package com.resonance.realesrgan;

import android.content.res.AssetManager;
import android.graphics.Bitmap;

/** Synchronous JNI bridge. Keep each live handle on one serialized background worker. */
public final class NativeBridge {
    public static final String VULKAN = "Vulkan";
    public static final String CPU = "CPU";
    public static final String CANCELLED = "CANCELLED";

    static {
        System.loadLibrary("realesrgan_jni");
    }

    private NativeBridge() {}

    public interface Callback {
        boolean isCancelled();
        /** Called on the calling worker; inputs are tile counts, not image counts. */
        void onProgress(int done, int total);
    }

    /** Assets are relative filenames, such as "models/realesrgan-x4plus.param". */
    public static native long open(AssetManager mgr, String param, String weights,
                                   int graphScale, int targetScale, boolean preferVulkan);

    public static native String backend(long handle);

    /**
     * Both bitmaps are CPU-accessible ARGB_8888. Output must be a distinct, mutable bitmap
     * whose dimensions are input dimensions times targetScale. Publish it only if this returns
     * without throwing. A cancelled partial output is invalid.
     */
    public static native void process(long handle, Bitmap input, Bitmap output, Callback callback);

    public static native void close(long handle);
}
