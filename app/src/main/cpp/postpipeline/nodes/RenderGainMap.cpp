//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "postpipeline/GainMap.hpp"
#include "gainmap_histogram.hpp"
#include "hdr_gainmap.hpp"
#include <algorithm>
#include <cmath>

namespace photon::post {
using namespace shaders;

namespace {
class RenderGainMap final : public PostNode {
  public:
    RenderGainMap(Sdr base, float scale, SdrImage& output, bool displayP3, bool tenBit)
        : base_(base), scale_(scale), output_(output), displayP3_(displayP3), tenBit_(tenBit) {}

  private:
    Sdr base_;
    float scale_;
    SdrImage& output_;
    bool displayP3_;
    bool tenBit_;
    void run(PostState&) override;
};

} // namespace

void RenderGainMap::run(PostState& s) {
    if (!(scale_ > 0) || !std::isfinite(scale_)) throw std::invalid_argument("Invalid HDR gain map scale");
    // A 10-bit sink is quantized first: the gain map is defined against the
    // 8-bit SDR rendition, and the shader must not read packed 10-bit words.
    const Sdr base = tenBit_ ? s.display8 : base_;
    if (!base.memory || base.size.x <= 0 || base.size.y <= 0)
        throw std::invalid_argument("Missing SDR base for gain map");
    auto program = s.passes.useProgram<hdr_gainmap>();
    auto counts = s.gpu.tensorT(std::vector<uint32_t>(512));
    s.upload({counts});
    auto histogram = s.passes.useProgram<gainmap_histogram>(base.size);
    histogram.setVar(gainmap_histogram::u_inOrigin, Size{0, 0});
    histogram.setVar(gainmap_histogram::u_fullSize, base.size);
    histogram.bindInputs(gainmap_histogram::Base(base), gainmap_histogram::Scene(s.sceneLuma))
        .writeTo(gainmap_histogram::Medians({counts, {256, 2}}));
    s.download({counts});
    float mid = std::clamp(gainMapMedian(counts->data()), 0.f, 1.f);
    float linear = mid <= .04045f ? mid / 12.92f : std::pow((mid + .055f) / 1.055f, 2.4f);
    program.setVar(hdr_gainmap::uAnchor, linear / std::max(.0001f, gainMapMedian(counts->data() + 256)));
    program.setVar(hdr_gainmap::uScale, scale_);
    program.setVar(hdr_gainmap::uDown, 1);
    program.setVar(hdr_gainmap::uEps, 1.f / 64);
    program.setVar(hdr_gainmap::uInOrigin, Size{0, 0});
    program.setVar(hdr_gainmap::u_outOrigin, Size{0, 0});
    // ISO 21496-1 measures Ysdr/Yhdr in the base image's primaries.
    program.setVar(hdr_gainmap::uLuma, displayP3_
            ? std::array<float, 3>{0.2289746f, 0.6917385f, 0.0792869f}
            : std::array<float, 3>{0.2126f, 0.7152f, 0.0722f});
    auto output = std::static_pointer_cast<kp::TensorT<uint32_t>>(
        gpu::pooledDeviceWords(s.gpu, size_t(base.size.x) * base.size.y));
    program.bindInputs(hdr_gainmap::InputBuffer(base), hdr_gainmap::LBuffer(s.sceneLuma))
        .writeTo(Sdr{output, base.size});
    s.download({output});
    output_ = {base.size, output->vector()};
}

PHOTON_NODE(RenderGainMap, (Sdr, float, SdrImage&, bool, bool));
} // namespace photon::post
