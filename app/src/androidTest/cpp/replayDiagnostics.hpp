// Android debug replay observes the same fields and packed buffers consumed by the Vulkan merge.
#pragma once
#include <cmath>

namespace {
void configureReplay(JNIEnv* env, jobject replay, BurstOptions& options) {
    auto cls = env->GetObjectClass(replay);
    auto field = [&](const char* name, const char* type) {
        auto id = env->GetFieldID(cls, name, type);
        checkJava(env);
        return id;
    };
    options.alignmentNoiseScale = env->GetFloatField(replay, field("alignmentNoiseScale", "F"));
    if (!std::isfinite(options.alignmentNoiseScale) || options.alignmentNoiseScale < 0)
        throw std::invalid_argument("Invalid replay alignment noise scale");
    if (env->GetBooleanField(replay, field("observeMotion", "Z"))) {
        auto motion = env->GetMethodID(cls, "motion", "(IIIILjava/nio/ByteBuffer;)V");
        checkJava(env);
        options.inspectMotion = [=](size_t index, Warp& warp) {
            auto view = env->NewDirectByteBuffer(warp.field.data(), warp.field.size() * sizeof(float));
            checkJava(env);
            env->CallVoidMethod(replay, motion, jint(index), warp.tile, warp.fieldWidth, warp.fieldHeight, view);
            env->DeleteLocalRef(view);
            checkJava(env);
        };
    }
    if (env->GetBooleanField(replay, field("observeMerge", "Z"))) {
        auto merge = env->GetMethodID(cls, "merged", "(IFFFLjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)V");
        checkJava(env);
        const auto g = geometryFor(options.sensor);
        const jlong bytes = jlong(g.rawHalfWidth + g.shiftX) * (g.rawHalfHeight + g.shiftY) * 8;
        options.inspectMerge = [=](size_t index, float weight, float s, float o,
                const uint32_t* base, const uint32_t* candidate, const uint32_t* result) {
            if (env->PushLocalFrame(3) < 0) throw std::bad_alloc();
            auto bufferView = [&](const uint32_t* pixels) {
                auto buf = env->NewDirectByteBuffer(const_cast<uint32_t*>(pixels), bytes);
                checkJava(env);
                return buf;
            };
            auto a = bufferView(base), b = bufferView(candidate), c = bufferView(result);
            env->CallVoidMethod(replay, merge, jint(index), jdouble(weight), jdouble(s), jdouble(o), a, b, c);
            env->PopLocalFrame(nullptr);
            checkJava(env);
        };
    }
}

void reportDefects(JNIEnv* env, jobject replay, const std::vector<size_t>& sites, const HotPixelStats& stats) {
    auto callback = env->GetMethodID(env->GetObjectClass(replay), "hotPixels", "([IIZ[I)V");
    checkJava(env);
    auto array = env->NewIntArray(sites.size());
    checkJava(env);
    std::vector<jint> indices(sites.begin(), sites.end());
    if (!indices.empty()) env->SetIntArrayRegion(array, 0, indices.size(), indices.data());
    checkJava(env);
    const auto& corrected = stats.correctedPerFrame;
    auto counts = env->NewIntArray(corrected.size());
    checkJava(env);
    if (!corrected.empty()) env->SetIntArrayRegion(counts, 0, corrected.size(), corrected.data());
    checkJava(env);
    env->CallVoidMethod(replay, callback, array, jint(stats.candidates), jboolean(stats.rejectedOverfull), counts);
    checkJava(env);
}
} // namespace
