package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Collections;

/**
 * Focused controller owning ALL barcode encoding, rotating TOTP scheduling, embedded card display,
 * and responsive fullscreen presentation.
 * - Runs all TOTP HMAC + QR/Code128 encoding on PassCatcherApp's dedicated single-thread barcodeExecutor
 *   (never on the UI thread, never starved by blocking network I/O).
 * - Uses BarcodeRefreshGuard to guarantee single-in-flight computation, strict sequence/revision/period
 *   validation, and immediate hiding of expired/stale codes if refresh fails.
 * - Respects Activity resumed state explicitly so late loads never restart a paused ticker.
 * - Preserves alternateText consistently across initial render and every rotating refresh.
 * - Keeps fullscreen close instructions separate from TOTP countdown, enforces minimum barcode
 *   viewport height under large font scaling, and applies FLAG_SECURE to dialogs.
 */
final class BarcodePresentationController {
    private static final class TargetSlot {
        final QrCodeView qrView;
        final Code128View code128View;
        final ProgressBar spinner;
        final TextView errorView;
        final TextView codeLabel;
        final TextView countdownView;
        final TextView metaHintView;
        final Button showValue;

        TargetSlot(QrCodeView qrView, Code128View code128View, ProgressBar spinner,
                   TextView errorView, TextView codeLabel, TextView countdownView,
                   TextView metaHintView, Button showValue) {
            this.qrView = qrView;
            this.code128View = code128View;
            this.spinner = spinner;
            this.errorView = errorView;
            this.codeLabel = codeLabel;
            this.countdownView = countdownView;
            this.metaHintView = metaHintView;
            this.showValue = showValue;
        }
    }

    private final Activity activity;
    private final PassCatcherApp app;
    private final BarcodeRefreshGuard guard = new BarcodeRefreshGuard();

    private PassModel pass;
    private TargetSlot embeddedSlot;
    private TargetSlot fullscreenSlot;
    private AlertDialog labelDialog;
    private Dialog fullscreenDialog;

    private boolean resumed = false;
    private boolean destroyed = false;
    private Runnable tickerRunnable;
    private String currentFullLabelText;

    BarcodePresentationController(Activity activity, PassCatcherApp app) {
        this.activity = activity;
        this.app = app;
    }

    void onResume() {
        resumed = true;
        if (pass != null) {
            if (guard.isDisplayedExpired(pass.rotatingSpec, System.currentTimeMillis())) {
                guard.clearDisplayedForExpiry();
                clearExpiredVisualsForRefresh();
            }
            refreshOrReuseAsync(false);
            startTickerIfNeeded();
        }
    }

    void onPause() {
        if (labelDialog != null) labelDialog.dismiss();
        resumed = false;
        stopTicker();
        if (pass != null && pass.rotatingSpec != null) {
            guard.invalidate();
            clearExpiredVisualsForRefresh();
        }
    }

    void onDestroy() {
        destroyed = true;
        if (labelDialog != null) labelDialog.dismiss();
        resumed = false;
        stopTicker();
        guard.invalidate();
        if (fullscreenDialog != null && fullscreenDialog.isShowing()) {
            fullscreenDialog.dismiss();
        }
        fullscreenDialog = null;
        fullscreenSlot = null;
        embeddedSlot = null;
    }

    void applyScreenPrivacy(boolean enabled) {
        UiKit.applyScreenPrivacy(fullscreenDialog, enabled);
    }

    /**
     * Builds the embedded barcode container for the ticket card and kicks off async rendering.
     * Returns null if the pass has no barcode or rotating specification.
     */
    View bindAndBuildEmbeddedView(PassModel passModel) {
        stopTicker();
        this.pass = passModel;
        this.embeddedSlot = null;
        this.currentFullLabelText = null;

        boolean hasAny = passModel != null && (passModel.rotatingSpec != null
                || passModel.rotatingError != null
                || !passModel.getEffectiveBarcodeCandidates().isEmpty());
        if (!hasAny) {
            guard.invalidate();
            return null;
        }

        guard.bindPass(passModel.id, passModel.revision);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setBackground(UiKit.roundRect(Color.WHITE, UiKit.dp(activity, 12), 0, 0));
        int qp = UiKit.dp(activity, 14);
        box.setPaddingRelative(qp, qp, qp, qp);
        LinearLayout.LayoutParams qbLp = UiKit.lpMatchWrap(0);
        qbLp.topMargin = UiKit.dp(activity, 6);
        box.setLayoutParams(qbLp);

        FrameLayout visualHost = new FrameLayout(activity);
        visualHost.setLayoutParams(UiKit.lpMatchWrap(0));

        ProgressBar spinner = new ProgressBar(activity);
        spinner.setContentDescription(activity.getString(R.string.status_loading_barcode));
        FrameLayout.LayoutParams spLp = new FrameLayout.LayoutParams(
                UiKit.dp(activity, 36), UiKit.dp(activity, 36), Gravity.CENTER);
        spinner.setLayoutParams(spLp);
        visualHost.addView(spinner);

        QrCodeView qrView = new QrCodeView(activity);
        qrView.setFullscreenMode(false);
        qrView.setBaseContentDescription(activity.getString(R.string.a11y_qr_code));
        int qrSize = UiKit.dp(activity, 220);
        qrView.setLayoutParams(new FrameLayout.LayoutParams(qrSize, qrSize, Gravity.CENTER));
        qrView.setVisibility(View.GONE);
        visualHost.addView(qrView);

        Code128View c128View = new Code128View(activity);
        c128View.setFullscreenMode(false);
        c128View.setBaseContentDescription(activity.getString(R.string.a11y_code128));
        c128View.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, UiKit.dp(activity, 96), Gravity.CENTER));
        c128View.setVisibility(View.GONE);
        visualHost.addView(c128View);

        TextView errorView = UiKit.text(activity, "", 12f, 0xFF991B1B, true);
        errorView.setGravity(Gravity.CENTER);
        errorView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        errorView.setVisibility(View.GONE);
        visualHost.addView(errorView);

        box.addView(visualHost);

        TextView codeLabel = UiKit.text(activity, "", 16f, 0xFF111827, true);
        codeLabel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeLabel.setGravity(Gravity.CENTER);
        codeLabel.setTextIsSelectable(false);
        LinearLayout.LayoutParams ctLp = UiKit.lpMatchWrap(0);
        ctLp.topMargin = UiKit.dp(activity, 8);
        codeLabel.setLayoutParams(ctLp);
        codeLabel.setVisibility(View.GONE);
        box.addView(codeLabel);
        Button showValue = addValueButton(box);

        TextView countdownView = UiKit.text(activity, "", 11f, 0xFF1D4ED8, true);
        countdownView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cdLp = UiKit.lpMatchWrap(0);
        cdLp.topMargin = UiKit.dp(activity, 4);
        countdownView.setLayoutParams(cdLp);
        countdownView.setVisibility(View.GONE);
        box.addView(countdownView);

        TextView metaHint = UiKit.text(activity, "", 10f, 0xFF6B7280, false);
        metaHint.setGravity(Gravity.CENTER);
        metaHint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams hLp = UiKit.lpMatchWrap(0);
        hLp.topMargin = UiKit.dp(activity, 4);
        metaHint.setLayoutParams(hLp);
        metaHint.setVisibility(View.GONE);
        box.addView(metaHint);

        if (pass.showCodeText != null) box.addView(UiKit.text(activity, pass.showCodeText, 13f, Color.BLACK, true));
        box.setClickable(true);
        box.setFocusable(true);
        box.setOnClickListener(v -> openFullscreenBarcode());

        embeddedSlot = new TargetSlot(qrView, c128View, spinner, errorView, codeLabel, countdownView, metaHint, showValue);

        // Kick off initial async render (never runs encoding on UI thread!)
        refreshOrReuseAsync(true);
        if (resumed) {
            startTickerIfNeeded();
        }
        return box;
    }

    boolean isFullscreen() { return fullscreenDialog != null && fullscreenDialog.isShowing(); }

    void openFullscreenBarcode() {
        if (pass == null || destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        if (fullscreenDialog != null && fullscreenDialog.isShowing()) return;

        Dialog dialog = new Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout wrap = new LinearLayout(activity);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.setBackgroundColor(Color.WHITE);
        int p = UiKit.dp(activity, 20);
        UiKit.applySystemBarPadding(wrap, p, p, p, p);

        // Weight=1 slot with guaranteed minimum height so large font scaling NEVER collapses the barcode
        FrameLayout barcodeSlot = new FrameLayout(activity);
        barcodeSlot.setMinimumHeight(UiKit.dp(activity, 160));
        LinearLayout.LayoutParams slotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        barcodeSlot.setLayoutParams(slotLp);

        ProgressBar spinner = new ProgressBar(activity);
        spinner.setContentDescription(activity.getString(R.string.status_loading_barcode));
        spinner.setLayoutParams(new FrameLayout.LayoutParams(
                UiKit.dp(activity, 40), UiKit.dp(activity, 40), Gravity.CENTER));
        barcodeSlot.addView(spinner);

        QrCodeView fsQr = new QrCodeView(activity);
        fsQr.setFullscreenMode(true);
        fsQr.setBaseContentDescription(activity.getString(R.string.a11y_fullscreen_barcode));
        fsQr.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        fsQr.setVisibility(View.GONE);
        barcodeSlot.addView(fsQr);

        Code128View fsC128 = new Code128View(activity);
        fsC128.setFullscreenMode(true);
        fsC128.setBaseContentDescription(activity.getString(R.string.a11y_fullscreen_barcode));
        fsC128.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, UiKit.dp(activity, 160), Gravity.CENTER));
        fsC128.setVisibility(View.GONE);
        barcodeSlot.addView(fsC128);

        TextView fsError = UiKit.text(activity, "", 13f, 0xFF991B1B, true);
        fsError.setGravity(Gravity.CENTER);
        fsError.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        fsError.setVisibility(View.GONE);
        barcodeSlot.addView(fsError);

        wrap.addView(barcodeSlot);

        // Constrained 2-line label with accessible click-to-expand dialog if text is long/scaled
        TextView codeLabel = UiKit.text(activity, "", 17f, Color.BLACK, true);
        codeLabel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeLabel.setGravity(Gravity.CENTER);
        codeLabel.setMaxLines(2);
        codeLabel.setEllipsize(TextUtils.TruncateAt.END);
        codeLabel.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View view, android.view.accessibility.AccessibilityNodeInfo node) {
                super.onInitializeAccessibilityNodeInfo(view, node);
                node.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                        activity.getString(R.string.a11y_expand_code_label)));
            }
        });
        LinearLayout.LayoutParams cLp = UiKit.lpMatchWrap(0);
        cLp.topMargin = UiKit.dp(activity, 10);
        codeLabel.setLayoutParams(cLp);
        codeLabel.setOnClickListener(v -> showFullLabelDialog(currentFullLabelText));
        wrap.addView(codeLabel);
        Button showValue = addValueButton(wrap);

        // Dedicated TOTP countdown line (NEVER overwrites closeHint!)
        TextView countdownView = UiKit.text(activity, "", 12f, 0xFF1D4ED8, true);
        countdownView.setGravity(Gravity.CENTER);
        countdownView.setMaxLines(1);
        countdownView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams cdLp = UiKit.lpMatchWrap(0);
        cdLp.topMargin = UiKit.dp(activity, 6);
        countdownView.setLayoutParams(cdLp);
        countdownView.setVisibility(View.GONE);
        wrap.addView(countdownView);

        TextView closeHint = UiKit.text(activity, activity.getString(R.string.tap_close), 12f, 0xFF6B7280, false);
        closeHint.setMaxLines(1);
        closeHint.setEllipsize(TextUtils.TruncateAt.END);
        closeHint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chLp.topMargin = UiKit.dp(activity, 6);
        closeHint.setLayoutParams(chLp);
        wrap.addView(closeHint);

        fullscreenSlot = new TargetSlot(fsQr, fsC128, spinner, fsError, codeLabel, countdownView, null, showValue);
        fullscreenDialog = dialog;

        barcodeSlot.setOnClickListener(v -> dialog.dismiss());
        wrap.setOnClickListener(v -> dialog.dismiss());

        dialog.setOnDismissListener(d -> {
            fullscreenSlot = null;
            fullscreenDialog = null;
            if (!destroyed && resumed && pass != null) {
                refreshOrReuseAsync(false);
            }
        });

        dialog.setContentView(wrap);
        Window win = dialog.getWindow();
        if (win != null) {
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            UiKit.applyScreenPrivacy(win, app.isScreenPrivacyEnabled());
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.screenBrightness = 1.0f;
            win.setAttributes(lp);
            if (win.getInsetsController() != null) {
                win.getInsetsController().setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        }
        dialog.show();
        updateCountdownText(System.currentTimeMillis());
        refreshOrReuseAsync(true);
    }

    private Button addValueButton(LinearLayout parent) {
        Button button = UiKit.button(activity, activity.getString(R.string.show_barcode_value),
                UiKit.color(activity, R.color.pc_accent_soft), UiKit.color(activity, R.color.pc_accent_text));
        button.setVisibility(View.GONE);
        parent.addView(button);
        return button;
    }

    private void showFullLabelDialog(String value) {
        if (value == null || value.isEmpty()) return;
        ScrollView sv = new ScrollView(activity);
        TextView tv = UiKit.text(activity, value, 15f, UiKit.color(activity, R.color.pc_text), false);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(false);
        int pad = UiKit.dp(activity, 20);
        tv.setPaddingRelative(pad, pad, pad, pad);
        sv.addView(tv);
        AlertDialog d = new AlertDialog.Builder(activity)
                .setTitle(R.string.label_barcode_full_text_title)
                .setView(sv)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        UiKit.applyScreenPrivacy(d, app.isScreenPrivacyEnabled());
        labelDialog = d;
        d.show();
    }

    private void startTickerIfNeeded() {
        stopTicker();
        if (!resumed || destroyed || pass == null || pass.rotatingSpec == null) return;
        tickerRunnable = new Runnable() {
            @Override
            public void run() {
                if (!resumed || destroyed || activity.isFinishing() || activity.isDestroyed() || pass == null) {
                    return;
                }
                long now = System.currentTimeMillis();
                // Immediately hide expired barcode pixels the instant the period deadline is crossed!
                if (guard.isDisplayedExpired(pass.rotatingSpec, now)) {
                    guard.clearDisplayedForExpiry();
                    clearExpiredVisualsForRefresh();
                }
                updateCountdownText(now);
                refreshOrReuseAsync(false);
                long delayMs = guard.millisUntilNextTick(pass.rotatingSpec, System.currentTimeMillis());
                app.getMainHandler().postDelayed(this, delayMs);
            }
        };
        long now = System.currentTimeMillis();
        updateCountdownText(now);
        app.getMainHandler().postDelayed(tickerRunnable, guard.millisUntilNextTick(pass.rotatingSpec, now));
    }

    private void clearExpiredVisualsForRefresh() {
        clearSlotForExpiry(embeddedSlot);
        clearSlotForExpiry(fullscreenSlot);
    }

    private void clearSlotForExpiry(TargetSlot slot) {
        if (slot == null) return;
        slot.qrView.setMatrix(null);
        slot.qrView.setVisibility(View.GONE);
        slot.code128View.setBars(null);
        slot.code128View.setVisibility(View.GONE);
        slot.errorView.setVisibility(View.GONE);
        slot.spinner.setVisibility(View.VISIBLE);
        slot.codeLabel.setText("");
        currentFullLabelText = null;
        if (labelDialog != null) labelDialog.dismiss();
    }

    private void stopTicker() {
        if (tickerRunnable != null) {
            app.getMainHandler().removeCallbacks(tickerRunnable);
            tickerRunnable = null;
        }
    }

    private void updateCountdownText(long nowMillis) {
        if (pass == null || pass.rotatingSpec == null) return;
        int remSec = (int) Math.max(1L, (TotpGenerator.millisRemaining(pass.rotatingSpec.periodMillis, nowMillis) + 999L) / 1000L);
        String msg = activity.getResources().getQuantityString(R.plurals.totp_refresh_seconds, remSec, remSec);
        if (embeddedSlot != null && embeddedSlot.countdownView != null) {
            embeddedSlot.countdownView.setText(msg);
            embeddedSlot.countdownView.setVisibility(View.VISIBLE);
        }
        if (fullscreenSlot != null && fullscreenSlot.countdownView != null) {
            fullscreenSlot.countdownView.setText(msg);
            fullscreenSlot.countdownView.setVisibility(View.VISIBLE);
        }
    }

    private void refreshOrReuseAsync(boolean showSpinnerIfMissing) {
        if (pass == null || destroyed) return;
        if (!resumed && pass.rotatingSpec != null) return;
        final PassModel snapshot = pass;
        long now = System.currentTimeMillis();

        BarcodeSymbology.RenderOutcome reusable = guard.getReusableOutcome(
                snapshot.id, snapshot.revision, snapshot.rotatingSpec, now);
        if (reusable != null) {
            applyOutcomeToActiveSlots(reusable);
            return;
        }

        if (showSpinnerIfMissing) {
            showLoadingOnActiveSlots();
        }

        final BarcodeRefreshGuard.RequestToken token = guard.tryBegin(snapshot.id, snapshot.revision);
        if (token == null) {
            return; // Single-in-flight active; coalesced rerunPending is already set
        }

        app.getBarcodeExecutor().execute(() -> {
            final long computeNow = System.currentTimeMillis();
            final BarcodeSymbology.RenderOutcome outcome = computeOutcome(snapshot, computeNow);
            app.getMainHandler().post(() -> {
                if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
                long applyNow = System.currentTimeMillis();
                BarcodeRefreshGuard.Completion comp = guard.complete(
                        token, computeNow, applyNow, snapshot.rotatingSpec, outcome);
                if (comp.decision == BarcodeRefreshGuard.Decision.APPLY) {
                    applyOutcomeToActiveSlots(outcome);
                } else if (comp.decision == BarcodeRefreshGuard.Decision.CLEAR_AND_SHOW_ERROR) {
                    if (comp.rerunQueued && snapshot.rotatingSpec != null) clearExpiredVisualsForRefresh();
                    else applyErrorOrClearToActiveSlots(outcome, snapshot.rotatingSpec != null);
                }
                if (comp.rerunQueued && resumed && !destroyed) {
                    refreshOrReuseAsync(false);
                }
            });
        });
    }

    private static BarcodeSymbology.RenderOutcome computeOutcome(PassModel p, long nowMillis) {
        if (p.rotatingSpec != null) {
            try {
                String currentVal = p.rotatingSpec.evaluate(nowMillis);
                String encoding = p.rotatingSpec.renderEncoding != null
                        ? p.rotatingSpec.renderEncoding : p.barcodeEncoding;
                BarcodeSymbology.Candidate c = new BarcodeSymbology.Candidate(
                        p.rotatingSpec.symbology, p.rotatingSpec.rawFormat,
                        currentVal, encoding, p.rotatingSpec.altText);
                return BarcodeSymbology.resolveAndEncode(Collections.singletonList(c));
            } catch (Exception ex) {
                return BarcodeSymbology.RenderOutcome.rotatingError(
                        p.rotatingSpec.rawFormat, p.rotatingSpec.altText, ex.getMessage());
            }
        }
        if (p.rotatingError != null && p.getEffectiveBarcodeCandidates().isEmpty()) {
            return BarcodeSymbology.RenderOutcome.rotatingError(p.barcodeFormat, p.barcodeAltText, p.rotatingError);
        }
        return BarcodeSymbology.resolveAndEncode(p.getEffectiveBarcodeCandidates());
    }

    private void showLoadingOnActiveSlots() {
        showLoadingOnSlot(embeddedSlot);
        showLoadingOnSlot(fullscreenSlot);
    }

    private void showLoadingOnSlot(TargetSlot slot) {
        if (slot == null) return;
        slot.spinner.setVisibility(View.VISIBLE);
        slot.qrView.setVisibility(View.GONE);
        slot.code128View.setVisibility(View.GONE);
        slot.errorView.setVisibility(View.GONE);
    }

    private void applyOutcomeToActiveSlots(BarcodeSymbology.RenderOutcome outcome) {
        applyOutcomeToSlot(embeddedSlot, outcome);
        applyOutcomeToSlot(fullscreenSlot, outcome);
    }

    private void applyOutcomeToSlot(TargetSlot slot, BarcodeSymbology.RenderOutcome outcome) {
        if (slot == null || outcome == null) return;
        slot.spinner.setVisibility(View.GONE);
        slot.errorView.setVisibility(View.GONE);

        slot.showValue.setVisibility(View.GONE);
        if (outcome.matrixData != null && outcome.qrMatrix != null) {
            slot.code128View.setBars(null);
            slot.code128View.setVisibility(View.GONE);
            slot.qrView.setMatrix(outcome.qrMatrix);
            slot.qrView.setVisibility(View.VISIBLE);
            if (slot.metaHintView != null) {
                slot.metaHintView.setText(activity.getString(R.string.tap_qr_enlarge)
                        + "  •  QR v" + outcome.qrMatrix.version + "/" + outcome.qrMatrix.eccLevel);
                slot.metaHintView.setVisibility(View.VISIBLE);
            }
        } else if (outcome.linearData != null) {
            slot.qrView.setMatrix(null);
            slot.qrView.setVisibility(View.GONE);
            slot.code128View.setBars(outcome.linearData.bars);
            slot.code128View.setVisibility(View.VISIBLE);
            if (slot.metaHintView != null) {
                slot.metaHintView.setText(activity.getString(R.string.tap_qr_enlarge) + "  •  Code 128");
                slot.metaHintView.setVisibility(View.VISIBLE);
            }
        }

        // Canonical alternateText selection — NEVER overwrites altText with raw rotating value!
        String label = outcome.selectDisplayLabel();
        currentFullLabelText = label;
        if (label != null && !label.isEmpty()) {
            slot.codeLabel.setText(label);
            slot.codeLabel.setVisibility(View.VISIBLE);
        } else {
            slot.codeLabel.setText("");
            slot.codeLabel.setVisibility(View.GONE);
        }
    }

    private void applyErrorOrClearToActiveSlots(BarcodeSymbology.RenderOutcome outcome, boolean isRotating) {
        applyErrorOrClearToSlot(embeddedSlot, outcome, isRotating);
        applyErrorOrClearToSlot(fullscreenSlot, outcome, isRotating);
    }

    private void applyErrorOrClearToSlot(TargetSlot slot, BarcodeSymbology.RenderOutcome outcome, boolean isRotating) {
        if (slot == null) return;
        slot.spinner.setVisibility(View.GONE);
        // Immediately hide any previous/expired barcode so a stale ticket code is NEVER scanned!
        slot.qrView.setMatrix(null);
        slot.qrView.setVisibility(View.GONE);
        slot.code128View.setBars(null);
        slot.code128View.setVisibility(View.GONE);
        if (slot.metaHintView != null) {
            slot.metaHintView.setVisibility(View.GONE);
        }

        String msg;
        if (outcome != null && outcome.state == BarcodeSymbology.RenderOutcome.State.ENCODING_ERROR) {
            msg = activity.getString(outcome.errorDetail != null && outcome.errorDetail.contains("too long")
                    ? R.string.code_length : R.string.code_encoding);
        } else if (isRotating) {
            msg = activity.getString(R.string.label_barcode_expired_error);
        } else if (outcome != null && outcome.symbology != null) {
            msg = activity.getString(R.string.label_barcode_cannot_render, outcome.symbology.displayName);
        } else {
            msg = activity.getString(R.string.label_barcode_cannot_render, "Barcode");
        }
        // Preserve the alternate label and reveal the actual static payload on request.
        if (!isRotating && outcome != null && !TextUtils.isEmpty(outcome.renderedValue)
                && !outcome.renderedValue.equals(outcome.selectDisplayLabel())) {
            slot.showValue.setOnClickListener(v -> showFullLabelDialog(outcome.renderedValue));
            slot.showValue.setVisibility(View.VISIBLE);
        } else {
            slot.showValue.setVisibility(View.GONE);
        }
        slot.errorView.setText(msg);
        slot.errorView.setVisibility(View.VISIBLE);

        // Show raw/alt text for static unsupported formats (e.g. Aztec/PDF417) so user can read code
        if (outcome != null && (!isRotating || outcome.altText != null)) {
            String label = isRotating ? outcome.altText : outcome.selectDisplayLabel();
            currentFullLabelText = label;
            if (label != null && !label.isEmpty()) {
                slot.codeLabel.setText(label);
                slot.codeLabel.setVisibility(View.VISIBLE);
            }
        } else {
            currentFullLabelText = null;
            slot.codeLabel.setText("");
            slot.codeLabel.setVisibility(View.GONE);
        }
    }
}
