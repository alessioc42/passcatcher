package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * First-launch setup bottom sheet:
 * - Shows supported link status (N/M enabled) with a shortcut to Open by default settings.
 * - Conditionally shows a Google Play services / Wallet section ONLY when pay.google.com
 *   currently resolves to com.google.android.gms or com.google.android.apps.walletnfcrel.
 */
final class SetupSheet {
    private static final String GMS_PACKAGE = "com.google.android.gms";
    private static final String WALLET_PACKAGE = "com.google.android.apps.walletnfcrel";

    static final class Status {
        final int enabledLinks;
        final int totalLinks;
        final String playInterceptorPkg;

        Status(int enabledLinks, int totalLinks, String playInterceptorPkg) {
            this.enabledLinks = enabledLinks;
            this.totalLinks = totalLinks;
            this.playInterceptorPkg = playInterceptorPkg;
        }

        boolean needsLinks() {
            return totalLinks > 0 && enabledLinks < totalLinks;
        }

        boolean needsAttention() {
            return needsLinks() || playInterceptorPkg != null;
        }
    }

    private final Activity activity;
    private Dialog dialog;
    private LinearLayout content;

    SetupSheet(Activity activity) {
        this.activity = activity;
    }

    static Status inspect(Context ctx) {
        int enabled = 0;
        int total = 0;
        try {
            DomainVerificationManager dvm = ctx.getSystemService(DomainVerificationManager.class);
            if (dvm != null) {
                DomainVerificationUserState state = dvm.getDomainVerificationUserState(ctx.getPackageName());
                if (state != null) {
                    total = state.getHostToStateMap().size();
                    if (state.isLinkHandlingAllowed()) {
                        for (int v : state.getHostToStateMap().values()) {
                            if (v == DomainVerificationUserState.DOMAIN_STATE_SELECTED
                                    || v == DomainVerificationUserState.DOMAIN_STATE_VERIFIED) {
                                enabled++;
                            }
                        }
                    }
                }
            }
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            // Fall through with 0/0.
        }
        return new Status(enabled, total, detectPlayInterceptor(ctx));
    }

    private static String detectPlayInterceptor(Context ctx) {
        Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("https://pay.google.com/gp/v/save/probe"));
        probe.addCategory(Intent.CATEGORY_BROWSABLE);
        PackageManager pm = ctx.getPackageManager();
        ResolveInfo ri = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
        if (ri != null && ri.activityInfo != null) {
            String pkg = ri.activityInfo.packageName;
            if (GMS_PACKAGE.equals(pkg) || WALLET_PACKAGE.equals(pkg)) {
                return pkg;
            }
            if (ctx.getPackageName().equals(pkg)) {
                return null;
            }
        }
        // On Android 12+, resolveActivity can return ResolverActivity when another candidate
        // (such as PassCatcher or a browser) also matches. Check the candidate list directly.
        for (ResolveInfo candidate : pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (candidate == null || candidate.activityInfo == null) continue;
            String pkg = candidate.activityInfo.packageName;
            if (GMS_PACKAGE.equals(pkg) || WALLET_PACKAGE.equals(pkg)) {
                return pkg;
            }
        }
        return null;
    }

    boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    void show(Status status, boolean privacyEnabled, Runnable onOpenLinks, Runnable onDismiss) {
        if (dialog == null || !dialog.isShowing()) {
            dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            FrameLayout root = new FrameLayout(activity);
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            int padH = UiKit.dp(activity, 20);
            card.setPaddingRelative(padH, UiKit.dp(activity, 10), padH, UiKit.dp(activity, 24));

            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setColor(UiKit.color(activity, R.color.pc_surface));
            float r = UiKit.dp(activity, 24);
            bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            card.setBackground(bg);

            View handle = new View(activity);
            handle.setBackground(UiKit.roundRect(UiKit.color(activity, R.color.pc_border), UiKit.dp(activity, 99), 0, 0));
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(UiKit.dp(activity, 36), UiKit.dp(activity, 4));
            hLp.gravity = Gravity.CENTER_HORIZONTAL;
            hLp.bottomMargin = UiKit.dp(activity, 16);
            card.addView(handle, hLp);

            content = new LinearLayout(activity);
            content.setOrientation(LinearLayout.VERTICAL);
            card.addView(content, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            root.addView(card, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
            dialog.setContentView(root);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(true);
            dialog.setOnDismissListener(d -> {
                if (onDismiss != null) onDismiss.run();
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
            card.animate().translationY(0f).alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        } else if (dialog.getWindow() != null) {
            UiKit.applyScreenPrivacy(dialog.getWindow(), privacyEnabled);
        }

        content.removeAllViews();
        int text = UiKit.color(activity, R.color.pc_text);
        int muted = UiKit.color(activity, R.color.pc_text_muted);
        int accent = UiKit.color(activity, R.color.pc_accent);
        int accentSoft = UiKit.color(activity, R.color.pc_accent_soft);
        int accentText = UiKit.color(activity, R.color.pc_accent_text);
        int warnBg = UiKit.color(activity, R.color.pc_warn_bg);
        int warnText = UiKit.color(activity, R.color.pc_warn_text);
        int surfaceAlt = UiKit.color(activity, R.color.pc_surface_alt);
        int border = UiKit.color(activity, R.color.pc_border);

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 12)));

        Drawable appIcon = TutuCompanion.loadAppIcon(activity, activity.getPackageName());
        if (appIcon != null) {
            ImageView iv = new ImageView(activity);
            iv.setImageDrawable(appIcon);
            int iconSize = UiKit.dp(activity, 36);
            LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(iconSize, iconSize);
            iLp.setMarginEnd(UiKit.dp(activity, 12));
            header.addView(iv, iLp);
        }

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(UiKit.text(activity, activity.getString(R.string.setup_title), 18f, text, true));
        titleCol.addView(UiKit.text(activity, activity.getString(R.string.setup_subtitle), 12f, muted, false));
        header.addView(titleCol);
        content.addView(header);

        if (status.totalLinks > 0) {
            LinearLayout linkCard = UiKit.card(activity, status.needsLinks() ? accentSoft : surfaceAlt, border);
            linkCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 10)));
            linkCard.addView(UiKit.text(activity,
                    activity.getString(R.string.setup_links_title, status.enabledLinks, status.totalLinks),
                    13f, status.needsLinks() ? accentText : text, true));
            TextView desc = UiKit.text(activity, activity.getString(R.string.setup_links_desc), 12f, muted, false);
            desc.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
            linkCard.addView(desc);

            if (status.needsLinks()) {
                Button openLinks = settingsButton(R.string.setup_open_links, activity.getPackageName(), accent, Color.WHITE);
                openLinks.setOnClickListener(v -> {
                    if (onOpenLinks != null) onOpenLinks.run();
                });
                linkCard.addView(openLinks);
            }
            content.addView(linkCard);
        }

        if (status.playInterceptorPkg != null) {
            LinearLayout gmsCard = UiKit.card(activity, warnBg, warnText);
            gmsCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 12)));
            String appLabel = WALLET_PACKAGE.equals(status.playInterceptorPkg)
                    ? activity.getString(R.string.setup_google_wallet_name)
                    : activity.getString(R.string.setup_play_services_name);
            gmsCard.addView(UiKit.text(activity, activity.getString(R.string.setup_play_title, appLabel), 13f, warnText, true));
            TextView gDesc = UiKit.text(activity, activity.getString(R.string.setup_play_desc, appLabel), 12f, warnText, false);
            gDesc.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(activity, 8)));
            gmsCard.addView(gDesc);

            Button openGms = settingsButton(R.string.setup_open_app_settings, status.playInterceptorPkg,
                    UiKit.color(activity, R.color.pc_surface), text);
            openGms.setOnClickListener(v -> openAppLinkSettings(status.playInterceptorPkg));
            gmsCard.addView(openGms);
            content.addView(gmsCard);
        }

        Button doneBtn = UiKit.button(activity,
                activity.getString(status.needsAttention() ? R.string.setup_done : android.R.string.ok),
                status.needsAttention() ? surfaceAlt : accent,
                status.needsAttention() ? text : Color.WHITE);
        doneBtn.setLayoutParams(UiKit.lpMatchWrap(0));
        doneBtn.setOnClickListener(v -> dismiss());
        content.addView(doneBtn);
    }

    private Button settingsButton(int label, String pkg, int background, int foreground) {
        Button button = UiKit.button(activity, activity.getString(label), background, foreground);
        Drawable icon = TutuCompanion.loadAppIcon(activity, pkg);
        if (icon != null) {
            int size = UiKit.dp(activity, 28);
            icon.setBounds(0, 0, size, size);
            button.setCompoundDrawablesRelative(null, null, icon, null);
            button.setCompoundDrawablePadding(UiKit.dp(activity, 12));
            button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        }
        return button;
    }

    private void openAppLinkSettings(String pkg) {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.parse("package:" + pkg));
            activity.startActivity(intent);
        } catch (RuntimeException ignored) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
            } catch (RuntimeException ignoredAgain) {}
        }
    }

    void dismiss() {
        if (dialog != null) {
            try {
                if (dialog.isShowing()) dialog.dismiss();
            } catch (IllegalArgumentException ignored) {}
            dialog = null;
            content = null;
        }
    }
}
