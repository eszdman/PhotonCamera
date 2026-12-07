#include "postpipeline/PostState.hpp"
#include "rgb_histogram.hpp"
#include <stdexcept>

namespace photon::post {
std::vector<uint32_t> PostState::rgbHistogram(int bins, std::array<float, 3> exposure, float offset) {
    using shaders::rgb_histogram;
    if (bins < 16 || bins > 16384) throw std::invalid_argument("Invalid post histogram size");
    auto counts = gpu.tensorT(std::vector<uint32_t>(3 * bins, 0));
    upload({counts});
    rgb_histogram::Parameters p;
    p.bins = bins;
    for (int c = 0; c < 3; ++c) p.exposure[c] = exposure[c] * float(bins - 1);
    p.binOffset = offset;
    // Common histograms fit in 3 KiB of shared memory. Each lane counts a 4x4
    // patch of the scale-3 lattice before the group merges its nonempty bins.
    p.samplesPerAxis = bins <= 256 ? 4 : 1;
    const int step = 3 * p.samplesPerAxis;
    Size grid{(rgb.size.x + step - 1) / step, (rgb.size.y + step - 1) / step};
    auto histogram = passes.useProgram<rgb_histogram>(grid);
    histogram.setVars(p);
    histogram.bindInputs(rgb_histogram::InputBuffer(rgb)).writeTo(rgb_histogram::Histogram({counts, {bins, 3}}));
    download({counts});
    return counts->vector();
}
} // namespace photon::post
