#include "Histogram.hpp"
#include "photon_histogram.hpp"
#include <stdexcept>

namespace photon::post {
namespace {
void checkBins(int bins) {
    if (bins < 16 || bins > 16384) throw std::invalid_argument("Invalid post histogram size");
}

template <Format F> void checkPlane(const Plane<F>& plane) {
    const auto& image = plane.memory;
    constexpr unsigned channels = F == Format::rgba16f ? 4 : 1;
    constexpr auto type = F == Format::rgba8 ? kp::Memory::DataTypes::eUnsignedInt : kp::Memory::DataTypes::eUnsignedShort;
    if (!image || plane.size.x < 1 || plane.size.y < 1 || unsigned(plane.size.x) != image->getX() ||
        unsigned(plane.size.y) != image->getY() || image->getNumChannels() != channels || image->dataType() != type)
        throw std::invalid_argument("Invalid histogram texture");
}
} // namespace

std::vector<uint32_t> rgbHistogram(PostState& frame, const Rgba& input, int bins, std::array<float, 3> exposure, float offset) {
    checkBins(bins);
    checkPlane(input);
    const auto views = frame.readTextureViews({input.memory});
    std::vector<uint32_t> counts(3 * bins);
    if (photon::histogram::rgba16f(views[0].pixels, input.size.x, input.size.y, views[0].rowBytes,
                                   bins, exposure, offset, counts.data()) != 0)
        throw std::runtime_error("Halide RGBA16F histogram failed");
    return counts;
}

std::vector<uint32_t> rgbHistogram(PostState& frame, const Sdr& input, int bins) {
    checkBins(bins);
    checkPlane(input);
    const auto views = frame.readTextureViews({input.memory});
    std::vector<uint32_t> counts(3 * bins);
    if (photon::histogram::rgba8(views[0].pixels, input.size.x, input.size.y, views[0].rowBytes, bins, counts.data()) != 0)
        throw std::runtime_error("Halide RGBA8 histogram failed");
    return counts;
}

std::array<uint32_t, 512> gainmapHistogram(PostState& frame, const Sdr& base, const Scalar& scene) {
    checkPlane(base);
    checkPlane(scene);
    if (base.size.x != scene.size.x || base.size.y != scene.size.y)
        throw std::invalid_argument("Gain-map base and scene dimensions differ");
    const auto views = frame.readTextureViews({base.memory, scene.memory});
    std::array<uint32_t, 512> counts;
    if (photon::histogram::gainmap(views[0].pixels, views[0].rowBytes, views[1].pixels, views[1].rowBytes,
                                   base.size.x, base.size.y, counts.data()) != 0)
        throw std::runtime_error("Halide gain-map histogram failed");
    return counts;
}
} // namespace photon::post
