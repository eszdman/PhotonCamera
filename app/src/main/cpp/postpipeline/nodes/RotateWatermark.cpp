//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "rotate0.hpp"
#include "rotate1.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class RotateWatermark final : public DisplayNode {
  public:
    RotateWatermark(const DisplaySettings& settings, Sdr sink) : DisplayNode(settings), sink_(sink) {}
    void run(PostState&) override;

  private:
    Sdr sink_;
};

template <class Pass> void rotate(PostState& s, const DisplaySettings& display, Rgba watermark, Sdr out) {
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
    Sdr out = sink_;
    if (w.pixels.empty()) {
        rotate<rotate0>(s, display, s.rgb, out);
    } else {
        if (w.size.x <= 0 || w.size.y <= 0 || w.pixels.size() != uint64_t(w.size.x) * w.size.y * 2 ||
            w.pixels.size() > s.gpu.getDeviceProperties().limits.maxStorageBufferRange / 4)
            throw std::invalid_argument("Invalid RGBA16F watermark");
        rotate<rotate1>(s, display, s.uploadRgba(w), out);
    }
}

PHOTON_NODE(RotateWatermark, (const DisplaySettings&, Sdr));
} // namespace photon::post
