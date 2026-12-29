//
// Created by eszdman on 19.11.2026.
//

#ifndef PHOTON_ESD4D_HALIDE_MATCHER_SETTINGS
#define PHOTON_ESD4D_HALIDE_MATCHER_SETTINGS

#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

struct HalideMatcherSettings {
    TUNABLE_OPTION("Alignment", "refineNet",
            "Use the raw/2 guide and a small neural network to refine Halide subpixel motion. "
            "Outputs one vector per 16 raw pixels. Off uses one per 32 raw pixels")
    bool refineNet = false;

    TUNABLE_OPTION("Alignment", "Halide accurate subpixel",
            "Fit fractional motion on the existing Halide grid, with noise-aware shift scoring. Off "
            "uses the faster original matcher. With refineNet, this selects the seed for the network")
    bool halideAccurateSubpixel = true;

    TUNABLE_OPTION("Alignment", "Halide global coarse seed",
            "Experimental: ambiguous coarse tiles prefer a shift supported by the whole image; strong "
            "local matches can override it. Keeps the existing grid. Requires accurate subpixel and refineNet off")
    bool halideCoarseGlobal = false;
};

} // namespace photon::esd4d
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
#include "Alignment.hpp"
#ifdef ESD4D_INTEGER_ALIGNMENT
#include "halide/integer/matcher.hpp"
#include <cstring>
#endif
#include "halfConvert.h"
#include "HalideBuffer.h"
#include "align_pads.h"
#include "alignburst_base_f16.h"
#include "alignburst_base_precise_f16.h"
#include "alignburst_f16.h"
#include "alignburst_f16_global.h"
#include "alignburst_f16_precise.h"
#include "alignburst_f16_reference.h"
#include "alignburst_f16_l0.h"
#include "alignburst_f16_reference_l0.h"
#include "alignburst_f16_precise_l0.h"
#include "halide/refineNet/refine_net.h"
#include <cmath>
#include <stdexcept>

namespace photon::esd4d {
namespace {
#ifdef ESD4D_INTEGER_ALIGNMENT
template<class U, class T> U bits(T v) {
    static_assert(sizeof(U) == sizeof(T));
    U result;
    std::memcpy(&result, &v, sizeof(result));
    return result;
}
#endif
template <class T = void> using Buffer = Halide::Runtime::Buffer<T>;
Buffer<> rawView(int w, int h, const std::vector<std::uint16_t>& pixels) {
    if (w < 32 || h < 32 || std::uint64_t(w) * h != pixels.size())
        throw std::invalid_argument("Invalid precise alignment frame");
    return Buffer<>(halide_type_t(halide_type_float, 16), const_cast<std::uint16_t*>(pixels.data()), w,
                    h);
}
float roundHalf(float v) { return halfValue(f32ToF16(v)); }

int tileCount(int levelSize) { return std::max(1, (levelSize - 16) / 8 + 1); }

Buffer<float> medianField(const Buffer<float>& src) {
    const int nx = src.dim(1).extent(), ny = src.dim(2).extent();
    Buffer<float> result(2, nx, ny);
    for (int y = 0; y < ny; ++y)
        for (int x = 0; x < nx; ++x)
            for (int c = 0; c < 2; ++c) {
                std::array<float, 9> v;
                for (int j = -1; j <= 1; ++j)
                    for (int i = -1; i <= 1; ++i)
                        v[(j + 1) * 3 + i + 1] =
                            src(c, std::clamp(x + i, 0, nx - 1), std::clamp(y + j, 0, ny - 1));
                std::nth_element(v.begin(), v.begin() + 4, v.end());
                result(c, x, y) = v[4];
            }
    return result;
}

template <class T> void allocateLevels(std::array<Buffer<T>, 5>& levels, int w, int h) {
    const auto pads = halide_align::level_paddings({});
    for (int i = 0; i < 5; ++i) {
        levels[i] = Buffer<T>((w >> (i + 1)) + 2 * pads[i], (h >> (i + 1)) + 2 * pads[i]);
        levels[i].translate(0, -pads[i]);
        levels[i].translate(1, -pads[i]);
    }
}
} // namespace
struct PreciseAlignment::State {
    int w, h;
    bool precise, accurate, refine;
#ifdef ESD4D_INTEGER_ALIGNMENT
    bool integer = false;
#endif
    std::array<Buffer<std::uint16_t>, 5> q3;
    std::array<Buffer<std::uint8_t>, 5> u8;
    RefineNetPtr network;
    State(int width, int height, const std::vector<std::uint16_t>& ref, bool accurateMode,
          bool refineMode, bool noiseAware, bool allowInteger = false)
        : w(width), h(height), precise(accurateMode && noiseAware),
          accurate(accurateMode), refine(refineMode) {
        auto input = rawView(w, h, ref);
        int status;
        if (precise) {
#ifdef ESD4D_INTEGER_ALIGNMENT
            if (allowInteger && !refine && w >= 512 && h >= 512 && w <= 32768 && h <= 32768 &&
                w % 4 == 0 && h % 4 == 0) {
                try {
                    q3 = intalign::make_pyramid(w, h, ref.data(), 1u << 24);
                    integer = true;
                    return;
                } catch (const std::invalid_argument&) {
                    // Out-of-range normalized samples need the original guide conversion.
                }
            }
#endif
            allocateLevels(q3, w, h);
            status = alignburst_base_precise_f16(input, 1, q3[0], q3[1], q3[2], q3[3], q3[4]);
        } else {
            allocateLevels(u8, w, h);
            status = alignburst_base_f16(input, 1, u8[0], u8[1], u8[2], u8[3], u8[4]);
        }
        if (status)
            throw std::runtime_error("Halide reference pyramid failed");
        if (refine) {
            auto cache = [&](const auto& l0) {
                network.reset(refine_net_create(w / 2, h / 2, l0.dim(1).stride(), &l0(0, 0), precise));
            };
            if (precise) cache(q3[0]); else cache(u8[0]);
            if (!network) throw std::runtime_error("Could not initialize refineNet");
        }
    }
};
PreciseAlignment::PreciseAlignment(int w, int h, const std::vector<std::uint16_t>& base, bool accurate,
                                   bool refine, bool noiseAware)
    : state_(std::make_unique<State>(w, h, base, accurate, refine, noiseAware)) {}
PreciseAlignment::PreciseAlignment(const BurstOptions& options, const std::vector<std::uint16_t>& base, NoiseModel noise)
    : state_(std::make_unique<State>(options.sensor.width, options.sensor.height, base,
              options.tunables.halideAccurateSubpixel, options.tunables.refineNet, noise.s > 0 || noise.o > 0,
              !options.tunables.halideCoarseGlobal && noise.s >= 0 && noise.s < 0.5 && noise.o >= 0 && noise.o < 0.5)) {}

Warp PreciseAlignment::estimate(const BurstFrame& frame, const BurstOptions& options, NoiseModel noise) const {
    const auto prewarped = frame.homography ? prewarpBayer(options.sensor, frame.pixels, *frame.homography)
                                            : std::vector<std::uint16_t>{};
    const auto& pixels = frame.homography ? prewarped : frame.pixels;
#ifdef ESD4D_INTEGER_ALIGNMENT
    auto& s = *state_;
    if (s.integer && !options.tunables.halideCoarseGlobal && frame.layerMultiplier >= 1 &&
        frame.layerMultiplier < 256 && pixels.size() == std::size_t(s.w) * s.h) {
        try {
            Warp warp;
            warp.tile = 32;
            warp.sampling = HalideMergeSampling::lanczos2;
            warp.fieldWidth = tileCount(s.w / 4);
            warp.fieldHeight = tileCount(s.h / 4);
            warp.field = intalign::estimate(s.q3, s.w, s.h, pixels.data(), bits<uint32_t>(frame.layerMultiplier),
                                            bits<uint64_t>(noise.s), bits<uint64_t>(noise.o));
            return warp;
        } catch (const std::invalid_argument&) {
            // Preserve floating-point handling for non-normalized alternates and unsupported metadata.
        }
    }
#endif
    return estimate(pixels, frame.exposure(),
                    float(noise.s), float(noise.o), options.tunables.halideCoarseGlobal);
}

PreciseAlignment::~PreciseAlignment() = default;

Warp PreciseAlignment::estimate(const std::vector<std::uint16_t>& frame, float exposure, float noiseS,
                                float noiseO, bool coarseGlobal) const {
    auto& s = *state_;
    auto input = rawView(s.w, s.h, frame);
    int nx = tileCount(s.w / 4), ny = tileCount(s.h / 4);
    Buffer<float> motion(2, nx, ny);
    int status;
    Buffer<> guide;
    if (s.refine && s.precise) {
        auto& l = s.q3;
        guide = Buffer<std::uint16_t>(s.w / 2, s.h / 2);
        status = alignburst_f16_precise_l0(l[0], l[1], l[2], l[3], l[4], input, 1 / exposure,
                                          noiseS * (1 + exposure), noiseO * (1 + exposure * exposure),
                                          0, motion, guide);
    } else if (s.refine) {
        auto& l = s.u8;
        guide = Buffer<std::uint8_t>(s.w / 2, s.h / 2);
        auto kernel = s.accurate ? alignburst_f16_l0 : alignburst_f16_reference_l0;
        status = kernel(l[0], l[1], l[2], l[3], l[4], input, 1 / exposure, motion, guide);
    } else if (s.precise) {
        auto& l = s.q3;
        status = alignburst_f16_precise(l[0], l[1], l[2], l[3], l[4], input, 1 / exposure,
                                        noiseS * (1 + exposure), noiseO * (1 + exposure * exposure),
                                        coarseGlobal, motion);
    } else {
        auto& l = s.u8;
        auto kernel = s.accurate ? (coarseGlobal ? alignburst_f16_global : alignburst_f16)
                                 : alignburst_f16_reference;
        status = kernel(l[0], l[1], l[2], l[3], l[4], input, 1 / exposure, motion);
    }
    if (status)
        throw std::runtime_error("Halide motion estimation failed");
    motion = medianField(motion);
    if (s.refine) {
        nx = tileCount(s.w / 2);
        ny = tileCount(s.h / 2);
        Buffer<float> dense(2, nx, ny);
        if (!refine_net_run(s.network.get(), guide.data(), guide.dim(1).stride(), motion.data(),
                            motion.number_of_elements(), dense.data(), dense.number_of_elements()))
            throw std::runtime_error("refineNet estimation failed");
        motion = std::move(dense);
    }
    Warp warp;
    warp.tile = s.refine ? 16 : 32;
    warp.sampling = HalideMergeSampling::lanczos2;
    warp.fieldWidth = nx;
    warp.fieldHeight = ny;
    warp.field.resize(std::size_t(nx) * ny * 4);
    for (int y = 0; y < ny; ++y)
        for (int x = 0; x < nx; ++x)
            for (int c = 0; c < 2; ++c) {
                float d = motion(c, x, y), whole = std::floor(d);
                auto at = (std::size_t(y) * nx + x) * 4 + c;
                warp.field[at] = roundHalf(whole / ((c ? s.h : s.w) / 2));
                warp.field[at + 2] = roundHalf(d - whole);
            }
    return warp;
}
} // namespace photon::esd4d
#endif // ESD4D_HAS_PRECISE_ALIGNMENT
#endif // PHOTON_DISCOVER_TUNABLES
