//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "rotate0.hpp"
#include "rotate1.hpp"
#include "rotate0_10.hpp"
#include "rotate1_10.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class RotateWatermark final : public DisplayNode {
  public:
    RotateWatermark(const DisplaySettings& settings, Size oriented, bool tenBit)
        : DisplayNode(settings), oriented_(oriented), tenBit_(tenBit) {}
    void run(PostState&) override;

  private:
    Size oriented_;
    bool tenBit_;
};

template <class Pass, class Sink> void rotate(PostState& s, const DisplaySettings& display, Rgba watermark, Sink out) {
    FramePasses::Program<Pass> program({s.passes});
    program.setVar(Pass::cropSize, s.image);
    program.setVar(Pass::rawSize, s.image);
    program.setVar(Pass::rotate, (4 - display.rotationDegrees / 90) % 4);
    program.setVar(Pass::mirror, int(display.mirror));
    // The Java shader currently excludes the dither term from the final color.
    program.bindInputs(Pass::InputBuffer(s.rgb), Pass::Watermark(watermark), Pass::Noise(watermark)).writeTo(out);
}
} // namespace

void RotateWatermark::run(PostState& s) {
    const auto& w = display.watermark;
    const bool marked = !w.pixels.empty();
    if (marked && (w.size.x <= 0 || w.size.y <= 0 || w.pixels.size() != uint64_t(w.size.x) * w.size.y * 2 ||
                   !fitsPostImage(s.gpu.getDeviceProperties().limits, w.size)))
        throw std::invalid_argument("Invalid RGBA16F watermark");
    const auto watermark = marked ? s.uploadRgba(w) : s.rgb;
    // The packed sink is first needed here, after the linear and tone batches.
    if (tenBit_) {
        s.display10 = s.sdr10(oriented_);
        if (marked) rotate<rotate1_10>(s, display, watermark, s.display10);
        else rotate<rotate0_10>(s, display, watermark, s.display10);
    } else {
        s.display8 = s.displayOutput = s.sdr(oriented_);
        if (marked) rotate<rotate1>(s, display, watermark, s.display8);
        else rotate<rotate0>(s, display, watermark, s.display8);
    }
}

PHOTON_NODE(RotateWatermark, (const DisplaySettings&, Size, bool));
} // namespace photon::post
