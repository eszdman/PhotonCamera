//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_KERNELNETPREP_SETTINGS
#define PHOTON_POST_KERNELNETPREP_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct KernelNetPrep {
    TUNABLE("Upscale", "Single-frame KernelNet sigma multiplier",
            "Scales the noise sigma fed to KernelNet when params are inferred for a single-frame crop (multi-frame crops reuse the merge params)",
            0.1f, 20.0f, 0.05f)
    float singleSigmaMpy = 1.0f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "postpipeline/PostGraph.hpp"
#include "KernelMap.hpp"
#include "Bayer.hpp"
#include "noise/ImageNoise.hpp"
#include "halfConvert.h"
#include <algorithm>
#include <cmath>
#include <future>

namespace photon::post {
namespace {
class KernelNetPrep final : public PostNode {
  public:
    KernelNetPrep(gpu::ComputeContext& ctx, const uint16_t* merged, const settings::KernelNetPrep& tuning, bool usePostNoise)
        : ctx_(ctx), merged_(merged), tuning_(tuning), usePostNoise_(usePostNoise) {}

  private:
    gpu::ComputeContext& ctx_;
    const uint16_t* merged_;
    settings::KernelNetPrep tuning_;
    bool usePostNoise_;
    void run(PostState&) override;
};
} // namespace

void KernelNetPrep::run(PostState& s) {
    const float fallbackVariance = .5f * s.settings.noiseS + s.settings.noiseO;
    s.singleKernelMap = std::async(std::launch::async, [size = s.image, fallbackVariance, multiplier = tuning_.singleSigmaMpy, raw = merged_, usePostNoise = usePostNoise_, &ctx = ctx_] {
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

PHOTON_NODE(KernelNetPrep,
                 (gpu::ComputeContext&, const uint16_t*, const settings::KernelNetPrep&, bool));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
