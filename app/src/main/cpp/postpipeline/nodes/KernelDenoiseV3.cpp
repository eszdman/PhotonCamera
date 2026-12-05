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
#include "framework/post/PostState.hpp"
#include "SparseDenoise.hpp"
#include "kernel_sparse_nlm.hpp"
#include "kernel_sparse_scatter.hpp"
#include "kernel_pyramid_quarter.hpp"
#include "kernel_pyramid_context.hpp"
#include "kernel_pyramid_predict.hpp"
#include "kernel_pyramid_down.hpp"
#include "kernel_pyramid_band.hpp"
#include "kernel_pyramid_restore.hpp"
#include <algorithm>
#include <array>
#include <cmath>
#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace photon::post {
namespace {
// A deficient quad can affect output pixels four positions away after feathering.
// Build a compact tile list before dispatch; atlas coordinates are independent of CFA phase.
std::vector<Size> sparseTiles(const DenoiseSupport& info, Size image, Size shift) {
    const int nx = (image.x + 15) / 16, ny = (image.y + 15) / 16;
    std::vector<uint8_t> active(size_t(nx) * ny);
    const float cutoff = .70f * info.frames;
    for (int y = 0; y < info.height; ++y) {
        const float* row = info.effective.data() + size_t(y) * info.width;
        for (int x = 0; x < info.width; ++x) {
            if (row[x] >= cutoff) continue;
            int px = 2*x - shift.x, py = 2*y - shift.y;
            // The shader clamps its support fetches at the raw boundary.
            int left = x == 0 ? 0 : std::max(0, px - 4);
            int right = x + 1 == info.width ? image.x - 1 : std::min(image.x - 1, px + 5);
            int top = y == 0 ? 0 : std::max(0, py - 4);
            int bottom = y + 1 == info.height ? image.y - 1 : std::min(image.y - 1, py + 5);
            if (left > right || top > bottom) continue;
            for (int j = top/16; j <= bottom/16; ++j)
                for (int i = left/16; i <= right/16; ++i) active[size_t(j)*nx+i] = 1;
        }
    }
    std::vector<Size> tiles;
    for (int j=0; j<ny; ++j)
        for (int i=0; i<nx; ++i)
            if (active[size_t(j)*nx+i]) tiles.push_back({16*i,16*j});
    return tiles;
}

} // namespace

void sparseNlm(PostState &s, const DenoiseSupport &info, const std::array<float, 3> &gains,
               Plane<Format::words> effective, int iterations) {
    using namespace shaders;
    const auto shift = s.kernelOrigin;
    auto tiles = sparseTiles(info, s.image, shift);
    if (tiles.empty()) return;
    if (!effective.memory) {
        effective = {s.gpu.tensorT(info.effective, kp::Memory::MemoryTypes::eHost), {info.width, info.height}};
    }
    const int cols = std::min(int(tiles.size()), (s.image.x + 15) / 16);
    const Size atlasSize{cols * 16, 16 * ((int(tiles.size()) + cols - 1) / cols)};
    const Size dispatch{atlasSize.x, atlasSize.y / 2};
    const auto atlas = s.rgba(atlasSize);
    auto origins = s.gpu.tensor(tiles.data(), tiles.size(), sizeof(Size), kp::Memory::DataTypes::eCustom,
                                kp::Memory::MemoryTypes::eHost);
    const Plane<Format::words> list{origins, {int(tiles.size()), 1}};
    for (int pass = 0; pass < iterations; ++pass) {
        auto filter = s.passes.useProgram<kernel_sparse_nlm>(dispatch);
        filter.setVar(kernel_sparse_nlm::Shift, shift);
        filter.setVar(kernel_sparse_nlm::SupportSize, {info.width, info.height});
        filter.setVar(kernel_sparse_nlm::Frames, float(info.frames));
        filter.setVar(kernel_sparse_nlm::Gain, gains);
        filter.setVar(kernel_sparse_nlm::NoiseModel, info.singleFrameNoise);
        filter.setVar(kernel_sparse_nlm::TileCount, int(tiles.size()));
        filter.setVar(kernel_sparse_nlm::Columns, cols);
        filter.bindInputs(kernel_sparse_nlm::Base(s.rgb), kernel_sparse_nlm::Counts(effective),
                          kernel_sparse_nlm::Tiles(list)).writeTo(kernel_sparse_nlm::Output(atlas));
        // All neighborhoods were read before this scatter; adjacent tiles cannot race.
        auto scatter = s.passes.useProgram<kernel_sparse_scatter>(dispatch);
        scatter.setVar(kernel_sparse_scatter::TileCount, int(tiles.size()));
        scatter.setVar(kernel_sparse_scatter::Columns, cols);
        scatter.setVar(kernel_sparse_scatter::FullSize, s.image);
        scatter.bindInputs(kernel_sparse_scatter::Atlas(atlas), kernel_sparse_scatter::Tiles(list))
               .writeTo(kernel_sparse_scatter::Output(s.rgb));
    }
}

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
    std::array<float, 3> gains{};
    std::transform(s.settings.whitePoint.begin(), s.settings.whitePoint.end(), gains.begin(),
                   [](float v) { return std::isfinite(v) && v > 0.f ? 1.f / v : 1.f; });

    const auto quarter = s.rgba(grid);
    s.passes.useProgram<kernel_pyramid_quarter>()
        .bindInputs(kernel_pyramid_quarter::Source(s.rgb)).writeTo(quarter);
    const auto context = s.scalar(grid);
    auto measure = s.passes.useProgram<kernel_pyramid_context>();
    measure.setVar(kernel_pyramid_context::NoiseModel, noise);
    measure.setVar(kernel_pyramid_context::SensorGain, gains);
    measure.bindInputs(kernel_pyramid_context::Quarter(quarter)).writeTo(context);

    const auto output = s.nextRgb();
    auto predict = s.passes.useProgram<kernel_pyramid_predict>();
    predict.setVar(kernel_pyramid_predict::NoiseModel, noise);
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
        auto configure = [&](auto pass, auto tag) {
            using Shader = decltype(tag);
            pass.setVar(Shader::NoiseModel, noise);
            pass.setVar(Shader::SensorGain, gains);
            pass.setVar(Shader::Strength, varianceScale[i] * (i < 2 ? 1.f : broad));
            pass.setVar(Shader::WeakPrior, weakPrior[i]);
            pass.setVar(Shader::LocalBandSupport, revised && i < 2 ? 1.f : 0.f);
            pass.setVar(Shader::DetailStrength, i < 2 ? std::clamp(wienerStrength, 0.f, 1.f) : 1.f);
            const float step = float(1 << i) * .25f;
            pass.setVar(Shader::ContextScale, {step / grid.x, step / grid.y});
            return pass.bindInputs(Shader::Bands(level.band), Shader::Base(base), Shader::Low(level.low),
                                   Shader::Context(context));
        };
        configure(s.passes.useProgram<kernel_pyramid_restore>(), kernel_pyramid_restore{}).writeTo(restored);
        base = restored;
    }
    s.rgb = base;
    const auto *support = revised ? s.denoiseSupport : nullptr;
    if (support && (support->frames < 2 || support->width < 1 || support->height < 1 ||
                    support->effective.size() != size_t(support->width) * support->height))
        support = nullptr;
    if (support) sparseNlm(s, *support, gains, {}, 1);
}
} // namespace photon::post
#endif
