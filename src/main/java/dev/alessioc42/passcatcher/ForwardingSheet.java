package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * Adaptive Hybrid bottom sheet for Tutu forwarding:
 * - Zero flash when an import finishes within {@link #SHOW_DELAY_MS} (e.g. inline Google JWT).
 * - Slides up as a thumb-friendly bottom sheet when fetching takes longer, needs confirmation,
 *   hits an error, or encounters a pass ineligible for Tutu.
 */
final class ForwardingSheet {
    static final long SHOW_DELAY_MS = 250L;

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean privacyEnabled;

    private Dialog dialog;
    private LinearLayout sheetContent;
    private Runnable pendingShow;
    private Runnable pendingLaunch;
    private Runnable onCancelAction;

    ForwardingSheet(Activity activity, boolean privacyEnabled) {
        this.activity = activity;
        this.privacyEnabled = privacyEnabled;
    }

    void setPrivacyEnabled(boolean enabled) {
        this.privacyEnabled = enabled;
        if (dialog != null) {
            UiKit.applyScreenPrivacy(dialog, enabled);
        }
    }

    boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    void cancelScheduled() {
        if (pendingShow != null) {
            handler.removeCallbacks(pendingShow);
            pendingShow = null;
        }
    }

    void scheduleProcessing(int queuedCount) {
        if (isShowing()) {
            showProcessing(queuedCount);
            return;
        }
        if (pendingShow != null) return;
        pendingShow = () -> {
            pendingShow = null;
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                showProcessing(queuedCount);
            }
        };
        handler.postDelayed(pendingShow, SHOW_DELAY_MS);
    }

    void showProcessing(int queuedCount) {
        cancelScheduled();
        onCancelAction = null;
        LinearLayout content = prepareSheet();
        int text = UiKit.color(activity, R.color.pc_text);
        int muted = UiKit.color(activity, R.color.pc_text_muted);
        int surfaceAlt = UiKit.color(activity, R.color.pc_surface_alt);

        LinearLayout iconRow = new LinearLayout(activity);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER);
        iconRow.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 14)));
        iconRow.addView(realAppBadge(activity.getPackageName(), "PC", UiKit.color(activity, R.color.pc_accent)));

        ProgressBar pb = new ProgressBar(activity);
        int pbSize = UiKit.dp(activity, 22);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(pbSize, pbSize);
        pbLp.setMarginStart(UiKit.dp(activity, 14));
        pbLp.setMarginEnd(UiKit.dp(activity, 14));
        iconRow.addView(pb, pbLp);

        TutuCompanion.DetectionResult det = TutuCompanion.detect(activity);
        iconRow.addView(realAppBadge(det.isVerified() ? det.packageName : TutuCompanion.TUTU_PACKAGE, "T", 0xFF111827));
        content.addView(iconRow);

        TextView title = UiKit.text(activity, activity.getString(R.string.fwd_still_fetching), 17f, text, true);
        title.setGravity(Gravity.CENTER);
        title.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 4)));
        content.addView(title);

        String sub = queuedCount > 0
                ? activity.getString(R.string.fwd_preparing_queued, queuedCount)
                : activity.getString(R.string.fwd_preparing);
        TextView subtitle = UiKit.text(activity, sub, 13f, muted, false);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 18)));
        content.addView(subtitle);

        Button hide = UiKit.button(activity, activity.getString(R.string.hide_processing), surfaceAlt, text);
        hide.setLayoutParams(UiKit.lpMatchWrap(0));
        hide.setOnClickListener(v -> dismiss());
        content.addView(hide);
    }

    void showConfirm(String titleStr, String url, Runnable onConfirm, Runnable onCancel) {
        cancelScheduled();
        onCancelAction = onCancel;
        LinearLayout content = prepareSheet();
        int text = UiKit.color(activity, R.color.pc_text);
        int muted = UiKit.color(activity, R.color.pc_text_muted);
        int accent = UiKit.color(activity, R.color.pc_accent);
        int surfaceAlt = UiKit.color(activity, R.color.pc_surface_alt);
        int border = UiKit.color(activity, R.color.pc_border);

        TextView title = UiKit.text(activity, titleStr, 17f, text, true);
        title.setGravity(Gravity.CENTER);
        title.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 6)));
        content.addView(title);

        if (url != null && !url.isEmpty()) {
            TextView urlView = UiKit.text(activity, url, 12f, muted, false);
            urlView.setTypeface(Typeface.MONOSPACE);
            urlView.setBackground(UiKit.roundRect(UiKit.color(activity, R.color.pc_bg), UiKit.dp(activity, 10), border, UiKit.dp(activity, 1)));
            int p = UiKit.dp(activity, 12);
            urlView.setPaddingRelative(p, UiKit.dp(activity, 10), p, UiKit.dp(activity, 10));
            urlView.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 16)));
            content.addView(urlView);
        }

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button cancelBtn = UiKit.button(activity, activity.getString(android.R.string.cancel), surfaceAlt, text);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cancelLp.setMarginEnd(UiKit.dp(activity, 8));
        cancelBtn.setOnClickListener(v -> {
            Runnable action = onCancelAction;
            dismiss();
            if (action != null) action.run();
        });
        row.addView(cancelBtn, cancelLp);

        Button fetchBtn = UiKit.button(activity, activity.getString(R.string.fwd_fetch_and_forward), accent, Color.WHITE);
        LinearLayout.LayoutParams fetchLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fetchBtn.setOnClickListener(v -> {
            onCancelAction = null;
            if (onConfirm != null) onConfirm.run();
        });
        row.addView(fetchBtn, fetchLp);
        content.addView(row);
    }

    void requireExplicitChoice() {
        if (dialog != null) dialog.setCancelable(false);
    }

    void showIssue(boolean blocked, String message, String primaryLabel, Runnable onPrimary, String secondaryLabel, Runnable onSecondary) {
        cancelScheduled();
        onCancelAction = onSecondary;
        LinearLayout content = prepareSheet();
        int text = UiKit.color(activity, R.color.pc_text);
        int muted = UiKit.color(activity, R.color.pc_text_muted);
        int accent = UiKit.color(activity, R.color.pc_accent);
        int surfaceAlt = UiKit.color(activity, R.color.pc_surface_alt);

        int badgeBg = blocked ? UiKit.color(activity, R.color.pc_warn_bg) : UiKit.color(activity, R.color.pc_danger_bg);
        int badgeFg = blocked ? UiKit.color(activity, R.color.pc_warn_text) : UiKit.color(activity, R.color.pc_danger_text);
        TextView badge = statusCircle("!", badgeBg, badgeFg);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(badge.getLayoutParams().width, badge.getLayoutParams().height);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        badgeLp.bottomMargin = UiKit.dp(activity, 12);
        content.addView(badge, badgeLp);

        TextView title = UiKit.text(activity,
                activity.getString(blocked ? R.string.fwd_blocked_title : R.string.fwd_failed_title),
                17f, text, true);
        title.setGravity(Gravity.CENTER);
        title.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 6)));
        content.addView(title);

        TextView msg = UiKit.text(activity, message, 13f, muted, false);
        msg.setGravity(Gravity.CENTER);
        msg.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 18)));
        content.addView(msg);

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button secBtn = UiKit.button(activity, secondaryLabel, surfaceAlt, text);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (onPrimary != null && primaryLabel != null) {
            secLp.setMarginEnd(UiKit.dp(activity, 8));
        }
        secBtn.setOnClickListener(v -> {
            Runnable action = onSecondary;
            dismiss();
            if (action != null) action.run();
        });
        row.addView(secBtn, secLp);

        if (onPrimary != null && primaryLabel != null) {
            Button priBtn = UiKit.button(activity, primaryLabel, accent, Color.WHITE);
            LinearLayout.LayoutParams priLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            priBtn.setOnClickListener(v -> {
                onCancelAction = null;
                dismiss();
                onPrimary.run();
            });
            row.addView(priBtn, priLp);
        }
        content.addView(row);
    }

    void showSuccess(boolean noLocalCopy, Runnable onDone) {
        cancelScheduled();
        onCancelAction = null;
        LinearLayout content = prepareSheet();
        int text = UiKit.color(activity, R.color.pc_text);
        int muted = UiKit.color(activity, R.color.pc_text_muted);

        LinearLayout iconRow = new LinearLayout(activity);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER);
        iconRow.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 12)));
        iconRow.addView(statusCircle("✓", 0xFFDCFCE7, 0xFF166534));
        View spacer = new View(activity);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(activity, 12), 1));
        iconRow.addView(spacer);
        TutuCompanion.DetectionResult det = TutuCompanion.detect(activity);
        iconRow.addView(realAppBadge(det.isVerified() ? det.packageName : TutuCompanion.TUTU_PACKAGE, "T", 0xFF111827));
        content.addView(iconRow);

        TextView title = UiKit.text(activity, activity.getString(R.string.fwd_success_title), 17f, text, true);
        title.setGravity(Gravity.CENTER);
        title.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 4)));
        content.addView(title);

        TextView sub = UiKit.text(activity,
                activity.getString(noLocalCopy ? R.string.fwd_success_nocopy : R.string.fwd_success_kept),
                13f, muted, false);
        sub.setGravity(Gravity.CENTER);
        sub.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
        content.addView(sub);

        dialog.setCancelable(false);
        if (onDone != null) {
            pendingLaunch = () -> {
                pendingLaunch = null;
                if (!activity.isFinishing() && !activity.isDestroyed()) {
                    dismiss();
                    onDone.run();
                }
            };
            handler.postDelayed(pendingLaunch, 420L);
        }
    }

    private void cancelLaunch() {
        if (pendingLaunch != null) handler.removeCallbacks(pendingLaunch);
        pendingLaunch = null;
    }

    void dismiss() {
        cancelLaunch();
        cancelScheduled();
        onCancelAction = null;
        if (dialog != null) {
            try {
                if (dialog.isShowing()) dialog.dismiss();
            } catch (IllegalArgumentException ignored) {}
            dialog = null;
            sheetContent = null;
        }
    }

    private LinearLayout prepareSheet() {
        cancelLaunch();
        if (dialog == null || !dialog.isShowing()) {
            dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            FrameLayout root = new FrameLayout(activity);
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            int padH = UiKit.dp(activity, 20);
            int padBottom = UiKit.dp(activity, 24);
            card.setPaddingRelative(padH, UiKit.dp(activity, 10), padH, padBottom);

            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setColor(UiKit.color(activity, R.color.pc_surface));
            float r = UiKit.dp(activity, 24);
            bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            card.setBackground(bg);

            View handle = new View(activity);
            handle.setBackground(UiKit.roundRect(UiKit.color(activity, R.color.pc_border), UiKit.dp(activity, 99), 0, 0));
            LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(UiKit.dp(activity, 36), UiKit.dp(activity, 4));
            handleLp.bottomMargin = UiKit.dp(activity, 18);
            card.addView(handle, handleLp);

            sheetContent = new LinearLayout(activity);
            sheetContent.setOrientation(LinearLayout.VERTICAL);
            sheetContent.setGravity(Gravity.CENTER_HORIZONTAL);
            card.addView(sheetContent, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
            scroll.addView(card);
            root.addView(scroll, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
            dialog.setContentView(root);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(false);
            dialog.setOnCancelListener(d -> {
                if (d == dialog && onCancelAction != null) {
                    Runnable action = onCancelAction;
                    onCancelAction = null;
                    action.run();
                }
            });

            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
                w.setGravity(Gravity.BOTTOM);
                w.setDimAmount(0.52f);
                UiKit.applyScreenPrivacy(w, privacyEnabled);
            }
            dialog.show();
            card.setTranslationY(UiKit.dp(activity, 48));
            card.setAlpha(0f);
            card.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(190L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }
        dialog.setCancelable(true);
        sheetContent.removeAllViews();
        return sheetContent;
    }

    private View realAppBadge(String packageName, String fallbackLabel, int fallbackBg) {
        android.graphics.drawable.Drawable icon = TutuCompanion.loadAppIcon(activity, packageName);
        if (icon != null) {
            android.widget.ImageView iv = new android.widget.ImageView(activity);
            iv.setImageDrawable(icon);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            int size = UiKit.dp(activity, 42);
            iv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            return iv;
        }
        return appBadge(fallbackLabel, fallbackBg, Color.WHITE);
    }

    private TextView appBadge(String label, int bgColor, int fgColor) {
        TextView tv = UiKit.text(activity, label, 13f, fgColor, true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(UiKit.roundRect(bgColor, UiKit.dp(activity, 12), 0, 0));
        int size = UiKit.dp(activity, 42);
        tv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return tv;
    }

    private TextView statusCircle(String glyph, int bgColor, int fgColor) {
        TextView tv = new TextView(activity);
        tv.setText(glyph);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(fgColor);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(bgColor);
        tv.setBackground(d);
        int size = UiKit.dp(activity, 42);
        tv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return tv;
    }
}
