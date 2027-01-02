package dev.alessioc42.passcatcher;

import android.app.Application;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.database.Cursor;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.provider.Settings;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Application-scoped coordinator holding:
 * - Single encrypted PassStore (initialized & migrated off the main thread) & PassImportService
 * - Dedicated I/O executor (2 threads) isolated from single-thread barcodeExecutor
 * - Screen-privacy preference
 * - Immutable Activity-free ImportRequest FIFO queue, bounded completed-outcome queue (no dropped
 *   background completions), originating-input tracking, operation-ID-bound retry state, and
 *   rotation-surviving pending confirmation state.
 */
public final class PassCatcherApp extends Application {
    private static final String PREFS_NAME = "passcatcher_prefs";
    private static final String KEY_SCREEN_PRIVACY = "screen_privacy";
    private static final String KEY_TUTU_AUTO_FORWARD = "tutu_auto_forward";
    private static final String KEY_TUTU_PASS_THROUGH = "tutu_pass_through";
    private static final String COMPANION_KEY_ALIAS = "passcatcher_companion_v1";
    private static final int MAX_LOCAL_ARCHIVE_BYTES = 16 * 1024 * 1024;
    static final int MAX_COERCED_TEXT_CHARS = 512 * 1024;
    private static final int MAX_IMPORT_QUEUE_SIZE = 16;

    public enum EnqueueStatus {
        STARTED,
        QUEUED,
        QUEUE_FULL
    }

    public static final class ImportRequest {
        enum Type { TEXT, LOCAL_URI, CLIP_ITEM, CONFIRMED_URL, MEMORY_ARCHIVE }

        final Type type;
        final String text;
        final String originatingManualText;
        final boolean externalIntent;
        final Uri uri;
        java.util.concurrent.Future<InputStream> queuedStream;
        final ClipData.Item clipItem;
        final PassImportService.Outcome confirmedOutcome;
        private byte[] archive;
        private String archiveName;

        private ImportRequest(Type type, String text, String originatingManualText,
                              boolean externalIntent, Uri uri, ClipData.Item clipItem,
                              PassImportService.Outcome confirmedOutcome) {
            this.type = type;
            this.text = text != null && text.length() > MAX_COERCED_TEXT_CHARS ? null : text;
            this.originatingManualText = originatingManualText != null && originatingManualText.length() > MAX_COERCED_TEXT_CHARS ? null : originatingManualText;
            this.externalIntent = externalIntent;
            this.uri = uri;
            this.clipItem = clipItem;
            this.confirmedOutcome = confirmedOutcome;
        }

        public static ImportRequest fromText(String text) {
            return new ImportRequest(Type.TEXT, text, null, true, null, null, null);
        }

        public static ImportRequest fromManualText(String text) {
            return new ImportRequest(Type.TEXT, text, text, false, null, null, null);
        }

        public static ImportRequest fromLocalUri(Uri uri) {
            return fromLocalUri(uri, false);
        }

        public static ImportRequest fromLocalUri(Uri uri, boolean externalIntent) {
            return new ImportRequest(Type.LOCAL_URI, null, null, externalIntent, uri, null, null);
        }

        public static ImportRequest fromClipItem(ClipData.Item item) {
            return new ImportRequest(Type.CLIP_ITEM, null, null, true, null, item, null);
        }

        /** A pass the user has just accepted from the browser companion. */
        static ImportRequest fromCompanion(CompanionProtocol.Incoming incoming) {
            if (incoming.archive == null) {
                return new ImportRequest(Type.TEXT, incoming.text, null, false, null, null, null);
            }
            ImportRequest request = new ImportRequest(Type.MEMORY_ARCHIVE, null, null, false, null, null, null);
            request.archive = incoming.archive;
            request.archiveName = incoming.filename;
            return request;
        }

        public static ImportRequest fromConfirmed(PassImportService.Outcome outcome,
                                                  String originatingManualText,
                                                  boolean externalIntent) {
            return new ImportRequest(Type.CONFIRMED_URL, null, originatingManualText, externalIntent, null, null, outcome);
        }
    }

    public static final class CompletedImport {
        public final int count;
        public final String firstId;
        public final String originatingManualText;
        public final boolean externalIntent;
        public final boolean passThrough;
        public final TutuPassPackager.PackageResult handoffPackage;
        public final TutuPassPackager.Eligibility handoffEligibility;

        CompletedImport(PassImportService.Outcome outcome, String originatingManualText, boolean externalIntent) {
            count = outcome.savedPasses.size();
            firstId = (outcome.kind == PassImportService.Outcome.Kind.SAVED && count > 0)
                    ? outcome.savedPasses.get(0).id : null;
            this.originatingManualText = originatingManualText != null && originatingManualText.length() > MAX_COERCED_TEXT_CHARS ? null : originatingManualText;
            this.externalIntent = externalIntent;
            this.passThrough = outcome.kind == PassImportService.Outcome.Kind.STAGED_HANDOFF;
            this.handoffPackage = outcome.handoffPackage;
            this.handoffEligibility = outcome.handoffEligibility;
        }
    }

    public static final class ImportUiState {
        public final boolean busy;
        public final int queuedCount;
        public final PassImportService.Outcome pendingConfirmation;
        public final List<CompletedImport> completedOutcomes;
        public final PassImportService.Outcome activeError;
        public final boolean canRetry;

        ImportUiState(boolean busy, int queuedCount,
                      PassImportService.Outcome pendingConfirmation,
                      List<CompletedImport> completedOutcomes,
                      PassImportService.Outcome activeError,
                      boolean canRetry) {
            this.busy = busy;
            this.queuedCount = queuedCount;
            this.pendingConfirmation = pendingConfirmation;
            this.completedOutcomes = completedOutcomes == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(completedOutcomes);
            this.activeError = activeError;
            this.canRetry = canRetry;
        }
    }

    public interface ImportListener {
        void onImportStateChanged(ImportUiState state);
    }

    private PassStore store;
    private PassImportService importService;
    private ExecutorService ioExecutor;
    private ExecutorService imageExecutor;
    private ExecutorService barcodeExecutor;
    private Handler mainHandler;
    private CompanionReceiver companion;

    private final Object importLock = new Object();
    private final Deque<ImportRequest> pendingQueue = new ArrayDeque<>();
    private CompletedImport pendingHandoff;
    private final List<CompletedImport> savedNotifications = new ArrayList<>();
    private long operationSeq = 0L;
    private boolean importBusy = false;
    private PassImportService.Outcome pendingConfirmation = null;
    private String pendingConfirmationOriginText = null;
    private boolean pendingConfirmationExternalIntent = false;
    private PassImportService.Outcome lastErrorOutcome = null;
    private ImportRequest retryableRequest = null;
    private ImportListener activeListener = null;
    private volatile boolean listDirty = true;

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        ioExecutor = Executors.newFixedThreadPool(2);
        imageExecutor = Executors.newFixedThreadPool(2);
        barcodeExecutor = Executors.newSingleThreadExecutor();
        File passesDir = new File(getFilesDir(), PassStore.DIR_NAME);
        AndroidKeystoreCipher cipher = new AndroidKeystoreCipher();
        store = new PassStore(passesDir, cipher);
        importService = new PassImportService(store);
        companion = createCompanion();
        // Perform startup crash recovery & legacy plaintext migration off the main thread!
        ioExecutor.execute(() -> {
            store.initializeAndMigrate();
            keySecurityLevel = cipher.queryKeySecurityLevel();
            publishReceiveShortcut();
        });
    }

    private CompanionReceiver createCompanion() {
        CompanionPairings pairings = new CompanionPairings(getFilesDir(), new AndroidKeystoreCipher(COMPANION_KEY_ALIAS));
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        worker.allowCoreThreadTimeOut(true);
        return new CompanionReceiver(pairings, () -> {
            String name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
            return name == null || name.isEmpty() ? Build.MODEL : name;
        }, CompanionNetworks::find, worker, mainHandler::postDelayed, SystemClock::elapsedRealtime);
    }

    CompanionReceiver getCompanion() {
        return companion;
    }

    /** Dynamic, because a shortcut in XML would name the release package in development builds. */
    private void publishReceiveShortcut() {
        try {
            ShortcutManager manager = getSystemService(ShortcutManager.class);
            if (manager == null) return;
            manager.setDynamicShortcuts(Collections.singletonList(new ShortcutInfo.Builder(this, "receive")
                    .setShortLabel(getString(R.string.companion_shortcut))
                    .setLongLabel(getString(R.string.companion_title))
                    .setIcon(Icon.createWithResource(this, R.drawable.ic_devices_shortcut))
                    .setIntent(new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_RECEIVE))
                    .build()));
        } catch (RuntimeException ignored) {
            // The menu item does the same.
        }
    }

    volatile String keySecurityLevel = "…";

    public PassStore getStore() {
        return store;
    }

    public PassImportService getImportService() {
        return importService;
    }

    public ExecutorService getIoExecutor() {
        return ioExecutor;
    }

    /** For images, which can take long: a page never waits behind them. Two, so that a download holds up no other. */
    ExecutorService getImageExecutor() {
        return imageExecutor;
    }

    public ExecutorService getBarcodeExecutor() {
        return barcodeExecutor;
    }

    public Handler getMainHandler() {
        return mainHandler;
    }

    public boolean isScreenPrivacyEnabled() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        return prefs.getBoolean(KEY_SCREEN_PRIVACY, true);
    }

    public void setScreenPrivacyEnabled(boolean enabled) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SCREEN_PRIVACY, enabled)
                .apply();
    }

    public boolean isTutuAutoForwardEnabled() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_TUTU_AUTO_FORWARD, false);
    }

    public void setTutuAutoForwardEnabled(boolean enabled) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_TUTU_AUTO_FORWARD, enabled)
                .apply();
    }

    public boolean isTutuPassThroughEnabled() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_TUTU_PASS_THROUGH, false);
    }

    public void setTutuPassThroughEnabled(boolean enabled) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_TUTU_PASS_THROUGH, enabled)
                .apply();
    }

    public boolean isLinkIntroShown() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean("setup_sheet_shown", false);
    }

    public void setLinkIntroShown() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean("setup_sheet_shown", true)
                .apply();
    }

    public void markListDirty() {
        listDirty = true;
    }

    public boolean consumeListDirty() {
        boolean was = listDirty;
        listDirty = false;
        return was;
    }

    public void attachImportListener(ImportListener listener) {
        final ImportUiState snapshot;
        synchronized (importLock) {
            activeListener = listener;
            if (listener == null) return;
            List<CompletedImport> drained = snapshotCompletionsLocked();
            snapshot = new ImportUiState(
                    importBusy,
                    pendingQueue.size(),
                    pendingConfirmation,
                    drained,
                    lastErrorOutcome,
                    retryableRequest != null);
        }
        listener.onImportStateChanged(snapshot);
    }

    /**
     * In split screen two windows are resumed. Questions and results belong where the user starts an
     * import, unless another window is still showing something about an earlier one.
     */
    void showImportsIn(ImportListener window) {
        synchronized (importLock) {
            // Idle means there is nothing to tell the window. The import that follows does that.
            if (activeListener != window && isImportIdle()) activeListener = window;
        }
    }

    public void detachImportListener(ImportListener listener) {
        synchronized (importLock) {
            if (activeListener == listener) {
                activeListener = null;
            }
        }
    }

    public EnqueueStatus enqueueImport(ImportRequest request) {
        if (request == null) return EnqueueStatus.QUEUE_FULL;
        synchronized (importLock) {
            if (importBusy || pendingConfirmation != null || pendingHandoff != null || lastErrorOutcome != null) {
                if (pendingQueue.size() >= MAX_IMPORT_QUEUE_SIZE) {
                    return EnqueueStatus.QUEUE_FULL;
                }
                if (request.uri != null && "content".equalsIgnoreCase(request.uri.getScheme())) {
                    // Open while the sender's temporary grant is live. Keep only a descriptor
                    // until this bounded queue reaches the request, never a full archive.
                    request.queuedStream = ioExecutor.submit(() -> getContentResolver().openInputStream(request.uri));
                }
                pendingQueue.addLast(request);
                dispatchStateLocked();
                return EnqueueStatus.QUEUED;
            }
            startRequestLocked(request);
            return EnqueueStatus.STARTED;
        }
    }

    /** Nothing is running, waiting, undecided, showing an error or still to be announced. */
    boolean isImportIdle() {
        synchronized (importLock) {
            return !importBusy && pendingConfirmation == null && pendingHandoff == null
                    && pendingQueue.isEmpty() && lastErrorOutcome == null && savedNotifications.isEmpty();
        }
    }

    /** Starts the request only if {@link #isImportIdle()}. */
    boolean enqueueIfIdle(ImportRequest request) {
        synchronized (importLock) {
            if (!isImportIdle()) return false;
            startRequestLocked(request);
            return true;
        }
    }

    public boolean retryLastFailedImport() {
        synchronized (importLock) {
            if (retryableRequest == null) return false;
            ImportRequest req = retryableRequest;
            retryableRequest = null;
            lastErrorOutcome = null;
            if (importBusy || pendingConfirmation != null) {
                if (pendingQueue.size() >= MAX_IMPORT_QUEUE_SIZE) return false;
                pendingQueue.addFirst(req);
                dispatchStateLocked();
                return true;
            }
            startRequestLocked(req);
            return true;
        }
    }

    public void dismissError() {
        synchronized (importLock) {
            lastErrorOutcome = null;
            retryableRequest = null;
            advanceQueueLocked();
            dispatchStateLocked();
        }
    }

    private void advanceQueueLocked() {
        if (!importBusy && pendingConfirmation == null && pendingHandoff == null
                && lastErrorOutcome == null && !pendingQueue.isEmpty()) {
            startRequestLocked(pendingQueue.removeFirst());
        }
    }

    /** Returns whether another request is waiting. The caller must be the current handoff owner. */
    public boolean acknowledgeHandoff(CompletedImport completed) {
        synchronized (importLock) {
            if (completed == null || pendingHandoff != completed) return false;
            pendingHandoff = null;
            boolean more = !pendingQueue.isEmpty();
            advanceQueueLocked();
            return more;
        }
    }

    /** Confirms only the question that was on screen. Another window may have settled it already. */
    boolean confirmPendingConfirmation(PassImportService.Outcome shown) {
        synchronized (importLock) {
            if (pendingConfirmation != shown) return false;
            PassImportService.Outcome conf = pendingConfirmation;
            String orig = pendingConfirmationOriginText;
            boolean ext = pendingConfirmationExternalIntent;
            if (conf == null) return false;
            pendingConfirmation = null;
            pendingConfirmationOriginText = null;
            pendingConfirmationExternalIntent = false;
            startRequestLocked(ImportRequest.fromConfirmed(conf, orig, ext));
            return true;
        }
    }

    void cancelPendingConfirmation(PassImportService.Outcome shown) {
        synchronized (importLock) {
            if (pendingConfirmation != shown) return;
            pendingConfirmation = null;
            pendingConfirmationOriginText = null;
            pendingConfirmationExternalIntent = false;
            if (!importBusy && !pendingQueue.isEmpty()) {
                startRequestLocked(pendingQueue.removeFirst());
            } else {
                dispatchStateLocked();
            }
        }
    }

    private void startRequestLocked(final ImportRequest request) {
        final long opId = ++operationSeq;
        importBusy = true;
        lastErrorOutcome = null;
        retryableRequest = null;
        dispatchStateLocked();

        ioExecutor.execute(() -> {
            PassImportService.Outcome result;
            try {
                result = executeRequest(request);
            } catch (Exception ex) {
                result = PassImportService.Outcome.error(
                        PassImportService.PassError.UNEXPECTED_ERROR,
                        "Could not process wallet pass.");
            }
            if (result.kind == PassImportService.Outcome.Kind.SAVED) {
                markListDirty();
            }
            final PassImportService.Outcome finalResult = result;
            mainHandler.post(() -> onOperationFinished(opId, request, finalResult));
        });
    }

    private void onOperationFinished(long opId, ImportRequest request, PassImportService.Outcome result) {
        synchronized (importLock) {
            if (operationSeq != opId) return;
            importBusy = false;

            if (result.kind == PassImportService.Outcome.Kind.NEEDS_CONFIRMATION) {
                pendingConfirmation = result;
                pendingConfirmationOriginText = request.originatingManualText;
                pendingConfirmationExternalIntent = request.externalIntent;
                dispatchStateLocked();
                return;
            }

            if (result.kind == PassImportService.Outcome.Kind.ERROR) {
                lastErrorOutcome = result;
                // An archive in memory is final: reading the same bytes again cannot succeed.
                retryableRequest = request.type == ImportRequest.Type.CLIP_ITEM
                        || request.type == ImportRequest.Type.MEMORY_ARCHIVE ? null : request;
            } else {
                lastErrorOutcome = null;
                retryableRequest = null;
            }

            if (result.kind == PassImportService.Outcome.Kind.SAVED
                    || result.kind == PassImportService.Outcome.Kind.STAGED_HANDOFF) {
                CompletedImport completed = new CompletedImport(result, request.originatingManualText, request.externalIntent);
                if (completed.handoffPackage != null) {
                    // Hold at most one package in memory until the resumed activity acknowledges it.
                    pendingHandoff = completed;
                } else {
                    if (savedNotifications.size() >= MAX_IMPORT_QUEUE_SIZE) savedNotifications.remove(0);
                    savedNotifications.add(completed);
                }
            }
            dispatchStateLocked();
            advanceQueueLocked();
        }
    }

    private List<CompletedImport> snapshotCompletionsLocked() {
        if (pendingHandoff != null) {
            savedNotifications.clear(); // Already persisted and included in the list refresh.
            return java.util.Collections.singletonList(pendingHandoff);
        }
        List<CompletedImport> out = new ArrayList<>(savedNotifications);
        savedNotifications.clear();
        return out;
    }

    private void dispatchStateLocked() {
        final ImportListener listener = activeListener;
        if (listener == null) return;
        mainHandler.post(() -> {
            ImportUiState snapshot;
            synchronized (importLock) {
                if (activeListener != listener) return;
                snapshot = new ImportUiState(importBusy, pendingQueue.size(), pendingConfirmation,
                        snapshotCompletionsLocked(), lastErrorOutcome, retryableRequest != null);
            }
            listener.onImportStateChanged(snapshot);
        });
    }

    private PassImportService.HandoffMode resolveActiveHandoffMode() {
        if (!isTutuAutoForwardEnabled()) return PassImportService.HandoffMode.NONE;
        if (!TutuCompanion.detect(this).isVerified()) return PassImportService.HandoffMode.NONE;
        return isTutuPassThroughEnabled()
                ? PassImportService.HandoffMode.PASS_THROUGH
                : PassImportService.HandoffMode.SAVE_AND_PACKAGE;
    }

    private PassImportService.Outcome executeRequest(ImportRequest request) {
        long now = System.currentTimeMillis();
        PassImportService.HandoffMode mode = resolveActiveHandoffMode();
        switch (request.type) {
            case TEXT:
                return importService.importFromText(request.text, now, mode);
            case CONFIRMED_URL: {
                PassImportService.Outcome c = request.confirmedOutcome;
                return importService.fetchConfirmedUrl(
                        c.originalUrl, c.pendingUrl, c.pendingSourceType,
                        c.outerChain, c.confirmationKind != PassImportService.ConfirmationKind.HTML_LANDING_PKPASS,
                        now, mode);
            }
            case MEMORY_ARCHIVE:
                return importService.importLocalArchive(request.archive, request.archiveName, null, now, mode);
            case CLIP_ITEM:
                return executeClipItemImport(request.clipItem, now, mode);
            case LOCAL_URI:
                java.util.concurrent.Future<InputStream> opened = request.queuedStream;
                request.queuedStream = null;
                return executeLocalUriImport(request.uri, now, opened, mode);
            default:
                return PassImportService.Outcome.error(
                        PassImportService.PassError.UNEXPECTED_ERROR,
                        "Could not process wallet pass.");
        }
    }

    /**
     * Inspects ClipData.Item URI first so file/content shares route through the bounded archive
     * importer rather than being coerced to text (CONTRACT-05).
     */
    private PassImportService.Outcome executeClipItemImport(ClipData.Item item, long now,
                                                            PassImportService.HandoffMode mode) {
        if (item == null) {
            return PassImportService.Outcome.error(
                    PassImportService.PassError.NO_VALID_URL,
                    "No valid HTTPS wallet URL or JWT found.");
        }
        Uri clipUri = item.getUri();
        if (clipUri != null) {
            String scheme = clipUri.getScheme();
            if ("content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme)) {
                return executeLocalUriImport(clipUri, now, null, mode);
            }
            if ("https".equalsIgnoreCase(scheme)
                    || "wallet".equalsIgnoreCase(scheme)) {
                return importService.importFromText(clipUri.toString(), now, mode);
            }
        }
        try {
            CharSequence cs = item.coerceToText(this);
            if (cs == null) {
                return PassImportService.Outcome.error(
                        PassImportService.PassError.NO_VALID_URL,
                        "No valid HTTPS wallet URL or JWT found.");
            }
            if (cs.length() > MAX_COERCED_TEXT_CHARS) {
                return PassImportService.Outcome.error(
                        PassImportService.PassError.FILE_TOO_LARGE,
                        "Shared content exceeds maximum supported size.");
            }
            return importService.importFromText(cs.toString(), now, mode);
        } catch (SecurityException ex) {
            return PassImportService.Outcome.error(
                    PassImportService.PassError.FILE_OPEN_FAILED,
                    "Cannot read shared content.");
        }
    }

    private PassImportService.Outcome executeLocalUriImport(Uri uri, long now,
                                                            java.util.concurrent.Future<InputStream> opened,
                                                            PassImportService.HandoffMode mode) {
        if (uri == null) {
            return PassImportService.Outcome.error(
                    PassImportService.PassError.FILE_OPEN_FAILED,
                    "Cannot open selected file.");
        }
        if ("file".equalsIgnoreCase(uri.getScheme()) && isInsideAppPrivateDir(uri)) {
            return PassImportService.Outcome.error(
                    PassImportService.PassError.PRIVATE_PATH_BLOCKED,
                    "Refusing to open private app storage path.");
        }
        try (InputStream in = opened == null ? getContentResolver().openInputStream(uri) : opened.get()) {
            String displayName = resolveDisplayName(uri);
            if (in == null) {
                return PassImportService.Outcome.error(
                        PassImportService.PassError.FILE_OPEN_FAILED,
                        "Cannot open selected file.");
            }
            byte[] bytes = readBounded(in, MAX_LOCAL_ARCHIVE_BYTES);
            return importService.importLocalArchive(bytes, displayName, uri.toString(), now, mode);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return PassImportService.Outcome.error(PassImportService.PassError.FILE_OPEN_FAILED, "Interrupted");
        } catch (java.util.concurrent.ExecutionException ex) {
            return PassImportService.Outcome.error(PassImportService.PassError.FILE_OPEN_FAILED, "Cannot read share");
        } catch (ArchiveTooLargeException ex) {
            return PassImportService.Outcome.error(
                    PassImportService.PassError.FILE_TOO_LARGE,
                    "Selected pass archive exceeds the maximum allowed size.");
        } catch (IOException | SecurityException ex) {
            return PassImportService.Outcome.error(
                    PassImportService.PassError.FILE_OPEN_FAILED,
                    "Cannot open selected file.");
        }
    }

    private boolean isInsideAppPrivateDir(Uri uri) {
        try {
            String path = uri.getPath();
            if (path == null) return false;
            String canonical = new File(path).getCanonicalPath();
            String dataCanon = getApplicationInfo().dataDir != null
                    ? new File(getApplicationInfo().dataDir).getCanonicalPath() : null;
            String filesCanon = getFilesDir().getCanonicalPath();
            boolean inData = dataCanon != null && (canonical.equals(dataCanon) || canonical.startsWith(dataCanon + File.separator));
            boolean inFiles = canonical.equals(filesCanon) || canonical.startsWith(filesCanon + File.separator);
            return inData || inFiles;
        } catch (IOException ex) {
            return true;
        }
    }

    private String resolveDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (RuntimeException ignored) {
            // Fallback to URI segment
        }
        return uri.getLastPathSegment();
    }

    private static final class ArchiveTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        long total = 0;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new ArchiveTooLargeException();
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
