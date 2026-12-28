package dev.alessioc42.passcatcher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-dependency, read-only ContentProvider that streams staged .pkpass / .pkpasses bytes
 * directly from memory over an OS pipe (zero plaintext written to flash storage).
 * - Declared android:exported="false" and android:grantUriPermissions="true".
 * - Uses unpredictable 128-bit random tokens with bounded LRU eviction and short TTL.
 * - Supports OpenableColumns.DISPLAY_NAME and OpenableColumns.SIZE queries required by Tutu.
 */
public final class PassExportProvider extends ContentProvider {
    private static final int MAX_STAGED = 6;
    private static final long TTL_MILLIS = 5L * 60L * 1000L;
    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static final class StagedEntry {
        final byte[] bytes;
        final String mimeType;
        final String filename;
        final long expiresAtMillis;

        StagedEntry(byte[] bytes, String mimeType, String filename, long expiresAtMillis) {
            this.bytes = bytes;
            this.mimeType = mimeType;
            this.filename = filename;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, StagedEntry> STAGED = new LinkedHashMap<>();

    private static final PipeDataWriter<byte[]> PIPE_WRITER =
            new PipeDataWriter<byte[]>() {
                @Override
                public void writeDataToPipe(ParcelFileDescriptor output, Uri uri, String mimeType,
                                            Bundle opts, byte[] args) {
                    try (FileOutputStream out = new FileOutputStream(output.getFileDescriptor())) {
                        if (args != null) {
                            out.write(args);
                            out.flush();
                        }
                    } catch (IOException ignored) {
                        // Receiver closed early (e.g. after magic-byte sniff); harmless.
                    }
                }
            };

    public static String authority(Context context) {
        return context.getPackageName() + ".export";
    }

    /**
     * Stages a packaged .pkpass or .pkpasses in memory and returns a one-time content:// URI.
     */
    public static Uri stagePackage(Context context, TutuPassPackager.PackageResult pkg) {
        if (context == null || pkg == null || pkg.bytes == null || pkg.bytes.length == 0) {
            throw new IllegalArgumentException("Invalid package to stage");
        }
        String token = randomToken();
        long now = System.currentTimeMillis();
        String safeName = sanitizeSegment(pkg.filename,
                TutuPassPackager.MIME_PKPASSES.equals(pkg.mimeType) ? "passes.pkpasses" : "pass.pkpass");
        synchronized (LOCK) {
            pruneExpiredLocked(now);
            while (STAGED.size() >= MAX_STAGED) {
                Iterator<String> it = STAGED.keySet().iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
            STAGED.put(token, new StagedEntry(pkg.bytes, pkg.mimeType, safeName, now + TTL_MILLIS));
        }
        return new Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath("handoff")
                .appendPath(token)
                .appendPath(safeName)
                .build();
    }

    static void clearAllForTest() {
        synchronized (LOCK) {
            STAGED.clear();
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        StagedEntry e = resolveEntry(uri);
        return e != null ? e.mimeType : null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        StagedEntry e = resolveEntry(uri);
        if (e == null) return null;
        String[] cols = (projection != null && projection.length > 0)
                ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        String[] outCols = new String[cols.length];
        Object[] row = new Object[cols.length];
        int count = 0;
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                outCols[count] = OpenableColumns.DISPLAY_NAME;
                row[count] = e.filename;
                count++;
            } else if (OpenableColumns.SIZE.equals(col)) {
                outCols[count] = OpenableColumns.SIZE;
                row[count] = (long) e.bytes.length;
                count++;
            }
        }
        String[] finalCols = new String[count];
        Object[] finalRow = new Object[count];
        System.arraycopy(outCols, 0, finalCols, 0, count);
        System.arraycopy(row, 0, finalRow, 0, count);
        MatrixCursor cursor = new MatrixCursor(finalCols, 1);
        cursor.addRow(finalRow);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode == null || !"r".equals(mode)) {
            throw new SecurityException("Only read-only mode ('r') is permitted");
        }
        StagedEntry e = resolveEntry(uri);
        if (e == null) {
            throw new FileNotFoundException("Staged pass not found or expired");
        }
        return openPipeHelper(uri, e.mimeType, null, e.bytes, PIPE_WRITER);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only export provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only export provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only export provider");
    }

    private static StagedEntry resolveEntry(Uri uri) {
        if (uri == null) return null;
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 3 || !"handoff".equals(segments.get(0))) {
            return null;
        }
        String token = segments.get(1);
        if (token == null || token.length() != 32) return null;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            pruneExpiredLocked(now);
            StagedEntry entry = STAGED.get(token);
            if (entry == null || entry.expiresAtMillis <= now) return null;
            return entry;
        }
    }

    private static void pruneExpiredLocked(long now) {
        Iterator<Map.Entry<String, StagedEntry>> it = STAGED.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAtMillis <= now) {
                it.remove();
            }
        }
    }

    private static String randomToken() {
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        char[] out = new char[32];
        for (int i = 0; i < 16; i++) {
            int v = raw[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static String sanitizeSegment(String name, String fallback) {
        if (name == null) return fallback;
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.isEmpty() || cleaned.startsWith(".") || cleaned.contains("..")) return fallback;
        return cleaned;
    }
}
