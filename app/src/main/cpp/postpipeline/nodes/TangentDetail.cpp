#include "postpipeline/PostGraph.hpp"
#include "tangent_impulse.hpp"
#include "tangent_impulse_scalar.hpp"
#include "tangent_gradient.hpp"
#include "tangent_tensor.hpp"
#include "tangent_guide.hpp"
#include "tangent_line.hpp"
#include "tangent_near.hpp"
#include "tangent_far.hpp"
#include "tangent_reconstruct.hpp"
#include <array>

namespace photon::post {
namespace {
class TangentDetail final : public PostNode {
    void run(PostState& s) override;
};
} // namespace

void TangentDetail::run(PostState& s) {
    using namespace shaders;
    if (s.settings.noiseS <= 0 && s.settings.noiseO <= 0) return;
    // The scalar model already describes the merge. With per-quad support,
    // each noise estimate divides the single-frame variance by its local count.
    const auto* support = s.validDenoiseSupport();
    const auto noise = s.settings.denoiseVariance(support);
    const auto clean = s.nextRgb();
    if (support) {
        const auto counts = s.uploadR32f(support->effective, {support->width, support->height});
        auto impulse = s.passes.useProgram<tangent_impulse>();
        impulse.setVar(tangent_impulse::NoiseModel, noise);
        impulse.setVar(tangent_impulse::SensorGain, s.settings.sensorGains());
        impulse.setVar(tangent_impulse::Shift, s.kernelOrigin);
        impulse.bindInputs(tangent_impulse::Source(s.rgb), tangent_impulse::Counts(counts)).writeTo(clean);
    } else {
        // Merged noise already accounts for the stack. No count sampler or dummy upload.
        auto impulse = s.passes.useProgram<tangent_impulse_scalar>();
        impulse.setVar(tangent_impulse_scalar::NoiseModel, noise);
        impulse.setVar(tangent_impulse_scalar::SensorGain, s.settings.sensorGains());
        impulse.bindInputs(tangent_impulse_scalar::Source(s.rgb)).writeTo(clean);
    }
    s.rgb = clean;

    // Keep clean for the final two-band reconstruction. Reuse the other RGB
    // buffer for the gradient, near pass and final output.
    const auto output = s.nextRgb();
    const auto guide = s.rgba(s.image);
    const auto scratch = s.rgba(s.image);
    s.passes.useProgram<tangent_gradient>().bindInputs(tangent_gradient::Source(clean)).writeTo(output);
    s.passes.useProgram<tangent_tensor>().bindInputs(tangent_tensor::Source(output)).writeTo(scratch);
    s.passes.useProgram<tangent_guide>().bindInputs(tangent_guide::Source(scratch)).writeTo(guide);

    s.passes.useProgram<tangent_line>()
        .bindInputs(tangent_line::Source(clean), tangent_line::Guide(guide)).writeTo(scratch);
    s.passes.useProgram<tangent_near>()
        .bindInputs(tangent_near::Source(scratch), tangent_near::Guide(guide)).writeTo(output);
    s.passes.useProgram<tangent_far>()
        .bindInputs(tangent_far::Source(output), tangent_far::Guide(guide)).writeTo(scratch);
    auto reconstruct = s.passes.useProgram<tangent_reconstruct>();
    reconstruct.setVar(tangent_reconstruct::LumaAlpha, s.settings.esd3d.luma);
    reconstruct.bindInputs(tangent_reconstruct::Source(scratch), tangent_reconstruct::Guide(guide),
                           tangent_reconstruct::Original(clean)).writeTo(output);
    s.rgb = output;
}

PHOTON_NODE(TangentDetail, ());
} // namespace photon::post
