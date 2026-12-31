package dev.alessioc42.passcatcher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.net.Uri;

/**
 * Which wallet links open in PassCatcher, and whether Google Play services or Google Wallet takes
 * pay.google.com links first. Only the user can change this, in the system settings.
 */
final class LinkStatus {
    static final String GMS_PACKAGE = "com.google.android.gms";
    static final String WALLET_PACKAGE = "com.google.android.apps.walletnfcrel";

    final int enabledLinks;
    /** 0 if the system does not report our domains. */
    final int totalLinks;
    /** The Google app that opens pay.google.com links, or null. */
    final String playInterceptorPkg;
    /** The Google app whose settings matter here, or null without Google apps. */
    final String googlePkg;

    private LinkStatus(int enabledLinks, int totalLinks, String playInterceptorPkg, String googlePkg) {
        this.enabledLinks = enabledLinks;
        this.totalLinks = totalLinks;
        this.playInterceptorPkg = playInterceptorPkg;
        this.googlePkg = googlePkg;
    }

    boolean needsAttention() {
        return (totalLinks > 0 && enabledLinks < totalLinks) || playInterceptorPkg != null;
    }

    static LinkStatus inspect(Context ctx) {
        int enabled = 0;
        int total = 0;
        try {
            DomainVerificationManager dvm = ctx.getSystemService(DomainVerificationManager.class);
            DomainVerificationUserState state = dvm == null ? null
                    : dvm.getDomainVerificationUserState(ctx.getPackageName());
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
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            // Fall through with 0/0.
        }
        String interceptor = detectPlayInterceptor(ctx);
        String google = interceptor != null ? interceptor : isInstalled(ctx, GMS_PACKAGE) ? GMS_PACKAGE : null;
        return new LinkStatus(enabled, total, interceptor, google);
    }

    private static boolean isInstalled(Context ctx, String packageName) {
        try {
            ctx.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return false;
        }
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
}
