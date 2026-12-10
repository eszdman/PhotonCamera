#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace photon::crawstill {
struct Frame {
    int width, height, cfa;
    std::vector<uint16_t> pixels;
};
// Reads only the still writer's CRAW v0.2, codec 1 subset. Callbacks are synchronous.
void read(const std::string& path, const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame);
}
