//
// Created by eszdman on 21.11.2026.
//

#include "BurstPipeline.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include <algorithm>
#include <atomic>
#include <cmath>
#include <future>
#include <stdexcept>
#include <thread>
#include <vector>

namespace photon::esd4d {
namespace {
class NormalizeFrames final : public BurstNode {
    void run(BurstState&) override;
};

Geometry validateInputs(const BurstOptions& options, const std::vector<BurstFrame>& frames) {
#if ESD4D_FLOWNET
    if (options.tunables.alignerSelect == AlignerSelect::flownet && !options.tunables.gyroOnly && !options.motion)
        throw std::invalid_argument("FlowNet alignment requires a motion provider");
#endif
    const auto& sensor = options.sensor;
    const auto geometry = geometryFor(sensor);
    if (frames.empty() || !std::isfinite(sensor.white) || !std::isfinite(options.sensorNoise.s) ||
        options.sensorNoise.s < 0 || !std::isfinite(options.sensorNoise.o) || options.sensorNoise.o < 0)
        throw std::invalid_argument("Invalid burst or sensor noise model");
    if (!std::all_of(sensor.black.begin(), sensor.black.end(),
                     [&](float b) { return std::isfinite(b) && b < sensor.white; }) ||
        !std::isfinite(std::exp2(options.tunables.mergeStrength)) ||
        !std::isfinite(options.tunables.noiseMpy) || options.tunables.noiseMpy < 0)
        throw std::invalid_argument("Invalid sensor levels or merge settings");
    return geometry;
}
} // namespace

void BurstState::loadNormalized(std::size_t index, std::vector<std::uint16_t>& destination) {
    const auto& frame = frames.at(index);
    loader->load(frame.sourceIndex, destination);
    normalizeBayer(options.sensor, destination, frame.format);
}

void NormalizeFrames::run(BurstState& state) {
    const auto& options = state.options;
    auto& frames = state.frames;
    const auto geometry = validateInputs(options, frames);
    const auto& sensor = options.sensor;
    std::vector<BurstFrame*> work;
    if (!state.loader) work.reserve(frames.size());
    for (auto& frame : frames) {
        if (!std::isfinite(frame.layerMultiplier) || frame.layerMultiplier <= 0 ||
            !std::isfinite(frame.exposure()))
            throw std::invalid_argument("Invalid exposure multiplier");
        if (state.loader) {
            if (frame.hasPacked() || !frame.pixels.empty())
                throw std::invalid_argument("File-backed frames require metadata only");
            continue;
        }
        if (frame.hasPacked()) {
            checkedPackedSamples(sensor, frame.packedData(), frame.packedSize(), frame.packedBits);
            // The detector can sample packed alternates directly, even without Halide.
            if (&frame != &frames.front()) {
                state.streamAlternates = true;
                continue;
            }
        }
        work.push_back(&frame);
    }

    auto normalize = [&](BurstFrame& frame) {
        if (frame.hasPacked()) {
            // Already parallel across frames unless this is a single reference.
            frame.decodeRaw(sensor, work.size() == 1);
        } else {
            normalizeBayer(sensor, frame.pixels, frame.format);
            frame.format = SampleFormat::NormalizedF16;
        }
    };
    if (state.loader) {
        state.loadNormalized(0, frames.front().pixels);
        frames.front().format = SampleFormat::NormalizedF16;
    } else if (work.size() == 1) {
        normalize(*work.front());
    } else {
        // Include the calling thread in the limit on simultaneous decodes.
        const auto workers = std::min<std::size_t>(work.size(), std::clamp(std::thread::hardware_concurrency(), 1u, 4u));
        std::atomic<std::size_t> next{0};
        auto runWorker = [&] {
            try {
                for (;;) {
                    const auto i = next.fetch_add(1, std::memory_order_relaxed);
                    if (i >= work.size()) return;
                    normalize(*work[i]);
                }
            } catch (...) {
                next.store(work.size(), std::memory_order_relaxed);
                throw;
            }
        };
        std::vector<std::future<void>> jobs;
        for (std::size_t i = 1; i < workers; ++i)
            jobs.push_back(std::async(std::launch::async, runWorker));
        runWorker();
        for (auto& job : jobs) job.get();
    }
    checkMergeLimits(state.context, geometry, options.tunables.mergeType != MergeType::current);
    state.result.geometry = geometry;
}

PHOTON_NODE(NormalizeFrames, ());
} // namespace photon::esd4d
