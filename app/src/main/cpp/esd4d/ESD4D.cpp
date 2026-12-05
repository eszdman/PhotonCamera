#ifndef PHOTON_ESD4D_PIPELINE_SETTINGS
#define PHOTON_ESD4D_PIPELINE_SETTINGS

#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

enum class AlignerSelect {
    halide TUNABLE_LABEL("Halide CPU neon"),
    flownet TUNABLE_LABEL("FlowNet optical flow"),
    off TUNABLE_LABEL("Off"),
};

struct Esd4dPipelineSettings {
    TUNABLE_OPTION("Alignment", "Aligner",
            "Choose Halide CPU alignment, FlowNet optical flow, or disable local alignment")
    AlignerSelect alignerSelect = AlignerSelect::halide;

    TUNABLE_OPTION("Alignment", "Gyroscope prealignment",
            "Prewarp Halide input using timestamped gyro motion and available OIS telemetry; off uses "
            "local alignment only")
    bool gyroPrealignment = false;

    TUNABLE_OPTION("Alignment", "Gyroscope only",
            "Test mergeAlign with gyro/OIS warping and no local matcher. Overrides Aligner and enables "
            "gyro prealignment; missing gyro data uses identity")
    bool gyroOnly = false;
};

} // namespace photon::esd4d
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "BurstPipeline.hpp"

namespace photon::esd4d {

bool usesHalideAlignment(const BurstOptions& options, std::size_t frameCount) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    // The AOT matcher vectorizes four tiles at raw/4 (tile 16, stride 8).
    return frameCount > 1 && !options.motion && !options.tunables.gyroOnly &&
           options.tunables.alignerSelect == AlignerSelect::halide &&
           options.sensor.width / 4 >= 16 + 3 * 8 && options.sensor.height >= 32;
#else
    return false;
#endif
}

namespace {
std::vector<std::size_t> mergeOrder(const std::vector<BurstFrame>& frames) {
    std::size_t shortest = 0;
    float minimum = 1;
    for (std::size_t i = 1; i < frames.size(); ++i) {
        float exposure = frames[i].exposure();
        if (exposure < minimum) {
            shortest = i;
            minimum = exposure;
        }
    }
    std::vector<std::size_t> order;
    order.reserve(frames.size() - 1);
    if (shortest) order.push_back(shortest);
    for (std::size_t i = 1; i < frames.size(); ++i)
        if (i != shortest) order.push_back(i);
    return order;
}

class StartAlignment final : public BurstNode {
    void run(BurstState& state) override {
        state.alignment.emplace(state, mergeOrder(state.frames));
    }
};
} // namespace

BurstGraph buildBurstPipeline(const Esd4dTunables& settings) {
    BurstGraph nodes;
    nodes.add<NormalizeFrames>("NormalizeFrames");
    nodes.add<PackReference>("PackReference");
    if (settings.enableAdaptiveNoise) nodes.add<EstimateNoise>("EstimateNoise");
    if (settings.enableHotPixelCorrection) nodes.add<RepairHotPixels>("RepairHotPixels");
    nodes.add<StartAlignment>("StartAlignment");
    nodes.add<MergeFrames>("MergeFrames");
    return nodes;
}

} // namespace photon::esd4d
#endif // PHOTON_DISCOVER_TUNABLES
