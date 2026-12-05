#pragma once
#include <array>

struct AAssetManager;

namespace noise {
struct NetworkConfig {
    std::array<float, 2> darkPair;
    float memoryThreshold;
};

// The APK supplies its assets before the first prediction. Standalone replays
// bundle the same graph and weights as resources along with KernelNet.
const NetworkConfig& networkConfig(AAssetManager* assets = nullptr);
std::array<float, 2> predictLogPair(const std::array<float, 57>& features);
float predictQualityLogit(const std::array<float, 7>& evidence);
}
