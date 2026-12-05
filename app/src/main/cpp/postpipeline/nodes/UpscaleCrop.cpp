//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_UPSCALECROP_SETTINGS
#define PHOTON_POST_UPSCALECROP_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct UpscaleCrop {
    TUNABLE("Upscale", "KernelNet upscale sigma scale",
            "Fine trim on the KernelNet map sigmas after the automatic map-to-crop rescaling (1.0 = calibrated)",
            0.1f, 4.0f, 0.05f)
    float sigmaScale = 0.9f;

    TUNABLE("Upscale", "KernelNet upscale abs min sigma",
            "Absolute floor on the reconstruction kernel sigma in crop pixels (numerical guard against tap-weight collapse)",
            0.05f, 1.0f, 0.01f)
    float absMinPx = 0.25f;

    TUNABLE("Upscale", "KernelNet upscale min sigma (output px)",
            "Additional sigma floor measured in output pixels - keeps the reconstruction equally crisp at every zoom factor (lower = sharper at extreme zoom)",
            0.1f, 8.0f, 0.05f)
    float outFloorPx = 1.25f;

    TUNABLE("Upscale", "KernelNet upscale max sigma",
            "Cap on the reconstruction kernel sigma in crop pixels (kept below radius/2 so the window rim never clips the kernel)",
            0.5f, 6.0f, 0.1f)
    float sigmaMaxPx = 1.2f;

    TUNABLE("Upscale", "KernelNet upscale blend",
            "Mix between bicubic (0) and the anisotropic KernelNet reconstruction (1)",
            0.0f, 1.0f, 0.05f)
    float anisoStrength = 1.0f;

    TUNABLE("Upscale", "KernelNet upscale radius",
            "Half-width of the anisotropic reconstruction window in crop pixels (5 = 11x11 taps). Must stay above sharpWide*sigmaMax*2 so the wide unsharp pass fits the window",
            1, 5, 1)
    int kernelRadius = 5;

    TUNABLE("Upscale", "KernelNet upscale max elongation",
            "Caps the sigma ratio max(s1,s2)/min(s1,s2) - prevents knife-thin edge kernels",
            1.0f, 8.0f, 0.5f)
    float maxElong = 7.0f;

    TUNABLE("Upscale", "KernelNet upscale acutance",
            "Edge-aligned unsharp-mask amount: sharpened = aniso + amt*gate*(aniso - wider aniso), where gate is the used fraction of maxElong (0 in flats, 1 on strong edges); 0 keeps the output strictly convex",
            0.0f, 1.5f, 0.05f)
    float sharpAmt = 0.75f;

    TUNABLE("Upscale", "KernelNet upscale acutance width",
            "Sigma multiplier of the wide pass used by the unsharp term (higher = softer wide pass, stronger bandpass). Effective value is capped at radius/(2*sigmaMax) so the wide kernel fits the window",
            1.1f, 4.0f, 0.05f)
    float sharpWide = 2.2f;

    TUNABLE("Upscale", "Debug: dump kernelnet params",
            "Renders the KernelNet params map (s1, s2, rho as RGB) into the debug overlay",
            0, 1, 1)
    int debugParams = 0;

    TUNABLE("Upscale", "Debug: bilinear vs reconstruction",
            "0=full anisotropic reconstruction (default), 1=plain bilinear upscale of input",
            0, 1, 1)
    int debugUpscale = 0;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "KernelMap.hpp"
#include "Bayer.hpp"
#include "../../noise/ImageNoise.hpp"
#include "halfConvert.h"
#include "anisoupscale.hpp"
#include "bicubic.hpp"
#include <algorithm>
#include <cmath>

namespace photon::post {
using namespace shaders;
void KernelNetPrep::run(PostState& s) {
    const float fallbackVariance = .5f * s.settings.noiseS + s.settings.noiseO;
    s.singleKernelMap = std::async(std::launch::async, [size = s.image, fallbackVariance, multiplier = sigmaMpy_, raw = merged_, usePostNoise = usePostNoise_, &ctx = ctx_] {
        const int width = ((size.x / 2 + 3) / 4) * 4, height = size.y / 2;
        std::vector<float> luma(size_t(width) * height);
        for (int y = 0; y < height; ++y)
            for (int x = 0; x < width; ++x) {
                size_t i = size_t(2 * y) * size.x + 2 * std::min(x, size.x / 2 - 1);
                float sum = esd4d::halfValue(raw[i]) + esd4d::halfValue(raw[i + 1]) +
                            esd4d::halfValue(raw[i + size.x]) + esd4d::halfValue(raw[i + size.x + 1]);
                luma[y * width + x] = esd4d::halfValue(f32ToF16(std::sqrt(std::clamp(sum * .25f, 0.f, 1.f))));
            }
        float sigma = std::sqrt(fallbackVariance);
        if (!usePostNoise) {
            const auto estimated = noise::predictGuide(luma.data(), size.x / 2, height, width, 1);
            if (estimated.usable) sigma = std::sqrt(.5f * estimated.shot + estimated.offset);
            sigma *= multiplier;
        }
        return RgbaImage{{(width + 1) / 2, (height + 1) / 2},
                         esd4d::inferKernelMap(ctx, luma, width, height, sigma)};
    });
}

namespace {
bool healthy(const RgbaImage& map) {
    if (map.size.x <= 0 || map.size.y <= 0 || map.pixels.size() != size_t(map.size.x) * map.size.y * 2)
        return false;
    for (size_t i : {size_t(0), map.pixels.size() - 2}) {
        float s1 = esd4d::halfValue(map.pixels[i]), s2 = esd4d::halfValue(map.pixels[i] >> 16),
              rho = esd4d::halfValue(map.pixels[i + 1]);
        if (!(s1 >= 0 && s1 <= 4 && s2 >= 0 && s2 <= 4 && rho >= -2 && rho <= 2)) return false;
    }
    return true;
}
} // namespace

Rgba PostState::resolveFreshKernelMap() {
    if (singleKernelMap.valid()) {
        try {
            const auto map = singleKernelMap.get();
            if (healthy(map)) inferredTexture = uploadRgba(map);
        } catch (const std::runtime_error&) { /* Use the available capture fallback. */ }
    }
    return inferredTexture;
}

Rgba PostState::resolveKernelMap() {
    if (kernelTexture.memory) return kernelTexture;
    if (mergeKernelMap && healthy(*mergeKernelMap)) kernelTexture = uploadRgba(*mergeKernelMap);
    else return resolveFreshKernelMap();
    return kernelTexture;
}

void UpscaleCrop::run(PostState& s) {
    const auto map = s.resolveKernelMap();
    auto out = s.rgba(target_);
    if (map.memory) {
        const auto& t = options_.upscale;
        const float zx = float(s.image.x) / target_.x, zy = float(s.image.y) / target_.y;
        auto program = s.passes.useProgram<anisoupscale>();
        program.setVar(anisoupscale::fullSize, target_);
        program.setVar(anisoupscale::scaleRatio, {1 / zx, 1 / zy});
        program.setVar(anisoupscale::sigmaScale, t.sigmaScale);
        program.setVar(anisoupscale::sigmaMinPx,
                       {std::min(std::max(t.absMinPx, t.outFloorPx * zx), t.sigmaMaxPx),
                        std::min(std::max(t.absMinPx, t.outFloorPx * zy), t.sigmaMaxPx)});
        program.setVar(anisoupscale::sigmaMaxPx, t.sigmaMaxPx);
        program.setVar(anisoupscale::strength, t.anisoStrength);
        program.setVar(anisoupscale::kernelRadius, t.kernelRadius);
        program.setVar(anisoupscale::sharpAmt, t.sharpAmt);
        program.setVar(anisoupscale::sharpWide, t.sharpWide);
        program.setVar(anisoupscale::maxElong, t.maxElong);
        program.setVar(anisoupscale::debugMode, t.debugUpscale);
        program.setVar(anisoupscale::u_winFullSize, {float(s.image.x), float(s.image.y)});
        program.bindInputs(anisoupscale::InputBuffer(s.rgb), anisoupscale::KernelsMap(map))
            .writeTo(out);
    } else {
        auto program = s.passes.useProgram<bicubic>();
        program.setVar(bicubic::size, target_);
        program.bindInputs(bicubic::InputBuffer(s.rgb)).writeTo(out);
    }
    s.image = target_;
    s.rgb = out;
    s.destination = out;
    s.alternate = {};
}
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
