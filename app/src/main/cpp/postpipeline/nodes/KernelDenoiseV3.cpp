#ifndef PHOTON_POST_KERNEL_DENOISE_V3
#define PHOTON_POST_KERNEL_DENOISE_V3
#include "framework/tuning/Annotations.hpp"

namespace photon::post {
struct PostState;
struct KernelDenoiseV3 {
    TUNABLE("Denoise", "kernelDenoise v3 pyramid bands", "Number of pyramid detail bands. Auto (0) uses all five; each successive band doubles the spatial scale.", 0, 5, 1)
    int colorScale = 0;

    TUNABLE("Denoise", "kernelDenoise v3 Wiener strength", "Fraction of the estimated luminance detail restored in the two finest bands", 0, 1, 0.05)
    float wienerStrength = 1.f;

    TUNABLE("Denoise", "kernelDenoise v3 low-frequency strength", "Noise power multiplier from the third band onward. Zero bypasses the broad bands.", 0, 8, 0.1)
    float lowFrequencyStrength = 1.f;

    TUNABLE_OPTION("Denoise", "kernelDenoise v3 fresh RAW map", "Generate kernels on the merged Bayer at post-merge noise. RGB captures use the available merge map.")
    bool freshMap = false;

    TUNABLE_OPTION("Denoise", "kernelDenoise v3 revised", "Use local fine-band evidence in shadows and sparse patch filtering where the burst lost support. Disable for the previous v3.")
    bool revised = true;

    void run(PostState&) const;
};
} // namespace photon::post
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "postpipeline/PostGraph.hpp"
#include "kernel_pyramid_quarter.hpp"
#include "kernel_pyramid_context.hpp"
#include "kernel_pyramid_predict.hpp"
#include "kernel_pyramid_down.hpp"
#include "kernel_pyramid_band.hpp"
#include "kernel_pyramid_restore.hpp"
#include <algorithm>
#include <array>
#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace photon::post {
void KernelDenoiseV3::run(PostState &s) const {
    const std::array<float, 2> noise{s.settings.noiseS, s.settings.noiseO};
    if (noise[0] == 0 && noise[1] == 0) return;
    auto map = freshMap ? s.resolveFreshKernelMap() : Rgba{};
    if (!map.memory) map = s.resolveKernelMap();
    if (!map.memory) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, "PostPipeline", "kernelDenoise v3: no usable kernel map, ESD3D2 fallback=%d",
                            s.settings.esd3d.enabledFor(s.settings));
#endif
        if (s.settings.esd3d.enabledFor(s.settings)) s.settings.esd3d.run(s);
        return;
    }
    using namespace shaders;
    const bool fresh = map.memory == s.inferredTexture.memory;
    const Size origin = fresh ? s.freshKernelOrigin : s.kernelOrigin;
    const Size grid{(s.image.x + 3) / 4, (s.image.y + 3) / 4};
    const auto gains = s.settings.sensorGains();

    const auto quarter = s.rgba(grid);
    s.passes.useProgram<kernel_pyramid_quarter>()
        .bindInputs(kernel_pyramid_quarter::Source(s.rgb)).writeTo(quarter);
    // R32F storage doesn't imply linear filter support. Match both readers
    // to the actual sampler; on nearest-only devices they interpolate a gather.
    const auto context = s.fullFloat(grid, true);
    const int32_t linear = context.memory->usesLinearFiltering();
    auto measure = s.passes.useProgram<kernel_pyramid_context>();
    measure.setVar(kernel_pyramid_context::NoiseModel, noise);
    measure.setVar(kernel_pyramid_context::SensorGain, gains);
    measure.bindInputs(kernel_pyramid_context::Quarter(quarter)).writeTo(context);

    const auto output = s.nextRgb();
    auto predict = s.passes.useProgram<kernel_pyramid_predict>();
    predict.setVar(kernel_pyramid_predict::NoiseModel, noise);
    predict.setVar(kernel_pyramid_predict::ContextLinear, linear);
    predict.setVar(kernel_pyramid_predict::MapOrigin, {float(origin.x), float(origin.y)});
    predict.setVar(kernel_pyramid_predict::MapExtent, {4.f * map.size.x, float(fresh ? s.image.y : s.kernelExtentY)});
    predict.bindInputs(kernel_pyramid_predict::Source(s.rgb), kernel_pyramid_predict::KernelsMap(map),
                       kernel_pyramid_predict::Context(context)).writeTo(output);

    // Residual noise power and weak luma prior, from fine to coarse.
    constexpr std::array<float, 5> varianceScale{.95f, .55f, .24f, .09f, .028f};
    constexpr std::array<float, 5> weakPrior{.836f, .94f, .266f, .105f, .049f};
    const float broad = std::clamp(lowFrequencyStrength, 0.f, 8.f);
    const int count = std::min(colorScale == 0 ? 5 : std::clamp(colorScale, 1, 5), broad > 0.f ? 5 : 2);
    struct Level { Rgba low, band; };
    std::array<Level, 5> levels;
    Rgba fine = output;
    for (int i = 0; i < count; ++i) {
        auto &level = levels[i];
        level.low = s.rgba({(fine.size.x + 1) / 2, (fine.size.y + 1) / 2});
        s.passes.useProgram<kernel_pyramid_down>().bindInputs(kernel_pyramid_down::Source(fine)).writeTo(level.low);
        level.band = s.rgba(fine.size);
        s.passes.useProgram<kernel_pyramid_band>()
            .bindInputs(kernel_pyramid_band::Fine(fine), kernel_pyramid_band::Low(level.low))
            .writeTo(level.band);
        fine = level.low;
    }

    auto base = fine;
    for (int i = count - 1; i >= 0; --i) {
        const auto &level = levels[i];
        auto restored = i == 0 ? output : s.rgba(level.band.size);
        using Shader = kernel_pyramid_restore;
        auto pass = s.passes.useProgram<Shader>();
        pass.setVar(Shader::NoiseModel, noise);
        pass.setVar(Shader::SensorGain, gains);
        pass.setVar(Shader::Strength, varianceScale[i] * (i < 2 ? 1.f : broad));
        pass.setVar(Shader::WeakPrior, weakPrior[i]);
        pass.setVar(Shader::LocalBandSupport, revised && i < 2 ? 1.f : 0.f);
        pass.setVar(Shader::DetailStrength, i < 2 ? std::clamp(wienerStrength, 0.f, 1.f) : 1.f);
        const float step = float(1 << i) * .25f;
        pass.setVar(Shader::ContextLinear, linear);
        pass.setVar(Shader::ContextScale, {step / grid.x, step / grid.y});
        pass.bindInputs(Shader::Bands(level.band), Shader::Base(base), Shader::Low(level.low), Shader::Context(context))
            .writeTo(restored);
        base = restored;
    }
    s.rgb = base;
    if (revised) {
        if (const auto* support = s.validDenoiseSupport()) s.sparseNlm(*support, gains);
    }
}
PHOTON_NODE(KernelDenoiseV3, (const KernelDenoiseV3&));
} // namespace photon::post
#endif
