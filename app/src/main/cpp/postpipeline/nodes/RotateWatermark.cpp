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
    RotateWatermark(const DisplaySettings& settings, Sdr sink, Sdr10 sink10, bool tenBit)
        : DisplayNode(settings), sink_(sink), sink10_(sink10), tenBit_(tenBit) {}
    void run(PostState&) override;

  private:
    Sdr sink_;
    Sdr10 sink10_;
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
    if (tenBit_) {
        if (w.pixels.empty()) {
            rotate<rotate0_10>(s, display, s.rgb, sink10_);
        } else {
            if (w.size.x <= 0 || w.size.y <= 0 || w.pixels.size() != uint64_t(w.size.x) * w.size.y * 2 ||
                w.pixels.size() > s.gpu.getDeviceProperties().limits.maxStorageBufferRange / 4)
                throw std::invalid_argument("Invalid RGBA16F watermark");
            rotate<rotate1_10>(s, display, s.uploadRgba(w), sink10_);
        }
        s.display10 = sink10_;
        return;
    }
    if (w.pixels.empty()) {
        rotate<rotate0>(s, display, s.rgb, sink_);
    } else {
        if (w.size.x <= 0 || w.size.y <= 0 || w.pixels.size() != uint64_t(w.size.x) * w.size.y * 2 ||
            w.pixels.size() > s.gpu.getDeviceProperties().limits.maxStorageBufferRange / 4)
            throw std::invalid_argument("Invalid RGBA16F watermark");
        rotate<rotate1>(s, display, s.uploadRgba(w), sink_);
    }
    s.display8 = sink_;
}

PHOTON_NODE(RotateWatermark, (const DisplaySettings&, Sdr, Sdr10, bool));
} // namespace photon::post
