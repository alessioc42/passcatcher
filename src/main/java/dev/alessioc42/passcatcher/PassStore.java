package dev.alessioc42.passcatcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Transactional, revision-checked, batch-atomic local filesystem store under <rootDir>/<id>/.
 * - Requires an explicit non-null StoreCipher (test-only plaintext factory is explicit).
 * - Defers crash recovery & legacy plaintext migration off the constructor (zero main-thread I/O).
 * - Journal recovery removes and verifies the pending journal BEFORE deleting the committed marker
 *   so no crash window can ever remove an already-committed batch.
 * - Validates serialized metadata round-trips through MiniJson before committing.
 * - Uses authoritative on-disk sibling inspection for shared bundle-source cleanup.
 * - Serves listSummariesDetailed() from an authoritative in-memory summary cache without repeated
 *   directory scans once warmed.
 */
public final class PassStore {
    public static final String DIR_NAME = "passes";
    private static final String POINTER_FILE = "current";
    private static final String META_FILE = "meta.json";
    private static final String RAW_FILE = "raw.json";
    private static final String ARCHIVE_FILE = "archive.pkpass";
    private static final String IMAGES_DIR = "images";
    private static final String BUNDLES_DIR = ".bundles";
    private static final String BUNDLE_SOURCE_FILE = "source.json";
    private static final String BATCH_PREFIX = ".batch-";
    private static final String BATCH_PENDING_SUFFIX = ".pending";
    private static final String BATCH_COMMITTED_SUFFIX = ".committed";
    private static final String MIGRATION_MARKER = ".migrated-v1";

    private static final ConcurrentHashMap<String, Object> PATH_LOCKS = new ConcurrentHashMap<>();

    public static final class ConflictException extends IOException {
        private static final long serialVersionUID = 1L;

        public ConflictException(String message) {
            super(message);
        }
    }

    public static final class LoadResult {
        public enum Status {
            FOUND,
            MISSING,
            UNREADABLE_DECRYPT,
            CORRUPTED,
            IO_ERROR
        }

        public final Status status;
        public final String passId;
        public final PassModel pass;

        private LoadResult(Status status, String passId, PassModel pass) {
            this.status = status;
            this.passId = passId;
            this.pass = pass;
        }

        public static LoadResult found(PassModel pass) {
            return new LoadResult(Status.FOUND, pass.id, pass);
        }

        public static LoadResult error(Status status, String passId) {
            return new LoadResult(status, passId, null);
        }
    }

    public static final class UnreadableRecord {
        public final String passId;
        public final LoadResult.Status status;

        public UnreadableRecord(String passId, LoadResult.Status status) {
            this.passId = passId;
            this.status = status;
        }
    }

    public static final class ListResult {
        public final List<PassModel.Summary> summaries;
        public final List<UnreadableRecord> unreadable;

        public ListResult(List<PassModel.Summary> summaries, List<UnreadableRecord> unreadable) {
            this.summaries = Collections.unmodifiableList(summaries);
            this.unreadable = Collections.unmodifiableList(unreadable);
        }
    }

    private static final class CachedRecord {
        final PassModel.Summary summary;
        final UnreadableRecord unreadable;

        final String bundleSourceRef;

        CachedRecord(PassModel.Summary summary, UnreadableRecord unreadable) {
            this(summary, unreadable, null);
        }

        CachedRecord(PassModel.Summary summary, UnreadableRecord unreadable, String bundleSourceRef) {
            this.bundleSourceRef = bundleSourceRef;
            this.summary = summary;
            this.unreadable = unreadable;
        }
    }

    private static final class StagedPass {
        final PassModel pass;
        final File passDir;
        final String genName;
        final File finalGenDir;
        final boolean createdPassDir;

        StagedPass(PassModel pass, File passDir, String genName, File finalGenDir, boolean createdPassDir) {
            this.pass = pass;
            this.passDir = passDir;
            this.genName = genName;
            this.finalGenDir = finalGenDir;
            this.createdPassDir = createdPassDir;
        }
    }

    private final File rootDir;
    private final StoreCipher cipher;
    private final Object lock;
    private final Map<String, CachedRecord> summaryCache = new HashMap<>();
    private final Map<String, List<PassModel.Summary>> bundleIndex = new HashMap<>();
    private boolean initialized = false;
    private boolean cacheAuthoritative = false;

    /**
     * Explicit test-only factory creating an unencrypted store for JVM unit tests.
     */
    public static PassStore createUnencryptedForTest(File rootDir) {
        return new PassStore(rootDir, new StoreCipher.NoOp());
    }

    public PassStore(File rootDir, StoreCipher cipher) {
        if (rootDir == null) throw new IllegalArgumentException("Store rootDir must not be null");
        if (cipher == null) throw new IllegalArgumentException("StoreCipher must not be null");
        this.rootDir = rootDir;
        this.cipher = cipher;
        String key;
        try {
            key = rootDir.getCanonicalPath();
        } catch (IOException ex) {
            key = rootDir.getAbsolutePath();
        }
        Object existing = PATH_LOCKS.putIfAbsent(key, new Object());
        this.lock = existing != null ? existing : PATH_LOCKS.get(key);
    }

    /**
     * Runs startup crash recovery, orphaned bundle cleanup, and legacy plaintext migration
     * on a background thread (never on Application.onCreate main thread).
     */
    public void initializeAndMigrate() {
        synchronized (lock) {
            ensureInitializedLocked();
        }
    }

    private void ensureInitializedLocked() {
        if (initialized) return;
        if (!rootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            rootDir.mkdirs();
        }
        recoverIncompleteBatchesLocked();
        initialized = true;
        if (!(cipher instanceof StoreCipher.NoOp)) migrateLegacyPlaintextLocked();
        rebuildCacheFromDiskLocked();
        reconcileOrphanedBundlesLocked();
    }

    public PassModel saveNew(PassModel pass) throws IOException {
        List<PassModel> saved = saveBatch(Collections.singletonList(pass));
        return saved.get(0);
    }

    public PassModel save(PassModel pass) throws IOException {
        return saveNew(pass);
    }

    /**
     * Atomically persists a batch of one or more new passes with idempotent crash recovery.
     * Cleanup ALWAYS deletes and verifies the pending journal BEFORE removing the commit marker.
     */
    public List<PassModel> saveBatch(List<PassModel> passes) throws IOException {
        if (passes == null || passes.isEmpty()) {
            throw new IllegalArgumentException("Batch must contain at least one pass");
        }
        synchronized (lock) {
            ensureInitializedLocked();
            String batchId = UUID.randomUUID().toString().replace("-", "");
            File pendingJournal = new File(rootDir, BATCH_PREFIX + batchId + BATCH_PENDING_SUFFIX);
            File committedMarker = new File(rootDir, BATCH_PREFIX + batchId + BATCH_COMMITTED_SUFFIX);

            List<String> plannedIds = new ArrayList<>(passes.size());
            String sharedBundleId = null;
            String sharedBundleSource = null;
            for (PassModel p : passes) {
                p.id = sanitizeId(p.ensureId());
                p.revision = Math.max(1L, p.revision);
                if (plannedIds.contains(p.id) || new File(rootDir, p.id).exists()) {
                    throw new IOException("Duplicate or existing pass ID");
                }
                plannedIds.add(p.id);
                if (p.bundleSourceRef != null && !p.bundleSourceRef.isEmpty()
                        && p.payload.sharedBundleSource != null && sharedBundleSource == null) {
                    sharedBundleId = sanitizeId(p.bundleSourceRef);
                    sharedBundleSource = p.payload.sharedBundleSource;
                }
            }

            StringBuilder journal = new StringBuilder();
            if (sharedBundleId != null) {
                if (new File(new File(rootDir, BUNDLES_DIR), sharedBundleId).exists()) {
                    throw new IOException("Existing bundle ID");
                }
                journal.append("bundle:").append(sharedBundleId).append('\n');
            }
            for (String pid : plannedIds) {
                journal.append("pass:").append(pid).append('\n');
            }
            writeBytesAtomic(pendingJournal, journal.toString().getBytes(StandardCharsets.UTF_8));

            List<StagedPass> staged = new ArrayList<>(passes.size());
            boolean rolledBack = false;
            boolean batchCommitted = false;

            try {
                if (sharedBundleId != null && sharedBundleSource != null) {
                    writeBundleSource(sharedBundleId, sharedBundleSource);

                }

                for (PassModel p : passes) {
                    staged.add(stageGeneration(p, stageDir -> writePayload(stageDir, p)));
                }

                for (StagedPass sp : staged) {
                    writeBytesAtomic(new File(sp.passDir, POINTER_FILE),
                            sp.genName.getBytes(StandardCharsets.UTF_8));
                }

                // Durable commit marker
                writeBytesAtomic(committedMarker, "ok".getBytes(StandardCharsets.UTF_8));
                batchCommitted = true;

                for (StagedPass sp : staged) {
                    cleanLegacyRootFiles(sp.passDir);
                    sp.pass.payload.sharedBundleSource = null;
                    sp.pass.payload.originalPkpassBytes = null;
                    summaryCache.put(sp.pass.id, new CachedRecord(sp.pass.toSummary(), null, sp.pass.bundleSourceRef));
                }
                rebuildBundleIndex();
                return new ArrayList<>(passes);
            } catch (IOException | RuntimeException ex) {
                if (!batchCommitted) {
                    boolean removed = true;
                    for (String id : plannedIds) {
                        removed &= deleteRecursiveVerified(new File(rootDir, id));
                        summaryCache.remove(id);
                    }
                    if (sharedBundleId != null) {
                        removed &= deleteRecursiveVerified(new File(new File(rootDir, BUNDLES_DIR), sharedBundleId));
                    }
                    rolledBack = removed;
                    rebuildBundleIndex();
                }
                if (ex instanceof IOException) throw (IOException) ex;
                throw new IOException("Batch save failed", ex);
            } finally {
                if (batchCommitted || rolledBack) cleanupBatchJournalSafe(pendingJournal, committedMarker, batchCommitted);
            }
        }
    }

    /**
     * Idempotent journal cleanup:
     * - When committed: ALWAYS delete and verify pendingJournal FIRST; ONLY delete committedMarker
     *   if pendingJournal is verified gone! That eliminates the crash window where pending exists
     *   without committed.
     * - When rolled back: delete pendingJournal only after rollback finishes.
     */
    static void cleanupBatchJournalSafe(File pendingJournal, File committedMarker, boolean committed) {
        if (committed) {
            boolean pendingGone = !pendingJournal.exists() || pendingJournal.delete() || !pendingJournal.exists();
            if (pendingGone && committedMarker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                committedMarker.delete();
            }
        } else {
            if (pendingJournal.exists()) {
                //noinspection ResultOfMethodCallIgnored
                pendingJournal.delete();
            }
        }
    }

    public PassModel updateIfRevisionMatches(PassModel updated, long expectedRevision) throws IOException {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId = sanitizeId(updated.id);
            updated.id = safeId;
            LoadResult currentRes = loadInternalDetailed(safeId, false);
            if (currentRes.status == LoadResult.Status.MISSING) {
                throw new ConflictException("Pass was deleted before update completed");
            }
            if (currentRes.status != LoadResult.Status.FOUND || currentRes.pass == null) {
                throw new IOException("Existing pass record cannot be read safely");
            }
            if (currentRes.pass.revision != expectedRevision) {
                throw new ConflictException("Pass was modified concurrently (expected rev "
                        + expectedRevision + ", found " + currentRes.pass.revision + ")");
            }
            updated.revision = expectedRevision + 1L;
            String oldGen = readPointerName(new File(rootDir, safeId));
            if (updated.heroImageUrl != null && updated.heroImageUrl.equals(currentRes.pass.heroImageUrl)
                    && !updated.payload.extractedImages.containsKey("hero.png")) {
                File hero = new File(new File(resolveActiveGenDir(new File(rootDir, safeId)), IMAGES_DIR), "hero.png");
                if (hero.isFile()) updated.payload.extractedImages.put("hero.png", cipher.decrypt(readRawBytes(hero)));
            }
            return replaceGenerationLocked(updated, oldGen, stageDir -> writePayload(stageDir, updated));
        }
    }

    private interface Contents {
        void writeTo(File stageDir) throws IOException;
    }

    private PassModel replaceGenerationLocked(PassModel updated, String oldGen, Contents contents) throws IOException {
        StagedPass staged = stageGeneration(updated, contents);
        boolean committed = false;
        try {
            writeBytesAtomic(new File(staged.passDir, POINTER_FILE),
                    staged.genName.getBytes(StandardCharsets.UTF_8));
            committed = true;
        } finally {
            if (!committed) {
                deleteRecursiveVerified(staged.finalGenDir);
            }
        }
        if (oldGen != null && !oldGen.equals(staged.genName)) {
            deleteRecursiveVerified(new File(staged.passDir, oldGen));
        }
        cleanLegacyRootFiles(staged.passDir);
        updated.payload.originalPkpassBytes = null;
        summaryCache.put(updated.id, new CachedRecord(updated.toSummary(), null, updated.bundleSourceRef));
        rebuildBundleIndex();
        return updated;
    }

    /** All other files stay as they are. Encrypting them again would hold up the store for seconds. */
    public void saveImageIfRevisionMatches(String passId, long expectedRevision,
                                           String filename, byte[] data) throws IOException {
        byte[] sealed = cipher.encrypt(data);
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId = sanitizeId(passId);
            String safeName = sanitizeFileName(filename);
            if (safeName == null) throw new IOException("Invalid image filename");
            LoadResult currentRes = loadInternalDetailed(safeId, false);
            if (currentRes.status != LoadResult.Status.FOUND
                    || currentRes.pass == null
                    || currentRes.pass.revision != expectedRevision) {
                throw new ConflictException("Pass changed or was deleted");
            }
            File active = resolveActiveGenDir(new File(rootDir, safeId));
            PassModel pass = currentRes.pass;
            pass.revision = expectedRevision + 1L;
            replaceGenerationLocked(pass, readPointerName(new File(rootDir, safeId)), stageDir -> {
                for (String name : new String[]{RAW_FILE, ARCHIVE_FILE}) {
                    File file = new File(active, name);
                    if (file.isFile()) writeBytesSync(new File(stageDir, name), readRawBytes(file));
                }
                File images = new File(stageDir, IMAGES_DIR);
                if (!images.mkdirs()) throw new IOException("Cannot create staged images directory");
                File old = new File(active, IMAGES_DIR);
                if (old.exists()) {
                    for (File image : listChecked(old)) {
                        if (image.isFile() && !image.getName().equals(safeName)) {
                            writeBytesSync(new File(images, image.getName()), readRawBytes(image));
                        }
                    }
                }
                writeBytesSync(new File(images, safeName), sealed);
            });
        }
    }

    /** Read metadata and payloads under the same store lock, then package off-lock. */
    List<PassModel> exportSnapshot(String[] ids, long[] revisions) throws IOException {
        synchronized (lock) {
            ensureInitializedLocked();
            if (ids.length == 0 || ids.length != revisions.length) throw new IOException("Invalid selection");
            List<PassModel> models = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < ids.length; i++) {
                String safeId = sanitizeId(ids[i]);
                if (!seen.add(safeId)) throw new IOException("Duplicate bundle member");
                PassModel model = load(safeId, false);
                if (model == null || model.revision != revisions[i]) {
                    throw new ConflictException("Pass changed or unavailable");
                }
                if (ids.length > 1 && (model.bundleId == null
                        || (i > 0 && !model.bundleId.equals(models.get(0).bundleId)))) {
                    throw new ConflictException("Incomplete bundle");
                }
                model.payload.originalPkpassBytes = readOriginalPkpass(model.id);
                if (model.payload.originalPkpassBytes == null) {
                    if (model.payload.hasStoredOriginal) throw new IOException("Missing original");
                    model.payload.extractedImages.putAll(readAllImages(model.id));
                }
                models.add(model);
            }
            if (ids.length > 1) {
                List<PassModel.Summary> liveMembers = listBundleMembers(models.get(0).bundleId);
                if (liveMembers.size() != models.size()) {
                    throw new ConflictException("Incomplete bundle");
                }
            }
            return models;
        }
    }

    public boolean hasOriginalPkpass(String passId) {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId;
            try {
                safeId = sanitizeId(passId);
            } catch (IllegalArgumentException ignored) {
                return false;
            }
            File passDir = new File(rootDir, safeId);
            if (!passDir.isDirectory()) return false;
            File f = new File(resolveActiveGenDir(passDir), ARCHIVE_FILE);
            return f.isFile();
        }
    }

    public byte[] readOriginalPkpass(String passId) throws IOException {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId = sanitizeId(passId);
            File passDir = new File(rootDir, safeId);
            if (!passDir.isDirectory()) return null;
            File f = new File(resolveActiveGenDir(passDir), ARCHIVE_FILE);
            if (!f.isFile()) return null;
            return cipher.decrypt(readRawBytes(f));
        }
    }

    public Map<String, byte[]> readAllImages(String passId) throws IOException {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId = sanitizeId(passId);
            File passDir = new File(rootDir, safeId);
            Map<String, byte[]> out = new java.util.LinkedHashMap<>();
            if (!passDir.isDirectory()) return out;
            File imgDir = new File(resolveActiveGenDir(passDir), IMAGES_DIR);
            if (!imgDir.isDirectory()) return out;
            File[] files = imgDir.listFiles();
            if (files == null) return out;
            java.util.Arrays.sort(files, Comparator.comparing(File::getName));
            for (File f : files) {
                if (f.isFile()) {
                    out.put(f.getName(), cipher.decrypt(readRawBytes(f)));
                }
            }
            return out;
        }
    }

    public boolean hasImage(String passId, String filename) {
        synchronized (lock) {
            ensureInitializedLocked();
            File f = resolveImageFileInternal(passId, filename);
            return f != null && f.isFile();
        }
    }

    public byte[] readImageBytes(String passId, String filename) throws IOException {
        return readImageBytes(passId, filename, () -> true);
    }

    /** Decrypts without the lock: that can take seconds, and other passes must open meanwhile. */
    byte[] readImageBytes(String passId, String filename, java.util.function.BooleanSupplier wanted) throws IOException {
        byte[] stored;
        synchronized (lock) {
            ensureInitializedLocked();
            File f = resolveImageFileInternal(passId, filename);
            if (f == null || !f.isFile()) return null;
            stored = readRawBytes(f);
        }
        return cipher.decrypt(stored, wanted);
    }

    public File getImageFile(String passId, String filename) {
        synchronized (lock) {
            ensureInitializedLocked();
            File f = resolveImageFileInternal(passId, filename);
            return (f != null && f.exists()) ? f : null;
        }
    }

    private File resolveImageFileInternal(String passId, String filename) {
        String safeId = sanitizeId(passId);
        String safeName = sanitizeFileName(filename);
        if (safeName == null) return null;
        File passDir = new File(rootDir, safeId);
        if (!passDir.isDirectory()) return null;
        File genDir = resolveActiveGenDir(passDir);
        return new File(new File(genDir, IMAGES_DIR), safeName);
    }

    String sourceFor(PassModel pass) {
        if (pass == null) return null;
        return pass.bundleSourceRef == null ? pass.sourceUrl : loadBundleSource(pass.bundleSourceRef);
    }

    public String loadBundleSource(String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return null;
        synchronized (lock) {
            ensureInitializedLocked();
            String safeBundle;
            try {
                safeBundle = sanitizeId(bundleId);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
            // Older versions retained group links after a member was deleted.
            // Never disclose a token that also contains missing or unreadable tickets.
            if (!cacheAuthoritative) rebuildCacheFromDiskLocked();
            if (!cacheAuthoritative) return null;
            int expected = 0;
            int readable = 0;
            for (CachedRecord record : summaryCache.values()) {
                if (!safeBundle.equals(record.bundleSourceRef)) continue;
                // Legacy single records may have a source reference without a bundle size.
                int size = Math.max(1, record.summary.bundleSize);
                if (expected != 0 && expected != size) return null;
                expected = size;
                readable++;
            }
            if (readable == 0 || readable != expected) return null;
            File f = new File(new File(new File(rootDir, BUNDLES_DIR), safeBundle), BUNDLE_SOURCE_FILE);
            if (!f.isFile()) return null;
            try {
                return readDecryptedUtf8(f);
            } catch (IOException ignored) {
                return null;
            }
        }
    }

    /**
     * Serves valid pass summaries and unreadable records from the authoritative in-memory cache
     * (zero directory scans or decryptions on repeated calls after initial warm-up).
     */
    public ListResult listSummariesDetailed() {
        synchronized (lock) {
            ensureInitializedLocked();
            if (!cacheAuthoritative) {
                rebuildCacheFromDiskLocked();
            }
            List<PassModel.Summary> summaries = new ArrayList<>();
            List<UnreadableRecord> unreadable = new ArrayList<>();
            for (CachedRecord rec : summaryCache.values()) {
                if (rec.summary != null) {
                    PassModel.Summary summary = rec.summary;
                    List<PassModel.Summary> members = bundleIndex.get(summary.bundleId);
                    if (members != null && members.size() != summary.bundleSize) {
                        summary = summary.withBundlePosition(members.indexOf(summary), members.size());
                    }
                    summaries.add(summary);
                } else if (rec.unreadable != null) {
                    unreadable.add(rec.unreadable);
                }
            }
            summaries.sort(Comparator.comparingLong((PassModel.Summary s) -> s.interceptedAtMillis).reversed()
                    .thenComparingInt(s -> s.bundleIndex));
            unreadable.sort(Comparator.comparing(u -> u.passId));
            return new ListResult(summaries, unreadable);
        }
    }

    public List<PassModel.Summary> listSummaries() {
        return new ArrayList<>(listSummariesDetailed().summaries);
    }

    public List<PassModel.Summary> listBundleMembers(String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return new ArrayList<>();
        synchronized (lock) {
            ensureInitializedLocked();
            if (!cacheAuthoritative) {
                rebuildCacheFromDiskLocked();
            }
            List<PassModel.Summary> indexed = bundleIndex.get(bundleId);
            return indexed == null ? new ArrayList<>() : new ArrayList<>(indexed);
        }
    }

    public List<PassModel> listAll() {
        synchronized (lock) {
            ensureInitializedLocked();
            List<PassModel> result = new ArrayList<>();
            File[] dirs = rootDir.listFiles();
            if (dirs == null) return result;
            for (File d : dirs) {
                if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                LoadResult r = loadInternalDetailed(d.getName(), false);
                if (r.status == LoadResult.Status.FOUND && r.pass != null) {
                    result.add(r.pass);
                }
            }
            result.sort((a, b) -> Long.compare(b.interceptedAtMillis, a.interceptedAtMillis));
            return result;
        }
    }

    public PassModel load(String passId) {
        return load(passId, true);
    }

    public PassModel load(String passId, boolean includeRawJson) {
        LoadResult res = loadDetailed(passId, includeRawJson);
        return res.status == LoadResult.Status.FOUND ? res.pass : null;
    }

    public LoadResult loadDetailed(String passId, boolean includeRawJson) {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId;
            try {
                safeId = sanitizeId(passId);
            } catch (IllegalArgumentException ex) {
                return LoadResult.error(LoadResult.Status.MISSING, passId);
            }
            return loadInternalDetailed(safeId, includeRawJson);
        }
    }

    public String loadRawJson(String passId) {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId = sanitizeId(passId);
            File passDir = new File(rootDir, safeId);
            if (!passDir.isDirectory()) return null;
            File raw = new File(resolveActiveGenDir(passDir), RAW_FILE);
            if (!raw.exists()) return null;
            try {
                return readDecryptedUtf8(raw);
            } catch (IOException ignored) {
                return null;
            }
        }
    }

    /**
     * Deletes a pass directory, verifying every File.delete() return value.
     * Determines shared bundle-source cleanup authoritatively from disk rather than cache state.
     */
    public boolean delete(String passId) {
        return deleteChecked(passId, false) == DeleteResult.DELETED;
    }

    public enum DeleteResult { DELETED, RECOVERED, FAILED }

    public DeleteResult deleteIfStillUnreadable(String passId) {
        return deleteChecked(passId, true);
    }

    private DeleteResult deleteChecked(String passId, boolean unreadableOnly) {
        synchronized (lock) {
            ensureInitializedLocked();
            String safeId = sanitizeId(passId);
            LoadResult existing = loadInternalDetailed(safeId, false);
            if (existing.status == LoadResult.Status.FOUND && existing.pass != null) {
                if (unreadableOnly) return DeleteResult.RECOVERED;
                // A shared Google token contains all tickets. Remove it first so a
                // crash cannot leave a deleted ticket accessible from its siblings.
                String ref = existing.pass.bundleSourceRef;
                if (ref != null && !ref.isEmpty()) {
                    File source = new File(new File(rootDir, BUNDLES_DIR), sanitizeId(ref));
                    if (!deleteRecursiveVerified(source)) return DeleteResult.FAILED;
                }
            }

            File passDir = new File(rootDir, safeId);
            boolean deleted = deleteRecursiveVerified(passDir);
            if (!deleted && passDir.exists()) {
                deleted = deleteRecursiveVerified(passDir);
            }
            if (!deleted || passDir.exists()) {
                cacheAuthoritative = false;
                return DeleteResult.FAILED;
            }

            summaryCache.remove(safeId);
            rebuildBundleIndex();

            return DeleteResult.DELETED;
        }
    }

    public void deleteOrThrow(String passId) throws IOException {
        if (!delete(passId)) {
            throw new IOException("Failed to remove pass files from storage");
        }
    }

    public void invalidateCache() {
        synchronized (lock) {
            summaryCache.clear();
            bundleIndex.clear();
            cacheAuthoritative = false;
        }
    }

    private void rebuildCacheFromDiskLocked() {
        summaryCache.clear();
        File[] dirs = rootDir.listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                String safeId = d.getName();
                LoadResult lr = loadInternalDetailed(safeId, false);
                if (lr.status == LoadResult.Status.FOUND && lr.pass != null) {
                    summaryCache.put(safeId, new CachedRecord(lr.pass.toSummary(), null, lr.pass.bundleSourceRef));
                } else if (lr.status != LoadResult.Status.MISSING) {
                    summaryCache.put(safeId, new CachedRecord(null, new UnreadableRecord(safeId, lr.status)));
                }
            }
        }
        rebuildBundleIndex();
        cacheAuthoritative = dirs != null;
    }

    private void rebuildBundleIndex() {
        bundleIndex.clear();
        for (CachedRecord rec : summaryCache.values()) {
            if (rec.summary != null && rec.summary.bundleId != null && !rec.summary.bundleId.isEmpty()) {
                bundleIndex.computeIfAbsent(rec.summary.bundleId, k -> new ArrayList<>()).add(rec.summary);
            }
        }
        for (List<PassModel.Summary> members : bundleIndex.values()) {
            members.sort(Comparator.comparingInt(s -> s.bundleIndex));
        }
    }

    private void reconcileOrphanedBundlesLocked() {
        File bundlesRoot = new File(rootDir, BUNDLES_DIR);
        if (!bundlesRoot.isDirectory()) return;
        File[] bDirs = bundlesRoot.listFiles();
        if (bDirs == null || bDirs.length == 0) return;

        if (!cacheAuthoritative) return;
        Set<String> referenced = new HashSet<>();
        for (CachedRecord record : summaryCache.values()) {
            if (record.unreadable != null) return;
            if (record.summary.bundleId != null) referenced.add(record.summary.bundleId);
            if (record.bundleSourceRef != null) referenced.add(record.bundleSourceRef);
        }
        for (File bd : bDirs) {
            if (bd.isDirectory() && !referenced.contains(bd.getName())) {
                deleteRecursiveVerified(bd);
            }
        }
    }

    /**
     * Transactionally re-encrypts any legacy unencrypted pass files and marks migration complete.
     */
    private void migrateLegacyPlaintextLocked() {
        File marker = new File(rootDir, ".migrated-v2");
        if (marker.isFile()) return;
        // v1 already migrated active records, but missed shared sources and obsolete files.
        boolean legacy = !new File(rootDir, MIGRATION_MARKER).exists();
        File[] entries = rootDir.listFiles();
        if (entries == null) return;
        boolean complete = true;
        for (File dir : entries) {
            if (!dir.isDirectory()) continue;
            try {
                if (BUNDLES_DIR.equals(dir.getName())) {
                    for (File bundle : listChecked(dir)) {
                        try {
                            migrateFile(new File(bundle, BUNDLE_SOURCE_FILE));
                        } catch (IOException | RuntimeException unavailable) {
                            complete = false;
                        }
                    }
                } else if (!dir.getName().startsWith(".")) {
                    migratePassDirectory(dir, legacy);
                }
            } catch (IOException | RuntimeException unavailable) {
                // A damaged record must not prevent migration of other passes.
                complete = false;
            }
        }
        if (complete) {
            try {
                writeBytesAtomic(marker, new byte[]{2});
            } catch (IOException ignored) {
                // Retry on startup. Normal reads always require authenticated ciphertext.
            }
        }
    }

    private void migratePassDirectory(File dir, boolean legacy) throws IOException {
        File active = resolveActiveGenDir(dir);
        File meta = new File(active, META_FILE);
        if (!meta.isFile()) throw new IOException("Missing active record");
        boolean changed = false;
        if (legacy) {
            changed = migrateFile(meta);
            changed |= migrateFile(new File(active, RAW_FILE));
            File images = new File(active, IMAGES_DIR);
            if (images.exists()) for (File img : listChecked(images)) changed |= migrateFile(img);
        }
        if (changed) {
            LoadResult loaded = loadInternalDetailed(dir.getName(), true);
            if (loaded.pass == null || !dir.getName().equals(loaded.pass.id)) throw new IOException("Invalid legacy record");
            File images = new File(active, IMAGES_DIR);
            if (images.exists()) for (File img : listChecked(images)) {
                loaded.pass.payload.extractedImages.put(img.getName(), cipher.decrypt(readRawBytes(img)));
            }
            updateIfRevisionMatches(loaded.pass, loaded.pass.revision);
            active = resolveActiveGenDir(dir);
        }
        if (!active.equals(dir) && loadInternalDetailed(dir.getName(), true).pass != null) {
            for (File file : listChecked(dir)) {
                String name = file.getName();
                if (!file.equals(active) && (name.startsWith("gen-") || name.startsWith(".stage-gen-")
                        || name.equals(META_FILE) || name.equals(RAW_FILE) || name.equals(IMAGES_DIR))) {
                    if (!deleteRecursiveVerified(file)) throw new IOException("Legacy cleanup incomplete");
                }
            }
        } else if (!active.equals(dir)) throw new IOException("Unreadable generation");
    }

    private static File[] listChecked(File dir) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("Directory unavailable");
        return files;
    }

    private boolean migrateFile(File file) throws IOException {
        if (!file.exists()) return false;
        byte[] source = readRawBytes(file);
        if (cipher.isEncryptedEnvelope(source)) return false;
        byte[] encrypted = cipher.encrypt(source);
        if (!java.util.Arrays.equals(cipher.decrypt(encrypted), source)) throw new IOException("Migration verification failed");
        writeBytesAtomic(file, encrypted);
        return true;
    }

    private void writeBundleSource(String safeBundleId, String source) throws IOException {
        File bundlesRoot = new File(rootDir, BUNDLES_DIR);
        File bundleDir = new File(bundlesRoot, safeBundleId);
        if (!bundleDir.exists() && !bundleDir.mkdirs()) {
            throw new IOException("Cannot create bundle source directory");
        }
        byte[] encrypted = cipher.encrypt(source.getBytes(StandardCharsets.UTF_8));
        writeBytesAtomic(new File(bundleDir, BUNDLE_SOURCE_FILE), encrypted);
    }

    private StagedPass stageGeneration(PassModel pass, Contents contents) throws IOException {
        // Enforce aggregate bounds & verify MiniJson round-trip BEFORE writing to disk (BUG-02)
        String metaJsonStr;
        try {
            metaJsonStr = MiniJson.stringify(pass.toMetadataMap(), 4 * 1024 * 1024);
            MiniJson.parseObject(metaJsonStr);
        } catch (RuntimeException ex) {
            throw new IOException("Serialized pass metadata exceeded reader limits", ex);
        }

        File passDir = new File(rootDir, pass.id);
        boolean createdPassDir = false;
        if (!passDir.exists()) {
            if (!passDir.mkdirs()) {
                throw new IOException("Cannot create pass directory");
            }
            createdPassDir = true;
        }

        String genName = "gen-" + pass.revision + "-" + UUID.randomUUID().toString().substring(0, 8);
        File stageDir = new File(passDir, ".stage-" + genName);
        File finalGenDir = new File(passDir, genName);

        boolean finalized = false;
        try {
            if (!stageDir.mkdirs()) {
                throw new IOException("Cannot create staging directory");
            }
            byte[] metaPlain = metaJsonStr.getBytes(StandardCharsets.UTF_8);
            writeBytesSync(new File(stageDir, META_FILE), cipher.encrypt(metaPlain));

            contents.writeTo(stageDir);

            if (!stageDir.renameTo(finalGenDir)) {
                throw new IOException("Failed to finalize staged pass generation");
            }
            finalized = true;
            return new StagedPass(pass, passDir, genName, finalGenDir, createdPassDir);
        } finally {
            if (!finalized) {
                deleteRecursiveVerified(stageDir);
                deleteRecursiveVerified(finalGenDir);
                if (createdPassDir) {
                    deleteRecursiveVerified(passDir);
                }
            }
        }
    }

    private void writePayload(File stageDir, PassModel pass) throws IOException {
        if (pass.payload.rawJson != null) {
            byte[] rawPlain = pass.payload.rawJson.getBytes(StandardCharsets.UTF_8);
            writeBytesSync(new File(stageDir, RAW_FILE), cipher.encrypt(rawPlain));
        }
        if (pass.payload.originalPkpassBytes != null && pass.payload.originalPkpassBytes.length > 0) {
            writeBytesSync(new File(stageDir, ARCHIVE_FILE), cipher.encrypt(pass.payload.originalPkpassBytes));
        }
        if (pass.payload.extractedImages != null && !pass.payload.extractedImages.isEmpty()) {
            File imgDir = new File(stageDir, IMAGES_DIR);
            if (!imgDir.mkdirs()) {
                throw new IOException("Cannot create staged images directory");
            }
            for (Map.Entry<String, byte[]> entry : pass.payload.extractedImages.entrySet()) {
                String safeImgName = sanitizeFileName(entry.getKey());
                if (safeImgName != null && entry.getValue() != null) {
                    writeBytesSync(new File(imgDir, safeImgName), cipher.encrypt(entry.getValue()));
                }
            }
        }
    }

    /**
     * Idempotent crash recovery:
     * - If BOTH pending & committed exist -> batch succeeded: delete & verify pending FIRST,
     *   then delete committed!
     * - If ONLY pending exists -> batch crashed before commit: roll back listed pass/bundle dirs,
     *   then delete pending.
     * - If ONLY committed exists -> clean up leftover committed marker.
     */
    void recoverIncompleteBatchesLocked() {
        File[] files = rootDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (!f.isFile() || !name.startsWith(BATCH_PREFIX)) continue;

            if (name.endsWith(BATCH_PENDING_SUFFIX)) {
                String batchId = name.substring(BATCH_PREFIX.length(), name.length() - BATCH_PENDING_SUFFIX.length());
                File committed = new File(rootDir, BATCH_PREFIX + batchId + BATCH_COMMITTED_SUFFIX);
                if (committed.exists()) {
                    // Already committed! Delete pending FIRST, and ONLY remove committed if pending is gone!
                    cleanupBatchJournalSafe(f, committed, true);
                } else {
                    try {
                        String content = new String(readRawBytes(f), StandardCharsets.UTF_8);
                        boolean allRemoved = true;
                        for (String line : content.split("\n")) {
                            String trimmed = line.trim();
                            if (trimmed.startsWith("pass:")) {
                                String pid = sanitizeFileName(trimmed.substring(5));
                                if (pid != null && !deleteRecursiveVerified(new File(rootDir, pid))) {
                                    allRemoved = false;
                                }
                            } else if (trimmed.startsWith("bundle:")) {
                                String bid = sanitizeFileName(trimmed.substring(7));
                                if (bid != null && !deleteRecursiveVerified(new File(new File(rootDir, BUNDLES_DIR), bid))) {
                                    allRemoved = false;
                                }
                            }
                        }
                        if (allRemoved) {
                            cleanupBatchJournalSafe(f, committed, false);
                        }
                    } catch (IOException ignored) {
                        // Preserve pending journal for retry on next startup
                    }
                }
            } else if (name.endsWith(BATCH_COMMITTED_SUFFIX)) {
                String batchId = name.substring(BATCH_PREFIX.length(), name.length() - BATCH_COMMITTED_SUFFIX.length());
                File pending = new File(rootDir, BATCH_PREFIX + batchId + BATCH_PENDING_SUFFIX);
                if (!pending.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    private void cleanLegacyRootFiles(File passDir) {
        File legacyMeta = new File(passDir, META_FILE);
        if (legacyMeta.exists()) {
            //noinspection ResultOfMethodCallIgnored
            legacyMeta.delete();
        }
        File legacyRaw = new File(passDir, RAW_FILE);
        if (legacyRaw.exists()) {
            //noinspection ResultOfMethodCallIgnored
            legacyRaw.delete();
        }
        File legacyImages = new File(passDir, IMAGES_DIR);
        if (legacyImages.exists()) {
            deleteRecursiveVerified(legacyImages);
        }
    }

    private LoadResult loadInternalDetailed(String safeId, boolean includeRawJson) {
        File passDir = new File(rootDir, safeId);
        if (!passDir.isDirectory()) return LoadResult.error(LoadResult.Status.MISSING, safeId);
        File genDir = resolveActiveGenDir(passDir);
        File meta = new File(genDir, META_FILE);
        if (!meta.exists()) {
            return LoadResult.error(LoadResult.Status.CORRUPTED, safeId);
        }
        try {
            String metaJson = readDecryptedUtf8(meta);
            Map<String, Object> map = MiniJson.parseObject(metaJson);
            PassModel pass = PassModel.fromMetadataMap(map);
            pass.id = safeId;
            pass.payload.hasStoredOriginal = new File(genDir, ARCHIVE_FILE).isFile();
            if (includeRawJson) {
                File raw = new File(genDir, RAW_FILE);
                if (raw.exists()) {
                    pass.payload.rawJson = readDecryptedUtf8(raw);
                }
            }
            return LoadResult.found(pass);
        } catch (StoreCipher.DecryptionException ex) {
            return LoadResult.error(LoadResult.Status.UNREADABLE_DECRYPT, safeId);
        } catch (IOException ex) {
            return LoadResult.error(LoadResult.Status.IO_ERROR, safeId);
        } catch (RuntimeException ex) {
            return LoadResult.error(LoadResult.Status.CORRUPTED, safeId);
        }
    }

    private File resolveActiveGenDir(File passDir) {
        String ptr = readPointerName(passDir);
        if (ptr != null) {
            File candidate = new File(passDir, ptr);
            if (candidate.isDirectory()) return candidate;
        }
        return passDir;
    }

    private static String readPointerName(File passDir) {
        File ptrFile = new File(passDir, POINTER_FILE);
        if (!ptrFile.exists()) return null;
        try {
            String raw = new String(readRawBytes(ptrFile), StandardCharsets.UTF_8).trim();
            String safe = sanitizeFileName(raw);
            return (safe != null && safe.startsWith("gen-")) ? safe : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    static boolean deleteRecursiveVerified(File f) {
        if (f == null || !f.exists()) return true;
        boolean ok = true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children == null) {
                ok = false;
            } else {
                for (File c : children) {
                    if (!deleteRecursiveVerified(c)) ok = false;
                }
            }
        }
        if (!f.delete()) {
            ok = false;
        }
        return ok && !f.exists();
    }

    private static String sanitizeId(String id) {
        if (id == null) throw new IllegalArgumentException("Pass ID is null");
        String cleaned = id.replaceAll("[^A-Za-z0-9_-]", "");
        if (cleaned.isEmpty()) throw new IllegalArgumentException("Invalid pass ID");
        return cleaned;
    }

    private static String sanitizeFileName(String name) {
        if (name == null) return null;
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "");
        if (cleaned.isEmpty() || cleaned.startsWith(".") || cleaned.contains("..")) return null;
        return cleaned;
    }

    private static void writeBytesSync(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
            out.getFD().sync();
        }
    }

    private static void writeBytesAtomic(File file, byte[] bytes) throws IOException {
        File tmp = new File(file.getParentFile(), "." + file.getName() + "." + UUID.randomUUID().toString().substring(0, 6) + ".tmp");
        try {
            writeBytesSync(tmp, bytes);
            if (!tmp.renameTo(file)) {
                throw new IOException("Atomic rename failed for " + file.getName());
            }
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private String readDecryptedUtf8(File file) throws IOException {
        byte[] decrypted = cipher.decrypt(readRawBytes(file));
        return new String(decrypted, StandardCharsets.UTF_8);
    }

    private static byte[] readRawBytes(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
