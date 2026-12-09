#pragma once
#include "postpipeline/PostPipeline.hpp"
#include <string>
namespace photon::post {
struct DngInput {
    Size size{};
    std::vector<uint16_t> pixels;
};
// Decode and apply DNG sensor metadata; leaves user-controlled processing settings intact.
DngInput loadDng(const std::string& path, PostPipelineSettings& settings, float noiseMultiplier);
}
