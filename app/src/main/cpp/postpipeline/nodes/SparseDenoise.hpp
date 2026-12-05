#pragma once
#include "framework/post/PostState.hpp"

namespace photon::post {
void sparseNlm(PostState& state, const DenoiseSupport& support, const std::array<float, 3>& gains,
               Plane<Format::words> counts, int iterations);
}
