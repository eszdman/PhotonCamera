#include "postpipeline/PostState.hpp"
#include "rgb_histogram.hpp"
#include "sdr_histogram.hpp"
#include <stdexcept>

namespace photon::post {
namespace {
template <class Shader, Format F>
std::vector<uint32_t> histogram(PostState& state, const Plane<F>& input, int bins,
                                std::array<float, 3> exposure, float offset) {
    if (bins < 16 || bins > 16384) throw std::invalid_argument("Invalid post histogram size");
    auto counts = state.gpu.tensorT(std::vector<uint32_t>(3 * bins, 0));
    state.upload({counts});
    typename Shader::Parameters p;
    p.bins = bins;
    for (int c = 0; c < 3; ++c) p.exposure[c] = exposure[c] * float(bins - 1);
    p.binOffset = offset;
    // Common histograms fit in 3 KiB of shared memory. Each lane counts a 4x4
    // patch of the scale-3 lattice before the group merges its nonempty bins.
    p.samplesPerAxis = bins <= 256 ? 4 : 1;
    const int step = 3 * p.samplesPerAxis;
    Size grid{(input.size.x - 1) / step + 1, (input.size.y - 1) / step + 1};
    auto pass = state.passes.useProgram<Shader>(grid);
    pass.setVars(p);
    pass.bindInputs(Shader::InputBuffer(input)).writeTo(Shader::Histogram({counts, {bins, 3}}));
    state.download({counts});
    return counts->vector();
}
} // namespace

std::vector<uint32_t> PostState::rgbHistogram(int bins, std::array<float, 3> exposure, float offset) {
    return histogram<shaders::rgb_histogram>(*this, rgb, bins, exposure, offset);
}

std::vector<uint32_t> rgbHistogram(gpu::ComputeContext& context, const SdrImage& image, int bins) {
    const auto size = image.size;
    if (size.x <= 0 || size.y <= 0 || image.pixels.size() != uint64_t(size.x) * size.y)
        throw std::invalid_argument("Invalid RGBA8 histogram dimensions");
    auto& gpu = context.device();
    gpu.clear(); // Drop expired resource handles from the worker's previous image.
    auto sequence = gpu.sequence();
    LinearSettings settings;
    PostState state{gpu, *sequence, size, settings, {}, {}, {}};
    auto pixels = gpu.tensorT(image.pixels);
    state.upload({pixels});
    return histogram<shaders::sdr_histogram>(state, Sdr{pixels, size}, bins, {1, 1, 1}, 0);
}
} // namespace photon::post
