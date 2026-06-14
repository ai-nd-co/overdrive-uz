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

// Bilinear sample of one byte channel in a strided plane. (sxOff,base col) + sample grid (gw x gh).
inline uint8_t bilinear(const uint8_t* plane, int stride, int colByteOff, int byteStep,
                        int gw, int gh, float u, float v) {
    float fx = u * (gw - 1);
    float fy = v * (gh - 1);
    int x0 = (int)fx, y0 = (int)fy;
    int x1 = x0 + 1 < gw ? x0 + 1 : x0;
    int y1 = y0 + 1 < gh ? y0 + 1 : y0;
    float ax = fx - x0, ay = fy - y0;
    const uint8_t* r0 = plane + (size_t)y0 * stride + colByteOff;
    const uint8_t* r1 = plane + (size_t)y1 * stride + colByteOff;
    float top = r0[x0 * byteStep] * (1.0f - ax) + r0[x1 * byteStep] * ax;
    float bot = r1[x0 * byteStep] * (1.0f - ax) + r1[x1 * byteStep] * ax;
    return (uint8_t)(top * (1.0f - ay) + bot * ay + 0.5f);
}

// Dewarp one fisheye into one output quadrant. Y plane (8bpp).
inline void dewarpQuadrantY(const uint8_t* src, int panoW,
                            uint8_t* dst, int outW,
                            int sxOff, int sw, int sh,
                            int dox, int doy, int qw, int qh,
                            bool flipX, bool flipY, float k1, float k2, float aspect) {
    for (int dy = 0; dy < qh; dy++) {
        uint8_t* drow = dst + (size_t)(doy + dy) * outW + dox;
        float ty = (dy + 0.5f) / qh;
        if (flipY) ty = 1.0f - ty;
        for (int dx = 0; dx < qw; dx++) {
            float tx = (dx + 0.5f) / qw;
            if (flipX) tx = 1.0f - tx;
            float u, v;
            rectifyTile(tx, ty, k1, k2, aspect, u, v);
            drow[dx] = bilinear(src, panoW, sxOff, 1, sw, sh, u, v);
        }
    }
}

// Dewarp one fisheye chroma block into one output quadrant. NV21(V,U) -> NV12(U,V).
inline void dewarpQuadrantC(const uint8_t* srcC, int panoW,
                            uint8_t* dstC, int outW,
                            int sxOff, int sw, int scH,
                            int dox, int doy, int qw, int qcH,
                            bool flipX, bool flipY, float k1, float k2, float aspect) {
    const int swc = sw / 2;  // chroma samples (pairs) per camera column
    for (int dy = 0; dy < qcH; dy++) {
        uint8_t* drow = dstC + (size_t)(doy + dy) * outW + dox;
        float ty = (dy + 0.5f) / qcH;
        if (flipY) ty = 1.0f - ty;
        for (int dx = 0; dx < qw; dx += 2) {
            float tx = (dx * 0.5f + 0.5f) / (qw * 0.5f);
            if (flipX) tx = 1.0f - tx;
            float u, v;
            rectifyTile(tx, ty, k1, k2, aspect, u, v);
            // NV21 interleaved (V,U): V at even byte, U at odd. byteStep=2 per sample.
            uint8_t vV = bilinear(srcC, panoW, sxOff + 0, 2, swc, scH, u, v);
            uint8_t vU = bilinear(srcC, panoW, sxOff + 1, 2, swc, scH, u, v);
            drow[dx]     = vU;  // NV12 U
            drow[dx + 1] = vV;  // NV12 V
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
    for (int q = 0; q < 4; q++) {
        dewarpQuadrantY(src, panoW, dst, outW, sxOff[q], sw, sh,
                        QUAD_OX[q] * qw, QUAD_OY[q] * qh, qw, qh,
                        fx[q] != 0, fy[q] != 0, k1, k2, aspect);
    }
    const uint8_t* srcC = src + (size_t)panoW * panoH;
    uint8_t* dstC = dst + (size_t)outW * outH;
    const int scH = sh / 2, qcH = qh / 2;
    for (int q = 0; q < 4; q++) {
        dewarpQuadrantC(srcC, panoW, dstC, outW, sxOff[q], sw, scH,
                        QUAD_OX[q] * qw, QUAD_OY[q] * qcH, qw, qcH,
                        fx[q] != 0, fy[q] != 0, k1, k2, aspect);
    }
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
