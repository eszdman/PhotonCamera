#pragma once

#include "postpipeline/PostPipeline.hpp"

namespace photon::android {
// The context owns the Vulkan device. Release the mapped readback before it.
struct NativeJpeg {
    std::unique_ptr<esd4d::ComputeContext> context;
    post::SdrReadback base;
    post::SdrImage gain;
    float gainScale;
    float gainMax = 0;

    NativeJpeg(std::unique_ptr<esd4d::ComputeContext> ctx, post::SdrReadback pixels,
               post::SdrImage gainMap, float scale)
        : context(std::move(ctx)), base(std::move(pixels)), gain(std::move(gainMap)), gainScale(scale) {}
    static bool available();
    void writeBase(int fd, int quality, const std::vector<uint8_t>& app1) const;
    void normalizeGain();
};
} // namespace photon::android
