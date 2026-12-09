#include "BurstPipeline.hpp"

namespace photon::esd4d {
namespace {
class StartAlignment final : public BurstNode {
    void run(BurstState& state) override {
        if (!state.alignment) state.alignment.emplace(state, mergeOrder(state.frames));
        state.alignment->startWorkers(state.options, state.result.appliedNoise);
    }
};
} // namespace

PHOTON_NODE(StartAlignment, ());
} // namespace photon::esd4d
