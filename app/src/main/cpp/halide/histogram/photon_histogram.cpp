#include "photon_histogram.hpp"
#include "HalideRuntime.h"
#include "gallery_gather.hpp"
#include "hist_half.h"
#include "hist_parallel.h"
#include "hist_scene.h"
#include "hist_serial.h"
#include "hist_unorm.h"
#include <cstdio>

namespace photon { namespace histogram {
namespace {
// This DSO hides its Halide runtime (independent of the burst alignment DSO).
// Do not let the runtime's default error handler abort the camera process.
void initRuntime() {
    static const auto previous = halide_set_error_handler([](void*, const char* msg) {
        std::fprintf(stderr, "Photon histogram: %s\n", msg);
    });
    (void)previous;
}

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
