//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "Histogram.hpp"
#include "hdr_gainmap.hpp"
#include <algorithm>
#include <cmath>
#include <numeric>

namespace photon::post {
using namespace shaders;

namespace {
class RenderGainMap final : public PostNode {
  public:
    RenderGainMap(float scale, SdrImage& output, bool displayP3, bool tenBit)
        : scale_(scale), output_(output), displayP3_(displayP3), tenBit_(tenBit) {}

  private:
    float scale_;
    SdrImage& output_;
    bool displayP3_;
    bool tenBit_;
    void run(PostState&) override;
};

float median(const uint32_t* bins) {
    auto total = std::accumulate(bins, bins + 256, uint64_t(0));
    if (!total) return 0;
    auto left = total / 2;
    for (int i = 255; i >= 0; --i) {
        if (left < bins[i]) return float((i + 1 - double(left) / bins[i]) / 255.);
        left -= bins[i];
    }
    return 1;
}
} // namespace

void RenderGainMap::run(PostState& s) {
    if (!(scale_ > 0) || !std::isfinite(scale_)) throw std::invalid_argument("Invalid HDR gain map scale");
    // A 10-bit sink is quantized first (Quantize10 sets displayOutput to the
    // 8-bit rendition): the gain map is defined against the 8-bit SDR
    // rendition, and the shader must not read packed 10-bit words.
    const Sdr base = tenBit_ ? s.display8 : s.displayOutput;
    if (!base.memory || base.size.x <= 0 || base.size.y <= 0)
        throw std::invalid_argument("Missing SDR base for gain map");
    const auto counts = gainmapHistogram(s);
    float mid = std::clamp(median(counts.data()), 0.f, 1.f);
    float linear = mid <= .04045f ? mid / 12.92f : std::pow((mid + .055f) / 1.055f, 2.4f);
    auto program = s.passes.useProgram<hdr_gainmap>();
    program.setVar(hdr_gainmap::uAnchor, linear / std::max(.0001f, median(counts.data() + 256)));
    program.setVar(hdr_gainmap::uScale, scale_);
    program.setVar(hdr_gainmap::uDown, 1);
    program.setVar(hdr_gainmap::uEps, 1.f / 64);
    // ISO 21496-1 measures Ysdr/Yhdr in the base image's primaries.
    program.setVar(hdr_gainmap::uLuma, displayP3_
            ? std::array<float, 3>{0.2289746f, 0.6917385f, 0.0792869f}
            : std::array<float, 3>{0.2126f, 0.7152f, 0.0722f});
    const auto output = s.sdr(base.size);
    program.bindInputs(hdr_gainmap::InputBuffer(base), hdr_gainmap::LBuffer(s.sceneLuma)).writeTo(output);
    output_ = {base.size, s.readbackSdr(output, false)->vector()};
}

PHOTON_NODE(RenderGainMap, (float, SdrImage&, bool, bool));
} // namespace photon::post
