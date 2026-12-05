#pragma once

#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

enum class HalideMergeSampling {
    cubic TUNABLE_LABEL("CFA cubic (sharp subpixel)"),
    bilinear TUNABLE_LABEL("CFA bilinear (subpixel)"),
    lanczos2 TUNABLE_LABEL("CFA Lanczos-2"),
    nearest TUNABLE_LABEL("Texel nearest (rounded)"),
    texel TUNABLE_LABEL("Texel legacy (floor)"),
};

} // namespace photon::esd4d
