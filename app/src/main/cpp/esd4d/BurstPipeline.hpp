#pragma once

#include "BurstAlignment.hpp"
#include "framework/kompute/KomputePipeline.hpp"

namespace photon::esd4d {

struct PackedReference {
    float exposure = 1;
    PackedQuads quads;
    std::vector<float> guide;
};

struct BurstState {
    gpu::ComputeContext& context;
    const BurstOptions& options;
    std::vector<BurstFrame>& frames;
    bool useHalide;
    BurstResult result{};
    PackedReference reference;
    // The Halide worker repairs alternates after decode and before matching.
    FrameRepair repairFrame;
    std::optional<BurstAlignment> alignment;

    void mark(const char* name) const {
        if (options.timings) options.timings->mark(name);
    }
};

using BurstGraph = gpu::KomputePipeline<BurstState>;
using BurstNode = gpu::KomputeNode<BurstState>;

namespace node {
#include "BurstNodeCatalog.inc"
}

void refreshRepairedReference(PackedReference&, const Sensor&, const Geometry&, const BurstFrame&,
                             const std::vector<std::size_t>& repairedSites);

} // namespace photon::esd4d
