package dev.alessioc42.passcatcher;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.view.View;
import android.widget.ImageView;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded destination-sized image loader reading decrypted image bytes from PassStore
 * under a shared per-screen 12 MB bitmap memory budget.
 */
final class PassImageLoader {
    private static final int MAX_IMAGE_SOURCE_DIM = 8192;
    private static final int MAX_COMBINED_BITMAP_BYTES = 12 * 1024 * 1024;

    private final PassCatcherApp app;
    private volatile AtomicInteger decodedBitmapBytes = new AtomicInteger(0);
    private volatile boolean destroyed;

    PassImageLoader(PassCatcherApp app) {
        this.app = app;
    }

    void resetBudget() {
        decodedBitmapBytes = new AtomicInteger();
    }

    void destroy() {
        destroyed = true;
    }

    void loadAsync(String passId, ImageView target, String primary, String fallback, int maxDestDim) {
        if (maxDestDim <= 0) throw new IllegalArgumentException("Invalid target size");
        AtomicInteger budget = decodedBitmapBytes;
        app.getIoExecutor().execute(() -> {
            if (destroyed || budget != decodedBitmapBytes) return;
            Bitmap bmp = decodeBounded(passId, primary, maxDestDim);
            if (bmp == null && fallback != null && !destroyed) {
                bmp = decodeBounded(passId, fallback, maxDestDim);
            }
            if (bmp == null) return;
            if (destroyed || budget != decodedBitmapBytes) {
                bmp.recycle();
                return;
            }
            int byteCount = bmp.getAllocationByteCount();
            if (budget.addAndGet(byteCount) > MAX_COMBINED_BITMAP_BYTES) {
                budget.addAndGet(-byteCount);
                bmp.recycle();
                return;
            }
            final Bitmap finalBmp = bmp;
            app.getMainHandler().post(() -> {
                if (destroyed || budget != decodedBitmapBytes) {
                    finalBmp.recycle();
                    return;
                }
                target.setImageBitmap(finalBmp);
                target.setVisibility(View.VISIBLE);
            });
        });
    }

    private Bitmap decodeBounded(String passId, String name, int maxDestDim) {
        byte[] bytes;
        try {
            bytes = app.getStore().readImageBytes(passId, name);
        } catch (IOException ignored) {
            return null;
        }
        if (bytes == null || bytes.length == 0) return null;

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        if (bounds.outWidth > MAX_IMAGE_SOURCE_DIM || bounds.outHeight > MAX_IMAGE_SOURCE_DIM) {
            return null;
        }
        int sample = 1;
        while ((bounds.outWidth / sample) > maxDestDim || (bounds.outHeight / sample) > maxDestDim) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
    }
}
