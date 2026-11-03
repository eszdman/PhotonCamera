#pragma once

#include "postpipeline/PostPipeline.hpp"

namespace photon::android {
// The context owns the Vulkan device. Release the mapped readback before it.
struct NativeFrame {
    std::unique_ptr<gpu::ComputeContext> context;
    post::SdrReadback base;
    post::SdrImage gain;
    float gainScale;
    float gainMax = 0;

    NativeFrame(std::unique_ptr<gpu::ComputeContext> ctx, post::SdrReadback pixels,
               post::SdrImage gainMap, float scale)
        : context(std::move(ctx)), base(std::move(pixels)), gain(std::move(gainMap)), gainScale(scale) {}
    void writeBase(int fd, int quality, const std::vector<uint8_t>& app1) const;
    void normalizeGain();
    bool tenBit() const { return base.tenBit; }
    const uint32_t* base8() const;

  private:
    mutable std::vector<uint32_t> base8Cache;
};
} // namespace photon::android
