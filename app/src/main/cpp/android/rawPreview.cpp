#include <jni.h>
#include <cmath>
#include "photon_histogram.hpp"
#include "raw_preview.hpp"
#include "preview_stats.hpp"

// The GL thread maps a completed pixel-pack buffer only for this call. The
// OES pass has already downsampled it; do not use the gallery's stride-3 gather.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_particlesdevs_photoncamera_ui_camera_views_viewfinder_DspHistogram_count(
        JNIEnv* env, jclass, jobject rgba, jintArray bins) {
    namespace preview = photon::preview;
    constexpr int bytes = preview::width * preview::height * 4;
    if (!rgba || !bins || env->GetDirectBufferCapacity(rgba) < bytes) return JNI_FALSE;
    const int words = env->GetArrayLength(bins);
    const auto* pixels = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rgba));
    alignas(64) uint32_t stats[preview::histogramWords + preview::tileCount];
    if (!preview::rgba8Stats(pixels, stats, words)) return JNI_FALSE;
    env->SetIntArrayRegion(bins, 0, words, reinterpret_cast<const jint*>(stats));
    return !env->ExceptionCheck();
}


namespace {
constexpr int shadingBytes = photon::preview::width * photon::preview::height * 4 * sizeof(float);
float* shadingGrid(JNIEnv* env, jobject grid) {
    if (!grid || env->GetDirectBufferCapacity(grid) < shadingBytes) return nullptr;
    auto* data = static_cast<float*>(env->GetDirectBufferAddress(grid));
    return uintptr_t(data) % alignof(float) ? nullptr : data;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_particlesdevs_photoncamera_capture_PreviewLensShading_expand(
        JNIEnv* env, jclass, jfloatArray factors, jint columns, jint rows, jint cfa,
        jint left, jint top, jint right, jint bottom, jfloat firstX, jfloat firstY,
        jfloat lastX, jfloat lastY, jobject grid) {
    float* dst = shadingGrid(env, grid);
    if (!dst || !factors || columns < 1 || columns > 64 || rows < 1 || rows > 64 ||
        env->GetArrayLength(factors) != columns * rows * 4 ||
        !std::isfinite(firstX) || !std::isfinite(firstY) ||
        !std::isfinite(lastX) || !std::isfinite(lastY)) return JNI_FALSE;
    auto* src = env->GetFloatArrayElements(factors, nullptr);
    if (!src) return JNI_FALSE;
    photon::preview::ShadingMap map{src, columns, rows, firstX, firstY, lastX, lastY};
    bool ok = photon::preview::prepareShading(map, cfa, left, top, right, bottom, dst);
    env->ReleaseFloatArrayElements(factors, src, JNI_ABORT);
    return ok;
}

// Both direct buffers belong to the caller. The camera plane must never escape
// this call; only the small linear frame survives for subsequent preview stages.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_particlesdevs_photoncamera_capture_RawPreviewAnalyzer_analyze(
        JNIEnv* env, jclass, jobject plane, jint limit, jint width, jint height,
        jint rowBytes, jint pixelBytes, jint bits, jint cfa,
        jint left, jint top, jint right, jint bottom, jfloatArray black, jint white,
        jobject linear, jintArray bins, jobject shading) {
    namespace preview = photon::preview;
    constexpr int pitch = preview::width * 4 * sizeof(uint16_t);
    constexpr int count = 3 * 256;
    if (!plane || !linear || !black || !bins || limit <= 0 ||
        env->GetDirectBufferCapacity(plane) < limit ||
        env->GetDirectBufferCapacity(linear) < pitch * preview::height ||
        env->GetArrayLength(black) != 4 || env->GetArrayLength(bins) != count) return JNI_FALSE;
    auto* data = static_cast<const uint8_t*>(env->GetDirectBufferAddress(plane));
    auto* rgba = static_cast<uint16_t*>(env->GetDirectBufferAddress(linear));
    if (reinterpret_cast<uintptr_t>(rgba) % alignof(uint16_t)) return JNI_FALSE;
    preview::Input input{data, size_t(limit), width, height, rowBytes, pixelBytes, bits, cfa,
                         left, top, right, bottom, {}, white};
    input.shading = shadingGrid(env, shading);
    env->GetFloatArrayRegion(black, 0, 4, input.black.data());
    if (env->ExceptionCheck() || !preview::prepare(input, rgba)) return JNI_FALSE;
    alignas(64) uint32_t counts[count];
    if (photon::histogram::preview16f(rgba, preview::width, preview::height, pitch, counts))
        return JNI_FALSE;
    env->SetIntArrayRegion(bins, 0, count, reinterpret_cast<const jint*>(counts));
    return !env->ExceptionCheck();
}
