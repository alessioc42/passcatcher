package dev.alessioc42.passcatcher;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.transition.ChangeBounds;
import android.transition.ChangeClipBounds;
import android.transition.ChangeTransform;
import android.transition.Fade;
import android.transition.Transition;
import android.transition.TransitionListenerAdapter;
import android.transition.TransitionSet;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ticket visualizer & redacted interception inspector.
 * Delegates barcode rendering/TOTP scheduling to BarcodePresentationController,
 * image decoding to PassImageLoader, and async store/network ops to PassDetailCoordinator.
 */
public final class PassDetailActivity extends Activity {
    static final String EXTRA_PASS_ID = "pass_id";
    private static final int MAX_VISIBLE_FIELDS = 100;
    private static final int MAX_VISIBLE_ENTRIES = 100;
    private static final int MAX_CLIPBOARD_CHARS = 128_000;
    private static final int REQ_EXPORT_JSON = 2001;
    private static final int REQ_SAVE_PKPASS = 2002;

    /** Connects a card in the list with the ticket on this page, so one can grow into the other. */
    static String sharedName(String passId) {
        return "pass-" + passId;
    }

    private enum HandoffAction { SAVE, OPEN_TUTU, SHARE }

    private PassCatcherApp app;
    private PassDetailCoordinator coordinator;
    /** How long the page waits for its images, so that they are part of the opening motion. */
    private static final int IMAGE_WAIT_MS = 150;

    private volatile int imageLoad;
    private PassImageLoader.Images images = new PassImageLoader.Images();
    private PassImageLoader.Images lateImages;
    private Runnable waitingPage;
    private boolean ticketMoving;
    private long lateImagesFrom;
    private BarcodePresentationController barcodeController;

    private String passId;
    private PassModel pass;
    private List<PassModel.Summary> bundleMembers;
    private FrameLayout rootHost;

    private boolean urlsRevealed = false;
    private int revealGen = 0;
    private boolean rawJsonLoaded = false;
    private WalletUrlParser.UrlKind sourceKind;
    private long exportRevision = -1;
    private String exportId;
    private String[] saveIds;
    private long[] saveRevisions;
    private boolean restoreFullscreen;
    private boolean hasHero;
    private Runnable redactVisibleUrls;
    private final List<Runnable> collapseJson = new java.util.ArrayList<>();
    private AlertDialog activeDialog;

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("passId", passId); // Not always the one from the intent, see switchToSibling().
        state.putLong("exportRevision", exportRevision);
        state.putString("exportId", exportId);
        state.putStringArray("saveIds", saveIds);
        state.putLongArray("saveRevisions", saveRevisions);
        state.putBoolean("fullscreen", barcodeController != null && barcodeController.isFullscreen());
    }

    private void showDialogSecurely(AlertDialog dialog) {
        if (isFinishing() || isDestroyed()) return;
        if (activeDialog != null) activeDialog.dismiss();
        activeDialog = dialog;
        UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        dialog.show();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            exportRevision = savedInstanceState.getLong("exportRevision", -1);
            exportId = savedInstanceState.getString("exportId");
            saveIds = savedInstanceState.getStringArray("saveIds");
            saveRevisions = savedInstanceState.getLongArray("saveRevisions");
            restoreFullscreen = savedInstanceState.getBoolean("fullscreen");
        }
        app = (PassCatcherApp) getApplication();

        UiKit.applyScreenPrivacy(getWindow(), app.isScreenPrivacyEnabled());

        if (savedInstanceState != null) passId = savedInstanceState.getString("passId");
        if (passId == null) passId = getIntent().getStringExtra(EXTRA_PASS_ID);
        if (passId == null || passId.isEmpty()) {
            finish();
            return;
        }

        coordinator = new PassDetailCoordinator(app);
        barcodeController = new BarcodePresentationController(this, app);

        rootHost = new FrameLayout(this);
        rootHost.setBackgroundColor(UiKit.color(this, R.color.pc_bg));
        UiKit.applySystemBarPadding(rootHost, 0, 0, 0, 0);
        setContentView(rootHost);
        showLoadingState();
        prepareTransition(savedInstanceState == null);
        loadPassAsync();
    }

    private boolean awaitingTransition;

    /** Holds the card animation back until the ticket exists, but never for long. */
    private void prepareTransition(boolean opening) {
        TransitionSet grow = new TransitionSet().addTransition(new ChangeBounds())
                .addTransition(new ChangeTransform()).addTransition(new ChangeClipBounds());
        grow.setDuration(420).setInterpolator(UiKit.EASE);
        Transition shrink = grow.clone().setDuration(320);
        grow.addListener(new ImageMotion(true));
        shrink.addListener(new ImageMotion(false));
        getWindow().setSharedElementEnterTransition(grow);
        getWindow().setSharedElementReturnTransition(shrink);
        Fade fade = new Fade();
        fade.excludeTarget(android.R.id.statusBarBackground, true);
        fade.excludeTarget(android.R.id.navigationBarBackground, true);
        fade.setDuration(220);
        getWindow().setEnterTransition(fade);
        getWindow().setReturnTransition(fade.clone().setDuration(160));
        if (!opening) return;
        awaitingTransition = true;
        postponeEnterTransition();
        app.getMainHandler().postDelayed(this::startTransition, 500);
    }

    private ValueAnimator imageMotion;

    /** The card in the list has no images. They unfold and fold together with the card's own motion. */
    private final class ImageMotion extends TransitionListenerAdapter {
        private final boolean opening;

        ImageMotion(boolean opening) { this.opening = opening; }

        @Override public void onTransitionEnd(Transition transition) {
            ticketMoving = false;
            // The card returns to its place in the page only after this call.
            app.getMainHandler().postDelayed(PassDetailActivity.this::showLateImages, 50);
        }

        @Override public void onTransitionCancel(Transition transition) { onTransitionEnd(transition); }

        @Override public void onTransitionStart(Transition transition) {
            ticketMoving = true;
            TicketView card = ticketView;
            if (card == null) return;
            card.showImages(opening ? 0f : 1f);
            // Going back right after opening: both would move the images.
            if (imageMotion != null) imageMotion.cancel();
            ValueAnimator motion = imageMotion = ValueAnimator.ofFloat(opening ? 0f : 1f, opening ? 1f : 0f);
            motion.setDuration(transition.getDuration());
            motion.setInterpolator(UiKit.EASE);
            motion.addUpdateListener(a -> card.showImages((float) a.getAnimatedValue()));
            motion.start();
        }
    }

    private void startTransition() {
        if (!awaitingTransition) return;
        awaitingTransition = false;
        lateImagesFrom = SystemClock.uptimeMillis() + 700; // Until then the motion has started, if there is one.
        if (!isDestroyed()) startPostponedEnterTransition();
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean priv = app.isScreenPrivacyEnabled();
        UiKit.applyScreenPrivacy(getWindow(), priv);
        if (barcodeController != null) {
            barcodeController.applyScreenPrivacy(priv);
            barcodeController.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (redactVisibleUrls != null) redactVisibleUrls.run();
        for (Runnable collapse : collapseJson) collapse.run();
        revealGen++;
        urlsRevealed = false;
        if (isFinishing()) imageLoad++; // Nobody sees these images any more. The next page needs the time.
        if (barcodeController != null) {
            barcodeController.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) activeDialog.dismiss();
        if (barcodeController != null) barcodeController.onDestroy();
        if (coordinator != null) coordinator.destroy();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXPORT_JSON) {
            final String id = exportId;
            final long revision = exportRevision;
            exportId = null;
            exportRevision = -1;
            if (resultCode != RESULT_OK || id == null || data == null || data.getData() == null) return;
            final Uri outUri = data.getData();
            app.getIoExecutor().execute(() -> {
                boolean ok;
                try {
                    PassModel snapshot = app.getStore().load(id, true);
                    if (snapshot == null || snapshot.revision != revision || snapshot.payload.rawJson == null
                            || !"content".equals(outUri.getScheme())) throw new IOException("Invalid export");
                    String payload = snapshot.payload.rawJson;
                    try (OutputStream out = getContentResolver().openOutputStream(outUri, "wt")) {
                        if (out == null) throw new IOException("Cannot open export URI");
                        out.write(payload.getBytes(StandardCharsets.UTF_8));
                    }
                    ok = true;
                } catch (IOException | SecurityException ignored) {
                    ok = false;
                }
                final boolean saved = ok;
                app.getMainHandler().post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this,
                            saved ? R.string.toast_export_saved : R.string.toast_export_failed,
                            Toast.LENGTH_SHORT).show();
                });
            });
        } else if (requestCode == REQ_SAVE_PKPASS) {
            final String[] ids = saveIds;
            final long[] revisions = saveRevisions;
            saveIds = null;
            saveRevisions = null;
            if (resultCode != RESULT_OK || ids == null || revisions == null || data == null || data.getData() == null) return;
            final Uri outUri = data.getData();
            app.getIoExecutor().execute(() -> {
                boolean ok = false;
                try {
                    if (!"content".equals(outUri.getScheme())) throw new IOException("Invalid URI scheme");
                    TutuPassPackager.PackageResult pkg = buildPassPackageSync(ids, revisions, true);
                    if (pkg == null || pkg.bytes == null || pkg.bytes.length == 0) {
                        throw new IOException("Empty package");
                    }
                    try (OutputStream out = getContentResolver().openOutputStream(outUri, "wt")) {
                        if (out == null) throw new IOException("Cannot open destination URI");
                        out.write(pkg.bytes);
                    }
                    ok = true;
                } catch (IOException | RuntimeException ignored) {
                    ok = false;
                }
                final boolean saved = ok;
                app.getMainHandler().post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this,
                            saved ? R.string.toast_save_pass_ok : R.string.toast_save_pass_failed,
                            Toast.LENGTH_SHORT).show();
                });
            });
        }
    }

    private void showLoadingState() {
        rootHost.removeAllViews();
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.addView(new ProgressBar(this));
        TextView tv = UiKit.text(this, getString(R.string.status_loading), 14f, UiKit.color(this, R.color.pc_text_muted), false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = UiKit.dp(this, 10);
        tv.setLayoutParams(lp);
        center.addView(tv);
        rootHost.addView(center);
    }

    private void loadPassAsync() {
        final String requested = passId;
        coordinator.loadPass(requested, (result, members, hero, kind) -> {
            if (!requested.equals(passId)) return;
            if (isFinishing() || isDestroyed()) return;
            if (result.status == PassStore.LoadResult.Status.MISSING) {
                Toast.makeText(this, R.string.toast_pass_not_found, Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            if (result.status != PassStore.LoadResult.Status.FOUND || result.pass == null) {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                showRecoveryState(result.status);
                startTransition();
                return;
            }
            if (waitingPage != null) app.getMainHandler().removeCallbacks(waitingPage);
            images = new PassImageLoader.Images();
            lateImages = null;
            waitingPage = () -> {
                waitingPage = null;
                if (requested.equals(passId) && !isFinishing() && !isDestroyed()) showPass(result.pass, members, hero, kind);
            };
            app.getMainHandler().postDelayed(waitingPage, IMAGE_WAIT_MS);
            final int load = ++imageLoad;
            coordinator.loadImages(requested, () -> load == imageLoad, this::onImagesLoaded);
        });
    }

    private void onImagesLoaded(PassImageLoader.Images loaded) {
        if (waitingPage != null) {
            images = loaded;
            app.getMainHandler().removeCallbacks(waitingPage);
            waitingPage.run();
        } else {
            lateImages = loaded;
            app.getMainHandler().postDelayed(this::showLateImages,
                    Math.max(0, lateImagesFrom - SystemClock.uptimeMillis()));
        }
    }

    /** Unfolds images that came after the page. Not while the card moves, that holds back its layout. */
    private void showLateImages() {
        PassImageLoader.Images late = lateImages;
        if (late == null || ticketMoving || isFinishing() || isDestroyed()) return;
        lateImages = null;
        if (late.logo != null) {
            logoView.setImageBitmap(late.logo);
            logoView.setVisibility(View.VISIBLE);
            logoView.setAlpha(0f);
            logoView.animate().alpha(1f).setDuration(280);
        }
        unfold(bannerBox, late.banner);
        unfold(thumbnailBox, late.thumbnail);
    }

    private static void unfold(FrameLayout box, Bitmap image) {
        if (image == null) return;
        ((ImageView) box.getChildAt(0)).setImageBitmap(image);
        UiKit.expand(box, true);
    }

    private void showPass(PassModel loaded, List<PassModel.Summary> members, boolean hero, WalletUrlParser.UrlKind kind) {
        if (activeDialog != null) activeDialog.dismiss();
        pass = loaded;
        hasHero = hero;
        bundleMembers = members;
        sourceKind = kind;
        rawJsonLoaded = false;
        urlsRevealed = false;
        revealGen++;
        // Scope FLAG_KEEP_SCREEN_ON strictly to passes that actually present a barcode
        boolean hasBarcode = pass.rotatingSpec != null || !pass.getEffectiveBarcodeCandidates().isEmpty();
        if (hasBarcode) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        rootHost.removeAllViews();
        redactVisibleUrls = null;
        collapseJson.clear();
        View page = buildUi();
        rootHost.addView(page);
        slideIn(page);
        afterLayout(page, this::startTransition);
        if (restoreFullscreen && hasBarcode) barcodeController.openFullscreenBarcode();
        restoreFullscreen = false;
    }

    private static void afterLayout(View view, Runnable action) {
        view.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                view.getViewTreeObserver().removeOnPreDrawListener(this);
                action.run();
                return true;
            }
        });
    }

    private void showRecoveryState(PassStore.LoadResult.Status status) {
        int bg = UiKit.color(this, R.color.pc_bg);
        int surface = UiKit.color(this, R.color.pc_surface);
        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        int text = UiKit.color(this, R.color.pc_text);
        int dangerBg = UiKit.color(this, R.color.pc_danger_bg);
        int dangerText = UiKit.color(this, R.color.pc_danger_text);

        rootHost.removeAllViews();
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(bg);
        int side = UiKit.sideMargin(this);
        wrap.setPaddingRelative(side, UiKit.dp(this, 5), side, side);

        View back = UiKit.iconButton(this, R.drawable.ic_back, text, getString(R.string.btn_back));
        back.setOnClickListener(v -> finish());
        wrap.addView(back);

        LinearLayout card = UiKit.card(this, surface);
        LinearLayout.LayoutParams cLp = UiKit.lpMatchWrap(0);
        cLp.topMargin = UiKit.dp(this, 16);
        card.setLayoutParams(cLp);
        card.addView(UiKit.text(this, getString(R.string.recovery_title), 17f, text, true));

        TextView msg = UiKit.text(this, LocalizedStrings.recoveryMessage(this, status), 15f, text, false);
        LinearLayout.LayoutParams mLp = UiKit.lpMatchWrap(UiKit.dp(this, 14));
        mLp.topMargin = UiKit.dp(this, 8);
        msg.setLayoutParams(mLp);
        card.addView(msg);

        Button retryBtn = UiKit.button(this, getString(R.string.btn_retry), accentSoft, accentText);
        retryBtn.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        retryBtn.setOnClickListener(v -> {
            showLoadingState();
            loadPassAsync();
        });
        card.addView(retryBtn);

        Button delBtn = UiKit.button(this, getString(R.string.btn_delete), dangerBg, dangerText);
        delBtn.setLayoutParams(UiKit.lpMatchWrap(0));
        delBtn.setOnClickListener(v -> confirmDelete(passId));
        card.addView(delBtn);

        wrap.addView(card);
        rootHost.addView(wrap);
    }

    private View buildUi() {
        int bg = UiKit.color(this, R.color.pc_bg);
        int text = UiKit.color(this, R.color.pc_text);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(bg);

        LinearLayout appBar = new LinearLayout(this);
        appBar.setGravity(Gravity.CENTER_VERTICAL);
        appBar.setMinimumHeight(UiKit.dp(this, 58));
        appBar.setPaddingRelative(UiKit.dp(this, 6), 0, UiKit.dp(this, 6), 0);
        View backBtn = UiKit.iconButton(this, R.drawable.ic_back, text, getString(R.string.btn_back));
        backBtn.setOnClickListener(v -> finishAfterTransition());
        appBar.addView(backBtn);
        appBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        boolean group = bundleMembers != null && bundleMembers.size() > 1;
        TutuPassPackager.Eligibility elig = TutuPassPackager.checkEligibility(pass, pass.payload.hasStoredOriginal);
        if (elig.isExportable()) {
            View shareBtn = UiKit.iconButton(this, R.drawable.ic_share, text, getString(R.string.btn_share_pkpass));
            shareBtn.setOnClickListener(v -> {
                if (group) chooseGroupOrTicket(shareBtn);
                else exportAndLaunchHandoff(shareBtn, false, HandoffAction.SHARE);
            });
            appBar.addView(shareBtn);
            View saveBtn = UiKit.iconButton(this, R.drawable.ic_save, text, getString(R.string.btn_save_pkpass));
            saveBtn.setOnClickListener(v -> confirmAndSavePass());
            appBar.addView(saveBtn);
        }
        View delBtn = UiKit.iconButton(this, R.drawable.ic_delete, text, getString(R.string.btn_delete));
        delBtn.setOnClickListener(v -> confirmDelete(pass.id));
        appBar.addView(delBtn);
        outer.addView(appBar, UiKit.lpMatchWrap(0));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int side = UiKit.sideMargin(this);
        root.setPaddingRelative(side, UiKit.dp(this, 4), side, UiKit.dp(this, 20));

        root.addView(buildTicketCard(), UiKit.lpMatchWrap(gap()));
        if (group) root.addView(buildBundleNavBar(), UiKit.lpMatchWrap(gap()));
        addTutuNote(root, elig);
        if (!pass.fields.isEmpty()) root.addView(buildFieldsSection(), UiKit.lpMatchWrap(gap()));
        root.addView(buildSourceSection(), UiKit.lpMatchWrap(gap()));
        if (!pass.archiveEntries.isEmpty()) root.addView(buildArchiveSection(), UiKit.lpMatchWrap(gap()));
        root.addView(buildJsonSection(), UiKit.lpMatchWrap(gap()));
        if (pass.jwtHeaderJson != null && !pass.jwtHeaderJson.isEmpty()) {
            root.addView(buildJwtHeaderSection(pass.jwtHeaderJson), UiKit.lpMatchWrap(gap()));
        }

        scroll.addView(root);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        if (elig.isExportable() && TutuCompanion.detect(this).isVerified()) outer.addView(buildTutuBar(group));
        return outer;
    }

    private int gap() {
        return UiKit.dp(this, 10);
    }

    private View buildBundleNavBar() {
        int surface = UiKit.color(this, R.color.pc_surface);
        int accent = UiKit.color(this, R.color.pc_accent);
        int myIdx = memberIndex(pass.id);

        LinearLayout bar = UiKit.card(this, surface);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int inset = UiKit.dp(this, 4);
        bar.setPadding(inset, inset, inset, inset);

        Button prevBtn = UiKit.button(this, getString(R.string.btn_prev_ticket), surface, accent);
        prevBtn.setEnabled(myIdx > 0);
        prevBtn.setOnClickListener(v -> switchToSibling(myIdx - 1));
        bar.addView(prevBtn);

        TextView label = UiKit.medium(this,
                getString(R.string.label_ticket_of_bundle,
                        myIdx >= 0 ? myIdx + 1 : pass.bundleIndex + 1, bundleMembers.size()),
                15f, UiKit.color(this, R.color.pc_text));
        label.setGravity(Gravity.CENTER);
        bar.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button nextBtn = UiKit.button(this, getString(R.string.btn_next_ticket), surface, accent);
        nextBtn.setEnabled(myIdx >= 0 && myIdx + 1 < bundleMembers.size());
        nextBtn.setOnClickListener(v -> switchToSibling(myIdx + 1));
        bar.addView(nextBtn);
        return bar;
    }

    private int memberIndex(String id) {
        for (int i = 0; bundleMembers != null && i < bundleMembers.size(); i++) {
            if (id.equals(bundleMembers.get(i).id)) return i;
        }
        return -1;
    }

    private int slideDirection;

    /** Stays on this page. */
    private void switchToSibling(int index) {
        if (index < 0 || index >= bundleMembers.size()) return;
        slideDirection = index > memberIndex(pass.id) ? 1 : -1;
        passId = bundleMembers.get(index).id;
        loadPassAsync();
    }

    private void slideIn(View page) {
        int direction = slideDirection;
        slideDirection = 0;
        if (direction == 0) return;
        if (rootHost.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) direction = -direction;
        ticketView.setTranslationX(direction * rootHost.getWidth());
        ticketView.animate().translationX(0f).setDuration(360).setInterpolator(UiKit.EASE);
    }

    /** Says why this pass cannot go to Tutu. Without Tutu, only a lost status is worth a note. */
    private void addTutuNote(LinearLayout root, TutuPassPackager.Eligibility elig) {
        TutuCompanion.DetectionResult det = TutuCompanion.detect(this);
        String note = null;
        if (!elig.isExportable()) {
            if (det.isVerified() || app.isTutuAutoForwardEnabled()
                    || elig == TutuPassPackager.Eligibility.UNSUPPORTED_LIFECYCLE) {
                note = LocalizedStrings.tutuIneligibleReason(this, elig);
            }
        } else if (det.state == TutuCompanion.TargetState.UNVERIFIED_SIGNATURE) {
            note = getString(R.string.toast_tutu_unverified_signer);
        }
        if (note == null) return;
        LinearLayout card = UiKit.card(this, UiKit.color(this, R.color.pc_surface));
        card.addView(UiKit.text(this, note, 14f, UiKit.color(this, R.color.pc_text_muted), false));
        root.addView(card, UiKit.lpMatchWrap(gap()));
    }

    private View buildTutuBar(boolean group) {
        LinearLayout bar = new LinearLayout(this);
        int side = UiKit.sideMargin(this);
        bar.setPaddingRelative(side, gap(), side, UiKit.dp(this, 12));
        if (group) {
            Button all = UiKit.button(this, getString(R.string.btn_open_bundle_in_tutu_short, bundleMembers.size()),
                    UiKit.color(this, R.color.pc_accent_soft), UiKit.color(this, R.color.pc_accent_text));
            all.setContentDescription(getString(R.string.btn_open_bundle_in_tutu, bundleMembers.size()));
            all.setOnClickListener(v -> exportAndLaunchHandoff(all, true, HandoffAction.OPEN_TUTU));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            lp.setMarginEnd(UiKit.dp(this, 8));
            bar.addView(all, lp);
        }
        Button one = UiKit.button(this, getString(R.string.btn_open_in_tutu),
                UiKit.color(this, R.color.pc_accent), UiKit.color(this, R.color.pc_on_accent));
        one.setOnClickListener(v -> exportAndLaunchHandoff(one, false, HandoffAction.OPEN_TUTU));
        bar.addView(one, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        return bar;
    }

    private void chooseGroupOrTicket(View shareBtn) {
        final PassModel selected = pass;
        int n = bundleMembers.size();
        showDialogSecurely(new AlertDialog.Builder(this)
                .setTitle(R.string.btn_share_pkpass)
                .setMessage(getString(R.string.group_question, n))
                .setPositiveButton(getString(R.string.group_all, n), (d, w) -> {
                    if (selected == pass) exportAndLaunchHandoff(shareBtn, true, HandoffAction.SHARE);
                })
                .setNegativeButton(R.string.group_this, (d, w) -> {
                    if (selected == pass) exportAndLaunchHandoff(shareBtn, false, HandoffAction.SHARE);
                })
                .setNeutralButton(android.R.string.cancel, null)
                .create());
    }

    private void confirmAndSavePass() {
        if (pass == null) return;
        final PassModel selected = pass;
        int n = bundleMembers == null ? 1 : bundleMembers.size();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.btn_save_pkpass)
                .setMessage(R.string.confirm_save_pass);
        if (n > 1) {
            dialog.setPositiveButton(getString(R.string.group_all, n), (d, w) -> {
                if (selected == pass) exportAndLaunchHandoff(null, true, HandoffAction.SAVE);
            }).setNegativeButton(R.string.group_this, (d, w) -> {
                if (selected == pass) exportAndLaunchHandoff(null, false, HandoffAction.SAVE);
            }).setNeutralButton(android.R.string.cancel, null);
        } else {
            dialog.setPositiveButton(R.string.btn_save, (d, w) -> {
                if (selected == pass) exportAndLaunchHandoff(null, false, HandoffAction.SAVE);
            }).setNegativeButton(android.R.string.cancel, null);
        }
        showDialogSecurely(dialog.create());
    }

    private List<PassModel.Summary> exportSelection(boolean wholeBundle) {
        return wholeBundle ? new java.util.ArrayList<>(bundleMembers)
                : java.util.Collections.singletonList(pass.toSummary());
    }

    private void openSavePicker(String[] ids, long[] revisions, TutuPassPackager.PackageResult pkg) {
        saveIds = ids;
        saveRevisions = revisions;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(pkg.mimeType);
        intent.putExtra(Intent.EXTRA_TITLE, pkg.filename);
        try {
            startActivityForResult(intent, REQ_SAVE_PKPASS);
        } catch (RuntimeException ex) {
            saveIds = null;
            saveRevisions = null;
            Toast.makeText(this, R.string.toast_save_pass_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private TutuPassPackager.PackageResult buildPassPackageSync(String[] ids, long[] revisions,
                                                                 boolean saving) throws IOException {
        List<PassModel> models = app.getStore().exportSnapshot(ids, revisions);
        PassModel first = models.get(0);
        if (saving && models.size() == 1 && first.payload.originalPkpassBytes != null) {
            return new TutuPassPackager.PackageResult(first.payload.originalPkpassBytes,
                    TutuPassPackager.MIME_PKPASS, TutuPassPackager.sanitizeFilenameBase(first.title) + ".pkpass", true, 1);
        }
        TutuPassPackager.Eligibility eligibility = TutuPassPackager.checkBatchEligibility(models, null);
        if (!eligibility.isExportable()) throw new ExportUnavailable(eligibility);
        return TutuPassPackager.packageBundle(models, null, null);
    }

    private static final class ExportUnavailable extends IOException {
        private static final long serialVersionUID = 1L;
        final TutuPassPackager.Eligibility reason;

        ExportUnavailable(TutuPassPackager.Eligibility reason) {
            this.reason = reason;
        }
    }

    private void exportAndLaunchHandoff(View triggerBtn, boolean wholeBundle, HandoffAction action) {
        if (pass == null) return;
        final PassModel selected = pass;
        List<PassModel.Summary> selection = exportSelection(wholeBundle);
        String[] ids = new String[selection.size()];
        long[] revisions = new long[selection.size()];
        for (int i = 0; i < selection.size(); i++) {
            ids[i] = selection.get(i).id;
            revisions[i] = selection.get(i).revision;
        }
        final CharSequence origLabel = (triggerBtn instanceof Button) ? ((Button) triggerBtn).getText() : null;
        if (triggerBtn != null) {
            triggerBtn.setEnabled(false);
            triggerBtn.setAlpha(0.45f);
        }
        if (triggerBtn instanceof Button) {
            ((Button) triggerBtn).setText(R.string.status_preparing_tutu);
        }

        app.getIoExecutor().execute(() -> {
            TutuPassPackager.PackageResult pkg = null;
            TutuPassPackager.Eligibility blocked = null;
            try {
                pkg = buildPassPackageSync(ids, revisions, action == HandoffAction.SAVE);
            } catch (ExportUnavailable ex) {
                blocked = ex.reason;
            } catch (IOException | RuntimeException ignored) {
                pkg = null;
            }
            final TutuPassPackager.PackageResult finalPkg = pkg;
            final TutuPassPackager.Eligibility reason = blocked;
            app.getMainHandler().post(() -> {
                if (isFinishing() || isDestroyed() || selected != pass) return;
                if (triggerBtn != null) {
                    triggerBtn.setEnabled(true);
                    triggerBtn.setAlpha(1f);
                }
                if (triggerBtn instanceof Button && origLabel != null) {
                    ((Button) triggerBtn).setText(origLabel);
                }
                if (finalPkg == null) {
                    String message = reason == null ? getString(R.string.toast_tutu_package_failed)
                            : LocalizedStrings.tutuIneligibleReason(this, reason);
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                    return;
                }
                if (action == HandoffAction.SAVE) {
                    openSavePicker(ids, revisions, finalPkg);
                    return;
                }
                boolean ok = (action == HandoffAction.OPEN_TUTU)
                        ? TutuCompanion.launchInVerifiedTutu(this, finalPkg)
                        : TutuCompanion.launchSystemShare(this, finalPkg, getString(R.string.btn_share_pkpass));
                if (!ok) {
                    Toast.makeText(this, R.string.toast_tutu_launch_failed, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private TicketView ticketView;
    private ImageView logoView;
    private FrameLayout bannerBox;
    private FrameLayout thumbnailBox;

    private View buildTicketCard() {
        TicketView card = new TicketView(this);
        ticketView = card;
        card.setTransitionName(sharedName(pass.id));
        // The parsers put this blue where the issuer names no label colour. It clashes with most cards.
        Integer label = pass.labelColor != null && pass.labelColor == 0xFFA5B4FC ? null : pass.labelColor;
        card.setColors(pass.backgroundColor, pass.foregroundColor, label);
        String title = (pass.title != null && !pass.title.isEmpty()) ? pass.title : getString(R.string.default_pass_title);
        LinearLayout head = card.addHead(
                LocalizedStrings.issuer(this, pass.organization, pass.subtitle, pass.sourceType), null, title, 4);

        logoView = ticketImage(images.logo, ImageView.ScaleType.FIT_END);
        logoView.setMaxWidth(UiKit.dp(this, 110));
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(this, 36));
        logoLp.setMarginStart(UiKit.dp(this, 12));
        logoLp.topMargin = UiKit.dp(this, 2);
        head.addView(logoView, logoLp);

        addTicketLine(card, pass.subtitle);
        addTicketLine(card, pass.passType);

        bannerBox = imageBox(images.banner, ImageView.ScaleType.CENTER_CROP,
                FrameLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 150));
        card.addView(bannerBox, UiKit.lpMatchWrap(0));

        card.addFields(pass.highlights(), 3);

        thumbnailBox = imageBox(images.thumbnail, ImageView.ScaleType.FIT_CENTER, UiKit.dp(this, 96), UiKit.dp(this, 96));
        card.addView(thumbnailBox, UiKit.lpMatchWrap(0));
        card.setImages(logoView, bannerBox, thumbnailBox);

        View barcodeBox = barcodeController.bindAndBuildEmbeddedView(pass);
        if (barcodeBox != null) {
            card.addPerforation();
            card.addView(barcodeBox);
        }

        if (pass.heroImageUrl != null && !pass.heroImageUrl.isEmpty() && !hasHero) {
            Button fetchHeroBtn = UiKit.button(this, getString(R.string.btn_load_hero),
                    UiKit.color(this, R.color.pc_accent_soft), UiKit.color(this, R.color.pc_accent_text));
            LinearLayout.LayoutParams fLp = UiKit.lpMatchWrap(0);
            fLp.topMargin = UiKit.dp(this, 12);
            fetchHeroBtn.setOnClickListener(v -> fetchHeroImage(fetchHeroBtn));
            card.addView(fetchHeroBtn, fLp);
        }

        LinearLayout badges = new LinearLayout(this);
        if (!pass.signatureVerified) {
            badges.addView(UiKit.pill(this, getString(R.string.unverified_badge),
                    UiKit.color(this, R.color.pc_warn_bg), UiKit.color(this, R.color.pc_warn_text)),
                    UiKit.lpWrapEndMargin(UiKit.dp(this, 6)));
        }
        PassModel.LifecycleStatus life = pass.computeLifecycleStatus(System.currentTimeMillis());
        int status = life == PassModel.LifecycleStatus.VOIDED ? R.string.badge_voided
                : life == PassModel.LifecycleStatus.EXPIRED ? R.string.badge_expired
                : life == PassModel.LifecycleStatus.INACTIVE ? R.string.badge_inactive : 0;
        if (status != 0) {
            badges.addView(UiKit.pill(this, getString(status),
                    UiKit.color(this, R.color.pc_danger_bg), UiKit.color(this, R.color.pc_danger_text)));
        }
        if (badges.getChildCount() > 0) {
            LinearLayout.LayoutParams badgesLp = UiKit.lpMatchWrap(0);
            badgesLp.topMargin = UiKit.dp(this, 12);
            card.addView(badges, badgesLp);
        }
        return card;
    }

    /** An image with its own space above, in a box that can unfold. */
    private FrameLayout imageBox(Bitmap image, ImageView.ScaleType scale, int width, int height) {
        ImageView view = ticketImage(image, scale);
        view.setVisibility(View.VISIBLE);
        FrameLayout box = new FrameLayout(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = UiKit.dp(this, 12);
        box.addView(view, lp);
        if (image == null) box.setVisibility(View.GONE);
        return box;
    }

    private ImageView ticketImage(Bitmap image, ImageView.ScaleType scale) {
        ImageView view = new ImageView(this);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setScaleType(scale);
        view.setAdjustViewBounds(true);
        view.setImageBitmap(image);
        if (image == null) view.setVisibility(View.GONE);
        return view;
    }

    private void addTicketLine(TicketView card, String line) {
        if (line == null || line.isEmpty()
                || line.equals(LocalizedStrings.issuer(this, pass.organization, pass.subtitle, pass.sourceType))) return;
        card.addView(UiKit.text(this, line, 14f, card.label(), false));
    }

    /** One row that unfolds. The first child is the button, the second the folded content. */
    private LinearLayout section(int iconRes, String title, String summary, LinearLayout body, boolean open,
                                 Runnable onOpen) {
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundRect(UiKit.color(this, R.color.pc_surface), UiKit.dp(this, 16), 0, 0));
        card.setClipToOutline(true);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(this, 64));
        int pad = UiKit.dp(this, 16);
        row.setPaddingRelative(pad, UiKit.dp(this, 10), pad, UiKit.dp(this, 10));
        row.setForeground(UiKit.rowFeedback(this, UiKit.dp(this, 16), UiKit.color(this, R.color.pc_accent),
                PassModel.isDarkColor(UiKit.color(this, R.color.pc_surface))));
        UiKit.asButton(row);
        row.addView(UiKit.icon(this, iconRes, text, 24));
        LinearLayout lines = new LinearLayout(this);
        lines.setOrientation(LinearLayout.VERTICAL);
        lines.addView(UiKit.medium(this, title, 16f, text));
        lines.addView(UiKit.text(this, summary, 14f, muted, false));
        LinearLayout.LayoutParams linesLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        linesLp.setMarginStart(UiKit.dp(this, 14));
        linesLp.setMarginEnd(UiKit.dp(this, 10));
        row.addView(lines, linesLp);
        ImageView chevron = UiKit.icon(this, R.drawable.ic_chevron, muted, 24);
        chevron.setRotation(open ? 180f : 0f);
        row.addView(chevron);
        card.addView(row);

        body.setPaddingRelative(pad, UiKit.dp(this, 2), pad, pad);
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        card.addView(body, UiKit.lpMatchWrap(0));
        UiKit.setExpanded(row, open);
        boolean[] isOpen = {open};
        row.setOnClickListener(v -> {
            isOpen[0] = !isOpen[0];
            if (isOpen[0] && onOpen != null) onOpen.run();
            UiKit.expand(body, isOpen[0]);
            chevron.animate().rotation(isOpen[0] ? 180f : 0f).setDuration(240).setInterpolator(UiKit.EASE);
            UiKit.setExpanded(row, isOpen[0]);
        });
        if (onOpen != null) {
            // Decoded data never stays open behind another app.
            collapseJson.add(() -> {
                if (!isOpen[0]) return;
                isOpen[0] = false;
                chevron.setRotation(0f);
                UiKit.setExpanded(row, false);
                Object running = body.getTag();
                if (running instanceof android.animation.ValueAnimator) ((android.animation.ValueAnimator) running).cancel();
                body.setVisibility(View.GONE);
            });
        }
        return card;
    }

    private LinearLayout sectionBody() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        return body;
    }

    private View buildFieldsSection() {
        LinearLayout body = sectionBody();
        Map<String, List<PassModel.PassField>> grouped = new LinkedHashMap<>();
        int shown = Math.min(pass.fields.size(), MAX_VISIBLE_FIELDS);
        for (PassModel.PassField f : pass.fields.subList(0, shown)) {
            grouped.computeIfAbsent(f.section, k -> new java.util.ArrayList<>()).add(f);
        }
        List<PassModel.PassField> token = grouped.remove("JWT");
        if (token != null) grouped.put("JWT", token); // What is on the ticket comes first.
        for (Map.Entry<String, List<PassModel.PassField>> e : grouped.entrySet()) {
            TextView heading = UiKit.medium(this, LocalizedStrings.localizeSection(this, e.getKey()), 14f,
                    UiKit.color(this, R.color.pc_accent));
            heading.setAccessibilityHeading(true);
            LinearLayout.LayoutParams lp = UiKit.lpMatchWrap(0);
            lp.topMargin = UiKit.dp(this, body.getChildCount() == 0 ? 2 : 16);
            body.addView(heading, lp);
            for (PassModel.PassField f : e.getValue()) {
                addRow(body, f.label, "Web Service URL".equals(f.label)
                        ? PassModel.redactUrl(f.value) : formatDisplayFieldValue(f.value), false);
            }
        }
        if (pass.fields.size() > shown) {
            int rem = pass.fields.size() - shown;
            addRow(body, "", getResources().getQuantityString(R.plurals.more_fields_in_json, rem, rem), false);
        }
        int n = pass.fields.size();
        return section(R.drawable.ic_fields, getString(R.string.section_fields),
                getResources().getQuantityString(R.plurals.field_count, n, n), body, true, null);
    }

    private String formatDisplayFieldValue(String raw) {
        if (raw == null) return null;
        if (raw.length() == 10) {
            try {
                return java.time.LocalDate.parse(raw).format(java.time.format.DateTimeFormatter
                        .ofLocalizedDate(java.time.format.FormatStyle.MEDIUM));
            } catch (java.time.DateTimeException ignored) {
                return raw;
            }
        }
        if (raw.length() < 19 || raw.length() > 35) return raw;
        if (!raw.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:\\d{2})")) {
            return raw;
        }
        try {
            java.time.OffsetDateTime odt = java.time.OffsetDateTime.parse(raw);
            Date date = new Date(odt.toInstant().toEpochMilli());
            return DateFormat.getDateInstance(DateFormat.MEDIUM).format(date) + " · "
                    + DateFormat.getTimeInstance(DateFormat.SHORT).format(date);
        } catch (RuntimeException ignored) {
            return raw;
        }
    }

    private View buildSourceSection() {
        LinearLayout body = sectionBody();
        DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM);
        addRow(body, getString(R.string.inspector_source_type), LocalizedStrings.source(this, pass.sourceType), false);
        if (pass.interceptedAtMillis > 0) {
            addRow(body, getString(R.string.inspector_intercepted_at), fmt.format(new Date(pass.interceptedAtMillis)), false);
        }
        if (pass.httpStatus > 0) {
            addRow(body, getString(R.string.inspector_http_status), String.valueOf(pass.httpStatus), false);
        }
        if (pass.fetchContentType != null && !pass.fetchContentType.isEmpty()) {
            addRow(body, getString(R.string.inspector_content_type), pass.fetchContentType, true);
        }
        if (pass.fetchFilename != null && !pass.fetchFilename.isEmpty()) {
            addRow(body, getString(R.string.inspector_filename), pass.fetchFilename, true);
        }

        final TextView urlValueView = (pass.sourceUrl != null && !pass.sourceUrl.isEmpty())
                ? addRow(body, getString(R.string.inspector_original_url), PassModel.redactUrl(pass.sourceUrl), true)
                : null;

        final TextView chainValueView = !pass.redirectChain.isEmpty()
                ? addRow(body, getString(R.string.inspector_redirect_chain), formatRedirectChain(false), true)
                : null;

        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        List<Button> actionButtons = new java.util.ArrayList<>();
        boolean shared = pass.bundleSourceRef != null;
        if (shared) {
            body.addView(UiKit.text(this, sourceKind == null ? getString(R.string.group_source_unavailable)
                    : getString(R.string.group_source_notice, pass.bundleSize), 14f,
                    UiKit.color(this, R.color.pc_text), false));
        }
        if ((!shared || sourceKind != null) && (urlValueView != null || chainValueView != null)) {
            Button revealBtn = UiKit.button(this, getString(R.string.btn_reveal_urls), accentSoft, accentText);
            redactVisibleUrls = () -> {
                if (urlValueView != null) urlValueView.setText(PassModel.redactUrl(pass.sourceUrl));
                if (chainValueView != null) chainValueView.setText(formatRedirectChain(false));
                revealBtn.setText(R.string.btn_reveal_urls);
            };
            revealBtn.setOnClickListener(v -> {
                urlsRevealed = !urlsRevealed;
                final int myGen = ++revealGen;
                final String reqPassId = pass.id;
                final long reqRev = pass.revision;
                if (urlsRevealed) {
                    ensureFullSourceLoaded(full -> {
                        if (!urlsRevealed || revealGen != myGen
                                || pass == null || !reqPassId.equals(pass.id) || pass.revision != reqRev) {
                            return;
                        }
                        if (urlValueView != null) urlValueView.setText(full != null ? full : pass.sourceUrl);
                        if (chainValueView != null) chainValueView.setText(formatRedirectChain(true));
                    });
                } else {
                    if (urlValueView != null) urlValueView.setText(PassModel.redactUrl(pass.sourceUrl));
                    if (chainValueView != null) chainValueView.setText(formatRedirectChain(false));
                }
                revealBtn.setText(urlsRevealed ? getString(R.string.btn_hide_urls) : getString(R.string.btn_reveal_urls));
            });
            actionButtons.add(revealBtn);
        }

        boolean pollAvailable;
        try {
            PassFetcher.buildAppleWebServiceUrl(pass);
            pollAvailable = true;
        } catch (IOException invalid) {
            pollAvailable = false;
        }
        if (pollAvailable) {
            Button pollBtn = UiKit.button(this, getString(R.string.btn_poll_update), accentSoft, accentText);
            pollBtn.setOnClickListener(v -> confirmPollApplePass(pollBtn));
            actionButtons.add(pollBtn);
        }

        if (sourceKind == WalletUrlParser.UrlKind.AIRSHIP_ADAPTIVE
                || sourceKind == WalletUrlParser.UrlKind.DIRECT_PKPASS
                || sourceKind == WalletUrlParser.UrlKind.PASSKIT_ADAPTIVE
                || sourceKind == WalletUrlParser.UrlKind.OTHER_HTTPS) {
            Button refetch = UiKit.button(this, getString(R.string.btn_refetch_url), accentSoft, accentText);
            refetch.setOnClickListener(v -> refetchPass(refetch));
            actionButtons.add(refetch);
        }

        if (pass.sourceUrl != null && !pass.sourceUrl.isEmpty()) {
            Button copyRedacted = UiKit.button(this, getString(R.string.btn_copy_redacted), accentSoft, accentText);
            // Mark even redacted wallet-derived URLs as sensitive in clipboard (SEC-01)
            copyRedacted.setOnClickListener(v -> copyToClipboard(
                    getString(R.string.label_redacted_url), PassModel.redactUrl(pass.sourceUrl), true));
            actionButtons.add(copyRedacted);

            if (sourceKind != null) {
                Button copyFull = UiKit.button(this, getString(shared ? R.string.copy_group_source
                        : R.string.btn_copy_full), accentSoft, accentText);
                copyFull.setOnClickListener(v -> ensureFullSourceLoaded(full ->
                        confirmAndCopySecret(getString(R.string.label_wallet_url), full)));
                actionButtons.add(copyFull);
            }
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams aLp = UiKit.lpMatchWrap(0);
        aLp.topMargin = UiKit.dp(this, 12);
        actions.setLayoutParams(aLp);

        int gap = UiKit.dp(this, 8);
        for (int i = 0; i < actionButtons.size(); i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            boolean hasNextRow = (i + 2 < actionButtons.size());
            row.setLayoutParams(UiKit.lpMatchWrap(hasNextRow ? gap : 0));

            Button left = actionButtons.get(i);
            boolean hasRight = (i + 1 < actionButtons.size());
            LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            if (hasRight) lLp.setMarginEnd(gap);
            row.addView(left, lLp);

            if (hasRight) {
                Button right = actionButtons.get(i + 1);
                row.addView(right, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            }
            actions.addView(row);
        }

        body.addView(actions);
        return section(R.drawable.ic_route, getString(R.string.section_inspector),
                LocalizedStrings.source(this, pass.sourceType), body, false, null);
    }

    private View buildArchiveSection() {
        LinearLayout body = sectionBody();
        int n = pass.archiveEntries.size();
        int limit = Math.min(n, MAX_VISIBLE_ENTRIES);
        for (PassModel.ArchiveEntryInfo e : pass.archiveEntries.subList(0, limit)) {
            addRow(body, e.name, android.text.format.Formatter.formatShortFileSize(this, e.size), false);
        }
        if (n > limit) {
            addRow(body, "", getResources().getQuantityString(R.plurals.more_entries_count, n - limit, n - limit), false);
        }
        return section(R.drawable.ic_archive, getString(R.string.section_archive),
                getResources().getQuantityString(R.plurals.file_count, n, n), body, false, null);
    }

    private void ensureFullSourceLoaded(PassDetailCoordinator.StringCallback cb) {
        if (pass.bundleSourceRef == null) {
            cb.onResult(pass.sourceUrl);
            return;
        }
        final PassModel selected = pass;
        final int requestGeneration = revealGen;
        coordinator.loadBundleSource(pass.bundleSourceRef, src -> {
            if (selected != pass || requestGeneration != revealGen || isFinishing() || isDestroyed()) return;
            if (src == null || src.isEmpty()) {
                Toast.makeText(this, R.string.group_source_unavailable, Toast.LENGTH_LONG).show();
                loadPassAsync();
                return;
            }
            cb.onResult(src);
        });
    }

    private String formatRedirectChain(boolean full) {
        StringBuilder chain = new StringBuilder();
        for (int i = 0; i < pass.redirectChain.size(); i++) {
            if (i > 0) chain.append("\n  ↳ ");
            String hop = pass.redirectChain.get(i);
            chain.append(i + 1).append(". ").append(full ? hop : PassModel.redactUrl(hop));
        }
        return chain.toString();
    }

    private TextView addRow(LinearLayout parent, String label, String value, boolean code) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        if (!label.isEmpty()) {
            row.addView(UiKit.text(this, label, 13f, UiKit.color(this, R.color.pc_text_muted), false));
        }
        TextView v = UiKit.text(this, value, code ? 13f : 15f, UiKit.color(this, R.color.pc_text), false);
        if (code) v.setTypeface(Typeface.MONOSPACE);
        v.setTextIsSelectable(false);
        row.addView(v);
        LinearLayout.LayoutParams lp = UiKit.lpMatchWrap(0);
        lp.topMargin = UiKit.dp(this, 9);
        parent.addView(row, lp);
        return v;
    }

    private TextView codeBlock(String json) {
        TextView code = UiKit.text(this, json, 12f, UiKit.color(this, R.color.pc_text), false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(false);
        code.setBackground(UiKit.roundRect(UiKit.color(this, R.color.pc_bg), UiKit.dp(this, 10), 0, 0));
        int cp = UiKit.dp(this, 12);
        code.setPaddingRelative(cp, cp, cp, cp);
        return code;
    }

    /** Copy and Export. They sit above the code, which can be very long. */
    private Button addCodeButton(LinearLayout row, int label) {
        Button button = UiKit.button(this, getString(label), UiKit.color(this, R.color.pc_accent_soft),
                UiKit.color(this, R.color.pc_accent_text));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (row.getChildCount() > 0) lp.setMarginStart(UiKit.dp(this, 8));
        row.addView(button, lp);
        return button;
    }

    private View buildJsonSection() {
        String title = getString(R.string.label_decoded_payload_json);
        LinearLayout body = sectionBody();
        LinearLayout buttons = new LinearLayout(this);
        Button copyBtn = addCodeButton(buttons, R.string.btn_copy);
        Button exportBtn = addCodeButton(buttons, R.string.btn_export_json);
        body.addView(buttons, UiKit.lpMatchWrap(gap()));
        TextView code = codeBlock("");
        body.addView(code);

        copyBtn.setOnClickListener(v -> ensureRawJsonLoaded(json -> {
            if (json == null || json.isEmpty()) {
                Toast.makeText(this, R.string.toast_no_payload_json, Toast.LENGTH_SHORT).show();
            } else {
                confirmAndCopySecret(title, json);
            }
        }));

        exportBtn.setOnClickListener(v -> ensureRawJsonLoaded(json -> {
            if (json == null || json.isEmpty()) {
                Toast.makeText(this, R.string.toast_no_payload_json, Toast.LENGTH_SHORT).show();
            } else {
                final PassModel selected = pass;
                showDialogSecurely(new AlertDialog.Builder(this)
                        .setTitle(R.string.btn_export_json)
                        .setMessage(R.string.confirm_export)
                        .setPositiveButton(R.string.btn_export_json, (d, w) -> {
                            if (selected == pass) launchJsonExport();
                        }).setNegativeButton(android.R.string.cancel, null).create());
            }
        }));

        collapseJson.add(() -> code.setText(""));
        return section(R.drawable.ic_code, title, getString(R.string.section_json_desc), body, false, () -> {
            if (!rawJsonLoaded) code.setText(R.string.status_loading_json);
            ensureRawJsonLoaded(json -> {
                if (json == null || json.isEmpty()) {
                    code.setText(R.string.label_no_raw_json);
                } else {
                    code.setText(json.length() > 24_000
                            ? json.substring(0, 24_000) + getString(R.string.label_json_truncated) : json);
                }
            });
        });
    }

    private void ensureRawJsonLoaded(PassDetailCoordinator.StringCallback cb) {
        if (pass == null) return;
        if (rawJsonLoaded) {
            cb.onResult(pass.payload.rawJson);
            return;
        }
        // Capture requested passId & revision so stale callbacks never mutate a reloaded pass (ARCH-02)
        final String reqId = pass.id;
        final long reqRev = pass.revision;
        final int generation = revealGen;
        coordinator.loadRawJson(reqId, raw -> {
            if (generation != revealGen) return;
            if (pass == null || !reqId.equals(pass.id) || pass.revision != reqRev) {
                return;
            }
            pass.payload.rawJson = raw;
            rawJsonLoaded = true;
            cb.onResult(raw);
        });
    }

    private void launchJsonExport() {
        exportRevision = pass.revision;
        exportId = pass.id;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "passcatcher-" + (pass != null ? pass.id : "pass") + ".json");
        try {
            startActivityForResult(intent, REQ_EXPORT_JSON);
        } catch (RuntimeException ex) {
            exportId = null;
            exportRevision = -1;
            Toast.makeText(this, R.string.toast_export_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private View buildJwtHeaderSection(String json) {
        String title = getString(R.string.label_jwt_header_json);
        LinearLayout body = sectionBody();
        LinearLayout buttons = new LinearLayout(this);
        addCodeButton(buttons, R.string.btn_copy).setOnClickListener(v -> copyToClipboard(title, json, true));
        body.addView(buttons, UiKit.lpMatchWrap(gap()));
        body.addView(codeBlock(json));
        return section(R.drawable.ic_key, title, getString(R.string.section_jwt_desc), body, false, () -> {});
    }

    private void fetchHeroImage(Button btn) {
        btn.setEnabled(false);
        btn.setText(getString(R.string.status_fetching_image));
        coordinator.fetchHeroImage(pass, ok -> {
            if (isFinishing() || isDestroyed()) return;
            if (ok) {
                Toast.makeText(this, R.string.toast_hero_loaded, Toast.LENGTH_SHORT).show();
                loadPassAsync();
            } else {
                btn.setEnabled(true);
                btn.setText(getString(R.string.btn_retry_hero));
                Toast.makeText(this, R.string.toast_hero_failed, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void confirmPollApplePass(Button btn) {
        final PassModel selected = pass;
        final long revision = selected.revision;
        String targetOrigin = safeOriginFromUrl(pass.webServiceUrl);
        String sourceOrigin = safeOriginFromUrl(pass.sourceUrl);
        boolean mismatch = sourceOrigin != null && targetOrigin != null && !sourceOrigin.equalsIgnoreCase(targetOrigin);
        String authLabel = pass.isOrderPass ? "AppleOrder" : "ApplePass";
        String msg = getString(R.string.confirm_poll_msg, authLabel, targetOrigin == null ? "?" : targetOrigin);
        if (mismatch) {
            msg = msg + getString(R.string.confirm_poll_origin_mismatch, sourceOrigin);
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_poll_title)
                .setMessage(msg)
                .setPositiveButton(R.string.btn_poll, (d, w) -> {
                    if (selected == pass && revision == pass.revision
                            && java.util.Objects.equals(targetOrigin, safeOriginFromUrl(pass.webServiceUrl))) {
                        doPollApplePass(btn);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showDialogSecurely(dialog);
    }

    private void doPollApplePass(Button btn) { updatePass(btn, true, null); }

    private void refetchPass(Button btn) { updatePass(btn, false, null); }

    private void updatePass(Button btn, boolean poll, String target) {
        final PassModel selected = pass;
        btn.setEnabled(false);
        btn.setText(poll ? R.string.status_polling : R.string.status_fetching);
        PassDetailCoordinator.OutcomeCallback callback = out -> {
            if (isFinishing() || isDestroyed() || selected != pass) return;
            btn.setEnabled(true);
            btn.setText(poll ? R.string.btn_poll_update : R.string.btn_refetch_url);
            if (out.kind == PassImportService.Outcome.Kind.NEEDS_CONFIRMATION) {
                showDialogSecurely(new AlertDialog.Builder(this)
                        .setTitle(LocalizedStrings.confirmationTitle(this, out.confirmationKind))
                        .setMessage(LocalizedStrings.confirmationMessage(this, out.confirmationKind, out.confirmDisplayUrl))
                        .setPositiveButton(R.string.btn_fetch, (d, w) -> {
                            if (selected == pass) updatePass(btn, poll, out.pendingUrl);
                        }).setNegativeButton(android.R.string.cancel, null).create());
            } else if (out.kind == PassImportService.Outcome.Kind.NOT_MODIFIED) {
                Toast.makeText(this, R.string.toast_pass_not_modified, Toast.LENGTH_SHORT).show();
            } else if (out.kind == PassImportService.Outcome.Kind.SAVED) {
                Toast.makeText(this, R.string.toast_pass_updated, Toast.LENGTH_SHORT).show();
                loadPassAsync();
            } else {
                Toast.makeText(this, LocalizedStrings.formatOutcomeError(this, out), Toast.LENGTH_LONG).show();
            }
        };
        if (poll) coordinator.pollApplePass(selected, target, callback);
        else coordinator.refetchPass(selected, target, callback);
    }

    private void confirmDelete(String idToDelete) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_delete_title)
                .setMessage(pass != null && pass.bundleSourceRef != null && sourceKind != null
                        ? R.string.confirm_delete_group_member : R.string.confirm_delete_msg)
                .setPositiveButton(R.string.btn_delete, (d, w) ->
                        coordinator.deletePassVerified(idToDelete, deleted -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (deleted) {
                                finish();
                            } else {
                                Toast.makeText(this, R.string.toast_delete_failed, Toast.LENGTH_LONG).show();
                            }
                        }))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showDialogSecurely(dialog);
    }

    private void confirmAndCopySecret(String label, String text) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_copy_secret_title)
                .setMessage(R.string.confirm_copy_secret_msg)
                .setPositiveButton(R.string.btn_copy, (d, w) -> copyToClipboard(label, text, true))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        showDialogSecurely(dialog);
    }

    private void copyToClipboard(String label, String text, boolean sensitive) {
        if (text != null && text.length() > MAX_CLIPBOARD_CHARS) {
            Toast.makeText(this, R.string.toast_clipboard_too_large, Toast.LENGTH_LONG).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            try {
                ClipData clip = ClipData.newPlainText(label, text);
                if (sensitive) {
                    PersistableBundle extras = new PersistableBundle();
                    String key = Build.VERSION.SDK_INT >= 33
                            ? android.content.ClipDescription.EXTRA_IS_SENSITIVE
                            : "android.content.extra.IS_SENSITIVE";
                    extras.putBoolean(key, true);
                    clip.getDescription().setExtras(extras);
                }
                cm.setPrimaryClip(clip);
                Toast.makeText(this, getString(R.string.toast_copied, label), Toast.LENGTH_SHORT).show();
            } catch (RuntimeException ex) {
                // Guards against Android Binder TransactionTooLargeException
                Toast.makeText(this, R.string.toast_clipboard_too_large, Toast.LENGTH_LONG).show();
            }
        }
    }

    private static String safeOriginFromUrl(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme();
            if (u.getHost() == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                return null;
            }
            int port = u.getPort() > 0 ? u.getPort() : ("http".equalsIgnoreCase(scheme) ? 80 : 443);
            return scheme + "://" + u.getHost() + ":" + port;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
