#include "photon_histogram.hpp"
#include "PreviewLlf.hpp"
#include "HalideRuntime.h"
#include "gallery_gather.hpp"
#include "hist_half.h"
#include "hist_parallel.h"
#include "hist_scene.h"
#include "hist_preview.h"
#include "develop_preview.h"
#include "preview_meter.h"
#include "raw_preview.hpp"
#include <algorithm>
#include <cmath>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include "hist_serial.h"
#include "hist_unorm.h"
#include <cstdio>

namespace photon { namespace histogram {
// This DSO hides its Halide runtime (independent of the burst alignment DSO).
// Do not let the runtime's default error handler abort the camera process.
void initRuntime() {
    static const bool initialized = [] {
        halide_set_error_handler([](void*, const char* msg) {
            std::fprintf(stderr, "Photon histogram: %s\n", msg);
        });
        installPreviewLlfHooks();
        return true;
    }();
    (void)initialized;
}

namespace {
bool valid(const void* host, int w, int h, int stride, int channels, int bytes) {
    return host && w > 0 && h > 0 && int64_t(w) * channels * bytes <= stride &&
           int64_t(h) * stride <= INT32_MAX && stride % bytes == 0 &&
           reinterpret_cast<uintptr_t>(host) % bytes == 0;
}

struct View {
    halide_dimension_t dims[2];
    halide_buffer_t buffer{};
    View(const void* host, halide_type_t type, int x, int y, int pitch)
        : dims{{0, x, 1, 0}, {0, y, pitch, 0}} {
        buffer.host = static_cast<uint8_t*>(const_cast<void*>(host));
        buffer.type = type;
        buffer.dimensions = 2;
        buffer.dim = dims;
    }
    View(const View&) = delete;
};
} // namespace

int rgba8Dense(const void* pixels, int width, int height, int rowBytes, int bins, uint32_t* counts) {
    if (!counts || bins < 16 || bins > 16384 || !valid(pixels, width, height, rowBytes, 4, 1)) return -1;
    initRuntime();
    View src(pixels, halide_type_of<uint8_t>(), 4 * width, height, rowBytes);
    View dst(counts, halide_type_of<int32_t>(), bins, 3, bins);
    if (bins == 256) {
        auto kernel = int64_t(width) * height < 4000000 ? hist_serial : hist_parallel;
        return kernel(&src.buffer, &dst.buffer);
    }
    float scale = float(bins - 1);
    return hist_unorm(&src.buffer, bins, scale, scale, scale, 0.f, &dst.buffer);
}

int rgba8(const void* pixels, int width, int height, int rowBytes, int bins, uint32_t* counts) {
    if (!counts || bins < 16 || bins > 16384 || !valid(pixels, width, height, rowBytes, 4, 1)) return -1;
    detail::GallerySamples samples(pixels, width, height, rowBytes);
    if (!samples.pixels) return -1;
    return rgba8Dense(samples.pixels.get(), samples.width, samples.height, 4 * samples.width, bins, counts);
}

int rgba16f(const void* pixels, int width, int height, int rowBytes, int bins,
            const std::array<float, 3>& exposure, float offset, uint32_t* counts) {
    if (!counts || bins < 16 || bins > 16384 || !valid(pixels, width, height, rowBytes, 4, 2)) return -1;
    initRuntime();
    View src(pixels, halide_type_of<uint16_t>(), 4 * width, height, rowBytes / 2);
    View dst(counts, halide_type_of<int32_t>(), bins, 3, bins);
    float scale = float(bins - 1);
    return hist_half(&src.buffer, bins, exposure[0] * scale, exposure[1] * scale,
                     exposure[2] * scale, offset, &dst.buffer);
}

int preview16f(const void* pixels, int width, int height, int rowBytes, uint32_t* counts) {
    if (!counts || !valid(pixels, width, height, rowBytes, 4, 2)) return -1;
    initRuntime();
    View src(pixels, halide_type_of<uint16_t>(), 4 * width, height, rowBytes / 2);
    View dst(counts, halide_type_of<int32_t>(), 256, 3, 256);
    return hist_preview(&src.buffer, &dst.buffer);
}

#if defined(__aarch64__)
namespace {
// Fixed, dense RGBA16F grid from raw_preview.hpp. Widen the nonnegative
// samples before arithmetic. Use real FP32 division in the same order as
// PreviewMeter: multiplying by a reciprocal can move a sample across a bin.
void meterNeon(const uint16_t* linear, int bins, const std::array<float, 3>& scale, uint32_t* counts) {
    constexpr int pixels = preview::width * preview::height;
    static_assert(pixels % 4 == 0);
    std::fill_n(counts, 3 * bins, 0u);
    auto* green = counts + bins;
    auto* blue = green + bins;
    const auto last = vdupq_n_u32(bins - 1);
    const auto widen = [](uint16x4_t words) { return vcvt_f32_f16(vreinterpret_f16_u16(words)); };
    for (int i = 0; i < pixels; i += 4) {
        const auto p = vld4_u16(linear + 4 * i);
        const auto lens = vmaxq_f32(widen(p.val[3]), vdupq_n_f32(1.f));
        const auto index = [&](uint16x4_t words, float factor) {
            const auto scaled = vmulq_n_f32(widen(words), factor);
            return vminq_u32(vcvtq_u32_f32(vdivq_f32(scaled, lens)), last);
        };
        const auto r = index(p.val[0], scale[0]);
        const auto g = index(p.val[1], scale[1]);
        const auto b = index(p.val[2], scale[2]);
        // A scatter must preserve multiple hits to the same bin, even when
        // all four lanes coincide. Interleave independent channel updates.
        for (int lane = 0; lane < 4; ++lane) {
            ++counts[r[lane]];
            ++green[g[lane]];
            ++blue[b[lane]];
        }
    }
}
} // namespace
#endif

int meterPreview(const uint16_t* linear, int bins, const std::array<float, 3>& scale, uint32_t* counts) {
    if (!linear || !counts || bins < 16 || bins > 16384) return -1;
    initRuntime();
    using namespace photon::preview;
#if defined(__aarch64__)
    meterNeon(linear, bins, scale, counts);
    return 0;
#else
    View src(linear, halide_type_of<uint16_t>(), 4 * width, height, 4 * width);
    View dst(counts, halide_type_of<int32_t>(), bins, 3, bins);
    return preview_meter(&src.buffer, bins, scale[0], scale[1], scale[2], &dst.buffer);
#endif
}

int renderPreview(const uint16_t* linear, const std::array<float, 12>& transform,
                  const std::array<float, 4096>& gammaTable, const float* exposure,
                  const std::array<float, 12>& values, uint8_t* rgba) {
    if (!linear || !exposure || !rgba || uintptr_t(linear) % 2 || uintptr_t(rgba) % 4) return -1;
    initRuntime();
    using namespace photon::preview;
    View src(linear, halide_type_of<uint16_t>(), 4 * width, height, 4 * width);
    View matrix(transform.data(), halide_type_of<float>(), 3, 4, 3);
    View gamma(gammaTable.data(), halide_type_of<float>(), 4096, 1, 4096);
    View curve(exposure, halide_type_of<float>(), 1024, 1, 1024);
    View params(values.data(), halide_type_of<float>(), 12, 1, 12);
    View dst(rgba, halide_type_of<uint32_t>(), width, height, width);
    return develop_preview(&src.buffer, &matrix.buffer, &gamma.buffer, &curve.buffer, &params.buffer, &dst.buffer);
}

int gainmap(const void* base, int baseRowBytes, const void* scene, int sceneRowBytes,
            int width, int height, int sceneWidth, int sceneHeight, uint32_t* counts) {
    if (!counts || !valid(base, width, height, baseRowBytes, 4, 1) ||
        !valid(scene, sceneWidth, sceneHeight, sceneRowBytes, 1, 2)) return -1;
    initRuntime();
    uint32_t rgb[3 * 256];
    View baseSrc(base, halide_type_of<uint8_t>(), 4 * width, height, baseRowBytes);
    View baseDst(rgb, halide_type_of<int32_t>(), 256, 3, 256);
    int status = hist_parallel(&baseSrc.buffer, &baseDst.buffer);
    if (status) return status;
    for (int i = 0; i < 256; ++i) counts[i] = rgb[i] + rgb[256 + i] + rgb[512 + i];
    View sceneSrc(scene, halide_type_of<uint16_t>(), sceneWidth, sceneHeight, sceneRowBytes / 2);
    View sceneDst(counts + 256, halide_type_of<int32_t>(), 256, 1, 256);
    return hist_scene(&sceneSrc.buffer, &sceneDst.buffer);
}
}} // namespace photon::histogram
