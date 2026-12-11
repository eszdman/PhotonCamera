#include <jni.h>
#include <android/bitmap.h>
#include <cstdint>
#include "photon_histogram.hpp"

namespace {
constexpr int kBins = 256;
constexpr int kCount = 3 * kBins;

jintArray fail(JNIEnv* env, const char* type, const char* message) {
    if (!env->ExceptionCheck()) {
        if (jclass cls = env->FindClass(type)) env->ThrowNew(cls, message);
    }
    return nullptr;
}

class PixelLock {
public:
    PixelLock(JNIEnv* env, jobject bitmap) : env_(env), bitmap_(bitmap) {}
    PixelLock(const PixelLock&) = delete;
    PixelLock& operator=(const PixelLock&) = delete;

    bool acquire(void** pixels) {
        locked_ = AndroidBitmap_lockPixels(env_, bitmap_, pixels) == ANDROID_BITMAP_RESULT_SUCCESS;
        return locked_;
    }
    bool release() {
        locked_ = false;
        return AndroidBitmap_unlockPixels(env_, bitmap_) == ANDROID_BITMAP_RESULT_SUCCESS;
    }
    ~PixelLock() { if (locked_) release(); }

private:
    JNIEnv* env_;
    jobject bitmap_;
    bool locked_ = false;
};
} // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_particlesdevs_photoncamera_processing_postpipeline_GalleryHistogram_compute(
        JNIEnv* env, jclass, jobject bitmap, jint bins) {
    if (!bitmap || bins != kBins)
        return fail(env, "java/lang/IllegalArgumentException", "Expected a bitmap and 256 bins");

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return fail(env, "java/lang/IllegalArgumentException", "Expected a software RGBA_8888 bitmap");

    // Halide's default AOT target uses signed 32-bit extents and byte offsets.
    const uint64_t rowBytes = uint64_t(info.width) * 4;
    if (!info.width || !info.height || rowBytes > info.stride ||
        uint64_t(info.stride) * info.height > INT32_MAX)
        return fail(env, "java/lang/IllegalArgumentException", "Unsupported bitmap dimensions or stride");

    alignas(64) jint counts[kCount];
    PixelLock lock(env, bitmap);
    void* pixels = nullptr;
    if (!lock.acquire(&pixels) || !pixels)
        return fail(env, "java/lang/IllegalStateException", "Cannot read bitmap pixels");

    const int status = photon::histogram::rgba8(pixels, info.width, info.height, info.stride,
                                                bins, reinterpret_cast<uint32_t*>(counts));
    if (!lock.release()) return fail(env, "java/lang/IllegalStateException", "Cannot unlock bitmap pixels");
    if (status != 0) return fail(env, "java/lang/IllegalStateException", "Halide histogram failed");

    jintArray result = env->NewIntArray(kCount);
    if (result) env->SetIntArrayRegion(result, 0, kCount, counts);
    return env->ExceptionCheck() ? nullptr : result;
}
