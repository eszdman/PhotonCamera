#include "Histogram.hpp"
#include "photon_histogram.hpp"
#include <stdexcept>

namespace photon::post {
namespace {
void checkBins(int bins) {
    if (bins < 16 || bins > 16384) throw std::invalid_argument("Invalid post histogram size");
}
} // namespace

std::vector<uint32_t> rgbHistogram(PostState& frame, int bins, std::array<float, 3> exposure, float offset) {
    checkBins(bins);
    const auto samples = frame.takeHistogramSamples(HistogramSource::rgb);
    std::vector<uint32_t> counts(3 * bins);
    if (photon::histogram::rgba16f(samples.words->data(), samples.size.x, samples.size.y, samples.rowBytes,
                                   bins, exposure, offset, counts.data()) != 0)
        throw std::runtime_error("Halide RGBA16F histogram failed");
    return counts;
}

std::vector<uint32_t> sdrHistogram(PostState& frame, int bins) {
    checkBins(bins);
    const auto samples = frame.takeHistogramSamples(HistogramSource::sdr);
    std::vector<uint32_t> counts(3 * bins);
    if (photon::histogram::rgba8Dense(samples.words->data(), samples.size.x, samples.size.y, samples.rowBytes,
                                      bins, counts.data()) != 0)
        throw std::runtime_error("Halide RGBA8 histogram failed");
    return counts;
}

std::array<uint32_t, 512> gainmapHistogram(PostState& frame) {
    const auto scene = frame.takeHistogramSamples(HistogramSource::gainMap);
    const Size base = frame.displayOutput.size;
    std::array<uint32_t, 512> counts;
    if (photon::histogram::gainmap(frame.outputReadback->data(), base.x * 4, scene.words->data(), scene.rowBytes,
                                   base.x, base.y, scene.size.x, scene.size.y, counts.data()) != 0)
        throw std::runtime_error("Halide gain-map histogram failed");
    return counts;
}
} // namespace photon::post
