#include "refine_net.h"
#include "observations.h"
#ifndef PHOTON_REFINE_NET_APK_ASSETS
#include "../../framework/EmbeddedModelReader.hpp"
#include <string>
CMRC_DECLARE(esdmodel);
#endif
#include <net.h>
#include <algorithm>
#include <cmath>
#include <stdexcept>

using halide_align::MatcherL0Plane;
namespace {
constexpr int threads = 4;
int tiles(int extent) { return std::max(1, (extent - 16) / 8 + 1); }
float middle(float a, float b, float c) { return std::max(std::min(a, b), std::min(std::max(a, b), c)); }
// For three sorted rows, the median of nine is the median of the largest
// row minimum, the middle row median, and the smallest row maximum.
float median9(const float *a, const float *b, const float *c, int k) {
    float lo[3], mid[3], hi[3];
    const float *rows[] = {a, b, c};
    for (int j = 0; j < 3; ++j) {
        auto p = rows[j] + k;
        float l = std::min(p[-2], p[0]), h = std::max(p[-2], p[0]);
        lo[j] = std::min(l, p[2]);
        mid[j] = std::max(l, std::min(h, p[2]));
        hi[j] = std::max(h, p[2]);
    }
    return middle(std::max({lo[0], lo[1], lo[2]}), middle(mid[0], mid[1], mid[2]),
                  std::min({hi[0], hi[1], hi[2]}));
}
void validate_seed(const float *seed, std::size_t count, int sx, int sy) {
    if (!seed || count != 2ULL * sx * sy ||
        !std::all_of(seed, seed + count, [](float x) { return std::isfinite(x) && std::abs(x) <= 4096; }))
        throw std::invalid_argument("Invalid seed");
}
void apply_head(const ncnn::Net &net, const ncnn::Mat &input, float* field,
                              int threads) {
    int w = input.w, h = input.h;
    auto ex = net.create_extractor();
    ncnn::Mat out;
    if (ex.input("in0", input) || ex.extract("out0", out) || out.w != w || out.h != h || out.c != 3)
        throw std::runtime_error("Invalid fast refiner output");
    const int stride = 2 * (w + 2);
    std::vector<float> local(h * stride);
    const float *mx = input.channel(0), *my = input.channel(1);
    const float *dx = out.channel(0), *dy = out.channel(1), *gate = out.channel(2);
#pragma omp parallel num_threads(threads)
    {
#pragma omp for
        for (int y = 0; y < h; ++y) {
            float *row = local.data() + stride * y + 2;
            for (int x = 0; x < w; ++x) {
                int i = y * w + x;
                row[2 * x] = field[2 * i] + mx[i] + std::clamp(dx[i], -4.f, 4.f);
                row[2 * x + 1] = field[2 * i + 1] + my[i] + std::clamp(dy[i], -4.f, 4.f);
            }
            row[-2] = row[0];
            row[-1] = row[1];
            row[2 * w] = row[2 * w - 2];
            row[2 * w + 1] = row[2 * w - 1];
        }
#pragma omp for
        for (int y = 0; y < h; ++y) {
            auto b = local.data() + y * stride + 2;
            auto a = y > 0 ? b - stride : b;
            auto c = y + 1 < h ? b + stride : b;
            for (int k = 0; k < 2 * w; ++k) {
                float smoothed = median9(a, b, c, k);
                field[y * 2 * w + k] =
                    smoothed + std::clamp(gate[y * w + k / 2], 0.f, 1.f) * (b[k] - smoothed);
            }
        }
        // Reuse the padded workspace for the final edge-preserving average.
#pragma omp for
        for (int y = 0; y < h; ++y) {
            float *dest = local.data() + y * stride + 2;
            std::copy_n(field + 2 * y * w, 2 * w, dest);
            std::copy_n(dest, 2, dest - 2);
            std::copy_n(dest + 2 * w - 2, 2, dest + 2 * w);
        }
#pragma omp for
        for (int y = 0; y < h; ++y) {
            auto row = local.data() + y * stride + 2;
            const float *rows[] = {y ? row - stride : row, row, y + 1 < h ? row + stride : row};
            for (int x = 0; x < w; ++x) {
                float u = row[2 * x], v = row[2 * x + 1], du = 0, dv = 0, sum = 1;
                for (int j = 0; j < 3; ++j) {
                    for (int i = -1; i <= 1; ++i) {
                        if (j == 1 && i == 0)
                            continue;
                        const float *neighbor = rows[j] + 2 * (x + i);
                        float dx = neighbor[0] - u, dy = neighbor[1] - v;
                        float weight = std::max(0.f, 1 - (dx * dx + dy * dy) * (1.f / (.32f * .32f)));
                        du += weight * dx;
                        dv += weight * dy;
                        sum += weight;
                    }
                }
                field[2 * (y * w + x)] = u + du / sum;
                field[2 * (y * w + x) + 1] = v + dv / sum;
            }
        }
    }
}

struct Model {
    ncnn::Net net;

    explicit Model(AAssetManager* assets) {
        net.opt.num_threads = threads;
        net.opt.use_fp16_storage = false;
        net.opt.use_fp16_arithmetic = false;
#ifdef PHOTON_REFINE_NET_APK_ASSETS
        if (!assets || net.load_param(assets, "models/refineNet.ncnn.param") ||
            net.load_model(assets, "models/refineNet.ncnn.bin"))
#else
        auto fs = cmrc::esdmodel::get_filesystem();
        auto param = fs.open("refineNet.ncnn.param");
        photon::EmbeddedModelReader weights(fs.open("refineNet.ncnn.bin"));
        if (net.load_param_mem(std::string(param.begin(), param.end()).c_str()) || net.load_model(weights))
#endif
            throw std::runtime_error("Could not load refineNet model assets");
    }
};

const ncnn::Net& model(AAssetManager* assets = nullptr) {
    static const Model instance(assets);
    return instance.net;
}
MatcherL0Plane guide(int width, int height, int stride, const void* pixels, bool q3) {
    return {width, height, stride, q3 ? nullptr : static_cast<const uint8_t*>(pixels),
            q3 ? static_cast<const uint16_t*>(pixels) : nullptr};
}
} // namespace

struct RefineNet {
    halide_align::L0Reference base;
    const ncnn::Net& net;
};

bool refine_net_load(AAssetManager* assets) noexcept {
    try {
        model(assets);
        return true;
    } catch (const std::exception&) {
        return false;
    }
}

RefineNet* refine_net_create(int width, int height, int stride, const void* base, bool q3) noexcept {
    try {
        return new RefineNet{halide_align::L0Reference(guide(width, height, stride, base, q3)), model()};
    } catch (const std::exception&) {
        return nullptr;
    }
}
void refine_net_destroy(RefineNet* net) noexcept { delete net; }

bool refine_net_run(const RefineNet* net, const void* alt, int stride, const float* seed,
                    std::size_t seedCount, float* dense, std::size_t denseCount) noexcept {
    if (!net || !dense) return false;
    try {
        const auto& base = net->base;
        validate_seed(seed, seedCount, tiles(base.width / 2), tiles(base.height / 2));
        const int nx = tiles(base.width), ny = tiles(base.height);
        if (denseCount != 2ULL * nx * ny) return false;
        ncnn::Mat features(nx, ny, 16);
        if (features.empty()) return false;
        observe_l0(base, guide(base.width, base.height, stride, alt, base.precise), seed, features.channel(0),
                   features.cstep, dense, threads);
        apply_head(net->net, features, dense, threads);
        return true;
    } catch (const std::exception&) {
        return false;
    }
}
