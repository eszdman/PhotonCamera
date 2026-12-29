#include "MicroPipeline.hpp"
#include "framework/tuning/ReadGroups.hpp"
#include "PostNodeReaders.inc"
#include "postpipeline/ExposureCurve.hpp"
#include "photon_histogram.hpp"
#include <chrono>
#include <utility>

namespace photon::microPipeline {
namespace {
const auto& displayCurve() {
    static const auto curve = [] {
        std::array<float, 4096> table{};
        for (int i = 0; i < 4096; ++i) table[i] = post::exposure::encode(i / 4095.f);
        return table;
    }();
    return curve;
}
} // namespace

MicroPipeline::MicroPipeline(ThreadPlacement mask) : placement(mask) {
    prepareMeter(config.exposure.histSize);
    (void)displayCurve(); // Build the process-wide gamma table before the first frame.
    configureLlf();
}

MicroPipeline::~MicroPipeline() = default;

void MicroPipeline::configureLlf() {
    budget = {};
    const auto& t = config.localContrast;
    // Do not silently replace a low-halo or color-protected mode with Classic.
    if (!t.enabled || t.algorithm != post::settings::LocalLaplacian2::Algorithm::original) {
        llf.reset();
        return;
    }
    if (!llf) {
        try {
            llf = std::make_unique<histogram::PreviewLlf>(placement);
        } catch (const std::exception&) {
            return; // Optional stage: keep base development available under memory pressure.
        }
    }
    llf->configure(t.midtone, t.detail, t.shadows, t.highlights);
}

void MicroPipeline::prepareMeter(int bins) {
    if (bins < 16 || bins > 16384) throw std::invalid_argument("Invalid post histogram size");
    const size_t size = 3 * bins;
    // Grow only at configuration boundaries. Reserve both before changing either
    // logical size so a failed allocation leaves the old stream renderable.
    hist.reserve(size);
    mapped.reserve(size);
    hist.resize(size);
    mapped.resize(size);
}

void MicroPipeline::loadTunables(const tuning::Preferences& preferences, const std::function<PostLut()>& loadLut) {
    Settings next;
    tuning::readGroups(std::tie(next.graph, next.exposure, next.initial, next.modern,
                                next.localContrast), preferences);
    PostLut nextLut;
    if (next.graph.tonePipeline == post::settings::PostPipeline::TonePipeline::curve &&
        !next.initial.postlut.empty() && loadLut) nextLut = loadLut();
    prepareMeter(next.exposure.histSize);
    postLut = std::move(nextLut);
    config = std::move(next);
    configureLlf();
}

int MicroPipeline::develop(const uint16_t* linear, const Frame& tone, uint8_t* rgba) {
    if (!linear || !rgba || uintptr_t(linear) % 2 || uintptr_t(rgba) % 4 ||
        !std::isfinite(tone.saturation) ||
        !std::isfinite(tone.contrast) || !std::isfinite(tone.shadows) ||
        !std::isfinite(tone.variance) || tone.variance < 0) return -1;
    for (float v : tone.matrix) if (!(std::abs(v) <= 256)) return -1;
    for (float v : tone.gains) if (!(v > 0 && v <= 64)) return -1;
    // Android may replace affinity after launch or resume. Recover before
    // exposure and tone as well as LLF, even with local contrast disabled.
    placement.ensureCurrent();
    using Clock = std::chrono::steady_clock;
    const auto start = llf ? Clock::now() : Clock::time_point{};
    using Mode = post::settings::PostPipeline::TonePipeline;
    const Mode mode = config.graph.tonePipeline;
    const auto& ae = config.exposure;
    const int n = ae.histSize;
    if (mode != Mode::off) {
        // The HUD's linear counts include achromatic lens falloff correction.
        // Post meters *before* that rolloff, and uses a different green extent.
        // Count the same small grid, never the camera buffer, in that domain.
        const auto& wb = tone.gains;
        auto extent = post::exposure::channelExtent({1 / wb[0], 1 / wb[1], 1 / wb[2]});
        std::array<float, 3> scale{};
        for (int c = 0; c < 3; ++c) scale[c] = wb[c] / extent[c] * (n - 1);
        int status = histogram::meterPreview(linear, n, scale, hist.data());
        if (status) return status;
        // Match the renderer's WB-space clip without another grid pass. A
        // balanced value of 1 lands at a different bin for each channel.
        for (int c = 0; c < 3; ++c) {
            const int limit = int((n - 1) / extent[c]);
            auto* bins = hist.data() + c * n;
            for (int i = limit + 1; i < n; ++i) {
                bins[limit] += bins[i];
                bins[i] = 0;
            }
        }
        // The DSP can change exposure in one frame. Meter this RAW frame
        // independently so the correction is trained on the same exposure.
        float white = 1;
        if (ae.target > 0 && ae.gainMax > 0) {
            post::exposure::build(ae, hist, extent, std::max(1e-20, double(tone.variance)),
                                  white, mapped, [&](int i, float x) { exposure[i] = x; });
        } else {
            exposure.fill(0);
        }
        exposure[1024] = white;
    }
    std::array<float, 12> transform{};
    std::copy(tone.matrix.begin(), tone.matrix.end(), transform.begin());
    transform[9] = .299f * tone.gains[0];
    transform[10] = .587f * tone.gains[1];
    transform[11] = .114f * tone.gains[2];
    // This is the Halide kernel ABI, not a preference layout. Never use the
    // generated enum ordinal: adding a post mode must not change this mapping.
    const auto& t = config.initial;
    const std::array<float, 12> params{
        std::max(1.f, exposure[1024]), tone.saturation, tone.contrast, tone.shadows,
        t.toneMix, t.tonemapx1, t.tonemapx2, t.tonemapx3, t.saturationRed,
        config.modern.highlightRange, config.modern.baseContrast,
        mode == Mode::off ? 2.f : mode == Mode::modern ? 1.f : 0.f};
    auto* base = llf ? llf->input() : rgba;
    int status = histogram::renderPreview(linear, transform, displayCurve(), exposure.data(), params, base);
    if (!status && llf) {
        // Do not train the adaptive budget on the temporary launch CPUs.
        const bool launch = placement.starting();
        llf->finish(rgba, launch ? 2 : budget.requested(tone.intervalNs), launch);
        const auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start);
        if (!launch) budget.observe(tone.intervalNs, elapsed.count(), llf->lastWorkerCount());
    }
    return status;
}
} // namespace photon::microPipeline
