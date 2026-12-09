#include "postpipeline/PostPipeline.hpp"
#include <android/bitmap.h>
#include <cstring>
#include <jni.h>
#include <stdexcept>

extern "C" JNIEXPORT jintArray JNICALL
Java_com_particlesdevs_photoncamera_processing_postpipeline_VulkanHistogram_compute(JNIEnv* env, jclass, jobject bitmap, jint bins) {
    try {
        AndroidBitmapInfo info{};
        if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
            info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
            throw std::invalid_argument("Expected an RGBA8 histogram bitmap");

        photon::post::SdrImage image{{int(info.width), int(info.height)}, {}};
        image.pixels.resize(size_t(info.width) * info.height);
        void* pixels;
        if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
            throw std::runtime_error("Cannot read histogram bitmap");
        for (size_t y = 0; y < info.height; ++y)
            std::memcpy(image.pixels.data() + y * info.width, static_cast<const uint8_t*>(pixels) + y * info.stride,
                        info.width * sizeof(uint32_t));
        AndroidBitmap_unlockPixels(env, bitmap);

        // The gallery executor owns this device until its worker exits.
        thread_local photon::gpu::ComputeContext context({}, photon::gpu::ComputeContext::QueuePriority::background);
        auto counts = photon::post::rgbHistogram(context, image, bins);
        auto result = env->NewIntArray(counts.size());
        if (result) env->SetIntArrayRegion(result, 0, counts.size(), reinterpret_cast<const jint*>(counts.data()));
        return result;
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return nullptr;
    }
}
