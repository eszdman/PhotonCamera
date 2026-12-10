#pragma once
#include "postpipeline/PostPipeline.hpp"
#include <string>
namespace photon::post {
struct DngInput {
    Size size{};
    int iso = 100;
    float layerMultiplier = 1;
    std::vector<uint16_t> pixels;
};
struct MergedDngProfile;
// Decode and apply DNG sensor metadata; leaves user-controlled processing settings intact.
DngInput loadDng(const std::string& path, PostPipelineSettings& settings, float noiseMultiplier,
                 bool readBurstExposure = false, MergedDngProfile* profile = nullptr);
}
