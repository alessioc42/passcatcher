package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.View;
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
import java.util.Locale;
import java.util.Map;

/**
 * Ticket visualizer & redacted interception inspector.
 * Delegates barcode rendering/TOTP scheduling to BarcodePresentationController,
 * encrypted image decoding to PassImageLoader, and async store/network ops to PassDetailCoordinator.
 */
public final class PassDetailActivity extends Activity {
    static final String EXTRA_PASS_ID = "pass_id";
    private static final int MAX_VISIBLE_FIELDS = 100;
    private static final int MAX_VISIBLE_ENTRIES = 100;
    private static final int MAX_CLIPBOARD_CHARS = 128_000;
    private static final int REQ_EXPORT_JSON = 2001;
    private static final int REQ_SAVE_PKPASS = 2002;

    private enum HandoffAction { SAVE, OPEN_TUTU, SHARE }

    private PassCatcherApp app;
    private PassDetailCoordinator coordinator;
    private PassImageLoader imageLoader;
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

        passId = getIntent().getStringExtra(EXTRA_PASS_ID);
        if (passId == null || passId.isEmpty()) {
            finish();
            return;
        }

        coordinator = new PassDetailCoordinator(app);
        imageLoader = new PassImageLoader(app);
        barcodeController = new BarcodePresentationController(this, app);

        rootHost = new FrameLayout(this);
        rootHost.setBackgroundColor(UiKit.color(this, R.color.pc_bg));
        UiKit.applySystemBarPadding(rootHost, 0, 0, 0, 0);
        setContentView(rootHost);
        showLoadingState();
        loadPassAsync();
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
        if (barcodeController != null) {
            barcodeController.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) activeDialog.dismiss();
        if (barcodeController != null) barcodeController.onDestroy();
        if (imageLoader != null) imageLoader.destroy();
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
            hasHero = hero;
            if (isFinishing() || isDestroyed()) return;
            if (result.status == PassStore.LoadResult.Status.MISSING) {
                Toast.makeText(this, R.string.toast_pass_not_found, Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            if (result.status != PassStore.LoadResult.Status.FOUND || result.pass == null) {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                showRecoveryState(result.status);
                return;
            }
            if (activeDialog != null) activeDialog.dismiss();
            pass = result.pass;
            bundleMembers = members;
            sourceKind = kind;
            imageLoader.resetBudget();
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
            rootHost.addView(buildUi());
            if (restoreFullscreen && hasBarcode) barcodeController.openFullscreenBarcode();
            restoreFullscreen = false;
        });
    }

    private void showRecoveryState(PassStore.LoadResult.Status status) {
        int bg = UiKit.color(this, R.color.pc_bg);
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int dangerBg = UiKit.color(this, R.color.pc_danger_bg);
        int dangerText = UiKit.color(this, R.color.pc_danger_text);

        rootHost.removeAllViews();
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(bg);
        int pad = UiKit.dp(this, 16);
        wrap.setPaddingRelative(pad, pad, pad, pad);

        Button back = UiKit.button(this, getString(R.string.btn_back), surfaceAlt, text);
        back.setLayoutParams(UiKit.lpWrapEndMargin(0));
        back.setOnClickListener(v -> finish());
        wrap.addView(back);

        LinearLayout card = UiKit.card(this, surface, border);
        LinearLayout.LayoutParams cLp = UiKit.lpMatchWrap(0);
        cLp.topMargin = UiKit.dp(this, 16);
        card.setLayoutParams(cLp);
        card.addView(UiKit.text(this, getString(R.string.recovery_title), 17f, text, true));

        TextView msg = UiKit.text(this, LocalizedStrings.recoveryMessage(this, status), 13f, text, false);
        LinearLayout.LayoutParams mLp = UiKit.lpMatchWrap(UiKit.dp(this, 14));
        mLp.topMargin = UiKit.dp(this, 8);
        msg.setLayoutParams(mLp);
        card.addView(msg);

        Button retryBtn = UiKit.button(this, getString(R.string.btn_retry), surfaceAlt, text);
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
        int surface = UiKit.color(this, R.color.pc_surface);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int accent = UiKit.color(this, R.color.pc_accent);
        int dangerText = UiKit.color(this, R.color.pc_danger_text);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(bg);

        // Proper 56dp Android App Bar pinned above scroll content
        LinearLayout appBar = new LinearLayout(this);
        appBar.setOrientation(LinearLayout.HORIZONTAL);
        appBar.setGravity(Gravity.CENTER_VERTICAL);
        appBar.setBackgroundColor(surface);
        int barH = UiKit.dp(this, 56);
        appBar.setMinimumHeight(barH);
        appBar.setPaddingRelative(UiKit.dp(this, 4), 0, UiKit.dp(this, 4), 0);

        android.widget.ImageButton backBtn = appBarIcon(R.drawable.ic_back, text, getString(R.string.btn_back));
        backBtn.setOnClickListener(v -> finish());
        appBar.addView(backBtn);

        View titleSpacer = new View(this);
        titleSpacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        appBar.addView(titleSpacer);

        TutuPassPackager.Eligibility elig = TutuPassPackager.checkEligibility(pass, pass.payload.hasStoredOriginal);
        TutuCompanion.DetectionResult det = TutuCompanion.detect(this);
        if (elig.isExportable()) {
            if (det.isVerified()) {
                android.graphics.drawable.Drawable tutuIcon = TutuCompanion.loadAppIcon(this, det.packageName);
                android.widget.ImageButton tutuBtn;
                if (tutuIcon != null) {
                    tutuBtn = new android.widget.ImageButton(this);
                    tutuBtn.setImageDrawable(tutuIcon);
                    tutuBtn.setContentDescription(getString(R.string.btn_open_in_tutu));
                    tutuBtn.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                    int iconPad = UiKit.dp(this, 10);
                    tutuBtn.setPaddingRelative(iconPad, iconPad, iconPad, iconPad);
                    android.util.TypedValue outValue = new android.util.TypedValue();
                    getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true);
                    tutuBtn.setBackgroundResource(outValue.resourceId);
                    int touch = UiKit.dp(this, 48);
                    tutuBtn.setLayoutParams(new LinearLayout.LayoutParams(touch, touch));
                } else {
                    tutuBtn = appBarIcon(R.drawable.ic_tutu, accent, getString(R.string.btn_open_in_tutu));
                }
                tutuBtn.setOnClickListener(v -> exportAndLaunchHandoff(tutuBtn, false, HandoffAction.OPEN_TUTU));
                appBar.addView(tutuBtn);
            }
            android.widget.ImageButton shareBtn = appBarIcon(R.drawable.ic_share, text, getString(R.string.btn_share_pkpass));
            shareBtn.setOnClickListener(v -> exportAndLaunchHandoff(shareBtn, false, HandoffAction.SHARE));
            appBar.addView(shareBtn);

            android.widget.ImageButton saveBtn = appBarIcon(R.drawable.ic_save, text, getString(R.string.btn_save_pkpass));
            saveBtn.setOnClickListener(v -> confirmAndSavePass(false));
            appBar.addView(saveBtn);
        }

        android.widget.ImageButton delBtn = appBarIcon(R.drawable.ic_delete, dangerText, getString(R.string.btn_delete));
        delBtn.setOnClickListener(v -> confirmDelete(pass.id));
        appBar.addView(delBtn);

        outer.addView(appBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, barH));

        View divider = new View(this);
        divider.setBackgroundColor(border);
        outer.addView(divider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 1)));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 16);
        root.setPaddingRelative(pad, pad, pad, pad);

        if (bundleMembers != null && bundleMembers.size() > 1) {
            root.addView(buildBundleNavBar());
        }

        root.addView(buildTicketCard());

        View handoffBar = buildTutuHandoffBar();
        if (handoffBar != null) {
            root.addView(handoffBar);
        }

        if (!pass.fields.isEmpty()) {
            root.addView(buildFieldsCard());
        }

        root.addView(buildInspectorCard());
        root.addView(buildLazyJsonCard(getString(R.string.label_decoded_payload_json)));

        if (pass.jwtHeaderJson != null && !pass.jwtHeaderJson.isEmpty()) {
            root.addView(buildStaticJsonCard(getString(R.string.label_jwt_header_json), pass.jwtHeaderJson));
        }

        scroll.addView(root);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return outer;
    }

    private android.widget.ImageButton appBarIcon(int iconRes, int tintColor, String contentDesc) {
        android.widget.ImageButton btn = new android.widget.ImageButton(this);
        btn.setImageResource(iconRes);
        btn.setImageTintList(android.content.res.ColorStateList.valueOf(tintColor));
        btn.setContentDescription(contentDesc);
        btn.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        android.util.TypedValue outValue = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true);
        btn.setBackgroundResource(outValue.resourceId);
        int touch = UiKit.dp(this, 48);
        btn.setLayoutParams(new LinearLayout.LayoutParams(touch, touch));
        return btn;
    }

    private View buildBundleNavBar() {
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int accentText = UiKit.color(this, R.color.pc_accent_text);

        int myIdx = -1;
        for (int i = 0; i < bundleMembers.size(); i++) {
            if (pass.id.equals(bundleMembers.get(i).id)) {
                myIdx = i;
                break;
            }
        }
        final int prevIdx = myIdx > 0 ? myIdx - 1 : -1;
        final int nextIdx = (myIdx >= 0 && myIdx + 1 < bundleMembers.size()) ? myIdx + 1 : -1;

        LinearLayout bar = UiKit.card(this, surface, border);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));

        Button prevBtn = UiKit.button(this, getString(R.string.btn_prev_ticket), surfaceAlt, text);
        prevBtn.setEnabled(prevIdx >= 0);
        if (prevIdx >= 0) {
            prevBtn.setOnClickListener(v -> switchToSibling(bundleMembers.get(prevIdx).id));
        }
        bar.addView(prevBtn);

        TextView label = UiKit.text(this,
                getString(R.string.label_ticket_of_bundle,
                        myIdx >= 0 ? myIdx + 1 : pass.bundleIndex + 1, bundleMembers.size()),
                13f, accentText, true);
        label.setGravity(Gravity.CENTER);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(label);

        Button nextBtn = UiKit.button(this, getString(R.string.btn_next_ticket), surfaceAlt, text);
        nextBtn.setEnabled(nextIdx >= 0);
        if (nextIdx >= 0) {
            nextBtn.setOnClickListener(v -> switchToSibling(bundleMembers.get(nextIdx).id));
        }
        bar.addView(nextBtn);
        return bar;
    }

    private void switchToSibling(String siblingId) {
        Intent i = new Intent(this, PassDetailActivity.class);
        i.putExtra(EXTRA_PASS_ID, siblingId);
        startActivity(i);
        finish();
    }

    private View buildTutuHandoffBar() {
        TutuPassPackager.Eligibility elig = TutuPassPackager.checkEligibility(pass, pass.payload.hasStoredOriginal);
        TutuCompanion.DetectionResult det = TutuCompanion.detect(this);
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int accent = UiKit.color(this, R.color.pc_accent);
        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);

        if (!elig.isExportable()) {
            if (!det.isVerified() && !app.isTutuAutoForwardEnabled()
                    && elig != TutuPassPackager.Eligibility.UNSUPPORTED_LIFECYCLE) return null;
            LinearLayout noteCard = UiKit.card(this, surface, border);
            noteCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));
            noteCard.addView(UiKit.text(this, LocalizedStrings.tutuIneligibleReason(this, elig), 12f, muted, false));
            return noteCard;
        }

        boolean useTutu = det.isVerified();
        boolean hasBundle = bundleMembers != null && bundleMembers.size() > 1;
        if (!hasBundle) {
            if (det.state == TutuCompanion.TargetState.UNVERIFIED_SIGNATURE) {
                LinearLayout warnCard = UiKit.card(this, surface, border);
                warnCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));
                warnCard.addView(UiKit.text(this, getString(R.string.toast_tutu_unverified_signer), 11f, muted, false));
                return warnCard;
            }
            return null;
        }

        LinearLayout box = UiKit.card(this, surface, border);
        box.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));
        int gap = UiKit.dp(this, 8);
        int n = bundleMembers.size();
        if (useTutu) {
            Button bundleTutuBtn = UiKit.button(this,
                    getString(R.string.btn_open_bundle_in_tutu, n),
                    accentSoft, accentText);
            bundleTutuBtn.setLayoutParams(UiKit.lpMatchWrap(gap));
            bundleTutuBtn.setOnClickListener(v -> exportAndLaunchHandoff(bundleTutuBtn, true, HandoffAction.OPEN_TUTU));
            box.addView(bundleTutuBtn);
        }

        LinearLayout bundleRow = new LinearLayout(this);
        bundleRow.setOrientation(LinearLayout.HORIZONTAL);
        bundleRow.setLayoutParams(UiKit.lpMatchWrap(0));

        Button shareBundleBtn = UiKit.button(this,
                getString(R.string.btn_share_pkpasses_short, n),
                useTutu ? surfaceAlt : accentSoft,
                useTutu ? UiKit.color(this, R.color.pc_text) : accentText);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        sbLp.setMarginEnd(gap);
        shareBundleBtn.setLayoutParams(sbLp);
        shareBundleBtn.setOnClickListener(v -> exportAndLaunchHandoff(shareBundleBtn, true, HandoffAction.SHARE));
        bundleRow.addView(shareBundleBtn);

        Button saveBundleBtn = UiKit.button(this,
                getString(R.string.btn_save_pkpasses_short, n),
                surfaceAlt,
                UiKit.color(this, R.color.pc_text));
        saveBundleBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        saveBundleBtn.setOnClickListener(v -> confirmAndSavePass(true));
        bundleRow.addView(saveBundleBtn);
        box.addView(bundleRow);
        return box;
    }

    private void confirmAndSavePass(boolean wholeBundle) {
        if (pass == null) return;
        final PassModel selected = pass;
        final boolean hasBundle = wholeBundle && bundleMembers != null && bundleMembers.size() > 1;
        int titleRes = hasBundle ? R.string.btn_save_pkpasses_title : R.string.btn_save_pkpass;
        showDialogSecurely(new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setMessage(R.string.confirm_save_pass)
                .setPositiveButton(R.string.btn_save, (d, w) -> {
                    if (selected == pass) exportAndLaunchHandoff(null, hasBundle, HandoffAction.SAVE);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create());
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

    private View buildTicketCard() {
        int bg = pass.backgroundColor != null ? (pass.backgroundColor | 0xFF000000) : 0xFF1A1E2A;
        int fg = UiKit.ensureReadableText(pass.foregroundColor != null ? pass.foregroundColor : 0xFFF5F7FA, bg);
        int lbl = UiKit.ensureReadableText(pass.labelColor != null ? pass.labelColor : 0xFFA5B4FC, bg);
        int border = PassModel.isDarkColor(bg) ? 0xFF32394A : 0xFFD1D5DB;

        LinearLayout card = UiKit.card(this, bg, border);
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));

        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 10)));
        boolean anyBadge = false;

        if (!pass.signatureVerified) {
            TextView warn = UiKit.pill(this, getString(R.string.unverified_badge),
                    UiKit.color(this, R.color.pc_warn_bg), UiKit.color(this, R.color.pc_warn_text));
            warn.setLayoutParams(UiKit.lpWrapEndMargin(UiKit.dp(this, 6)));
            badgeRow.addView(warn);
            anyBadge = true;
        }
        PassModel.LifecycleStatus life = pass.computeLifecycleStatus(System.currentTimeMillis());
        if (life == PassModel.LifecycleStatus.EXPIRED
                || life == PassModel.LifecycleStatus.VOIDED
                || life == PassModel.LifecycleStatus.INACTIVE) {
            int labelRes = life == PassModel.LifecycleStatus.VOIDED
                    ? R.string.badge_voided
                    : (life == PassModel.LifecycleStatus.EXPIRED ? R.string.badge_expired : R.string.badge_inactive);
            TextView statusPill = UiKit.pill(this, getString(labelRes),
                    UiKit.color(this, R.color.pc_danger_bg), UiKit.color(this, R.color.pc_danger_text));
            badgeRow.addView(statusPill);
            anyBadge = true;
        }
        if (anyBadge) {
            card.addView(badgeRow);
        }

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        topRow.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 10)));

        ImageView logoView = new ImageView(this);
        logoView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        logoView.setScaleType(ImageView.ScaleType.FIT_START);
        logoView.setAdjustViewBounds(true);
        logoView.setVisibility(View.GONE);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(this, 36));
        ivLp.setMarginEnd(UiKit.dp(this, 10));
        logoView.setLayoutParams(ivLp);
        topRow.addView(logoView);
        imageLoader.loadAsync(pass.id, logoView, "logo.png", "icon.png", 256);

        LinearLayout orgCol = new LinearLayout(this);
        orgCol.setOrientation(LinearLayout.VERTICAL);
        orgCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (pass.organization != null && !pass.organization.isEmpty()) {
            orgCol.addView(UiKit.text(this, pass.organization, 12f, lbl, true));
        }
        if (pass.passType != null && !pass.passType.isEmpty()) {
            orgCol.addView(UiKit.text(this, pass.passType, 11f, lbl, false));
        }
        topRow.addView(orgCol);
        card.addView(topRow);

        ImageView bannerView = new ImageView(this);
        bannerView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bannerView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bannerView.setAdjustViewBounds(true);
        bannerView.setVisibility(View.GONE);
        LinearLayout.LayoutParams bLp = UiKit.lpMatchWrap(UiKit.dp(this, 12));
        bLp.height = UiKit.dp(this, 170);
        bannerView.setLayoutParams(bLp);
        card.addView(bannerView);
        imageLoader.loadAsync(pass.id, bannerView, "strip.png", "hero.png", 1024);

        String title = (pass.title != null && !pass.title.isEmpty()) ? pass.title : getString(R.string.default_pass_title);
        card.addView(UiKit.text(this, title, 22f, fg, true));
        if (pass.subtitle != null && !pass.subtitle.isEmpty()) {
            TextView sub = UiKit.text(this, pass.subtitle, 14f, lbl, false);
            LinearLayout.LayoutParams sLp = UiKit.lpMatchWrap(UiKit.dp(this, 10));
            sLp.topMargin = UiKit.dp(this, 2);
            sub.setLayoutParams(sLp);
            card.addView(sub);
        }

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        int quickCount = 0;
        for (PassModel.PassField f : pass.fields) {
            if ("Primary".equals(f.section) || "Header".equals(f.section)) {
                LinearLayout col = new LinearLayout(this);
                col.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (quickCount > 0) colLp.setMarginStart(UiKit.dp(this, 10));
                col.setLayoutParams(colLp);
                col.addView(UiKit.text(this, f.label.toUpperCase(Locale.ROOT), 10f, lbl, true));
                col.addView(UiKit.text(this, f.value, 16f, fg, true));
                quickRow.addView(col);
                quickCount++;
                if (quickCount >= 3) break;
            }
        }
        if (quickCount > 0) card.addView(quickRow);

        ImageView thumbView = new ImageView(this);
        thumbView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        thumbView.setAdjustViewBounds(true);
        thumbView.setVisibility(View.GONE);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(UiKit.dp(this, 96), UiKit.dp(this, 96));
        tLp.bottomMargin = UiKit.dp(this, 12);
        tLp.gravity = Gravity.CENTER_HORIZONTAL;
        thumbView.setLayoutParams(tLp);
        card.addView(thumbView);
        imageLoader.loadAsync(pass.id, thumbView, "thumbnail.png", null, 256);

        View barcodeBox = barcodeController.bindAndBuildEmbeddedView(pass);
        if (barcodeBox != null) {
            card.addView(barcodeBox);
        }

        if (pass.heroImageUrl != null && !pass.heroImageUrl.isEmpty()
                && !hasHero) {
            Button fetchHeroBtn = UiKit.button(this, getString(R.string.btn_load_hero),
                    UiKit.color(this, R.color.pc_surface_alt), UiKit.color(this, R.color.pc_accent_text));
            LinearLayout.LayoutParams fLp = UiKit.lpMatchWrap(0);
            fLp.topMargin = UiKit.dp(this, 10);
            fetchHeroBtn.setLayoutParams(fLp);
            fetchHeroBtn.setOnClickListener(v -> fetchHeroImage(fetchHeroBtn));
            card.addView(fetchHeroBtn);
        }
        return card;
    }

    private View buildFieldsCard() {
        int surface = UiKit.color(this, R.color.pc_surface);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);
        int accentText = UiKit.color(this, R.color.pc_accent_text);

        LinearLayout card = UiKit.card(this, surface, border);
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));
        card.addView(UiKit.text(this, getString(R.string.section_fields), 11f, muted, true));

        Map<String, StringBuilder> grouped = new LinkedHashMap<>();
        int shown = 0;
        for (PassModel.PassField f : pass.fields) {
            if (shown >= MAX_VISIBLE_FIELDS) break;
            shown++;
            grouped.computeIfAbsent(f.section, k -> new StringBuilder());
            StringBuilder sb = grouped.get(f.section);
            if (sb.length() > 0) sb.append('\n');
            if (!f.label.isEmpty()) sb.append(f.label).append(": ");
            String displayVal = "Web Service URL".equals(f.label)
                    ? PassModel.redactUrl(f.value)
                    : formatDisplayFieldValue(f.value);
            sb.append(displayVal);
        }
        for (Map.Entry<String, StringBuilder> e : grouped.entrySet()) {
            TextView sec = UiKit.text(this, LocalizedStrings.localizeSection(this, e.getKey()), 12f, accentText, true);
            LinearLayout.LayoutParams sLp = UiKit.lpMatchWrap(UiKit.dp(this, 2));
            sLp.topMargin = UiKit.dp(this, 10);
            sec.setLayoutParams(sLp);
            card.addView(sec);

            TextView val = UiKit.text(this, e.getValue().toString(), 13f, text, false);
            val.setTextIsSelectable(false);
            card.addView(val);
        }
        if (pass.fields.size() > MAX_VISIBLE_FIELDS) {
            int rem = pass.fields.size() - MAX_VISIBLE_FIELDS;
            card.addView(UiKit.text(this,
                    getResources().getQuantityString(R.plurals.more_fields_in_json, rem, rem),
                    11f, muted, false));
        }
        return card;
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

    private View buildInspectorCard() {
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);
        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);

        LinearLayout card = UiKit.card(this, surface, border);
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = UiKit.text(this, getString(R.string.section_inspector), 11f, muted, true);
        titleTv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(titleTv);

        Button toggleBtn = UiKit.button(this, getString(R.string.btn_show), accentSoft, accentText);
        header.addView(toggleBtn);
        card.addView(header);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(View.GONE);
        LinearLayout.LayoutParams bodyLp = UiKit.lpMatchWrap(0);
        bodyLp.topMargin = UiKit.dp(this, 6);
        body.setLayoutParams(bodyLp);
        card.addView(body);

        toggleBtn.setOnClickListener(v -> {
            boolean show = body.getVisibility() != View.VISIBLE;
            body.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleBtn.setText(show ? R.string.btn_hide : R.string.btn_show);
        });

        DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM);
        addInspectorRow(body, getString(R.string.inspector_source_type), LocalizedStrings.source(this, pass.sourceType));
        if (pass.interceptedAtMillis > 0) {
            addInspectorRow(body, getString(R.string.inspector_intercepted_at), fmt.format(new Date(pass.interceptedAtMillis)));
        }
        if (pass.httpStatus > 0) {
            addInspectorRow(body, getString(R.string.inspector_http_status), String.valueOf(pass.httpStatus));
        }
        if (pass.fetchContentType != null && !pass.fetchContentType.isEmpty()) {
            addInspectorRow(body, getString(R.string.inspector_content_type), pass.fetchContentType);
        }
        if (pass.fetchFilename != null && !pass.fetchFilename.isEmpty()) {
            addInspectorRow(body, getString(R.string.inspector_filename), pass.fetchFilename);
        }

        final TextView urlValueView = (pass.sourceUrl != null && !pass.sourceUrl.isEmpty())
                ? addInspectorRow(body, getString(R.string.inspector_original_url), PassModel.redactUrl(pass.sourceUrl))
                : null;

        final TextView chainValueView = !pass.redirectChain.isEmpty()
                ? addInspectorRow(body, getString(R.string.inspector_redirect_chain), formatRedirectChain(false))
                : null;

        if (!pass.archiveEntries.isEmpty()) {
            StringBuilder entries = new StringBuilder();
            int limit = Math.min(pass.archiveEntries.size(), MAX_VISIBLE_ENTRIES);
            for (int i = 0; i < limit; i++) {
                PassModel.ArchiveEntryInfo e = pass.archiveEntries.get(i);
                if (entries.length() > 0) entries.append('\n');
                entries.append("• ").append(e.name).append(" (").append(e.size).append(" B)");
            }
            if (pass.archiveEntries.size() > limit) {
                int rem = pass.archiveEntries.size() - limit;
                entries.append(getResources().getQuantityString(R.plurals.more_entries_count, rem, rem));
            }
            addInspectorRow(body, getString(R.string.inspector_archive_contents, pass.archiveEntries.size()), entries.toString());
        }

        List<Button> actionButtons = new java.util.ArrayList<>();
        boolean shared = pass.bundleSourceRef != null;
        if (shared) {
            body.addView(UiKit.text(this, sourceKind == null ? getString(R.string.group_source_unavailable)
                    : getString(R.string.group_source_notice, pass.bundleSize), 13f, text, true));
        }
        if ((!shared || sourceKind != null) && (urlValueView != null || chainValueView != null)) {
            Button revealBtn = UiKit.button(this, getString(R.string.btn_reveal_urls), surfaceAlt, text);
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
                || sourceKind == WalletUrlParser.UrlKind.WALLETPASSES_BRIDGE
                || sourceKind == WalletUrlParser.UrlKind.OTHER_HTTPS) {
            Button refetch = UiKit.button(this, getString(R.string.btn_refetch_url), accentSoft, accentText);
            refetch.setOnClickListener(v -> refetchPass(refetch));
            actionButtons.add(refetch);
        }

        if (pass.sourceUrl != null && !pass.sourceUrl.isEmpty()) {
            Button copyRedacted = UiKit.button(this, getString(R.string.btn_copy_redacted), surfaceAlt, text);
            // Mark even redacted wallet-derived URLs as sensitive in clipboard (SEC-01)
            copyRedacted.setOnClickListener(v -> copyToClipboard(
                    getString(R.string.label_redacted_url), PassModel.redactUrl(pass.sourceUrl), true));
            actionButtons.add(copyRedacted);

            if (sourceKind != null) {
                Button copyFull = UiKit.button(this, getString(shared ? R.string.copy_group_source
                        : R.string.btn_copy_full), surfaceAlt, text);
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
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (hasRight) lLp.setMarginEnd(gap);
            row.addView(left, lLp);

            if (hasRight) {
                Button right = actionButtons.get(i + 1);
                row.addView(right, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            }
            actions.addView(row);
        }

        body.addView(actions);
        return card;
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

    private TextView addInspectorRow(LinearLayout parent, String label, String value) {
        TextView l = UiKit.text(this, label, 11f, UiKit.color(this, R.color.pc_accent_text), true);
        LinearLayout.LayoutParams lLp = UiKit.lpMatchWrap(UiKit.dp(this, 1));
        lLp.topMargin = UiKit.dp(this, 8);
        l.setLayoutParams(lLp);
        parent.addView(l);

        TextView v = UiKit.text(this, value, 12f, UiKit.color(this, R.color.pc_text), false);
        v.setTypeface(Typeface.MONOSPACE);
        v.setTextIsSelectable(false);
        parent.addView(v);
        return v;
    }

    private View buildLazyJsonCard(String title) {
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        int bg = UiKit.color(this, R.color.pc_bg);

        LinearLayout card = UiKit.card(this, surface, border);
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = UiKit.text(this, title, 12f, text, true);
        titleTv.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        header.addView(titleTv);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setLayoutParams(UiKit.lpMatchWrap(0));

        Button copyBtn = UiKit.button(this, getString(R.string.btn_copy), surfaceAlt, text);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        copyLp.setMarginEnd(UiKit.dp(this, 6));
        copyBtn.setLayoutParams(copyLp);
        btnRow.addView(copyBtn);

        Button exportBtn = UiKit.button(this, getString(R.string.btn_export_json), surfaceAlt, text);
        LinearLayout.LayoutParams exportLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        exportLp.setMarginEnd(UiKit.dp(this, 6));
        exportBtn.setLayoutParams(exportLp);
        btnRow.addView(exportBtn);

        Button toggleBtn = UiKit.button(this, getString(R.string.btn_show), accentSoft, accentText);
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        toggleBtn.setLayoutParams(toggleLp);
        btnRow.addView(toggleBtn);
        header.addView(btnRow);
        card.addView(header);

        TextView code = UiKit.text(this, "", 11f, text, false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(false);
        code.setBackground(UiKit.roundRect(bg, UiKit.dp(this, 8), border, UiKit.dp(this, 1)));
        int cp = UiKit.dp(this, 10);
        code.setPaddingRelative(cp, cp, cp, cp);
        LinearLayout.LayoutParams cLp = UiKit.lpMatchWrap(0);
        cLp.topMargin = UiKit.dp(this, 10);
        code.setLayoutParams(cLp);
        code.setVisibility(View.GONE);
        card.addView(code);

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

        collapseJson.add(() -> {
            code.setVisibility(View.GONE);
            toggleBtn.setText(R.string.btn_show);
        });
        toggleBtn.setOnClickListener(v -> {
            if (code.getVisibility() == View.VISIBLE) {
                code.setVisibility(View.GONE);
                toggleBtn.setText(getString(R.string.btn_show));
                return;
            }
            code.setText(getString(R.string.status_loading_json));
            code.setVisibility(View.VISIBLE);
            toggleBtn.setText(getString(R.string.btn_hide));
            ensureRawJsonLoaded(json -> {
                if (json == null || json.isEmpty()) {
                    code.setText(getString(R.string.label_no_raw_json));
                } else {
                    String display = json.length() > 24_000
                            ? json.substring(0, 24_000) + getString(R.string.label_json_truncated)
                            : json;
                    code.setText(display);
                }
            });
        });
        return card;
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

    private View buildStaticJsonCard(String title, String json) {
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int text = UiKit.color(this, R.color.pc_text);
        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        int bg = UiKit.color(this, R.color.pc_bg);

        LinearLayout card = UiKit.card(this, surface, border);
        card.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = UiKit.text(this, title, 12f, text, true);
        titleTv.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        header.addView(titleTv);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setLayoutParams(UiKit.lpMatchWrap(0));

        Button copyBtn = UiKit.button(this, getString(R.string.btn_copy), surfaceAlt, text);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        copyLp.setMarginEnd(UiKit.dp(this, 8));
        copyBtn.setLayoutParams(copyLp);
        copyBtn.setOnClickListener(v -> copyToClipboard(title, json, true));
        btnRow.addView(copyBtn);

        Button toggleBtn = UiKit.button(this, getString(R.string.btn_show), accentSoft, accentText);
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        toggleBtn.setLayoutParams(toggleLp);
        btnRow.addView(toggleBtn);
        header.addView(btnRow);
        card.addView(header);

        TextView code = UiKit.text(this, json, 11f, text, false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(false);
        code.setBackground(UiKit.roundRect(bg, UiKit.dp(this, 8), border, UiKit.dp(this, 1)));
        int cp = UiKit.dp(this, 10);
        code.setPaddingRelative(cp, cp, cp, cp);
        LinearLayout.LayoutParams cLp = UiKit.lpMatchWrap(0);
        cLp.topMargin = UiKit.dp(this, 10);
        code.setLayoutParams(cLp);
        code.setVisibility(View.GONE);
        card.addView(code);

        collapseJson.add(() -> {
            code.setVisibility(View.GONE);
            toggleBtn.setText(R.string.btn_show);
        });
        toggleBtn.setOnClickListener(v -> {
            boolean show = code.getVisibility() != View.VISIBLE;
            code.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleBtn.setText(show ? getString(R.string.btn_hide) : getString(R.string.btn_show));
        });
        return card;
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
