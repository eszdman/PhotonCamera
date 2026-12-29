#pragma once

#include "framework/tuning/Preferences.hpp"
#include <jni.h>
#include <stdexcept>

namespace photon::tuning {
inline std::string stringValue(JNIEnv *env, jstring value) {
    if (!value)
        throw std::invalid_argument("Missing post setting");
    const char *text = env->GetStringUTFChars(value, nullptr);
    if (!text) throw std::runtime_error("Could not read post setting");
    struct Release {
        JNIEnv *env;
        jstring value;
        const char *text;
        ~Release() { env->ReleaseStringUTFChars(value, text); }
    } release{env, value, text};
    return text;
}

// Both the capture snapshot and microPipeline are alternating key/value strings.
inline Preferences readPreferences(JNIEnv* env, jobjectArray pairs) {
    if (!pairs) throw std::invalid_argument("Missing post preferences");
    const int count = env->GetArrayLength(pairs);
    if (count % 2) throw std::invalid_argument("Incomplete post preferences");
    Preferences result;
    result.reserve(count / 2);
    auto at = [&](int index) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(pairs, index));
        auto text = stringValue(env, value);
        env->DeleteLocalRef(value);
        return text;
    };
    for (int i = 0; i < count; i += 2) result.emplace(at(i), at(i + 1));
    return result;
}
} // namespace photon::tuning
