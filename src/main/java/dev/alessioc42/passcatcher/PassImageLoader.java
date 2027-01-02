package dev.alessioc42.passcatcher;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * Decodes the encrypted images of one pass to about the size they are shown at. All of them together
 * may take 12 MB. The secure hardware decrypts them, which can take longer than the user should wait.
 */
final class PassImageLoader {
    private static final int MAX_IMAGE_SOURCE_DIM = 8192;
    private static final int MAX_COMBINED_BITMAP_BYTES = 12 * 1024 * 1024;

    /** Each is null if the pass has no such image, or none that can be shown. */
    static final class Images {
        Bitmap logo;
        Bitmap banner;
        Bitmap thumbnail;
    }

    private final PassStore store;
    private final String passId;
    private final BooleanSupplier wanted;
    private int decodedBytes;

    private PassImageLoader(PassStore store, String passId, BooleanSupplier wanted) {
        this.store = store;
        this.passId = passId;
        this.wanted = wanted;
    }

    /** Not for the main thread. Stops early when the images are no longer {@code wanted}. */
    static Images load(PassStore store, String passId, BooleanSupplier wanted) {
        PassImageLoader loader = new PassImageLoader(store, passId, wanted);
        Images images = new Images();
        images.logo = loader.decode(256, "logo.png", "icon.png");
        images.banner = loader.decode(1024, "strip.png", "hero.png");
        images.thumbnail = loader.decode(256, "thumbnail.png");
        return images;
    }

    /** The first of these images that is readable. */
    private Bitmap decode(int maxDestDim, String... names) {
        for (String name : names) {
            if (!wanted.getAsBoolean()) return null;
            Bitmap bmp = decodeBounded(name, maxDestDim);
            if (bmp == null) continue;
            int byteCount = bmp.getAllocationByteCount();
            if (decodedBytes + byteCount > MAX_COMBINED_BITMAP_BYTES) {
                bmp.recycle();
                return null;
            }
            decodedBytes += byteCount;
            bmp.prepareToDraw();
            return bmp;
        }
        return null;
    }

    private Bitmap decodeBounded(String name, int maxDestDim) {
        byte[] bytes;
        try {
            bytes = store.readImageBytes(passId, name, wanted);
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
