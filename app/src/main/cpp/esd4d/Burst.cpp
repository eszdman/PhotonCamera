#include "BurstPipeline.hpp"
#include "framework/esd4d/ComputeContext.hpp"
#include <stdexcept>
#include <utility>

namespace photon::esd4d {

BurstResult processBurst(const BurstOptions& options, std::vector<BurstFrame> frames) {
    return processBurst(options, std::move(frames), std::make_shared<ComputeContext>(options.pipelineCacheDirectory));
}

BurstResult processBurst(const BurstOptions& options, std::vector<BurstFrame> frames,
                         std::shared_ptr<ComputeContext> context) {
    if (!context) throw std::invalid_argument("Missing compute context");
    BurstState state{*context, options, frames, usesHalideAlignment(options, frames.size())};
    state.result.appliedNoise = options.sensorNoise;
    auto nodes = buildBurstPipeline(options.tunables);
    nodes.forEachNode([&](const char* name, auto& node) {
        node.run(state);
        state.mark(name);
    });
    return std::move(state.result);
}

} // namespace photon::esd4d
