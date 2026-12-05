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
    ComputeContext& context;
    const BurstOptions& options;
    std::vector<BurstFrame>& frames;
    bool useHalide;
    BurstResult result{};
    PackedReference reference;
    std::optional<BurstAlignment> alignment;

    void mark(const char* name) const {
        if (options.timings) options.timings->mark(name);
    }
};

using BurstGraph = KomputePipeline<BurstState>;
BurstGraph buildBurstPipeline(const Esd4dTunables&);

class NormalizeFrames final : public KomputeNode<BurstState> {
    void run(BurstState&) override;
};
class PackReference final : public KomputeNode<BurstState> {
    void run(BurstState&) override;
};
void refreshRepairedReference(PackedReference&, const Sensor&, const Geometry&, const BurstFrame&,
                             const std::vector<std::size_t>& repairedSites);

} // namespace photon::esd4d
