#include "image/vision_iqa.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>

namespace va_native {

IqaMetrics evaluate8x8TilesRgbWithConfig(
    const uint8_t* rgb,
    int width,
    int height,
    const IqaConfig& cfg
) {
    IqaMetrics out{};
    if (!rgb || width < 16 || height < 16) return out;

    constexpr int kGrid = 8;
    const int tileW = width / kGrid;
    const int tileH = height / kGrid;
    if (tileW < 2 || tileH < 2) return out;

    const bool useRoi = (cfg.roiX1 > cfg.roiX0) && (cfg.roiY1 > cfg.roiY0) &&
                        (cfg.roiX0 >= 0) && (cfg.roiY0 >= 0) &&
                        (cfg.roiX1 <= width) && (cfg.roiY1 <= height);

    std::array<float, kGrid * kGrid> activeSharpness{};
    std::array<uint8_t, kGrid * kGrid> tileOccluded{};
    double globalLumaSum = 0.0;
    double globalRSum = 0.0;
    double globalGSum = 0.0;
    double globalBSum = 0.0;
    size_t totalSampled = 0;
    int darkTiles = 0;
    int glareTiles = 0;
    int activeCount = 0;

    const int lapStep = std::max(1, std::min(width, height) / std::max(1, cfg.lapStepDivisor));
    const int maxMargin = std::max(1, std::min(tileW, tileH) / 2 - 1);
    const int margin = std::min(lapStep, maxMargin);
    const int sampleStride = std::max(2, lapStep);
    const size_t rowStrideBytes = static_cast<size_t>(width) * 3u;
    const size_t marginBytes = static_cast<size_t>(margin) * 3u;

    for (int ty = 0; ty < kGrid; ++ty) {
        const int tileTop = ty * tileH;
        const int tileBot = (ty + 1) * tileH;
        for (int tx = 0; tx < kGrid; ++tx) {
            const int tileLeft = tx * tileW;
            const int tileRight = (tx + 1) * tileW;
            if (useRoi && (tileRight <= cfg.roiX0 || tileLeft >= cfg.roiX1 ||
                           tileBot <= cfg.roiY0 || tileTop >= cfg.roiY1)) {
                continue;
            }
            const int x0 = tileLeft + margin;
            const int y0 = tileTop + margin;
            const int x1 = tileRight - margin;
            const int y1 = tileBot - margin;

            double tileLuma = 0.0;
            double tileR = 0.0;
            double tileG = 0.0;
            double tileB = 0.0;
            double gradSum = 0.0;
            size_t count = 0;
            size_t glarePx = 0;

            for (int y = y0; y < y1; y += sampleStride) {
                const size_t rowOff = static_cast<size_t>(y) * rowStrideBytes;
                const size_t prevRow = static_cast<size_t>(y - margin) * rowStrideBytes;
                const size_t nextRow = static_cast<size_t>(y + margin) * rowStrideBytes;
                for (int x = x0; x < x1; x += sampleStride) {
                    const size_t colOff = static_cast<size_t>(x) * 3u;
                    const size_t idx = rowOff + colOff;
                    const int rVal = rgb[idx];
                    const int gVal = rgb[idx + 1];
                    const int bVal = rgb[idx + 2];
                    const int lum = (77 * rVal + 150 * gVal + 29 * bVal) >> 8;
                    const int lumL = (77 * rgb[idx - marginBytes] +
                                      150 * rgb[idx - marginBytes + 1] +
                                      29 * rgb[idx - marginBytes + 2]) >> 8;
                    const int lumR = (77 * rgb[idx + marginBytes] +
                                      150 * rgb[idx + marginBytes + 1] +
                                      29 * rgb[idx + marginBytes + 2]) >> 8;
                    const int lumU = (77 * rgb[prevRow + colOff] +
                                      150 * rgb[prevRow + colOff + 1] +
                                      29 * rgb[prevRow + colOff + 2]) >> 8;
                    const int lumD = (77 * rgb[nextRow + colOff] +
                                      150 * rgb[nextRow + colOff + 1] +
                                      29 * rgb[nextRow + colOff + 2]) >> 8;

                    const int lap = std::abs(4 * lum - lumL - lumR - lumU - lumD);
                    gradSum += static_cast<double>(lap);
                    tileLuma += static_cast<double>(lum);
                    tileR += static_cast<double>(rVal);
                    tileG += static_cast<double>(gVal);
                    tileB += static_cast<double>(bVal);
                    if (lum >= cfg.glareLumaThreshold) ++glarePx;
                    ++count;
                }
            }

            if (count > 0) {
                const double invCount = 1.0 / static_cast<double>(count);
                const float meanTileLuma = static_cast<float>(tileLuma * invCount);
                const float meanTileR = static_cast<float>(tileR * invCount);
                const float meanTileG = static_cast<float>(tileG * invCount);
                const float meanTileB = static_cast<float>(tileB * invCount);
                const float sharp = static_cast<float>(gradSum * invCount);
                if (meanTileLuma < cfg.darkLumaThreshold) ++darkTiles;
                if (static_cast<float>(glarePx) / static_cast<float>(count) > cfg.tileGlareFractionThreshold) ++glareTiles;
                const bool flatDarkOcclusion =
                    (sharp < cfg.flatDarkOcclusionSharpMax) && (meanTileLuma < cfg.flatDarkOcclusionLumaMax);
                const bool fingerGlowOcclusion =
                    (sharp < cfg.fingerOcclusionSharpMax) && (meanTileLuma < cfg.fingerOcclusionLumaMax) &&
                    (meanTileR > meanTileG * cfg.fingerOcclusionRedOverGreenMin) &&
                    (meanTileR > meanTileB * cfg.fingerOcclusionRedOverBlueMin);
                tileOccluded[ty * kGrid + tx] = (flatDarkOcclusion || fingerGlowOcclusion) ? 1u : 0u;
                activeSharpness[activeCount++] = sharp;
                globalLumaSum += tileLuma;
                globalRSum += tileR;
                globalGSum += tileG;
                globalBSum += tileB;
                totalSampled += count;
            }
        }
    }

    if (activeCount <= 0) return out;

    // Largest 4-connected cluster of occluded tiles (zero heap allocations).
    std::array<uint8_t, kGrid * kGrid> visited{};
    std::array<int, kGrid * kGrid> queue{};
    int maxCluster = 0;
    for (int start = 0; start < kGrid * kGrid; ++start) {
        if (!tileOccluded[start] || visited[start]) continue;
        int head = 0;
        int tail = 0;
        queue[tail++] = start;
        visited[start] = 1u;
        while (head < tail) {
            const int cur = queue[head++];
            const int cx = cur % kGrid;
            const int cy = cur / kGrid;
            const int neigh[4][2] = {{cx - 1, cy}, {cx + 1, cy}, {cx, cy - 1}, {cx, cy + 1}};
            for (const auto& nb : neigh) {
                if (nb[0] < 0 || nb[0] >= kGrid || nb[1] < 0 || nb[1] >= kGrid) continue;
                const int nid = nb[1] * kGrid + nb[0];
                if (tileOccluded[nid] && !visited[nid]) {
                    visited[nid] = 1u;
                    queue[tail++] = nid;
                }
            }
        }
        if (tail > maxCluster) maxCluster = tail;
    }

    std::sort(activeSharpness.begin(), activeSharpness.begin() + activeCount);
    const size_t p90Idx = static_cast<size_t>(
        std::clamp(cfg.sharpnessPercentile, 0.0f, 1.0f) * static_cast<float>(activeCount - 1)
    );
    const float denom = static_cast<float>(activeCount);
    out.laplacianP90 = activeSharpness[p90Idx];
    out.meanLuma = totalSampled > 0 ? static_cast<float>(globalLumaSum / static_cast<double>(totalSampled)) : 0.0f;
    out.darkTileRatio = static_cast<float>(darkTiles) / denom;
    out.glareTileRatio = static_cast<float>(glareTiles) / denom;
    out.occludedClusterRatio = static_cast<float>(maxCluster) / denom;
    if (totalSampled > 0 && out.meanLuma >= 1.0f) {
        const float meanR = static_cast<float>(globalRSum / static_cast<double>(totalSampled));
        const float meanG = static_cast<float>(globalGSum / static_cast<double>(totalSampled));
        const float meanB = static_cast<float>(globalBSum / static_cast<double>(totalSampled));
        const float maxDev = std::max(std::abs(meanR - meanG), std::abs(meanB - meanG));
        out.colorCastStrength = maxDev / std::max(out.meanLuma, 1.0f);
    }
    return out;
}

IqaMetrics evaluate8x8TilesRgb(
    const uint8_t* rgb,
    int width,
    int height,
    float darkLumaThreshold,
    int glareLumaThreshold
) {
    IqaConfig cfg;
    cfg.darkLumaThreshold = darkLumaThreshold;
    cfg.glareLumaThreshold = glareLumaThreshold;
    return evaluate8x8TilesRgbWithConfig(rgb, width, height, cfg);
}

bool evaluatePlacardEdgeGateRgb(
    const uint8_t* rgb,
    int width,
    int height
) {
    if (!rgb || width < 32 || height < 32) return false;

    constexpr int kCols = 8;
    constexpr int kRows = 6;
    const int tileW = width / kCols;
    const int tileH = height / kRows;
    if (tileW < 4 || tileH < 4) return false;

    const int step = (width >= 960 || height >= 960) ? 4 : 2;
    int activeEdgeTiles = 0;
    float maxTileEdge = 0.0f;

    for (int ty = 0; ty < kRows; ++ty) {
        const int y0 = std::max(step, ty * tileH);
        const int y1 = std::min(height - step, (ty + 1) * tileH);
        for (int tx = 0; tx < kCols; ++tx) {
            const int x0 = std::max(step, tx * tileW);
            const int x1 = std::min(width - step, (tx + 1) * tileW);

            double edgeSum = 0.0;
            int minLum = 255;
            int maxLum = 0;
            size_t cnt = 0;

            for (int y = y0; y < y1; y += step) {
                const size_t row = static_cast<size_t>(y) * static_cast<size_t>(width) * 3u;
                const size_t prevRow = static_cast<size_t>(y - step) * static_cast<size_t>(width) * 3u;
                const size_t nextRow = static_cast<size_t>(y + step) * static_cast<size_t>(width) * 3u;
                for (int x = x0; x < x1; x += step) {
                    const size_t col = static_cast<size_t>(x) * 3u;
                    const size_t idx = row + col;
                    const int lum = (77 * rgb[idx] + 150 * rgb[idx + 1] + 29 * rgb[idx + 2]) >> 8;
                    const int lumL = (77 * rgb[idx - step * 3] + 150 * rgb[idx - step * 3 + 1] + 29 * rgb[idx - step * 3 + 2]) >> 8;
                    const int lumR = (77 * rgb[idx + step * 3] + 150 * rgb[idx + step * 3 + 1] + 29 * rgb[idx + step * 3 + 2]) >> 8;
                    const int lumU = (77 * rgb[prevRow + col] + 150 * rgb[prevRow + col + 1] + 29 * rgb[prevRow + col + 2]) >> 8;
                    const int lumD = (77 * rgb[nextRow + col] + 150 * rgb[nextRow + col + 1] + 29 * rgb[nextRow + col + 2]) >> 8;

                    edgeSum += static_cast<double>(std::abs(lumR - lumL) + std::abs(lumD - lumU));
                    minLum = std::min(minLum, lum);
                    maxLum = std::max(maxLum, lum);
                    ++cnt;
                }
            }

            if (cnt > 0) {
                const float meanEdge = static_cast<float>(edgeSum / static_cast<double>(cnt));
                const int contrastRange = maxLum - minLum;
                maxTileEdge = std::max(maxTileEdge, meanEdge);
                if (meanEdge >= 14.0f && contrastRange >= 48) {
                    ++activeEdgeTiles;
                }
            }
        }
    }

    return activeEdgeTiles >= 2 || maxTileEdge >= 22.0f;
}

}  // namespace va_native
