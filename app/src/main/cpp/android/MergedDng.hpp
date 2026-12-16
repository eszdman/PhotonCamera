#pragma once
#include "DngInput.hpp"
#include <tinydng.h>

namespace photon::post {
// Own only copied color tags: never retain document-owned pointers after decoding a frame.
struct MergedDngProfile {
    tinydng_raw_info color{};
    std::string make, model, datetime, description, xmp;
    double aperture = 0, focalLength = 0;
    unsigned orientation = 1;
    int iso = 0;
    double exposure = 0;
    std::vector<float> gain; // Camera2 channel order. Empty if shading is already baked (ZIP).
};
// Camera2 video and DNG can both supply XYZ-to-camera matrices and a scene neutral.
void applyDngColor(const tinydng_raw_info& raw, PostPipelineSettings& settings);
void writeMergedDng(const std::string& path, const DngInput& merged, const PostPipelineSettings& settings,
                    MergedDngProfile& profile, double noiseS, double noiseO);
}
