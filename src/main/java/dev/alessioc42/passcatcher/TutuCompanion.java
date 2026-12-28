package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Companion integration controller for Tutu Wallet (is.tutu.app) and legacy Walt (is.walt.app).
 * - Pins the official Tutu & Walt APK signing certificate SHA-256 fingerprints published in
 *   tutu-wallet/passes-android so auto-forward never leaks passes to an impostor package.
 * - Launches Tutu's ImportPassActivity directly via explicit-package ACTION_VIEW (no chooser),
 *   granting temporary read-only URI permission to PassExportProvider.
 */
public final class TutuCompanion {
    public static final String TUTU_PACKAGE = "is.tutu.app";
    public static final String TUTU_CERT_SHA256 =
            "fcfcb7b1cdc05133175381310ddb408647afbb0adfe1281efd4bcb589cd35ad8";

    public static final String WALT_PACKAGE = "is.walt.app";
    public static final String WALT_CERT_SHA256 =
            "6c8d5053eb9d0a4a8472ca7d92f2529efba94c24e4901d99d16bb85a79346499";

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public enum TargetState {
        VERIFIED_TUTU,
        VERIFIED_WALT,
        UNVERIFIED_SIGNATURE,
        NOT_INSTALLED
    }

    public static final class DetectionResult {
        public final TargetState state;
        public final String packageName;

        public DetectionResult(TargetState state, String packageName) {
            this.state = state;
            this.packageName = packageName;
        }

        public boolean isVerified() {
            return state == TargetState.VERIFIED_TUTU || state == TargetState.VERIFIED_WALT;
        }
    }

    private TutuCompanion() {}

    public static DetectionResult detect(Context context) {
        if (context == null) return new DetectionResult(TargetState.NOT_INSTALLED, null);
        PackageManager pm = context.getPackageManager();
        DetectionResult tutu = checkCandidate(pm, TUTU_PACKAGE, TUTU_CERT_SHA256, TargetState.VERIFIED_TUTU);
        if (tutu.state != TargetState.NOT_INSTALLED) {
            return tutu;
        }
        return checkCandidate(pm, WALT_PACKAGE, WALT_CERT_SHA256, TargetState.VERIFIED_WALT);
    }

    public static android.graphics.drawable.Drawable loadAppIcon(Context context, String packageName) {
        if (context == null || packageName == null || packageName.isEmpty()) return null;
        try {
            return context.getPackageManager().getApplicationIcon(packageName);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return null;
        }
    }

    private static DetectionResult checkCandidate(PackageManager pm, String pkg,
                                                  String expectedSha256, TargetState verifiedState) {
        PackageInfo info;
        try {
            info = getPackageInfoWithSigners(pm, pkg);
        } catch (PackageManager.NameNotFoundException ignored) {
            return new DetectionResult(TargetState.NOT_INSTALLED, null);
        }
        if (info == null) return new DetectionResult(TargetState.NOT_INSTALLED, null);

        if (!signerMatches(info, expectedSha256)) {
            return new DetectionResult(TargetState.UNVERIFIED_SIGNATURE, pkg);
        }
        if (!canHandlePkpassView(pm, pkg)) {
            return new DetectionResult(TargetState.NOT_INSTALLED, null);
        }
        return new DetectionResult(verifiedState, pkg);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageInfoWithSigners(PackageManager pm, String pkg)
            throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= 33) {
            return pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        }
        if (Build.VERSION.SDK_INT >= 28) {
            return pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
    }

    @SuppressWarnings("deprecation")
    private static boolean signerMatches(PackageInfo info, String expectedSha256) {
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo signingInfo = info.signingInfo;
            if (signingInfo != null) {
                sigs = signingInfo.hasMultipleSigners()
                        ? signingInfo.getApkContentsSigners()
                        : signingInfo.getSigningCertificateHistory();
            }
        } else {
            sigs = info.signatures;
        }
        if (sigs == null || sigs.length == 0) return false;
        String target = expectedSha256.toLowerCase(Locale.ROOT);
        for (Signature sig : sigs) {
            if (sig != null && target.equals(sha256Hex(sig.toByteArray()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean canHandlePkpassView(PackageManager pm, String pkg) {
        Intent probe = new Intent(Intent.ACTION_VIEW);
        probe.setDataAndType(Uri.parse("content://dev.alessioc42.passcatcher.export/handoff/probe/pass.pkpass"),
                TutuPassPackager.MIME_PKPASS);
        probe.setPackage(pkg);
        return probe.resolveActivity(pm) != null;
    }

    /**
     * Stages pkg into PassExportProvider and launches Tutu directly via explicit-package ACTION_VIEW.
     * Returns true if Tutu's import screen was launched, false otherwise.
     */
    public static boolean launchInVerifiedTutu(Activity activity, TutuPassPackager.PackageResult pkg) {
        if (activity == null || pkg == null) return false;
        DetectionResult det = detect(activity);
        if (!det.isVerified() || det.packageName == null) return false;

        Uri uri = PassExportProvider.stagePackage(activity, pkg);
        Intent intent = buildDirectViewIntent(activity, uri, pkg.mimeType, pkg.filename, det.packageName);
        try {
            activity.grantUriPermission(det.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(intent);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * Launches Android's share sheet with the packaged .pkpass / .pkpasses for any compatible wallet app.
     */
    public static boolean launchSystemShare(Activity activity, TutuPassPackager.PackageResult pkg, String chooserTitle) {
        if (activity == null || pkg == null) return false;
        Uri uri = PassExportProvider.stagePackage(activity, pkg);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(pkg.mimeType);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(ClipData.newRawUri(pkg.filename, uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, chooserTitle);
        try {
            activity.startActivity(chooser);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static Intent buildDirectViewIntent(Context context, Uri uri, String mimeType,
                                        String filename, String targetPackage) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mimeType);
        intent.setClipData(ClipData.newRawUri(filename, uri));
        intent.setPackage(targetPackage);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return intent;
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            char[] out = new char[d.length * 2];
            for (int i = 0; i < d.length; i++) {
                int v = d[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException ex) {
            return "";
        }
    }
}
