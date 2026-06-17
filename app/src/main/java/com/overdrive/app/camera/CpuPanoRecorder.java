package com.overdrive.app.camera;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.surveillance.HardwareEventRecorderGpu;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * CPU recording engine: the off-GPU analog of {@link com.overdrive.app.surveillance.GpuMosaicRecorder}.
 *
 * <p>Pulls the raw NV21 pano (5120x960, four fisheyes) from the AVM HAL via {@code enablePreviewCallback},
 * retiles it to an NV12 2x2 mosaic on the CPU ({@link NativePanoProcessor}, off the Adreno), and feeds a
 * byte-buffer {@link HardwareEventRecorderGpu}. The encoder's existing background drainer writes to the
 * muxer, so all sidecar / segment-rotation / audio parity is inherited unchanged.
 *
 * <p>Lifecycle (camera open/close is owned by the caller, e.g. PanoramicCameraGpu):
 * <pre>
 *   start(cameraObj, avmClass, cbIface)  // setPreviewCallback → startPreview → enablePreviewCallback → worker
 *   ... frames pumped on the worker thread ...
 *   stop()                               // disablePreviewCallback → stopPreview → setPreviewCallback(null) → drain
 * </pre>
 *
 * <p>HAL order constraint (matches AvmByteCallbackProbe): {@code setPreviewCallback} before
 * {@code startPreview}, {@code enablePreviewCallback} after.
 */
public final class CpuPanoRecorder {
    private static final DaemonLogger logger = DaemonLogger.getInstance("CpuPanoRecorder");

    private static final int QUEUE_DEPTH = 4;
    private static final byte[] EOS = new byte[0];

    private final HardwareEventRecorderGpu encoder;
    private final int outW, outH;
    private final int[] srcXoff, flipX, flipY;
    private final int viewIndex;

    // Phase 2 parity: dewarp + burned overlay (mirrors the GPU mosaic shader).
    private final float aspect;                 // per-tile h/w (0.75 Seal) for the dewarp
    private volatile float rectK1 = 0f, rectK2 = 0f;
    private int rectStrengthCached = -1;
    private int frameCounter = 0;
    private static final int RECT_REREAD_STRIDE = 30;   // re-read rectifyStrength ~ every 2s

    private final boolean overlayEnabled;
    private final com.overdrive.app.telemetry.TelemetryDataCollector telemetryCollector;
    private com.overdrive.app.telemetry.OverlayBitmapRenderer overlayRenderer;
    private static final int OVL_W = 1280, OVL_H = 80;   // OverlayBitmapRenderer dims
    private static final int OVL_BAND_H = 160;           // top band on the 1920px frame
    private final int[] overlayPixels = new int[OVL_W * OVL_H];
    private boolean overlayHasContent = false;
    private int overlayStride = 8;                       // ~2 Hz at 15 fps

    // Reusable buffers (worker-thread-only after allocation).
    private volatile ByteBuffer srcBuf; // direct NV21, sized from the first frame's dims (C1: volatile — published cross-thread)
    private final ByteBuffer dstBuf;    // direct NV12, encoder-matched (outW*outH*3/2)
    private final byte[] dstBytes;      // staging for HardwareEventRecorderGpu.feedFrame(byte[])
    private volatile int panoW = -1, panoH = -1;  // C1: volatile — written on callback thread, read on worker

    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(QUEUE_DEPTH);
    // Reusable NV21 buffers, recycled between the callback (producer) and the worker (consumer), so
    // we don't allocate a fresh ~7.4 MB byte[] every frame (which churned ~150 MB/s of garbage and
    // pinned HeapTaskDaemon at ~20% CPU — cores the dewarp needs).
    private final java.util.concurrent.ArrayBlockingQueue<byte[]> freePool =
            new java.util.concurrent.ArrayBlockingQueue<>(QUEUE_DEPTH + 2);
    private volatile Thread worker;
    private volatile boolean running;

    // Reflection handles (HAL camera owned by the caller).
    private Class<?> avmClass;
    private Class<?> cbIface;
    private Object cameraObj;
    private Object callbackProxy;

    private volatile long framesFed;
    private volatile long framesDropped;
    // Frames dropped at the bounded NV21 queue (producer/callback faster than the worker). This was
    // previously silent — the drop-oldest path didn't count, so the worker bottleneck was invisible.
    private volatile long queueDropped;
    // Worker-thread only: zero-base the fed PTS to the first frame so segment durations can't pick up
    // a raw System.nanoTime() (~device-uptime) value if a frame ever reaches the muxer un-rebased.
    private long firstFrameUs = -1L;

    public CpuPanoRecorder(HardwareEventRecorderGpu encoder, int outW, int outH,
                           int[] srcXoff, int[] flipX, int[] flipY, int viewIndex,
                           float aspect, boolean overlayEnabled,
                           com.overdrive.app.telemetry.TelemetryDataCollector telemetryCollector) {
        this.encoder = encoder;
        this.outW = outW;
        this.outH = outH;
        this.srcXoff = srcXoff;
        this.flipX = flipX;
        this.flipY = flipY;
        this.viewIndex = viewIndex;
        this.aspect = aspect > 0f ? aspect : 0.75f;
        this.overlayEnabled = overlayEnabled;
        this.telemetryCollector = telemetryCollector;
        this.dstBuf = ByteBuffer.allocateDirect(outW * outH * 3 / 2).order(ByteOrder.nativeOrder());
        this.dstBytes = new byte[outW * outH * 3 / 2];
        if (overlayEnabled && telemetryCollector != null) {
            try { overlayRenderer = new com.overdrive.app.telemetry.OverlayBitmapRenderer(); }
            catch (Throwable t) { logger.warn("Overlay renderer init failed: " + t.getMessage()); }
        }
    }

    /** Optional explicit native lib load (shell daemon path). Safe to skip if already loaded. */
    public void ensureNativeLoaded(String nativeLibDir) {
        if (!NativePanoProcessor.isLibraryLoaded() && nativeLibDir != null) {
            NativePanoProcessor.tryLoadLibrary(nativeLibDir);
        }
    }

    /**
     * Wire the NV21 callback onto the (already opened) camera and start the tiling worker.
     * Caller owns camera open/close.
     */
    public synchronized void start(Object cameraObj, Class<?> avmClass, Class<?> cbIface) throws Exception {
        if (running) return;
        if (!NativePanoProcessor.isLibraryLoaded()) {
            throw new IllegalStateException("libsurveillance not loaded: " + NativePanoProcessor.getLoadError());
        }
        this.cameraObj = cameraObj;
        this.avmClass = avmClass;
        this.cbIface = cbIface;

        callbackProxy = Proxy.newProxyInstance(cbIface.getClassLoader(),
                new Class<?>[]{cbIface}, new Handler());

        // setPreviewCallback BEFORE startPreview, enablePreviewCallback AFTER (HAL order).
        Method mSet = avmClass.getDeclaredMethod("setPreviewCallback", cbIface);
        mSet.setAccessible(true);
        mSet.invoke(cameraObj, callbackProxy);

        Method mStart = avmClass.getDeclaredMethod("startPreview");
        mStart.setAccessible(true);
        Object sp = mStart.invoke(cameraObj);

        Method mEnable = avmClass.getDeclaredMethod("enablePreviewCallback", int.class);
        mEnable.setAccessible(true);
        Object en = mEnable.invoke(cameraObj, viewIndex);

        running = true;
        worker = new Thread(this::workerLoop, "CpuPanoRecorder-tile");
        worker.setDaemon(true);
        worker.start();
        logger.info("CPU recorder started (view=" + viewIndex + " out=" + outW + "x" + outH
                + " startPreview=" + sp + " enable=" + en + ")");
    }

    /** Stop callbacks and drain the worker. Caller closes the camera afterward. */
    public synchronized void stop() {
        if (!running) return;
        running = false;
        // Stop frames first so none land mid-teardown.
        try {
            invokeQuiet("disablePreviewCallback", new Class<?>[]{int.class}, new Object[]{viewIndex});
            invokeQuiet("stopPreview", new Class<?>[0], new Object[0]);
            invokeQuiet("setPreviewCallback", new Class<?>[]{cbIface}, new Object[]{null});
        } catch (Throwable t) {
            logger.warn("CPU recorder teardown (callback) warn: " + t.getMessage());
        }
        // Unblock + join the worker.
        Thread w = worker;
        if (w != null) {
            queue.poll();              // make room
            queue.offer(EOS);
            try { w.join(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            if (w.isAlive()) w.interrupt();
        }
        worker = null;
        if (overlayRenderer != null) {
            try { overlayRenderer.release(); } catch (Throwable ignored) {}
        }
        logger.info("CPU recorder stopped (fed=" + framesFed + " fedDropped=" + framesDropped
                + " queueDropped=" + queueDropped + ")");
    }

    private void invokeQuiet(String name, Class<?>[] types, Object[] args) {
        try {
            Method m = avmClass.getDeclaredMethod(name, types);
            m.setAccessible(true);
            m.invoke(cameraObj, args);
        } catch (Throwable t) {
            logger.warn("invoke " + name + " failed: " + t.getMessage());
        }
    }

    private void workerLoop() {
        try {
            while (running) {
                byte[] nv21 = queue.poll(200, TimeUnit.MILLISECONDS);
                if (nv21 == EOS) break;
                if (nv21 == null) continue;
                if (Thread.currentThread().isInterrupted()) break;
                ByteBuffer sb = srcBuf;                 // C1: snapshot volatile; skip until first-frame alloc is published
                if (sb == null || panoW < 0) continue;
                try {
                    frameCounter++;
                    refreshDewarpCoeffs();
                    sb.clear();
                    sb.put(nv21, 0, Math.min(nv21.length, sb.capacity()));
                    freePool.offer(nv21);   // data is now in srcBuf — recycle the NV21 buffer
                    // Dewarp parity: when rectifyStrength>0 use the dewarp tiler, else the cheap one.
                    if (rectK1 > 0f || rectK2 > 0f) {
                        NativePanoProcessor.tileDewarpNv21ToNv12(sb, panoW, panoH, dstBuf, outW, outH,
                                srcXoff, flipX, flipY, rectK1, rectK2, aspect);
                    } else {
                        NativePanoProcessor.tileNv21ToNv12(sb, panoW, panoH, dstBuf, outW, outH,
                                srcXoff, flipX, flipY);
                    }
                    // Overlay parity: raster the telemetry strip ~2 Hz, alpha-blit onto the top band.
                    if (overlayRenderer != null) {
                        maybeBlitOverlay();
                    }
                    dstBuf.rewind();
                    dstBuf.get(dstBytes);
                    long nowUs = System.nanoTime() / 1_000L;
                    if (firstFrameUs < 0) firstFrameUs = nowUs;
                    long ptsUs = nowUs - firstFrameUs;   // zero-based, monotonic
                    if (encoder.feedFrame(dstBytes, ptsUs)) framesFed++;
                    else framesDropped++;
                } catch (Throwable t) {
                    logger.warn("tile/feed error: " + t.getMessage());
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            logger.warn("worker error: " + t.getMessage());
        }
    }

    /** Re-read recording.rectifyStrength periodically and map to division-model coeffs. */
    private void refreshDewarpCoeffs() {
        if (frameCounter != 1 && (frameCounter % RECT_REREAD_STRIDE) != 0) return;
        try {
            int s = com.overdrive.app.config.UnifiedConfigManager.getRectifyStrength();
            if (s != rectStrengthCached) {
                rectStrengthCached = s;
                float t = Math.max(0, Math.min(100, s)) / 100f;
                rectK1 = 0.30f * t;   // matches GpuMosaicRecorder.setRectifyStrength
                rectK2 = 0.10f * t;
            }
        } catch (Throwable ignored) {}
    }

    /** Raster the telemetry overlay (~2 Hz) and alpha-blit it onto the NV12 top band. */
    private void maybeBlitOverlay() {
        try {
            if ((frameCounter == 1 || frameCounter % overlayStride == 0) && telemetryCollector != null) {
                com.overdrive.app.telemetry.TelemetrySnapshot snap = telemetryCollector.getLatestSnapshot();
                overlayRenderer.renderFrame(snap, frameCounter / overlayStride);
                android.graphics.Bitmap bmp = overlayRenderer.swapAndGetFront();
                if (bmp != null && !bmp.isRecycled()) {
                    bmp.getPixels(overlayPixels, 0, OVL_W, 0, 0, OVL_W, OVL_H);
                    overlayHasContent = true;
                }
            }
            if (overlayHasContent) {
                // H3: scale the overlay band with the (possibly resolution-scaled) frame height so the
                // strip stays proportionally the same as OVL_BAND_H/1920 at any resolutionScale. Even-align.
                int bandH = (((outH * OVL_BAND_H) / 1920) + 1) & ~1;
                if (bandH < 2) bandH = 2;
                NativePanoProcessor.blitOverlayNv12(dstBuf, outW, outH,
                        overlayPixels, OVL_W, OVL_H, 0, bandH);
            }
        } catch (Throwable t) {
            logger.warn("overlay blit error: " + t.getMessage());
        }
    }

    /** IPreviewCallback proxy: parse onPreview, copy NV21 into the bounded queue (drop-oldest). */
    private final class Handler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("equals".equals(name) && args != null && args.length == 1) return proxy == args[0];
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return "CpuPanoRecorderCallback(view=" + viewIndex + ")";
            try {
                if (!"onPreview".equals(name) || args == null || args.length < 8) return null;
                Object payload = args[1];
                if (!(payload instanceof byte[])) return null;
                byte[] data = (byte[]) payload;
                int w = (Integer) args[2];
                int h = (Integer) args[3];
                int bufSize = (Integer) args[5];
                if (w <= 0 || h <= 0 || bufSize <= 0 || data.length == 0) return null;
                if (panoW < 0) {
                    panoW = w; panoH = h;
                    srcBuf = ByteBuffer.allocateDirect(w * h * 3 / 2).order(ByteOrder.nativeOrder());
                    logger.info("CPU recorder first frame: pano=" + w + "x" + h + " bufSize=" + bufSize);
                }
                int copyLen = Math.min(data.length, bufSize);
                byte[] copy = freePool.poll();          // reuse a recycled buffer when available
                if (copy == null || copy.length != copyLen) copy = new byte[copyLen];
                System.arraycopy(data, 0, copy, 0, copyLen);
                if (!queue.offer(copy)) {   // drop oldest, keep newest
                    byte[] dropped = queue.poll();
                    queue.offer(copy);
                    queueDropped++;         // worker can't keep up — count it (was silent)
                    if (dropped != null && dropped != EOS) freePool.offer(dropped);  // recycle it
                }
            } catch (Throwable t) {
                logger.warn("onPreview parse error: " + t.getMessage());
            }
            return null;
        }
    }

    public long getFramesFed() { return framesFed; }
    public long getFramesDropped() { return framesDropped; }
    public long getQueueDropped() { return queueDropped; }
}
