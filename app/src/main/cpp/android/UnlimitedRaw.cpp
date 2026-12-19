#include "packedRaw.hpp"
#include <jni.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <stdexcept>
#include <vector>

namespace {
struct Stack {
    int width, height;
    std::array<float, 4> black, limit;
    std::array<double, 4> scale;
    std::vector<double> sum;
    int frames = 0;

    Stack(int w, int h, int white, const std::array<float, 4>& levels,
          const std::array<float, 3>& neutral, int cfa)
        : width(w), height(h), black(levels) {
        if (w <= 0 || h <= 0 || int64_t(w) * h > INT32_MAX / 2)
            throw std::invalid_argument("Invalid Unlimited RAW dimensions");
        for (int site = 0; site < 4; ++site) {
            const double range = white - black[site];
            if (!(range > 0) || !std::isfinite(range))
                throw std::invalid_argument("Invalid Unlimited RAW sensor levels");
            // CFA is the red site's parity. Both green sites share a neutral value.
            const int parity = site ^ cfa;
            constexpr int colors[] = {0, 1, 1, 2};
            const float point = cfa >= 0 && cfa < 4 ? neutral[colors[parity]] : 1.f;
            if (!(point > 0) || !std::isfinite(point))
                throw std::invalid_argument("Invalid Unlimited RAW white point");
            // The original average clips each white-balanced sample before undoing the gain.
            limit[site] = range * std::min(1.f, point);
            scale[site] = 65535.0 / range;
        }
        sum.resize(size_t(w) * h);
    }

    void add(const uint8_t* raw, int stride, int bits) {
        if (frames == std::numeric_limits<int>::max())
            throw std::overflow_error("Too many Unlimited RAW frames");
        std::vector<uint16_t> decoded(bits ? width : 0);
        for (int y = 0; y < height; ++y) {
            const auto* row = raw + size_t(y) * stride;
            if (bits) {
                photon::unpackSensorSamples(row, decoded.data(), width, bits);
                row = reinterpret_cast<const uint8_t*>(decoded.data());
            }
            auto* dest = sum.data() + size_t(y) * width;
            for (int x = 0; x < width; ++x) {
                uint16_t sample;
                std::memcpy(&sample, row + 2 * x, sizeof(sample));
                const int site = 2 * (y & 1) + (x & 1);
                dest[x] += std::clamp(sample - black[site], 0.f, limit[site]);
            }
        }
        ++frames;
    }

    void finish(uint16_t* output) const {
        if (frames == 0) throw std::logic_error("No Unlimited RAW frames");
        auto weights = scale;
        for (auto& weight : weights) weight /= frames;
        for (int y = 0; y < height; ++y) {
            for (int x = 0; x < width; ++x) {
                const auto index = size_t(y) * width + x;
                const int site = 2 * (y & 1) + (x & 1);
                output[index] = static_cast<uint16_t>(std::clamp(sum[index] * weights[site], 0.0, 65535.0));
            }
        }
    }
};

void report(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_particlesdevs_photoncamera_processing_processor_UnlimitedRaw_create(
        JNIEnv* env, jclass, jint w, jint h, jint white, jfloatArray black, jfloatArray neutral, jint cfa) {
    try {
        std::array<float, 4> levels;
        std::array<float, 3> points;
        if (!black || !neutral) throw std::invalid_argument("Missing Unlimited RAW sensor levels");
        env->GetFloatArrayRegion(black, 0, levels.size(), levels.data());
        if (env->ExceptionCheck()) return 0;
        env->GetFloatArrayRegion(neutral, 0, points.size(), points.data());
        if (env->ExceptionCheck()) return 0;
        return reinterpret_cast<jlong>(new Stack(w, h, white, levels, points, cfa));
    } catch (const std::exception& e) {
        report(env, e);
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_particlesdevs_photoncamera_processing_processor_UnlimitedRaw_accumulate(
        JNIEnv* env, jclass, jlong handle, jobject input, jint stride, jint bits) {
    try {
        auto& stack = *reinterpret_cast<Stack*>(handle);
        const auto* raw = static_cast<const uint8_t*>(env->GetDirectBufferAddress(input));
        const auto rowBytes = bits ? int64_t(stack.width) * bits / 8 : int64_t(stack.width) * 2;
        if (!raw || (bits && (!photon::isCameraRaw(bits) || stack.width % 4)) || stride < rowBytes ||
            env->GetDirectBufferCapacity(input) < int64_t(stack.height - 1) * stride + rowBytes)
            throw std::invalid_argument("Invalid Unlimited RAW plane or row stride");
        stack.add(raw, stride, bits);
        return stack.frames;
    } catch (const std::exception& e) {
        report(env, e);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_processor_UnlimitedRaw_write(
        JNIEnv* env, jclass, jlong handle, jobject output) {
    try {
        auto& stack = *reinterpret_cast<Stack*>(handle);
        auto* pixels = static_cast<uint16_t*>(env->GetDirectBufferAddress(output));
        if (!pixels || env->GetDirectBufferCapacity(output) < int64_t(stack.width) * stack.height * 2)
            throw std::invalid_argument("Invalid Unlimited RAW output buffer");
        stack.finish(pixels);
    } catch (const std::exception& e) {
        report(env, e);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_processor_UnlimitedRaw_destroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Stack*>(handle);
}
