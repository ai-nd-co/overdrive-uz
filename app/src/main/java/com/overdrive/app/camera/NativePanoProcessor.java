package com.overdrive.app.camera;

import java.nio.ByteBuffer;

/**
 * JNI bridge to the native CPU pano retiler (libsurveillance.so) used by the CPU recording engine.
 *
 * Tiles a {@code panoW x panoH} NV21 pano (four fisheyes side by side) into a {@code outW x outH}
 * NV12 2x2 mosaic on the CPU, off the contended Adreno GPU. Layout is parameterized so the caller
 * passes the same per-quadrant strip offsets + flips that {@link com.overdrive.app.surveillance.GpuMosaicRecorder}
 * bakes into its shader, keeping the CPU output visually identical to the GPU path.
 *
 * Uses the same {@code libsurveillance} loader as {@link com.overdrive.app.surveillance.NativeMotion}.
 */
public final class NativePanoProcessor {
    private NativePanoProcessor() {}

    private static volatile boolean libraryLoaded = false;
    private static volatile String loadError = null;

    static {
        try {
            System.loadLibrary("surveillance");
            libraryLoaded = true;
        } catch (UnsatisfiedLinkError e) {
            loadError = e.getMessage();
        }
    }

    /** Load from an explicit nativeLibDir when the default path is unavailable (shell daemon). */
    public static boolean tryLoadLibrary(String nativeLibDir) {
        if (libraryLoaded) return true;
        try {
            System.load(nativeLibDir + "/libsurveillance.so");
            libraryLoaded = true;
            return true;
        } catch (UnsatisfiedLinkError e) {
            loadError = e.getMessage();
            return false;
        }
    }

    public static boolean isLibraryLoaded() { return libraryLoaded; }
    public static String getLoadError() { return loadError; }

    /**
     * Retile {@code src} (NV21, panoW x panoH) into {@code dst} (NV12, outW x outH) as a 2x2 mosaic.
     * Both buffers MUST be direct {@link ByteBuffer}s. {@code dst} capacity must be outW*outH*3/2.
     *
     * @param srcXoff per output-quadrant (TL,TR,BL,BR) source X offset in pixels of the fisheye start
     * @param flipX   per-quadrant horizontal mirror (0/1)
     * @param flipY   per-quadrant vertical mirror (0/1)
     */
    public static native void tileNv21ToNv12(
            ByteBuffer src, int panoW, int panoH,
            ByteBuffer dst, int outW, int outH,
            int[] srcXoff, int[] flipX, int[] flipY);

    /**
     * Tile + fisheye dewarp in one pass (division model, bilinear). {@code k1=0.30*strength/100},
     * {@code k2=0.10*strength/100}, {@code aspect}=tile height/width (0.75 Seal). Matches the GPU
     * {@code rectifyTile} shader. When k1==k2==0 prefer {@link #tileNv21ToNv12} (cheaper).
     */
    public static native void tileDewarpNv21ToNv12(
            ByteBuffer src, int panoW, int panoH,
            ByteBuffer dst, int outW, int outH,
            int[] srcXoff, int[] flipX, int[] flipY,
            float k1, float k2, float aspect);

    /**
     * Alpha-blend an {@code ow x oh} ARGB overlay onto the top {@code dstH} rows of an NV12 frame
     * ({@code w x h}), stretched to full width. {@code dstY0}/{@code dstH} must be even.
     */
    public static native void blitOverlayNv12(
            ByteBuffer dst, int w, int h,
            int[] argb, int ow, int oh, int dstY0, int dstH);

    /**
     * Convert per-quadrant strip-offset fractions (e.g. GpuMosaicRecorder's
     * {@code {0.75,0.50,0.00,0.25}} for Seal) into pixel offsets for {@link #tileNv21ToNv12}.
     */
    public static int[] stripOffsetsToPixels(float[] fractions, int panoW) {
        int[] px = new int[4];
        for (int i = 0; i < 4; i++) px[i] = Math.round(fractions[i] * panoW);
        return px;
    }
}
