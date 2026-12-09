#include "BurstPipeline.hpp"

namespace photon::esd4d {
namespace {
// Starts only the reference-pyramid builder (right after NormalizeFrames
// decoded the reference), so the build overlaps PackReference/EstimateNoise
// instead of the GenerateKernelMap window. Workers still start at
// StartAlignment with the final noise model. Skipped when hot-pixel repair
// is enabled: repair rewrites reference pixels, so the pyramid must be
// built from the repaired reference.
class PrebuildPyramid final : public BurstNode {
    void run(BurstState& state) override {
        if (!state.useHalide || state.options.tunables.enableHotPixelCorrection) return;
        state.alignment.emplace(state, mergeOrder(state.frames), true);
    }
};
} // namespace

PHOTON_NODE(PrebuildPyramid, ());
} // namespace photon::esd4d
