#include "microPipeline/MicroPipeline.hpp"
#include "TunablePreferences.hpp"
#include "raw_preview.hpp"
#include <cstdio>
#include <exception>
#include <memory>
#include <string>
#include <utility>

#define STB_IMAGE_STATIC
#define STBI_ONLY_PNG
#define STBI_MAX_DIMENSIONS 4096
#define STB_IMAGE_IMPLEMENTATION
#include <stb_image.h>

namespace photon::microPipeline {
ThreadPlacement consumeWorkerPlacement() noexcept; // workerAffinity.cpp
}

using photon::microPipeline::MicroPipeline;
using photon::microPipeline::PostLut;

namespace {
// Synchronous configure callback only. Never keep a JNI reference or reuse a
// previous selection when this snapshot's file is missing or malformed.
PostLut loadPostLut(JNIEnv* env, jbyteArray filename) {
    if (!filename) return {};
    const jsize length = env->GetArrayLength(filename);
    if (!length) return {};
    std::string path(length, '\0');
    env->GetByteArrayRegion(filename, 0, length, reinterpret_cast<jbyte*>(path.data()));
    if (env->ExceptionCheck() || path.find('\0') != std::string::npos) return {};

    // Check the tiled dimensions before allocating pixels. stbi_info_from_file
    // restores the file position, so a replacement cannot change the open file.
    std::unique_ptr<FILE, decltype(&std::fclose)> file(std::fopen(path.c_str(), "rb"), std::fclose);
    int width = 0, height = 0;
    if (!file || !stbi_info_from_file(file.get(), &width, &height, nullptr) ||
        !PostLut::validSize(width, height)) return {};
    int w = 0, h = 0;
    auto* data = stbi_load_from_file(file.get(), &w, &h, nullptr, STBI_rgb_alpha);
    if (!data) return {};
    std::shared_ptr<uint8_t> pixels(data, stbi_image_free);
    if (w != width || h != height) return {};
    return PostLut(std::move(pixels), w, h);
}
} // namespace

// MicroPipeline.java serializes configure/develop/close on the owning stream.
extern "C" JNIEXPORT jlong JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_create(JNIEnv*, jclass) {
    try {
        // Consume before allocation so a failed create cannot authorize a later session.
        const auto placement = photon::microPipeline::consumeWorkerPlacement();
        return reinterpret_cast<jlong>(new MicroPipeline(placement));
    } catch (const std::exception&) {
        // Stream creation includes metering scratch; never throw across JNI.
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_workerCount(JNIEnv*, jclass, jlong handle) {
    return handle ? reinterpret_cast<MicroPipeline*>(handle)->lastWorkerCount() : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_destroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<MicroPipeline*>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_configure(
        JNIEnv* env, jclass, jlong handle, jobjectArray pairs, jbyteArray lutPath) {
    if (!handle) return JNI_FALSE;
    try {
        reinterpret_cast<MicroPipeline*>(handle)->loadTunables(photon::tuning::readPreferences(env, pairs),
                [env, lutPath] { return loadPostLut(env, lutPath); });
        return JNI_TRUE;
    } catch (const std::exception&) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_applyPostLut(
        JNIEnv* env, jclass, jlong handle, jobject cube) {
    if (!handle || !cube || env->GetDirectBufferCapacity(cube) < 4 * PostLut::colors) return JNI_FALSE;
    auto* data = static_cast<uint8_t*>(env->GetDirectBufferAddress(cube));
    return data && reinterpret_cast<MicroPipeline*>(handle)->applyPostLut(data);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_develop(
        JNIEnv* env, jclass, jlong handle, jobject linear, jfloatArray matrix, jfloatArray gains,
        jfloat saturation, jfloat contrast, jfloat shadows, jfloat variance, jlong intervalNs, jobject rgba) {
    constexpr int bytes = photon::preview::width * photon::preview::height * 4;
    if (!handle || !linear || !matrix || !gains || !rgba ||
        env->GetDirectBufferCapacity(linear) < 2 * bytes || env->GetDirectBufferCapacity(rgba) < bytes ||
        env->GetArrayLength(matrix) != 9 || env->GetArrayLength(gains) != 3) return JNI_FALSE;
    auto* src = static_cast<const uint16_t*>(env->GetDirectBufferAddress(linear));
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(rgba));
    photon::microPipeline::Frame frame{{}, {}, saturation, contrast, shadows, variance, intervalNs};
    env->GetFloatArrayRegion(matrix, 0, 9, frame.matrix.data());
    env->GetFloatArrayRegion(gains, 0, 3, frame.gains.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    try {
        return reinterpret_cast<MicroPipeline*>(handle)->develop(src, frame, dst) == 0;
    } catch (const std::exception&) {
        return JNI_FALSE;
    }
}
