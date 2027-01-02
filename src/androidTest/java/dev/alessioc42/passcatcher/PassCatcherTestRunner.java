package dev.alessioc42.passcatcher.test;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.WindowManager;

import dev.alessioc42.passcatcher.AndroidKeystoreCipher;
import dev.alessioc42.passcatcher.Code128Encoder;
import dev.alessioc42.passcatcher.Code128View;
import dev.alessioc42.passcatcher.JwtPassParser;
import dev.alessioc42.passcatcher.MainActivity;
import dev.alessioc42.passcatcher.PassCatcherApp;
import dev.alessioc42.passcatcher.PassImportService;
import dev.alessioc42.passcatcher.PassDetailActivity;
import dev.alessioc42.passcatcher.PassModel;
import dev.alessioc42.passcatcher.PassStore;
import dev.alessioc42.passcatcher.QrCodeEncoder;
import dev.alessioc42.passcatcher.QrCodeView;
import dev.alessioc42.passcatcher.StoreCipher;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Isolated Android Instrumentation runner targeting ONLY dev.alessioc42.passcatcher.dev.
 * - Uses a dedicated test Keystore alias (passcatcher_inst_test_v1) and unique nonces.
 * - Restores preferences and removes created test records unconditionally in finally.
 * - Exercises production QrCodeView and Code128View measure/layout/draw into Bitmaps
 *   (verifying quiet zones, dark modules, and narrow-screen StaticLayout + TalkBack switch).
 */
public final class PassCatcherTestRunner extends Instrumentation {
    private boolean checkPublicHttps;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        checkPublicHttps = arguments != null && "true".equals(arguments.getString("checkPublicHttps"));
        start();
    }

    @Override
    public void onStart() {
        Bundle results = new Bundle();
        int passed = 0;
        final int total = 10;

        Context targetCtx = getTargetContext();
        PassCatcherApp app = (PassCatcherApp) targetCtx.getApplicationContext();
        boolean origAuto = app.isTutuAutoForwardEnabled();
        boolean origThrough = app.isTutuPassThroughEnabled();
        boolean origPrivacy = app.isScreenPrivacyEnabled();
        String createdPassId = null;
        File isolatedTestRoot = new File(targetCtx.getCacheDir(), "inst-store-" + UUID.randomUUID());

        try {
            // Guard against ever running against the release package!
            if (!"dev.alessioc42.passcatcher.dev".equals(targetCtx.getPackageName())) {
                throw new AssertionError("Instrumentation must target dev.alessioc42.passcatcher.dev, got "
                        + targetCtx.getPackageName());
            }

            app.setTutuAutoForwardEnabled(false);
            app.setTutuPassThroughEnabled(false);
            if (checkPublicHttps) {
                dev.alessioc42.passcatcher.PassFetcher.FetchResult probe = dev.alessioc42.passcatcher.PassFetcher.fetchPass("https://example.com/");
                if (probe.body == null || !new String(probe.body, StandardCharsets.UTF_8).contains("Example Domain")) {
                    throw new AssertionError("Unexpected HTTPS response");
                }
                results.putString("https", "issuer hostname and TLS verified");
            }

            // 1. Dedicated test-alias AndroidKeyStore AES-256-GCM round-trip + tamper rejection
            AndroidKeystoreCipher cipher = new AndroidKeystoreCipher("passcatcher_inst_test_v1");
            try {
                cipher.decrypt(new byte[]{1, 2, 3});
                throw new AssertionError("Plaintext accepted");
            } catch (StoreCipher.DecryptionException expected) { /* Strict reads. */ }
            byte[] secret = "totp-seed-and-auth-token".getBytes(StandardCharsets.UTF_8);
            byte[] enc = cipher.encrypt(secret);
            if (enc.length <= secret.length) throw new AssertionError("Ciphertext too short");
            byte[] dec = cipher.decrypt(enc);
            if (!new String(dec, StandardCharsets.UTF_8).equals("totp-seed-and-auth-token")) {
                throw new AssertionError("Keystore decrypt mismatch");
            }
            byte[] large = new byte[300_000];
            new java.util.Random(1).nextBytes(large);
            byte[] sealed = cipher.encrypt(large);
            if (!Arrays.equals(large, cipher.decrypt(sealed))) throw new AssertionError("Large decrypt mismatch");
            // More often than the hardware has room for: each one must really end.
            for (int i = 0; i < 40; i++) {
                int[] asked = {0};
                try {
                    cipher.decrypt(sealed, () -> ++asked[0] < 3);
                    throw new AssertionError("Decryption was not stopped");
                } catch (java.io.InterruptedIOException expected) {
                    if (asked[0] != 3) throw new AssertionError("Stopped late");
                }
            }
            if (!Arrays.equals(large, cipher.decrypt(sealed))) throw new AssertionError("Decrypt after stopping");
            byte[] tampered = Arrays.copyOf(enc, enc.length);
            tampered[tampered.length - 1] ^= 0x01;
            boolean caughtTamper = false;
            try {
                cipher.decrypt(tampered);
            } catch (StoreCipher.DecryptionException expected) {
                caughtTamper = true;
            }
            if (!caughtTamper) throw new AssertionError("Tampered ciphertext was not rejected");
            passed++;

            // 2. Isolated encrypted PassStore CRUD, encrypted images on disk, verified delete
            PassStore store = new PassStore(isolatedTestRoot, cipher);
            store.initializeAndMigrate();
            byte[] fakePng = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
            PassModel p = new PassModel();
            p.title = "On-Device Ticket";
            p.barcodeValue = "INST-QR-1";
            p.barcodeFormat = "PKBarcodeFormatQR";
            p.payload.rawJson = "{\"ok\":true}";
            p.payload.extractedImages.put("logo.png", fakePng);
            store.saveNew(p);

            File imgOnDisk = store.getImageFile(p.id, "logo.png");
            if (imgOnDisk == null || !imgOnDisk.isFile()) throw new AssertionError("Image not persisted");
            byte[] rawImgDisk = readAll(imgOnDisk);
            if (rawImgDisk.length >= 4 && (rawImgDisk[0] & 0xFF) == 0x89 && rawImgDisk[1] == 'P') {
                throw new AssertionError("Image stored in plaintext on disk!");
            }
            if (!Arrays.equals(fakePng, store.readImageBytes(p.id, "logo.png"))) {
                throw new AssertionError("Decrypted image mismatch");
            }
            if (!store.delete(p.id)) throw new AssertionError("Verified delete returned false");
            if (store.loadDetailed(p.id, false).status != PassStore.LoadResult.Status.MISSING) {
                throw new AssertionError("Deleted pass still present");
            }
            passed++;

            // 3. MainActivity launch & FLAG_SECURE verification
            app.setScreenPrivacyEnabled(true);
            Intent launch = new Intent(targetCtx, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity mainAct = startActivitySync(launch);
            if (mainAct == null || mainAct.isFinishing()) {
                throw new AssertionError("MainActivity failed to launch");
            }
            waitForIdleSync();
            if ((mainAct.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0) {
                throw new AssertionError("MainActivity missing FLAG_SECURE when privacy enabled");
            }
            checkPendingLaunchCancelled(mainAct);
            mainAct.finish();
            waitForIdleSync();
            passed++;

            // 4. Offline ACTION_SEND with styled CharSequence (unique nonce prevents colliding with any existing record)
            String nonce = "INST-" + UUID.randomUUID().toString().substring(0, 8);
            String hdr = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
            String pay = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ("{\"iss\":\"inst@test\",\"typ\":\"savetowallet\",\"payload\":{\"eventTicketObjects\":[{"
                            + "\"id\":\"inst." + nonce + "\",\"eventName\":{\"defaultValue\":{\"value\":\"" + nonce + "\"}},"
                            + "\"barcode\":{\"type\":\"QR_CODE\",\"value\":\"INST-SHARE-OK\",\"renderEncoding\":\"UTF_8\"}"
                            + "}]}}").getBytes(StandardCharsets.UTF_8));
            String url = "https://pay.google.com/gp/v/save/" + hdr + "." + pay + ".sig";
            SpannableString styled = new SpannableString(url);
            styled.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), 0, 10, 0);

            Intent sendIntent = new Intent(targetCtx, MainActivity.class);
            sendIntent.setAction(Intent.ACTION_SEND);
            sendIntent.setType("text/plain");
            sendIntent.putExtra(Intent.EXTRA_TEXT, styled);
            sendIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity sendAct = startActivitySync(sendIntent);
            waitForIdleSync();
            for (int i = 0; i < 30; i++) {
                List<PassModel.Summary> cur = app.getStore().listSummaries();
                for (PassModel.Summary s : cur) {
                    if (nonce.equals(s.title)) {
                        createdPassId = s.id;
                        break;
                    }
                }
                if (createdPassId != null) break;
                Thread.sleep(100);
            }
            if (createdPassId == null) {
                throw new AssertionError("Styled CharSequence ACTION_SEND import did not persist");
            }
            sendAct.finish();
            waitForIdleSync();
            passed++;

            // 5. PassDetailActivity launch, FLAG_SECURE, invalid-ID safety, and recreation
            Intent badDetail = new Intent(targetCtx, PassDetailActivity.class);
            badDetail.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity badAct = startActivitySync(badDetail);
            waitForIdleSync();
            if (badAct != null && !badAct.isFinishing()) badAct.finish();

            Intent detailIntent = new Intent(targetCtx, PassDetailActivity.class);
            detailIntent.putExtra("pass_id", createdPassId);
            detailIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity detailAct = startActivitySync(detailIntent);
            if (detailAct == null || detailAct.isFinishing()) {
                throw new AssertionError("PassDetailActivity failed to launch");
            }
            waitForIdleSync();
            if ((detailAct.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0) {
                throw new AssertionError("PassDetailActivity missing FLAG_SECURE");
            }
            checkDetailPrivacy(detailAct);
            ActivityMonitor monitor = addMonitor(PassDetailActivity.class.getName(), null, false);
            runOnMainSync(detailAct::recreate);
            Activity replacement = waitForMonitorWithTimeout(monitor, 8000);
            waitForIdleSync();
            if (replacement == null || replacement == detailAct || replacement.isFinishing()
                    || !detailAct.isDestroyed() || (replacement.getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE) == 0) {
                throw new AssertionError("Recreated detail missing or insecure");
            }
            runOnMainSync(replacement::finish);
            waitForIdleSync();
            passed++;

            // 6. Exercise REAL production QrCodeView and Code128View measure/layout/draw + narrow a11y
            QrCodeEncoder.QrMatrix qr = QrCodeEncoder.encode("ART-TEST-2026");
            QrCodeView qrView = new QrCodeView(targetCtx);
            qrView.setBaseContentDescription("BASE_QR");
            qrView.setMatrix(qr);
            int qrDim = 240;
            qrView.measure(View.MeasureSpec.makeMeasureSpec(qrDim, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(qrDim, View.MeasureSpec.EXACTLY));
            qrView.layout(0, 0, qrDim, qrDim);
            Bitmap qrBmp = Bitmap.createBitmap(qrDim, qrDim, Bitmap.Config.ARGB_8888);
            qrView.draw(new Canvas(qrBmp));
            if (qrBmp.getPixel(0, 0) != Color.WHITE) throw new AssertionError("QrCodeView quiet zone not white");
            if (!hasAnyDarkPixel(qrBmp)) throw new AssertionError("QrCodeView drew no dark modules");
            results.putString("pcqr", png(qrBmp));
            qrBmp.recycle();

            // Constrained narrow QrCodeView triggers warning + updates TalkBack description
            qrView.layout(0, 0, 16, 16);
            if (!qrView.isTooNarrowForCurrentSize() || "BASE_QR".equals(qrView.getContentDescription())) {
                throw new AssertionError("Narrow QrCodeView did not update accessibility state");
            }
            Bitmap narrowQrBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
            qrView.draw(new Canvas(narrowQrBmp));
            narrowQrBmp.recycle();

            boolean[] c128 = Code128Encoder.encode("ART-128");
            Code128View c128View = new Code128View(targetCtx);
            c128View.setBaseContentDescription("BASE_C128");
            c128View.setBars(c128);
            c128View.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY));
            c128View.layout(0, 0, 400, 120);
            Bitmap c128Bmp = Bitmap.createBitmap(400, 120, Bitmap.Config.ARGB_8888);
            c128View.draw(new Canvas(c128Bmp));
            if (c128Bmp.getPixel(0, 60) != Color.WHITE) throw new AssertionError("Code128View quiet zone not white");
            if (!hasAnyDarkPixel(c128Bmp)) throw new AssertionError("Code128View drew no bars");
            results.putString("pc128", png(c128Bmp));
            c128Bmp.recycle();

            c128View.layout(0, 0, 32, 120);
            if (!c128View.isTooNarrowForCurrentSize() || "BASE_C128".equals(c128View.getContentDescription())) {
                throw new AssertionError("Narrow Code128View did not update accessibility state");
            }
            passed++;

            // 7. Rotating TOTP evaluation & alternateText preservation on ART
            String rotPay = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ("{\"iss\":\"art@test\",\"typ\":\"savetowallet\",\"payload\":{\"eventTicketObjects\":[{"
                            + "\"id\":\"art.rot.1\",\"rotatingBarcode\":{\"type\":\"QR_CODE\",\"renderEncoding\":\"UTF_8\","
                            + "\"valuePattern\":\"R-{totp_value_0}\",\"alternateText\":\"STATIC ALT\","
                            + "\"totpDetails\":{\"algorithm\":\"TOTP_SHA1\",\"periodMillis\":30000,"
                            + "\"parameters\":[{\"key\":\"3132333435363738393031323334353637383930\",\"valueLength\":8}]}}"
                            + "}]}}").getBytes(StandardCharsets.UTF_8));
            PassModel rotPass = JwtPassParser.parseJwt(hdr + "." + rotPay + ".sig", "https://pay.google.com/gp/v/save/x", 59_000L);
            if (!"R-94287082".equals(rotPass.barcodeValue)) {
                throw new AssertionError("ART rotating TOTP mismatch: " + rotPass.barcodeValue);
            }
            if (!"STATIC ALT".equals(rotPass.rotatingSpec.displayLabel(rotPass.barcodeValue))) {
                throw new AssertionError("ART rotating alternateText not preserved");
            }
            passed++;

            // 8. Exhaustive WCAG 2.1 contrast check across all 256 grays
            for (int g = 0; g <= 255; g++) {
                int bg = (0xFF << 24) | (g << 16) | (g << 8) | g;
                int chosen = PassModel.ensureReadableText(bg, bg);
                double ratio = PassModel.contrastRatio(chosen, bg);
                if (ratio < 4.5) {
                    throw new AssertionError("Contrast < 4.5 on gray " + g + ": " + ratio);
                }
            }
            passed++;

            // 9. PassExportProvider in-memory streaming, OpenableColumns, read-only enforcement & Tutu detection
            PassModel exportModel = new PassModel();
            exportModel.id = "exp-1";
            exportModel.title = "Tutu Export Test";
            exportModel.organization = "Test Rail";
            exportModel.sourceType = PassModel.SourceType.GOOGLE_WALLET_JWT;
            exportModel.barcodeValue = "TUTU-ART-CHECK";
            exportModel.barcodeFormat = "AZTEC";
            dev.alessioc42.passcatcher.TutuPassPackager.PackageResult pkg =
                    dev.alessioc42.passcatcher.TutuPassPackager.packageSingle(exportModel, null, null);
            android.net.Uri exportUri = dev.alessioc42.passcatcher.PassExportProvider.stagePackage(targetCtx, pkg);
            if (!dev.alessioc42.passcatcher.TutuPassPackager.MIME_PKPASS.equals(targetCtx.getContentResolver().getType(exportUri))) {
                throw new AssertionError("PassExportProvider MIME mismatch");
            }
            try (android.database.Cursor c = targetCtx.getContentResolver().query(exportUri, null, null, null, null)) {
                if (c == null || !c.moveToFirst()) throw new AssertionError("PassExportProvider query empty");
                String dn = c.getString(c.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME));
                long sz = c.getLong(c.getColumnIndexOrThrow(android.provider.OpenableColumns.SIZE));
                if (!dn.endsWith(".pkpass") || sz != pkg.bytes.length) {
                    throw new AssertionError("PassExportProvider metadata mismatch: " + dn + " / " + sz);
                }
            }
            byte[] streamed;
            try (java.io.InputStream in = targetCtx.getContentResolver().openInputStream(exportUri);
                 java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                streamed = out.toByteArray();
            }
            if (!Arrays.equals(pkg.bytes, streamed)) {
                throw new AssertionError("PassExportProvider streamed bytes mismatch");
            }
            boolean writeBlocked = false;
            try {
                targetCtx.getContentResolver().openOutputStream(exportUri, "w");
            } catch (SecurityException expected) {
                writeBlocked = true;
            }
            if (!writeBlocked) throw new AssertionError("PassExportProvider allowed write mode!");
            dev.alessioc42.passcatcher.TutuCompanion.DetectionResult det = dev.alessioc42.passcatcher.TutuCompanion.detect(targetCtx);
            results.putString("tutu_detect", det.state.name() + ":" + det.packageName);
            if (det.isVerified()) {
                checkHandoffQueue(app, url);
                results.putString("handoff_queue", "retry state, reattachment and ordered acknowledgement passed");
            }
            passed++;

            // 10. Companion: pairings under a test alias, and the receive sheet across recreation and close
            checkCompanion(app, targetCtx, new File(isolatedTestRoot, "companion"), cipher);
            passed++;

            results.putString(Instrumentation.REPORT_KEY_STREAMRESULT,
                    "PASSCATCHER INSTRUMENTED TESTS PASSED (" + passed + "/" + total + ")\n");

        } catch (Throwable t) {
            results.putString(Instrumentation.REPORT_KEY_STREAMRESULT,
                    "INSTRUMENTED TEST FAILED: " + t.getClass().getSimpleName() + ": " + t.getMessage() + "\n");
            passed = -1;
        } finally {
            app.setTutuAutoForwardEnabled(origAuto);
            app.setTutuPassThroughEnabled(origThrough);
            app.setScreenPrivacyEnabled(origPrivacy);
            if (createdPassId != null) {
                app.getStore().delete(createdPassId);
            }
            deleteRecursive(isolatedTestRoot);
            finish(passed == total ? Activity.RESULT_OK : Activity.RESULT_CANCELED, results);
        }
    }

    private static Object call(Object target, String method, Class<?>[] types, Object... args) throws Exception {
        java.lang.reflect.Method m = target.getClass().getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private static Object field(Object target, String name) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private void checkCompanion(PassCatcherApp app, Context ctx, File dir, StoreCipher cipher) throws Exception {
        java.lang.reflect.Constructor<?> create = Class.forName("dev.alessioc42.passcatcher.CompanionPairings")
                .getDeclaredConstructor(File.class, StoreCipher.class);
        create.setAccessible(true);
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        call(create.newInstance(dir, cipher), "add", new Class<?>[]{String.class, byte[].class, long.class}, "Inst Browser", key, 1L);
        List<?> loaded = (List<?>) call(create.newInstance(dir, cipher), "load", new Class<?>[0]);
        if (loaded.size() != 1 || !Arrays.equals(key, (byte[]) field(loaded.get(0), "key"))) {
            throw new AssertionError("Pairing did not survive a reload");
        }
        for (File f : dir.listFiles()) {
            if (new String(readAll(f), StandardCharsets.ISO_8859_1).contains("Inst Browser")) {
                throw new AssertionError("Pairing stored in plaintext");
            }
        }

        app.setScreenPrivacyEnabled(true);
        Object receiver = call(app, "getCompanion", new Class<?>[0]);
        Activity activity = startActivitySync(new Intent(ctx, MainActivity.class)
                .setAction("dev.alessioc42.passcatcher.action.RECEIVE").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        awaitPhase(receiver, "LISTENING", "NO_NETWORK");
        android.app.Dialog dialog = (android.app.Dialog) field(field(activity, "companionSheet"), "dialog");
        if (!dialog.isShowing() || (dialog.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0) {
            throw new AssertionError("Receive sheet missing or insecure");
        }
        ActivityMonitor monitor = addMonitor(MainActivity.class.getName(), null, false);
        runOnMainSync(activity::recreate);
        Activity replacement = waitForMonitorWithTimeout(monitor, 8000);
        waitForIdleSync();
        awaitPhase(receiver, "LISTENING", "NO_NETWORK");
        if (replacement == null || !((android.app.Dialog) field(field(replacement, "companionSheet"), "dialog")).isShowing()) {
            throw new AssertionError("Receive sheet lost on recreation");
        }
        runOnMainSync(replacement::finish);
        awaitPhase(receiver, "OFF");

        // A companion import never queues behind an undecided one.
        Class<?> request = PassCatcherApp.ImportRequest.class;
        app.enqueueImport(PassCatcherApp.ImportRequest.fromText("https://unknown-host.example/pass"));
        for (int i = 0; i < 80 && field(app, "pendingConfirmation") == null; i++) Thread.sleep(50);
        Object next = PassCatcherApp.ImportRequest.fromText("not a pass");
        if ((Boolean) call(app, "enqueueIfIdle", new Class<?>[]{request}, next)) {
            throw new AssertionError("Started next to an undecided import");
        }
        Class<?>[] outcome = {PassImportService.Outcome.class};
        Object question = field(app, "pendingConfirmation");
        call(app, "confirmPendingConfirmation", outcome, new Object[]{null});
        if (field(app, "pendingConfirmation") != question) throw new AssertionError("Confirmed another question");
        call(app, "cancelPendingConfirmation", outcome, question);
        if (!(Boolean) call(app, "enqueueIfIdle", new Class<?>[]{request}, next)) {
            throw new AssertionError("Refused although idle");
        }
        for (int i = 0; i < 80 && field(app, "lastErrorOutcome") == null; i++) Thread.sleep(50);
        app.dismissError();
    }

    private static void awaitPhase(Object receiver, String... wanted) throws Exception {
        String phase = null;
        for (int i = 0; i < 80; i++) {
            phase = String.valueOf(field(call(receiver, "state", new Class<?>[0]), "phase"));
            if (Arrays.asList(wanted).contains(phase)) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Receiver is " + phase + ", expected " + Arrays.toString(wanted));
    }

    private void checkPendingLaunchCancelled(Activity activity) throws Exception {
        java.util.concurrent.atomic.AtomicBoolean launched = new java.util.concurrent.atomic.AtomicBoolean();
        runOnMainSync(() -> {
            try {
                Object sheet = field(activity, "catchField");
                java.lang.reflect.Method success = sheet.getClass().getDeclaredMethod(
                        "showSuccess", boolean.class, Runnable.class);
                success.setAccessible(true);
                success.invoke(sheet, true, (Runnable) () -> launched.set(true));
                callActivityOnPause(activity);
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
        Thread.sleep(550);
        runOnMainSync(() -> callActivityOnResume(activity));
        if (launched.get()) throw new AssertionError("Delayed launch survived pause");
    }

    private void checkHandoffQueue(PassCatcherApp app, String url) throws Exception {
        // Use the real coordinator with synthetic offline tickets. Never send test data to Tutu.
        app.setTutuAutoForwardEnabled(true);
        app.setTutuPassThroughEnabled(true);
        java.util.concurrent.LinkedBlockingQueue<PassCatcherApp.ImportUiState> events =
                new java.util.concurrent.LinkedBlockingQueue<>();
        PassCatcherApp.ImportListener listener = events::offer;
        try {
            runOnMainSync(() -> {
                app.attachImportListener(listener);
                app.enqueueImport(PassCatcherApp.ImportRequest.fromText("not a pass"));
                app.enqueueImport(PassCatcherApp.ImportRequest.fromText(url));
                app.enqueueImport(PassCatcherApp.ImportRequest.fromText(url));
            });
            PassCatcherApp.ImportUiState failure = awaitImport(events);
            if (failure.activeError == null || !failure.canRetry || failure.queuedCount != 2) {
                throw new AssertionError("Queue lost failed import");
            }
            runOnMainSync(app::dismissError);
            PassCatcherApp.CompletedImport first = awaitImport(events).completedOutcomes.get(0);
            if (!first.passThrough || first.handoffPackage == null) throw new AssertionError("Missing pass-through package");
            runOnMainSync(() -> {
                app.detachImportListener(listener);
                events.clear();
                app.attachImportListener(listener);
            });
            if (awaitImport(events).completedOutcomes.get(0) != first) throw new AssertionError("Lost pending handoff");
            runOnMainSync(() -> app.acknowledgeHandoff(first));
            PassCatcherApp.CompletedImport second = awaitImport(events).completedOutcomes.get(0);
            if (!second.passThrough || second == first) throw new AssertionError("Incorrect second handoff");
            runOnMainSync(() -> app.acknowledgeHandoff(second));
        } finally {
            runOnMainSync(() -> app.detachImportListener(listener));
        }
    }

    private PassCatcherApp.ImportUiState awaitImport(
            java.util.concurrent.LinkedBlockingQueue<PassCatcherApp.ImportUiState> events) throws Exception {
        for (;;) {
            PassCatcherApp.ImportUiState event = events.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            if (event == null) throw new AssertionError("Timed out waiting for import");
            if (event.activeError != null || !event.completedOutcomes.isEmpty()) return event;
        }
    }

    private void checkDetailPrivacy(Activity activity) throws Exception {
        java.lang.reflect.Field revealed = PassDetailActivity.class.getDeclaredField("urlsRevealed");
        revealed.setAccessible(true);
        java.lang.reflect.Field controller = PassDetailActivity.class.getDeclaredField("barcodeController");
        controller.setAccessible(true);
        int revealId = dev.alessioc42.passcatcher.R.string.btn_reveal_urls;
        String label = activity.getString(revealId);
        for (int attempt = 0; attempt < 50; attempt++) {
            java.util.concurrent.atomic.AtomicReference<View> button = new java.util.concurrent.atomic.AtomicReference<>();
            runOnMainSync(() -> button.set(findLabel(activity.getWindow().getDecorView(), label)));
            if (button.get() == null) {
                Thread.sleep(50);
                continue;
            }
            runOnMainSync(() -> button.get().performClick());
            if (!revealed.getBoolean(activity)) throw new AssertionError("Reveal did not activate");
            String jsonTitle = activity.getString(dev.alessioc42.passcatcher.R.string.label_decoded_payload_json);
            java.util.concurrent.atomic.AtomicReference<View> json = new java.util.concurrent.atomic.AtomicReference<>();
            runOnMainSync(() -> {
                View row = findLabel(activity.getWindow().getDecorView(), jsonTitle);
                while (row != null && !row.hasOnClickListeners()) row = (View) row.getParent();
                if (row == null) throw new AssertionError("Missing decoded data section");
                row.performClick();
                json.set(((android.view.ViewGroup) row.getParent()).getChildAt(1));
            });
            boolean loaded = false;
            for (int i = 0; i < 60 && !loaded; i++) {
                Thread.sleep(50);
                loaded = json.get().getVisibility() == View.VISIBLE && containsText(json.get(), "savetowallet");
            }
            if (!loaded) throw new AssertionError("Decoded data not shown");
            runOnMainSync(() -> {
                callActivityOnPause(activity);
                if (json.get().getVisibility() == View.VISIBLE || containsText(json.get(), "savetowallet")) {
                    throw new AssertionError("Decoded data not hidden on pause");
                }
            });
            if (revealed.getBoolean(activity) || !label.contentEquals(((android.widget.TextView) button.get()).getText())) {
                throw new AssertionError("URL toggle not reset on pause");
            }
            runOnMainSync(() -> callActivityOnResume(activity));
            Object barcode = controller.get(activity);
            java.lang.reflect.Method open = barcode.getClass().getDeclaredMethod("openFullscreenBarcode");
            open.setAccessible(true);
            runOnMainSync(() -> {
                try { open.invoke(barcode); } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            });
            java.lang.reflect.Field dialog = barcode.getClass().getDeclaredField("fullscreenDialog");
            dialog.setAccessible(true);
            android.app.Dialog full = (android.app.Dialog) dialog.get(barcode);
            if (full == null || !full.isShowing() || (full.getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE) == 0) throw new AssertionError("Fullscreen not secure");
            return;
        }
        throw new AssertionError("Detail reveal control missing");
    }

    private static boolean containsText(View view, String part) {
        if (view instanceof android.widget.TextView && ((android.widget.TextView) view).getText().toString().contains(part)) return true;
        if (!(view instanceof android.view.ViewGroup)) return false;
        android.view.ViewGroup group = (android.view.ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), part)) return true;
        return false;
    }

    private static View findLabel(View view, String label) {
        if (view instanceof android.widget.TextView && label.contentEquals(((android.widget.TextView) view).getText())) return view;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findLabel(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String png(Bitmap bitmap) {
        java.io.ByteArrayOutputStream stream = new java.io.ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw new AssertionError("PNG encoding failed");
        return Base64.getEncoder().encodeToString(stream.toByteArray());
    }

    private static boolean hasAnyDarkPixel(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                if (bmp.getPixel(x, y) == Color.BLACK) return true;
            }
        }
        return false;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return buf;
        }
    }
}
