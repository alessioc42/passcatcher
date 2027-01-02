package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * One sentence below the field that says where a caught pass goes. "Change" unfolds the three
 * choices. Hidden while no Tutu or Walt app is installed, because there is nothing to choose then.
 */
final class ForwardChoice extends LinearLayout {
    static final int STAY = 0;
    static final int BOTH = 1;
    static final int WALLET_ONLY = 2;

    private final Activity activity;
    private final PassCatcherApp app;
    private final Runnable onToggle;
    private final LinearLayout sentence;
    private final LinearLayout icons;
    private final TextView text;
    private final LinearLayout options;
    private boolean available;
    private boolean suppressed;
    private boolean open;

    ForwardChoice(Activity activity, PassCatcherApp app, Runnable onToggle) {
        super(activity);
        this.activity = activity;
        this.app = app;
        this.onToggle = onToggle;
        setOrientation(VERTICAL);

        sentence = new LinearLayout(activity);
        sentence.setGravity(Gravity.CENTER_VERTICAL);
        sentence.setMinimumHeight(dp(48));
        sentence.setPaddingRelative(dp(8), dp(4), dp(8), dp(4));
        sentence.setForeground(UiKit.rowFeedback(activity, dp(14), color(R.color.pc_accent),
                PassModel.isDarkColor(color(R.color.pc_bg))));
        UiKit.asButton(sentence);
        UiKit.setExpanded(sentence, false);
        icons = new LinearLayout(activity);
        sentence.addView(icons);
        text = UiKit.text(activity, "", 15f, color(R.color.pc_text_muted), false);
        LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(10));
        lp.setMarginEnd(dp(10));
        sentence.addView(text, lp);
        sentence.addView(UiKit.medium(activity, activity.getString(R.string.forward_change), 15f, color(R.color.pc_accent)));
        sentence.setOnClickListener(v -> setOpen(true));
        LayoutParams rowLp = UiKit.lpMatchWrap(0);
        rowLp.topMargin = dp(6);
        addView(sentence, rowLp);

        options = new LinearLayout(activity);
        options.setOrientation(VERTICAL);
        options.setBackground(UiKit.roundRect(color(R.color.pc_surface), dp(22), 0, 0));
        options.setClipToOutline(true);
        options.setVisibility(GONE);
        LayoutParams optionsLp = UiKit.lpMatchWrap(0);
        optionsLp.topMargin = dp(8);
        addView(options, optionsLp);
        refresh();
    }

    boolean isOpen() { return open; }

    /** The field needs the room, or shows something the choice no longer changes. */
    void setSuppressed(boolean next) {
        suppressed = next;
        if (next) setOpen(false);
        updateVisibility();
    }

    void setOpen(boolean next) {
        if (open == next) return;
        open = next;
        if (next) fillOptions();
        UiKit.setExpanded(sentence, next);
        updateVisibility();
        UiKit.expand(options, next);
        onToggle.run();
    }

    private void updateVisibility() {
        setVisibility(available && !suppressed ? VISIBLE : GONE);
        sentence.setVisibility(open ? GONE : VISIBLE);
    }

    int mode() {
        return !app.isTutuAutoForwardEnabled() ? STAY : app.isTutuPassThroughEnabled() ? WALLET_ONLY : BOTH;
    }

    void refresh() {
        TutuCompanion.DetectionResult target = TutuCompanion.detect(activity);
        available = target.isVerified() || target.state == TutuCompanion.TargetState.UNVERIFIED_SIGNATURE;
        int mode = target.isVerified() ? mode() : STAY;
        text.setText(describe(activity, mode, target));
        icons.removeAllViews();
        if (mode != WALLET_ONLY) addIcon(activity.getPackageName());
        if (mode != STAY) addIcon(target.packageName);
        if (open) fillOptions();
        updateVisibility();
    }

    static String describe(Activity activity, int mode, TutuCompanion.DetectionResult target) {
        return activity.getString(mode == STAY ? R.string.forward_stay
                : mode == BOTH ? R.string.forward_both : R.string.forward_wallet_only, walletName(target));
    }

    private static String walletName(TutuCompanion.DetectionResult target) {
        return target.state == TutuCompanion.TargetState.VERIFIED_WALT ? "Walt" : "Tutu";
    }

    private void addIcon(String packageName) {
        Drawable icon = TutuCompanion.loadAppIcon(activity, packageName);
        if (icon == null) return;
        View view = UiKit.appIcon(activity, icon, 8);
        LayoutParams lp = new LayoutParams(dp(27), dp(27));
        if (icons.getChildCount() > 0) lp.setMarginStart(dp(4));
        icons.addView(view, lp);
    }

    private void fillOptions() {
        TutuCompanion.DetectionResult target = TutuCompanion.detect(activity);
        String wallet = walletName(target);
        int[] names = {R.string.tutu_local_only, R.string.tutu_both, R.string.tutu_wallet_only};
        int[] details = {R.string.tutu_mode_off_desc, R.string.tutu_mode_auto_forward_desc,
                R.string.tutu_mode_no_local_copy_desc};
        int current = target.isVerified() ? mode() : STAY;
        options.removeAllViews();
        for (int i = 0; i < names.length; i++) {
            final int choice = i;
            if (i > 0) addLine();
            options.addView(option(activity.getString(names[i], wallet), activity.getString(details[i], wallet),
                    i == current, target.isVerified() || i == STAY, () -> {
                        app.setTutuAutoForwardEnabled(choice != STAY);
                        app.setTutuPassThroughEnabled(choice == WALLET_ONLY);
                        refresh();
                        setOpen(false);
                        sentence.requestFocus();
                    }));
        }
        addLine();
        TextView status = UiKit.text(activity, activity.getString(!target.isVerified() ? R.string.tutu_status_unverified
                : target.state == TutuCompanion.TargetState.VERIFIED_WALT ? R.string.tutu_status_verified_walt
                : R.string.tutu_status_verified, target.packageName), 13f, color(R.color.pc_text_muted), false);
        status.setPaddingRelative(dp(16), dp(12), dp(16), dp(14));
        options.addView(status);
    }

    private View option(String name, String detail, boolean checked, boolean enabled, Runnable action) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPaddingRelative(dp(16), dp(8), dp(16), dp(8));
        row.setForeground(UiKit.rowFeedback(activity, dp(14), color(R.color.pc_accent),
                PassModel.isDarkColor(color(R.color.pc_surface))));
        row.setAlpha(enabled ? 1f : 0.5f);
        View dot = new View(activity);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(dp(checked ? 6 : 2), color(checked ? R.color.pc_accent : R.color.pc_text_muted));
        dot.setBackground(ring);
        row.addView(dot, dp(20), dp(20));
        LinearLayout lines = new LinearLayout(activity);
        lines.setOrientation(VERTICAL);
        lines.addView(UiKit.medium(activity, name, 16f, color(R.color.pc_text)));
        lines.addView(UiKit.text(activity, detail, 14f, color(R.color.pc_text_muted), false));
        LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(14));
        row.addView(lines, lp);
        row.setOnClickListener(v -> action.run());
        row.setEnabled(enabled);
        row.setFocusable(true);
        row.setAccessibilityDelegate(new AccessibilityDelegate() {
            @SuppressWarnings("deprecation") // The replacement needs Android 16.
            @Override public void onInitializeAccessibilityNodeInfo(
                    View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.RadioButton.class.getName());
                info.setCheckable(true);
                info.setChecked(checked);
            }
        });
        return row;
    }

    private void addLine() {
        View line = new View(activity);
        line.setBackgroundColor(color(R.color.pc_border));
        options.addView(line, ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
    }

    private int color(int res) { return UiKit.color(activity, res); }

    private int dp(int value) { return UiKit.dp(activity, value); }
}
