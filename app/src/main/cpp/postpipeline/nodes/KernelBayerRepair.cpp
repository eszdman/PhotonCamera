#include "postpipeline/PostGraph.hpp"
#include "kernel_impulse_bayer.hpp"
#include <algorithm>

namespace photon::post {
namespace {
// Populates the pre-calibration CFA plane for the selected KernelNet denoiser.
class KernelBayerRepair final : public PostNode {
  public:
    void run(PostState&) override;
};
} // namespace

void KernelBayerRepair::run(PostState& s) {
    // A failed kernel inference falls back to ESD3D2 on the original Bayer.
    if (std::min(s.image.x, s.image.y) < 6 || !s.resolveKernelMap().memory) return;
    using Pass = shaders::kernel_impulse_bayer;
    auto repair = s.passes.useProgram<Pass>();
    repair.setVar(Pass::NoiseModel, {s.settings.noiseS, s.settings.noiseO});
    auto repaired = s.packedScalar(s.image);
    repair.bindInputs(Pass::InputBuffer(s.mergedBayer)).writeTo(repaired);
    s.mergedBayer = repaired;
}

PHOTON_NODE(KernelBayerRepair, ());
} // namespace photon::post
