//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "capturesharpening.hpp"
#include "correctingflow.hpp"
#include "lsharpening3.hpp"
#include "rotate0.hpp"
#include "rotate1.hpp"
#include <algorithm>

namespace photon::post {
using namespace shaders;
void CaptureSharpening::run(PostState& s) {
    auto program = s.passes.useProgram<capturesharpening>();
    program.setVar(capturesharpening::SHARPSTR,
                   display.captureIntensity * (.2f + std::min(display.sharpness, 0.f)) / .2f * s.sharpenScale);
    program.setVar(capturesharpening::SHARPSIZEKER, display.captureRadius);
    auto out = s.nextRgb();
    program.bindInputs(capturesharpening::InputBuffer(s.rgb)).writeTo(out);
    s.rgb = out;
}

void CorrectingFlow::run(PostState& s) {
    const auto& c = display.aberration;
    auto program = s.passes.useProgram<correctingflow>();
    program.setVar(correctingflow::C, {c[0], c[1]});
    program.setVar(correctingflow::RC, {c[2], c[3]});
    program.setVar(correctingflow::GC, {c[4], c[5]});
    program.setVar(correctingflow::BC, {c[6], c[7]});
    auto out = s.nextRgb();
    program.bindInputs(correctingflow::InputBuffer(s.rgb)).writeTo(out);
    s.rgb = out;
}

void Sharpen2::run(PostState& s) {
    auto program = s.passes.useProgram<lsharpening3>();
    program.setVar(lsharpening3::strength, std::max(0.f, display.sharpness) * s.sharpenScale);
    program.setVar(lsharpening3::size, display.sharpen.sharpSize);
    program.setVar(lsharpening3::SHARPSIZE, display.sharpen.sharpSize);
    program.setVar(lsharpening3::SHARPMAX, display.sharpen.sharpMax);
    program.setVar(lsharpening3::SHARPMIN, display.sharpen.sharpMin);
    program.setVar(lsharpening3::INTENSE, display.sharpen.denoiseActivity);
    program.setVar(lsharpening3::NOISES, s.settings.noiseS);
    program.setVar(lsharpening3::NOISEO, s.settings.noiseO);
    auto out = s.nextRgb();
    program.bindInputs(lsharpening3::InputBuffer(s.rgb)).writeTo(out);
    s.rgb = out;
}

namespace {
template <class Pass> void rotate(PostState& s, const DisplaySettings& display, Rgba watermark, Sdr out) {
    auto program = s.passes.useProgram<Pass>();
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
        auto values = s.gpu.tensorT(w.pixels);
        s.upload({values});
        rotate<rotate1>(s, display, {values, w.size}, out);
    }
}

} // namespace photon::post
