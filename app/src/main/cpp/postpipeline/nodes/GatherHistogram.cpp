#include "postpipeline/PostGraph.hpp"
#include "photon_histogram.hpp"
#include "gather_packed4.hpp"
#include "gather_rgba16f.hpp"
#include "gather_rgba8.hpp"

namespace photon::post {
namespace {
template <Format F> void checkPlane(const Plane<F>& plane) {
    const auto& image = plane.memory;
    const Size extent = F == Format::packed4 ? packedExtent(plane.size) : plane.size;
    constexpr unsigned channels = F == Format::rgba16f || F == Format::packed4 ? 4 : 1;
    constexpr auto type = F == Format::rgba8 ? kp::Memory::DataTypes::eUnsignedInt : kp::Memory::DataTypes::eUnsignedShort;
    if (!image || plane.size.x < 1 || plane.size.y < 1 || unsigned(extent.x) != image->getX() ||
        unsigned(extent.y) != image->getY() || image->getNumChannels() != channels || image->dataType() != type)
        throw std::invalid_argument("Invalid histogram texture");
}

class GatherHistogram final : public PostNode {
  public:
    explicit GatherHistogram(HistogramSource source) : source_(source) {}

  private:
    HistogramSource source_;
    void run(PostState& s) override {
        switch (source_) {
        case HistogramSource::rgb: return gather<shaders::gather_rgba16f>(s, s.rgb);
        case HistogramSource::sdr: return gather<shaders::gather_rgba8>(s, s.displayOutput);
        case HistogramSource::gainMap:
            checkPlane(s.displayOutput);
            if (s.displayOutput.size.x != s.sceneLuma.size.x || s.displayOutput.size.y != s.sceneLuma.size.y)
                throw std::invalid_argument("Gain-map base and scene dimensions differ");
            return gather<shaders::gather_packed4>(s, s.sceneLuma);
        }
    }

    template <class Shader, Format F> void gather(PostState& s, const Plane<F>& input) const {
        checkPlane(input);
        constexpr int bits = Shader::Variant::PIXEL_BITS;
        const Size size{histogram::gatherExtent(input.size.x), histogram::gatherExtent(input.size.y)};
        const int rowWords = (size.x * bits + 31) / 32;
        const uint64_t count = uint64_t(rowWords) * size.y;
        if (count * 4 > s.gpu.getDeviceProperties().limits.maxStorageBufferRange || count * 4 > INT32_MAX)
            throw std::length_error("Histogram samples exceed storage buffer limits");
        auto words = s.gpu.tensorT<uint32_t>(count, kp::Memory::MemoryTypes::eStorage);
        // Pack two FP16 histogram samples per word, independent of the input packing.
        const Size grid{bits == 16 ? rowWords : size.x, size.y};
        auto program = s.passes.useProgram<Shader>(grid);
        program.setVar(Shader::uStep, histogram::gatherStep);
        program.bindInputs(Shader::InputBuffer(input)).writeTo(Shader::Samples({words, size}));
        s.finishGather({source_, size, rowWords * 4, words});
    }
};
} // namespace

PHOTON_NODE(GatherHistogram, (HistogramSource));
} // namespace photon::post
