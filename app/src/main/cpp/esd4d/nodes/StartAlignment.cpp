#include "BurstPipeline.hpp"

namespace photon::esd4d {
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
        if (!state.alignment) startAlignment(state);
    }
};
} // namespace

void startAlignment(BurstState& state, AlignmentPreview preview) {
    state.alignment.emplace(state, mergeOrder(state.frames), std::move(preview));
}

PHOTON_NODE(StartAlignment, ());
} // namespace photon::esd4d
