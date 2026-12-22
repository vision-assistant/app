#include "image/vision_yuv_neon.h"

#include <cstddef>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace va_native {

namespace {

inline uint8_t clampU8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

#if defined(__aarch64__)
inline void yuv8x2ToRgb16Neon(
    const uint8x16_t yVec,
    const uint8x8_t u8,
    const uint8x8_t v8,
    uint8x16x3_t& outRgb
) {
    const uint8x8_t uLo8 = vzip1_u8(u8, u8);
    const uint8x8_t uHi8 = vzip2_u8(u8, u8);
    const uint8x8_t vLo8 = vzip1_u8(v8, v8);
    const uint8x8_t vHi8 = vzip2_u8(v8, v8);

    const int16x8_t c128 = vdupq_n_s16(128);
    const int16x8_t uLoS16 = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(uLo8)), c128);
    const int16x8_t uHiS16 = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(uHi8)), c128);
    const int16x8_t vLoS16 = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(vLo8)), c128);
    const int16x8_t vHiS16 = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(vHi8)), c128);

    const int16x8_t yLoS16 = vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(yVec)));
    const int16x8_t yHiS16 = vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(yVec)));

    const int16x4_t k359 = vdup_n_s16(359);
    const int16x4_t k88 = vdup_n_s16(88);
    const int16x4_t k183 = vdup_n_s16(183);
    const int16x4_t k454 = vdup_n_s16(454);

    auto convert8 = [&](int16x8_t y8, int16x8_t u8s, int16x8_t v8s, uint8x8_t& rOut, uint8x8_t& gOut, uint8x8_t& bOut) {
        const int16x4_t y0 = vget_low_s16(y8);
        const int16x4_t y1 = vget_high_s16(y8);
        const int16x4_t u0 = vget_low_s16(u8s);
        const int16x4_t u1 = vget_high_s16(u8s);
        const int16x4_t v0 = vget_low_s16(v8s);
        const int16x4_t v1 = vget_high_s16(v8s);

        const int32x4_t r0 = vaddq_s32(vmovl_s16(y0), vrshrq_n_s32(vmull_s16(v0, k359), 8));
        const int32x4_t r1 = vaddq_s32(vmovl_s16(y1), vrshrq_n_s32(vmull_s16(v1, k359), 8));
        const int32x4_t g0 = vsubq_s32(vmovl_s16(y0), vrshrq_n_s32(vmlal_s16(vmull_s16(u0, k88), v0, k183), 8));
        const int32x4_t g1 = vsubq_s32(vmovl_s16(y1), vrshrq_n_s32(vmlal_s16(vmull_s16(u1, k88), v1, k183), 8));
        const int32x4_t b0 = vaddq_s32(vmovl_s16(y0), vrshrq_n_s32(vmull_s16(u0, k454), 8));
        const int32x4_t b1 = vaddq_s32(vmovl_s16(y1), vrshrq_n_s32(vmull_s16(u1, k454), 8));

        rOut = vqmovun_s16(vcombine_s16(vqmovn_s32(r0), vqmovn_s32(r1)));
        gOut = vqmovun_s16(vcombine_s16(vqmovn_s32(g0), vqmovn_s32(g1)));
        bOut = vqmovun_s16(vcombine_s16(vqmovn_s32(b0), vqmovn_s32(b1)));
    };

    uint8x8_t rLo, gLo, bLo, rHi, gHi, bHi;
    convert8(yLoS16, uLoS16, vLoS16, rLo, gLo, bLo);
    convert8(yHiS16, uHiS16, vHiS16, rHi, gHi, bHi);

    outRgb.val[0] = vcombine_u8(rLo, rHi);
    outRgb.val[1] = vcombine_u8(gLo, gHi);
    outRgb.val[2] = vcombine_u8(bLo, bHi);
}
#endif

}  // namespace

void convertYuv420ToUprightRgb(
    const uint8_t* yPlane, int yRowStride,
    const uint8_t* uPlane, int uvRowStride, int uvPixelStride,
    const uint8_t* vPlane,
    int srcWidth, int srcHeight,
    int rotationDeg,
    uint8_t* dstRgb,
    int& outWidth, int& outHeight
) {
    const int rot = ((rotationDeg % 360) + 360) % 360;
    const bool swapDims = (rot == 90 || rot == 270);
    outWidth = swapDims ? srcHeight : srcWidth;
    outHeight = swapDims ? srcWidth : srcHeight;
    if (!yPlane || !uPlane || !vPlane || !dstRgb || srcWidth <= 0 || srcHeight <= 0) return;

    for (int sy = 0; sy < srcHeight; ++sy) {
        const uint8_t* yRow = yPlane + static_cast<size_t>(sy) * yRowStride;
        const int uvY = sy >> 1;
        const uint8_t* uRow = uPlane + static_cast<size_t>(uvY) * uvRowStride;
        const uint8_t* vRow = vPlane + static_cast<size_t>(uvY) * uvRowStride;
        int sx = 0;

#if defined(__aarch64__)
        if (uvPixelStride == 1 || uvPixelStride == 2) {
            const int neonLimit = (uvPixelStride == 2) ? (srcWidth - 18) : (srcWidth - 16);
            uint8_t scratch48[48];
            for (; sx <= neonLimit; sx += 16) {
                const uint8x16_t yVec = vld1q_u8(yRow + sx);
                uint8x8_t u8;
                uint8x8_t v8;
                const int uvOff = (sx >> 1) * uvPixelStride;
                if (uvPixelStride == 1) {
                    u8 = vld1_u8(uRow + uvOff);
                    v8 = vld1_u8(vRow + uvOff);
                } else {
                    u8 = vld2_u8(uRow + uvOff).val[0];
                    v8 = vld2_u8(vRow + uvOff).val[0];
                }
                uint8x16x3_t rgbVec;
                yuv8x2ToRgb16Neon(yVec, u8, v8, rgbVec);

                if (rot == 0) {
                    vst3q_u8(dstRgb + (static_cast<size_t>(sy) * outWidth + sx) * 3, rgbVec);
                } else if (rot == 180) {
                    uint8x16x3_t rev;
                    rev.val[0] = vrev64q_u8(rgbVec.val[0]);
                    rev.val[0] = vcombine_u8(vget_high_u8(rev.val[0]), vget_low_u8(rev.val[0]));
                    rev.val[1] = vrev64q_u8(rgbVec.val[1]);
                    rev.val[1] = vcombine_u8(vget_high_u8(rev.val[1]), vget_low_u8(rev.val[1]));
                    rev.val[2] = vrev64q_u8(rgbVec.val[2]);
                    rev.val[2] = vcombine_u8(vget_high_u8(rev.val[2]), vget_low_u8(rev.val[2]));
                    const int dy = srcHeight - 1 - sy;
                    const int dxStart = srcWidth - sx - 16;
                    vst3q_u8(dstRgb + (static_cast<size_t>(dy) * outWidth + dxStart) * 3, rev);
                } else {
                    vst3q_u8(scratch48, rgbVec);
                    const size_t rowStep = static_cast<size_t>(outWidth) * 3u;
                    if (rot == 90) {
                        const int dx = srcHeight - 1 - sy;
                        uint8_t* colPtr = dstRgb + (static_cast<size_t>(sx) * outWidth + dx) * 3u;
                        for (int k = 0; k < 16; ++k) {
                            colPtr[0] = scratch48[k * 3 + 0];
                            colPtr[1] = scratch48[k * 3 + 1];
                            colPtr[2] = scratch48[k * 3 + 2];
                            colPtr += rowStep;
                        }
                    } else {  // rot == 270
                        const int dx = sy;
                        uint8_t* colPtr = dstRgb + (static_cast<size_t>(srcWidth - 1 - sx) * outWidth + dx) * 3u;
                        for (int k = 0; k < 16; ++k) {
                            colPtr[0] = scratch48[k * 3 + 0];
                            colPtr[1] = scratch48[k * 3 + 1];
                            colPtr[2] = scratch48[k * 3 + 2];
                            colPtr -= rowStep;
                        }
                    }
                }
            }
        }
#endif

        for (; sx < srcWidth; ++sx) {
            const int uvOffset = (sx >> 1) * uvPixelStride;
            const int yVal = static_cast<int>(yRow[sx]);
            const int uVal = static_cast<int>(uRow[uvOffset]) - 128;
            const int vVal = static_cast<int>(vRow[uvOffset]) - 128;

            const int r = yVal + ((359 * vVal + 128) >> 8);
            const int g = yVal - ((88 * uVal + 183 * vVal + 128) >> 8);
            const int b = yVal + ((454 * uVal + 128) >> 8);

            int dx = sx;
            int dy = sy;
            if (rot == 90) {
                dx = srcHeight - 1 - sy;
                dy = sx;
            } else if (rot == 180) {
                dx = srcWidth - 1 - sx;
                dy = srcHeight - 1 - sy;
            } else if (rot == 270) {
                dx = sy;
                dy = srcWidth - 1 - sx;
            }

            uint8_t* dstPx = dstRgb + (static_cast<size_t>(dy) * outWidth + dx) * 3;
            dstPx[0] = clampU8(r);
            dstPx[1] = clampU8(g);
            dstPx[2] = clampU8(b);
        }
    }
}

}  // namespace va_native
