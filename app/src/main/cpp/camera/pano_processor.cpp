// pano_processor.cpp — CPU NV21 pano → NV12 2x2 mosaic for the CPU recording engine.
//
// The BYD AVM pano preview callback delivers one panoW x panoH NV21 buffer = four fisheyes
// stitched left-to-right. Hardware H.264 encoders on this head unit cap width at 4096, so the
// 5120-wide strip can't be encoded directly. This retiles it into an encoder-friendly
// outW x outH NV12 2x2 mosaic on the CPU (idle cores) instead of the Adreno (contended by the UI).
//
// Layout is fully parameterized so the Java caller passes the SAME geometry GpuMosaicRecorder
// uses (per-profile strip offsets + per-quadrant flips), guaranteeing visual parity:
//   - srcXoff[q]  : source X (px) where the fisheye for output quadrant q begins
//   - flipX[q]    : mirror that quadrant horizontally
//   - flipY[q]    : mirror that quadrant vertically
// Output quadrants are the fixed 2x2 grid in order q = {0:TL, 1:TR, 2:BL, 3:BR}.
//
// NV21 stores chroma interleaved (V,U); NV12 wants (U,V) — every chroma write swaps the pair.
// Each fisheye is (panoW/4 x panoH); it is nearest-neighbour scaled to each (outW/2 x outH/2)
// output quadrant so resolutionScale (75/50) works. When the sizes match (scale 100, no flipX)
// the Y plane is a row memcpy and the chroma plane uses a NEON deinterleave-swap fast path.

#include <jni.h>
#include <android/log.h>
#include <arm_neon.h>
#include <cstdint>
#include <cstring>
#include <time.h>
#include <thread>

#define TAG "PanoProcessor"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

namespace {

// Output quadrant origins in the 2x2 grid, in {TL,TR,BL,BR} order, as (x,y) multiples of (qw,qh).
constexpr int QUAD_OX[4] = {0, 1, 0, 1};
constexpr int QUAD_OY[4] = {0, 0, 1, 1};

// Copy one source fisheye (sw x sh at src column sxOff) into one output quadrant (qw x qh at
// dst origin dox,doy), nearest-neighbour scaled, with optional per-axis flip. Y (luma) plane.
inline void copyQuadrantY(const uint8_t* src, int panoW,
                          uint8_t* dst, int outW,
                          int sxOff, int sw, int sh,
                          int dox, int doy, int qw, int qh,
                          bool flipX, bool flipY) {
    const bool identity = (qw == sw && qh == sh);
    if (identity && !flipX) {
        // Fast path: straight row copy (optionally bottom-up for flipY).
        for (int dy = 0; dy < qh; dy++) {
            int sy = flipY ? (sh - 1 - dy) : dy;
            const uint8_t* srow = src + (size_t)sy * panoW + sxOff;
            uint8_t* drow = dst + (size_t)(doy + dy) * outW + dox;
            memcpy(drow, srow, (size_t)qw);
        }
        return;
    }
    for (int dy = 0; dy < qh; dy++) {
        int sy = (qh == sh) ? dy : (dy * sh) / qh;
        if (flipY) sy = sh - 1 - sy;
        const uint8_t* srow = src + (size_t)sy * panoW + sxOff;
        uint8_t* drow = dst + (size_t)(doy + dy) * outW + dox;
        for (int dx = 0; dx < qw; dx++) {
            int sx = (qw == sw) ? dx : (dx * sw) / qw;
            if (flipX) sx = sw - 1 - sx;
            drow[dx] = srow[sx];
        }
    }
}

// Copy one source fisheye chroma block into one output quadrant chroma block, NV21(V,U) -> NV12(U,V).
// Chroma planes are half-height; widths equal the luma widths (interleaved pairs per 2 luma px).
inline void copyQuadrantC(const uint8_t* srcC, int panoW,
                          uint8_t* dstC, int outW,
                          int sxOff, int sw, int scH,
                          int dox, int doy, int qw, int qcH,
                          bool flipX, bool flipY) {
    const bool identity = (qw == sw && qcH == scH);
    if (identity && !flipX) {
        for (int dy = 0; dy < qcH; dy++) {
            int sy = flipY ? (scH - 1 - dy) : dy;
            const uint8_t* srow = srcC + (size_t)sy * panoW + sxOff;
            uint8_t* drow = dstC + (size_t)(doy + dy) * outW + dox;
            // NEON: load V,U interleaved, store U,V interleaved (swap the two lanes).
            int c = 0;
            for (; c + 16 <= qw; c += 16) {
                uint8x8x2_t vu = vld2_u8(srow + c);   // vu.val[0]=V, vu.val[1]=U
                uint8x8x2_t uv;
                uv.val[0] = vu.val[1];                // U
                uv.val[1] = vu.val[0];                // V
                vst2_u8(drow + c, uv);
            }
            for (; c < qw; c += 2) {
                drow[c]     = srow[c + 1];            // U
                drow[c + 1] = srow[c];                // V
            }
        }
        return;
    }
    for (int dy = 0; dy < qcH; dy++) {
        int sy = (qcH == scH) ? dy : (dy * scH) / qcH;
        if (flipY) sy = scH - 1 - sy;
        const uint8_t* srow = srcC + (size_t)sy * panoW + sxOff;
        uint8_t* drow = dstC + (size_t)(doy + dy) * outW + dox;
        for (int dx = 0; dx < qw; dx += 2) {
            int px = (qw == sw) ? dx : ((dx * sw) / qw) & ~1;  // keep on a chroma pair boundary
            if (flipX) px = sw - 2 - px;
            drow[dx]     = srow[px + 1];              // U
            drow[dx + 1] = srow[px];                  // V
        }
    }
}

// ---- Fisheye dewarp (division model), exact port of GpuMosaicRecorder.rectifyTile ----
// local tile coord (tx,ty) in 0..1 -> source cam UV in 0..1 (clamped). Identity at k1==k2==0.
inline void rectifyTile(float tx, float ty, float k1, float k2, float aspect,
                        float& u, float& v) {
    float nx = tx * 2.0f - 1.0f;
    float ny = ty * 2.0f - 1.0f;
    float nyA = ny * aspect;
    float r2 = nx * nx + nyA * nyA;
    float r4 = r2 * r2;
    float invDenom = 1.0f / (1.0f + k1 * r2 + k2 * r4);
    float aspect2 = aspect * aspect;
    float aspect4 = aspect2 * aspect2;
    float zoom = 1.0f + k1 * aspect2 + k2 * aspect4;
    float sax = (nx * invDenom) * zoom;
    float say = (nyA * invDenom) * zoom;
    u = sax * 0.5f + 0.5f;
    v = (say / aspect) * 0.5f + 0.5f;
    u = u < 0.0f ? 0.0f : (u > 1.0f ? 1.0f : u);
    v = v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

// ---- Precomputed remap LUT (the dewarp mapping is constant per recording) ----
// rectifyTile + the bilinear index math depend only on (tx,ty,k1,k2,aspect,grid). Recomputing
// them per pixel every frame (incl. a 1/x reciprocal over ~4.9M samples) was the ~2 fps bottleneck.
// Precompute (x0,y0,ax,ay + edge step) once per (geometry, k1/k2/aspect, flip), then make the
// per-frame loop a pure integer Q8/Q16 4-tap gather — no float, no division. The integer gather is
// also immune to the fast-math gather miscompile that produced the "stripes", so NEON is safe again.
struct LutEntry {
    uint16_t x0, y0;          // source base sample (column index / row)
    uint8_t  ax, ay;          // Q8 bilinear weights (frac * 256, clamped 0..255)
    uint8_t  xstep, ystep;    // 0/1 — bakes the right/bottom edge clamp in (x1 = x0 + xstep)
};  // 8 bytes, no padding

struct LutSet { LutEntry* y = nullptr; LutEntry* c = nullptr; };

struct LutCache {
    uint64_t sig = 0;                      // geometry + k1/k2/aspect signature (NOT flips)
    int qw = 0, qh = 0, qcH = 0;           // output quadrant dims (Y) + chroma rows
    int sw = 0, sh = 0, swc = 0, scH = 0;  // source fisheye grids (Y / chroma)
    LutSet byFlip[4];                      // index = (flipY<<1)|flipX, built lazily
};
static LutCache g_lut;

static uint64_t fbits(float f) { uint32_t b; memcpy(&b, &f, 4); return b; }

// 64-bit FNV-1a over the params that change the LUT contents. Flips are excluded — flip combos are
// cached per slot, so a flip change only builds a new slot instead of rebuilding everything.
static uint64_t computeSig(float k1, float k2, float aspect,
                           int panoW, int panoH, int outW, int outH) {
    uint64_t h = 1469598103934665603ULL;
    uint64_t words[7] = { fbits(k1), fbits(k2), fbits(aspect),
                          (uint64_t)panoW, (uint64_t)panoH, (uint64_t)outW, (uint64_t)outH };
    for (uint64_t w : words) { h ^= w; h *= 1099511628211ULL; }
    return h;
}

static void freeLutCache() {
    for (auto& s : g_lut.byFlip) {
        delete[] s.y; s.y = nullptr;
        delete[] s.c; s.c = nullptr;
    }
}

// Build one plane's LUT: nx samples wide, ny rows; source grid gw x gh; tx/ty = (i+0.5)/N with flip.
// Runs once per (sig, flip) change on the worker thread — precise FP for parity, speed irrelevant.
static LutEntry* buildPlaneLut(int nx, int ny, int gw, int gh,
                               bool flipX, bool flipY, float k1, float k2, float aspect) {
    LutEntry* lut = new LutEntry[(size_t)nx * ny];
    for (int iy = 0; iy < ny; iy++) {
        float ty = (iy + 0.5f) / ny;
        if (flipY) ty = 1.0f - ty;
        LutEntry* row = lut + (size_t)iy * nx;
        for (int ix = 0; ix < nx; ix++) {
            float tx = (ix + 0.5f) / nx;
            if (flipX) tx = 1.0f - tx;
            float u, v;
            rectifyTile(tx, ty, k1, k2, aspect, u, v);
            float fx = u * (gw - 1);
            float fy = v * (gh - 1);
            int x0 = (int)fx, y0 = (int)fy;
            int ax = (int)((fx - x0) * 256.0f + 0.5f);
            int ay = (int)((fy - y0) * 256.0f + 0.5f);
            if (ax > 255) ax = 255; else if (ax < 0) ax = 0;
            if (ay > 255) ay = 255; else if (ay < 0) ay = 0;
            LutEntry& e = row[ix];
            e.x0 = (uint16_t)x0;
            e.y0 = (uint16_t)y0;
            e.ax = (uint8_t)ax;
            e.ay = (uint8_t)ay;
            e.xstep = (uint8_t)((x0 + 1 < gw) ? 1 : 0);
            e.ystep = (uint8_t)((y0 + 1 < gh) ? 1 : 0);
        }
    }
    return lut;
}

// Integer Q8/Q16 4-tap gather, Y plane. sxOff folds in the per-quadrant source column.
static void gatherQuadrantY(const uint8_t* src, int panoW, uint8_t* dst, int outW,
                            int sxOff, int dox, int doy, int qw, int qh, const LutEntry* lut) {
    for (int dy = 0; dy < qh; dy++) {
        uint8_t* drow = dst + (size_t)(doy + dy) * outW + dox;
        const LutEntry* lrow = lut + (size_t)dy * qw;
        for (int dx = 0; dx < qw; dx++) {
            const LutEntry e = lrow[dx];
            const uint8_t* r0 = src + (size_t)e.y0 * panoW + sxOff + e.x0;
            const uint8_t* r1 = r0 + (size_t)e.ystep * panoW;
            uint32_t top = (uint32_t)r0[0] * (256u - e.ax) + (uint32_t)r0[e.xstep] * e.ax;
            uint32_t bot = (uint32_t)r1[0] * (256u - e.ax) + (uint32_t)r1[e.xstep] * e.ax;
            drow[dx] = (uint8_t)((top * (256u - e.ay) + bot * e.ay + (1u << 15)) >> 16);
        }
    }
}

// Integer 4-tap gather, chroma. byteStep 2 (NV21 V,U interleaved); writes NV12 U,V.
static void gatherQuadrantC(const uint8_t* srcC, int panoW, uint8_t* dstC, int outW,
                            int sxOff, int dox, int doy, int qw, int qcH, const LutEntry* lut) {
    const int nx = qw / 2;
    for (int dy = 0; dy < qcH; dy++) {
        uint8_t* drow = dstC + (size_t)(doy + dy) * outW + dox;
        const LutEntry* lrow = lut + (size_t)dy * nx;
        for (int sx = 0; sx < nx; sx++) {
            const LutEntry e = lrow[sx];
            const int xs = e.x0 * 2, xst = (e.x0 + e.xstep) * 2;
            const uint8_t* r0 = srcC + (size_t)e.y0 * panoW + sxOff;   // V at +0, U at +1
            const uint8_t* r1 = r0 + (size_t)e.ystep * panoW;
            uint32_t vtop = (uint32_t)r0[xs] * (256u - e.ax) + (uint32_t)r0[xst] * e.ax;
            uint32_t vbot = (uint32_t)r1[xs] * (256u - e.ax) + (uint32_t)r1[xst] * e.ax;
            uint32_t utop = (uint32_t)r0[xs + 1] * (256u - e.ax) + (uint32_t)r0[xst + 1] * e.ax;
            uint32_t ubot = (uint32_t)r1[xs + 1] * (256u - e.ax) + (uint32_t)r1[xst + 1] * e.ax;
            uint8_t V = (uint8_t)((vtop * (256u - e.ay) + vbot * e.ay + (1u << 15)) >> 16);
            uint8_t U = (uint8_t)((utop * (256u - e.ay) + ubot * e.ay + (1u << 15)) >> 16);
            const int dx = sx * 2;
            drow[dx]     = U;   // NV12 U
            drow[dx + 1] = V;   // NV12 V
        }
    }
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_overdrive_app_camera_NativePanoProcessor_tileNv21ToNv12(
        JNIEnv* env, jclass,
        jobject srcBuf, jint panoW, jint panoH,
        jobject dstBuf, jint outW, jint outH,
        jintArray srcXoffArr, jintArray flipXArr, jintArray flipYArr) {
    auto* src = (uint8_t*)env->GetDirectBufferAddress(srcBuf);
    auto* dst = (uint8_t*)env->GetDirectBufferAddress(dstBuf);
    if (!src || !dst) { LOGE("tileNv21ToNv12: null direct buffer"); return; }

    jint sxOff[4], fx[4], fy[4];
    env->GetIntArrayRegion(srcXoffArr, 0, 4, sxOff);
    env->GetIntArrayRegion(flipXArr, 0, 4, fx);
    env->GetIntArrayRegion(flipYArr, 0, 4, fy);

    const int sw = panoW / 4;          // one fisheye width
    const int sh = panoH;              // one fisheye height
    const int qw = outW / 2;           // one output quadrant width
    const int qh = outH / 2;           // one output quadrant height

    // Y plane.
    for (int q = 0; q < 4; q++) {
        copyQuadrantY(src, panoW, dst, outW,
                      sxOff[q], sw, sh,
                      QUAD_OX[q] * qw, QUAD_OY[q] * qh, qw, qh,
                      fx[q] != 0, fy[q] != 0);
    }

    // Chroma plane: source VU starts after the Y plane (panoW*panoH); dst UV after outW*outH.
    const uint8_t* srcC = src + (size_t)panoW * panoH;
    uint8_t* dstC = dst + (size_t)outW * outH;
    const int scH = sh / 2;            // source chroma rows for one fisheye
    const int qcH = qh / 2;            // dst chroma rows for one quadrant
    for (int q = 0; q < 4; q++) {
        copyQuadrantC(srcC, panoW, dstC, outW,
                      sxOff[q], sw, scH,
                      QUAD_OX[q] * qw, QUAD_OY[q] * qcH, qw, qcH,
                      fx[q] != 0, fy[q] != 0);
    }
}

// Tile + fisheye dewarp in one pass (division model, bilinear). k1/k2 from rectifyStrength,
// aspect = tile height/width (0.75 Seal). k1==k2==0 falls back to the plain tiler upstream.
extern "C" JNIEXPORT void JNICALL
Java_com_overdrive_app_camera_NativePanoProcessor_tileDewarpNv21ToNv12(
        JNIEnv* env, jclass,
        jobject srcBuf, jint panoW, jint panoH,
        jobject dstBuf, jint outW, jint outH,
        jintArray srcXoffArr, jintArray flipXArr, jintArray flipYArr,
        jfloat k1, jfloat k2, jfloat aspect) {
    auto* src = (uint8_t*)env->GetDirectBufferAddress(srcBuf);
    auto* dst = (uint8_t*)env->GetDirectBufferAddress(dstBuf);
    if (!src || !dst) { LOGE("tileDewarpNv21ToNv12: null direct buffer"); return; }

    jint sxOff[4], fx[4], fy[4];
    env->GetIntArrayRegion(srcXoffArr, 0, 4, sxOff);
    env->GetIntArrayRegion(flipXArr, 0, 4, fx);
    env->GetIntArrayRegion(flipYArr, 0, 4, fy);

    const int sw = panoW / 4, sh = panoH;
    const int qw = outW / 2, qh = outH / 2;
    const int swc = sw / 2, scH = sh / 2, qcH = qh / 2;

    // Rebuild the LUT cache when geometry / strength changed (a rectifyStrength change arrives as
    // new k1/k2 -> new sig). Flip combos are cached per slot and built lazily below.
    const uint64_t sig = computeSig(k1, k2, aspect, panoW, panoH, outW, outH);
    if (g_lut.sig != sig) {
        freeLutCache();
        g_lut.sig = sig;
        g_lut.qw = qw; g_lut.qh = qh; g_lut.qcH = qcH;
        g_lut.sw = sw; g_lut.sh = sh; g_lut.swc = swc; g_lut.scH = scH;
    }

    const uint8_t* srcC = src + (size_t)panoW * panoH;
    uint8_t* dstC = dst + (size_t)outW * outH;

    // Build each distinct flip combo's LUTs (Y + chroma together) once, serially. Lazy/cached.
    for (int q = 0; q < 4; q++) {
        const int fc = ((fy[q] != 0) ? 2 : 0) | ((fx[q] != 0) ? 1 : 0);
        if (g_lut.byFlip[fc].y == nullptr) {
            struct timespec t0{}, t1{};
            clock_gettime(CLOCK_MONOTONIC, &t0);
            g_lut.byFlip[fc].y = buildPlaneLut(qw, qh, sw, sh, fx[q] != 0, fy[q] != 0, k1, k2, aspect);
            g_lut.byFlip[fc].c = buildPlaneLut(qw / 2, qcH, swc, scH, fx[q] != 0, fy[q] != 0, k1, k2, aspect);
            clock_gettime(CLOCK_MONOTONIC, &t1);
            long ms = (t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_nsec - t0.tv_nsec) / 1000000;
            LOGI("dewarp LUT built (flip=%d k1=%.4f k2=%.4f) in %ld ms", fc, k1, k2, ms);
        }
    }

    // Gather the 4 quadrants in parallel — each writes a DISJOINT dst region (Y + chroma), src and
    // the LUTs are read-only. The scalar gather is cache-bound (~110 ms single-threaded for the full
    // frame); splitting it 4 ways brings it well under the 50 ms / 20 fps budget. One worker stays on
    // the calling (recorder) thread so we only spawn 3.
    auto doQuadrant = [&](int q) {
        const int fc = ((fy[q] != 0) ? 2 : 0) | ((fx[q] != 0) ? 1 : 0);
        gatherQuadrantY(src, panoW, dst, outW, sxOff[q],
                        QUAD_OX[q] * qw, QUAD_OY[q] * qh, qw, qh, g_lut.byFlip[fc].y);
        gatherQuadrantC(srcC, panoW, dstC, outW, sxOff[q],
                        QUAD_OX[q] * qw, QUAD_OY[q] * qcH, qw, qcH, g_lut.byFlip[fc].c);
    };
    std::thread t1(doQuadrant, 1), t2(doQuadrant, 2), t3(doQuadrant, 3);
    doQuadrant(0);
    t1.join(); t2.join(); t3.join();
}

// Alpha-blend an ow x oh ARGB (0xAARRGGBB) overlay onto the top dstH rows of an NV12 frame,
// stretched to w x dstH. RGB->YUV BT.601. dstY0/dstH must be even.
extern "C" JNIEXPORT void JNICALL
Java_com_overdrive_app_camera_NativePanoProcessor_blitOverlayNv12(
        JNIEnv* env, jclass,
        jobject dstBuf, jint w, jint h,
        jintArray argbArr, jint ow, jint oh, jint dstY0, jint dstH) {
    auto* dst = (uint8_t*)env->GetDirectBufferAddress(dstBuf);
    if (!dst) { LOGE("blitOverlayNv12: null direct buffer"); return; }
    jint* argb = env->GetIntArrayElements(argbArr, nullptr);
    if (!argb) return;
    uint8_t* Y = dst;
    uint8_t* UV = dst + (size_t)w * h;
    for (int dy = 0; dy < dstH; dy++) {
        int sy = (dy * oh) / dstH;
        int oy = dstY0 + dy;
        for (int dx = 0; dx < w; dx++) {
            int sx = (dx * ow) / w;
            uint32_t p = (uint32_t)argb[(size_t)sy * ow + sx];
            int a = (p >> 24) & 0xff;
            if (a == 0) continue;
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            int yv = (77 * r + 150 * g + 29 * b) >> 8;
            int uu = (((-43 * r - 85 * g + 128 * b) >> 8) + 128);
            int vv = (((128 * r - 107 * g - 21 * b) >> 8) + 128);
            uint8_t* yp = Y + (size_t)oy * w + dx;
            *yp = (uint8_t)((*yp * (255 - a) + yv * a) / 255);
            if ((dx & 1) == 0 && (dy & 1) == 0) {
                uint8_t* up = UV + (size_t)(oy / 2) * w + (dx & ~1);  // NV12: U,V
                up[0] = (uint8_t)((up[0] * (255 - a) + uu * a) / 255);
                up[1] = (uint8_t)((up[1] * (255 - a) + vv * a) / 255);
            }
        }
    }
    env->ReleaseIntArrayElements(argbArr, argb, JNI_ABORT);
}
