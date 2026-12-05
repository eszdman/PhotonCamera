#include "ImageNoise.hpp"
#include <jni.h>
#include <android/asset_manager_jni.h>

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_ml_ImageNoiseEstimator_loadModel(
    JNIEnv* env, jclass, jobject assets) {
    try {
        noise::networkConfig(AAssetManager_fromJava(env, assets));
    } catch (const std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
    }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_particlesdevs_photoncamera_processing_ml_ImageNoiseEstimator_predictNative(
    JNIEnv* env, jclass, jobject buffer, jint width, jint height, jint stride, jfloat layer) {
    if (!buffer || width <= 0 || height <= 0 || stride < width ||
        env->GetDirectBufferCapacity(buffer) < jlong(stride) * height) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid direct float guide");
        return nullptr;
    }
    try {
        auto guide = static_cast<const float*>(env->GetDirectBufferAddress(buffer));
        auto result = noise::predictGuide(guide, width, height, stride, layer);
        const float values[] = {result.shot, result.offset, result.confidence, result.usable ? 1.f : 0.f};
        auto output = env->NewFloatArray(4);
        if (output)
            env->SetFloatArrayRegion(output, 0, 4, values);
        return output;
    } catch (const std::exception& error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), error.what());
        return nullptr;
    }
}
