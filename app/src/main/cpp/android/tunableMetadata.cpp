#include <iterator>
#include <jni.h>

namespace {
constexpr const char* groups[] = {
#include "Esd4dMetadata.inc"
#include "PostNodeMetadata.inc"
};
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_particlesdevs_photoncamera_settings_TunableSettingsAdapter_readMetadata(JNIEnv* env, jclass) {
    auto stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;
    auto result = env->NewObjectArray(std::size(groups), stringClass, nullptr);
    if (!result) return nullptr;
    for (jsize i = 0; i < static_cast<jsize>(std::size(groups)); ++i) {
        auto group = env->NewStringUTF(groups[i]);
        if (!group) return nullptr;
        env->SetObjectArrayElement(result, i, group);
        env->DeleteLocalRef(group);
        if (env->ExceptionCheck()) return nullptr;
    }
    return result;
}
