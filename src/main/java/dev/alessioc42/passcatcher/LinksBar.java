package dev.alessioc42.passcatcher;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;

/**
 * Floats over the passes and says whether wallet links open here. It unfolds upwards into one row
 * for each settings page. Android lets only the user change these settings, so every button opens one.
 */
final class LinksBar extends LinearLayout {
    private final Consumer<String> openSettings;
    private final Runnable onToggle;
    private final ScrollView details;
    private final LinearLayout rows;
    final LinearLayout base;
    private final ImageView icon;
    private final TextView title;
    private final TextView subtitle;
    private final ImageView chevron;
    private boolean open;

    /** @param openSettings gets the package whose "Open by default" page to show */
    LinksBar(Context ctx, Consumer<String> openSettings, Runnable onToggle) {
        super(ctx);
        this.openSettings = openSettings;
        this.onToggle = onToggle;
        int text = UiKit.color(ctx, R.color.pc_text);
        int muted = UiKit.color(ctx, R.color.pc_text_muted);
        int radius = UiKit.dp(ctx, 24);
        setOrientation(VERTICAL);
        setBackground(UiKit.roundRect(UiKit.color(ctx, R.color.pc_surface), radius,
                UiKit.color(ctx, R.color.pc_border), UiKit.dp(ctx, 1)));
        setElevation(UiKit.dp(ctx, 8));
        setClipToOutline(true);
        setClickable(true); // Taps between the buttons must not reach the passes below.

        rows = new LinearLayout(ctx);
        rows.setOrientation(VERTICAL);
        details = new ScrollView(ctx);
        details.addView(rows);
        details.setVisibility(GONE);
        // The weight only shrinks it when the window is too low for everything.
        addView(details, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 1f));

        base = new LinearLayout(ctx);
        base.setGravity(Gravity.CENTER_VERTICAL);
        base.setMinimumHeight(UiKit.dp(ctx, 62));
        base.setPaddingRelative(UiKit.dp(ctx, 13), UiKit.dp(ctx, 8), UiKit.dp(ctx, 16), UiKit.dp(ctx, 8));
        base.setForeground(UiKit.rowFeedback(ctx, radius, UiKit.color(ctx, R.color.pc_accent),
                PassModel.isDarkColor(UiKit.color(ctx, R.color.pc_surface))));
        UiKit.asButton(base);
        icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        int round = UiKit.dp(ctx, 36);
        int inset = UiKit.dp(ctx, 8);
        icon.setPadding(inset, inset, inset, inset);
        base.addView(icon, round, round);
        LinearLayout lines = new LinearLayout(ctx);
        lines.setOrientation(VERTICAL);
        title = UiKit.medium(ctx, "", 15f, text);
        subtitle = UiKit.text(ctx, "", 13f, muted, false);
        lines.addView(title);
        lines.addView(subtitle);
        base.addView(lines, textLp());
        chevron = UiKit.icon(ctx, R.drawable.ic_chevron, muted, 22);
        chevron.setRotation(180f);
        base.addView(chevron);
        base.setOnClickListener(v -> setOpen(!open));
        addView(base, UiKit.lpMatchWrap(0));
        UiKit.setExpanded(base, false);
    }

    boolean isOpen() { return open; }

    void setOpen(boolean next) {
        if (open == next) return;
        open = next;
        UiKit.expand(details, next);
        subtitle.setVisibility(next ? GONE : VISIBLE);
        chevron.animate().rotation(next ? 0f : 180f).setDuration(240).setInterpolator(UiKit.EASE);
        UiKit.setExpanded(base, next);
        onToggle.run();
    }

    void show(LinkStatus s) {
        Context ctx = getContext();
        boolean known = s.totalLinks > 0;
        boolean off = known && s.enabledLinks == 0;
        boolean google = s.playInterceptorPkg != null;
        boolean bad = off || google;
        String googleName = s.googlePkg == null ? "" : ctx.getString(LinkStatus.WALLET_PACKAGE.equals(s.googlePkg)
                ? R.string.links_google_wallet : R.string.links_play_services);

        icon.setImageResource(bad ? R.drawable.ic_warning : R.drawable.ic_link);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(
                UiKit.color(ctx, bad ? R.color.pc_warn_text : R.color.pc_accent_text)));
        icon.setBackground(UiKit.roundRect(UiKit.color(ctx, bad ? R.color.pc_warn_bg : R.color.pc_accent_soft),
                UiKit.dp(ctx, 18), 0, 0));
        int missing = s.totalLinks - s.enabledLinks;
        if (!known) {
            title.setText(R.string.links_unknown);
            subtitle.setText(R.string.links_unknown_desc);
        } else if (off) {
            title.setText(R.string.links_none);
            subtitle.setText(R.string.links_none_desc);
        } else if (google) {
            title.setText(R.string.links_google_first);
            subtitle.setText(ctx.getString(R.string.links_google_first_desc, googleName));
        } else if (missing > 0) {
            title.setText(ctx.getString(R.string.links_some, s.enabledLinks, s.totalLinks));
            subtitle.setText(getResources().getQuantityString(R.plurals.links_some_desc, missing, missing));
        } else {
            title.setText(R.string.links_all);
            subtitle.setText(ctx.getString(R.string.links_all_desc, s.enabledLinks, s.totalLinks));
        }

        rows.removeAllViews();
        addRow(R.drawable.ic_link, ctx.getString(R.string.links_supported),
                off ? ctx.getString(R.string.links_turned_off)
                        : known ? ctx.getString(R.string.links_count, s.enabledLinks, s.totalLinks)
                        : ctx.getString(R.string.links_unknown_desc),
                off, R.string.links_turn_on, ctx.getPackageName());
        if (s.googlePkg != null) {
            addRow(google ? R.drawable.ic_warning : R.drawable.ic_check, googleName,
                    ctx.getString(google ? R.string.links_google_takes : R.string.links_google_ok),
                    google, R.string.links_fix, s.googlePkg);
        }
    }

    private void addRow(int iconRes, String name, String state, boolean urgent, int urgentLabel, String pkg) {
        Context ctx = getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(ctx, 66));
        row.setPaddingRelative(UiKit.dp(ctx, 20), UiKit.dp(ctx, 8), UiKit.dp(ctx, 12), UiKit.dp(ctx, 8));
        row.addView(UiKit.icon(ctx, iconRes, UiKit.color(ctx, R.color.pc_text), 22));
        LinearLayout lines = new LinearLayout(ctx);
        lines.setOrientation(VERTICAL);
        lines.addView(UiKit.medium(ctx, name, 15f, UiKit.color(ctx, R.color.pc_text)));
        lines.addView(UiKit.text(ctx, state, 13f, UiKit.color(ctx, R.color.pc_text_muted), false));
        row.addView(lines, textLp());
        String label = ctx.getString(urgent ? urgentLabel : R.string.links_settings);
        Button button = UiKit.button(ctx, label,
                UiKit.color(ctx, urgent ? R.color.pc_accent : R.color.pc_accent_soft),
                UiKit.color(ctx, urgent ? R.color.pc_on_accent : R.color.pc_accent_text));
        button.setContentDescription(label + ", " + name);
        button.setOnClickListener(v -> openSettings.accept(pkg));
        row.addView(button);
        rows.addView(row);
        View line = new FrameLayout(ctx);
        line.setBackgroundColor(UiKit.color(ctx, R.color.pc_border));
        rows.addView(line, LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 1));
    }

    private LayoutParams textLp() {
        LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(UiKit.dp(getContext(), 12));
        lp.setMarginEnd(UiKit.dp(getContext(), 12));
        return lp;
    }
}
