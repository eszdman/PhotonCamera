#include "BurstPipeline.hpp"
#include <algorithm>

namespace photon::esd4d {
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

// Only keep temporal samples that are next in the actual HDR schedule. The
// reference supplies one more plane; together they never exceed the pool.
void BurstState::cacheSample(std::size_t index, std::vector<std::uint16_t>& pixels) {
    if (!loader || !index || !frames[index].pixels.empty()) return;
    if (order.empty()) order = mergeOrder(frames);
    const auto limit = std::min(order.size(), std::size_t(std::clamp(options.tunables.frameBuffers, 2, 4) - 1));
    if (std::find(order.begin(), order.begin() + limit, index) != order.begin() + limit) {
        frames[index].pixels.swap(pixels);
        ++result.frameCacheHits;
    }
}

namespace {
class StartAlignment final : public BurstNode {
    void run(BurstState& state) override {
        if (!state.alignment) startAlignment(state);
    }
};
} // namespace

void startAlignment(BurstState& state, AlignmentPreview preview) {
    if (state.order.empty()) state.order = mergeOrder(state.frames);
    state.alignment.emplace(state, std::move(state.order), std::move(preview));
}

PHOTON_NODE(StartAlignment, ());
} // namespace photon::esd4d
