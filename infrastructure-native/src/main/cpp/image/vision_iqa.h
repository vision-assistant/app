#pragma once

#include <cstdint>

namespace va_native {

struct IqaMetrics {
    float laplacianP90 = 0.0f;
    float meanLuma = 0.0f;
    float darkTileRatio = 0.0f;
    float glareTileRatio = 0.0f;
    float occludedClusterRatio = 0.0f;
    float colorCastStrength = 0.0f;
};

struct IqaConfig {
    int gridSize = 8;
    int lapStepDivisor = 480;
    float sharpnessPercentile = 0.90f;
    float darkLumaThreshold = 14.0f;
    int glareLumaThreshold = 252;
    float tileGlareFractionThreshold = 0.35f;
    float flatDarkOcclusionSharpMax = 2.8f;
    float flatDarkOcclusionLumaMax = 28.0f;
    float fingerOcclusionSharpMax = 3.5f;
    float fingerOcclusionLumaMax = 145.0f;
    float fingerOcclusionRedOverGreenMin = 1.32f;
    float fingerOcclusionRedOverBlueMin = 1.42f;
    int roiX0 = 0;
    int roiY0 = 0;
    int roiX1 = 0;
    int roiY1 = 0;
};

IqaMetrics evaluate8x8TilesRgbWithConfig(
    const uint8_t* rgb,
    int width,
    int height,
    const IqaConfig& cfg
);

IqaMetrics evaluate8x8TilesRgb(
    const uint8_t* rgb,
    int width,
    int height,
    float darkLumaThreshold,
    int glareLumaThreshold
);

bool evaluatePlacardEdgeGateRgb(
    const uint8_t* rgb,
    int width,
    int height
);

}  // namespace va_native
