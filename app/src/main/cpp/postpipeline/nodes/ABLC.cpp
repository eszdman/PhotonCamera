//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_ABLC_SETTINGS
#define PHOTON_POST_ABLC_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct ABLC {
    TUNABLE_OPTION("ABLC", "Enable auto black level", "")
    bool enable = true;

    TUNABLE("ABLC", "Histogram size", "Histogram bin count", 64, 16384, 32)
    int histSize = 256;

    TUNABLE("ABLC", "Noise exposure compensation EV",
            "Multiply black-point noise sigma for ABL search by selected power of 2",
            -10.0f, 10.0f, 0.5f)
    double noiseEV = 0.0f;

    TUNABLE("ABLC", "Max black level (noise sigmas)",
            "Black level search upper bound in black-noise sigmas; caps the correction so scenes without blacks cannot over-correct",
            1.0f, 32.0f, 1.0f)
    double minExposureMpy = 4.0f;

    TUNABLE("ABLC", "Max exposure compensation",
            "Max possible exposure compensation to search dark regions if noise is low",
            1.0f, 16.0f, 1.0f)
    double maxEV = 10.0f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "Histogram.hpp"
#include "rgb_histogram.hpp"
#include "levelcorrection.hpp"
#include <algorithm>
#include <cmath>
#include <numeric>

namespace photon::post {
using namespace shaders;
std::vector<uint32_t> rgbHistogram(PostState& s, int bins, std::array<float, 3> exposure, float offset) {
    if (bins < 16 || bins > 16384) throw std::invalid_argument("Invalid post histogram size");
    auto counts = s.gpu.tensorT(std::vector<uint32_t>(3 * bins, 0));
    s.upload({counts});
    rgb_histogram::Parameters p;
    p.bins = bins;
    for (int c = 0; c < 3; ++c) p.exposure[c] = exposure[c] * float(bins - 1);
    p.binOffset = offset;
    // Common histograms fit in 3 KiB of shared memory. Each lane counts a 4x4
    // patch of the scale-3 lattice before the group merges its nonempty bins.
    p.samplesPerAxis = bins <= 256 ? 4 : 1;
    const int step = 3 * p.samplesPerAxis;
    Size grid{(s.rgb.size.x + step - 1) / step, (s.rgb.size.y + step - 1) / step};
    auto histogram = s.passes.useProgram<rgb_histogram>(grid);
    histogram.setVars(p);
    histogram.bindInputs(rgb_histogram::InputBuffer(s.rgb)).writeTo(rgb_histogram::Histogram({counts, {bins, 3}}));
    s.download({counts});
    return counts->vector();
}

void ABLC::run(PostState& s) {
    const auto& t = s.settings.blackLevels;
    const int bins = t.histSize;
    const double noise = std::sqrt(s.settings.noiseO) * std::exp2(t.noiseEV);
    const double floor = std::exp2(-t.maxEV), gain = 1 / (16 * noise + floor);
    const float g = float(gain);
    auto hist = rgbHistogram(s, bins, {g, g, g}, float(4 * noise * gain * (bins - 1)));
    levelcorrection::Parameters p;
    for (int c = 0; c < 3; ++c) {
        auto begin = hist.begin() + c * bins;
        auto target = std::accumulate(begin, begin + bins, uint64_t(0)) / 100;
        uint64_t sum = 0;
        for (int i = 0; i < bins; ++i) {
            sum += begin[i];
            if (sum >= target) {
                double black = float(i) / float(bins - 1) - (4 - 2.326) * noise * gain;
                p.blackLevel[c] = float(std::clamp(black, 0., t.minExposureMpy * (noise + floor) * gain)) / g;
                break;
            }
        }
    }
    auto output = s.nextRgb();
    auto program = s.passes.useProgram<levelcorrection>();
    program.setVars(p);
    program.bindInputs(levelcorrection::InputBuffer(s.rgb)).writeTo(output);
    s.rgb = output;
}
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
