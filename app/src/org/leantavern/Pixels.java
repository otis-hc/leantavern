package org.leantavern;

import android.graphics.Bitmap;
import android.util.LruCache;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Images come from the core as raw pixels, never as files: Android's image decoders never see
 * stored data. Thumbnails and avatars are cached here, by key.
 */
final class Pixels {
    private Pixels() {}

    /** An eighth of the heap. Evicted bitmaps aren't wiped: a view may still be drawing one. */
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<>((int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 8)) {
                @Override
                protected int sizeOf(String key, Bitmap b) {
                    return b.getAllocationByteCount();
                }
            };

    /** {@code [width][height]} (big-endian) then premultiplied RGBA, which is zeroed once copied. */
    static Bitmap bitmap(byte[] data) {
        try {
            ByteBuffer in = ByteBuffer.wrap(data);
            int width = in.getInt(), height = in.getInt();
            if (width <= 0 || height <= 0 || (long) width * height * 4 != data.length - 8) {
                throw new IllegalArgumentException("Bad image data.");
            }
            Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(in);
            return b;
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static Bitmap cached(String key) {
        return CACHE.get(key);
    }

    static void cache(String key, Bitmap b) {
        CACHE.put(key, b);
    }

    static void forget(String key) {
        CACHE.remove(key);
    }

    /** On lock: every cached image is blanked and dropped. */
    static void clear() {
        for (Bitmap b : CACHE.snapshot().values()) wipe(b);
        CACHE.evictAll();
    }

    /** Blanks the pixels in place. A view still drawing it shows nothing rather than failing. */
    static void wipe(Bitmap b) {
        if (b != null && b.isMutable() && !b.isRecycled()) b.eraseColor(0);
    }
}
