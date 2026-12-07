#pragma once
#include <array>
#include <cstdint>

namespace photon::gpu {
struct ImageWorkgroup {
    unsigned x = 8, y = 8;
    std::array<std::uint32_t, 3> groups(unsigned width, unsigned height, unsigned depth = 1) const {
        return {(width + x - 1) / x, (height + y - 1) / y, depth};
    }
};
} // namespace photon::gpu
