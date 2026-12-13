//
// Created by eszdman on 21.11.2026.
//

#include "BurstPipeline.hpp"
#include "../../halfConvert.h"
#include <cmath>

namespace photon::esd4d {
namespace {
class PackReference final : public BurstNode {
    void run(BurstState&) override;
};
} // namespace

void PackReference::run(BurstState& state) {
    const auto& frame = state.frames.front();
    auto& reference = state.reference;
    reference.exposure = frame.exposure();
    reference.quads = packBayer(state.options.sensor, frame.pixels, frame.format, reference.exposure);
    reference.guide = kernelLuma(state.result.geometry, reference.quads);
}

void refreshRepairedReference(PackedReference& reference, const Sensor& sensor, const Geometry& g,
                              const BurstFrame& frame, const std::vector<std::size_t>& repairedSites) {
    // Interior sites have exactly one packed lane, including shifted CFAs. Patch it
    // directly instead of repacking the entire reference after a sparse repair.
    const int width = sensor.width, packedWidth = g.rawHalfWidth + g.shiftX;
    for (auto site : repairedSites) {
        const int x = (int(site % width) + g.shiftX) / 2;
        const int y = (int(site / width) + g.shiftY) / 2;
        auto* quad = &reference.quads[2 * (size_t(y) * packedWidth + x)];
        const int row = (int(site / width) + g.shiftY) & 1;
        const int shift = ((int(site % width) + g.shiftX) & 1) * 16;
        auto bits = frame.pixels[site];
        if (reference.exposure != 1)
            bits = f32ToF16(halfValue(bits) * reference.exposure);
        quad[row] = (quad[row] & ~(0xffffu << shift)) | (uint32_t(bits) << shift);
        float sum = 0;
        for (int c = 0; c < 4; ++c)
            sum += halfValue(uint16_t(quad[c / 2] >> (16 * (c % 2))));
        reference.guide[size_t(y) * kernelLumaWidth(g) + x] = halfValue(f32ToF16(std::sqrt(sum * .25f)));
    }
}

PHOTON_NODE(PackReference, ());
} // namespace photon::esd4d
