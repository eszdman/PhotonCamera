#include "KernelSupportOwner.hpp"
#include "halfConvert.h"
#include "NativeJpeg.hpp"
#include "postpipeline/PostPipeline.hpp"
#include <algorithm>
#include <android/bitmap.h>
#include <android/log.h>
#include <cstring>
#include <jni.h>
#include <stdexcept>

namespace {
using namespace photon::post;

void check(JNIEnv *env) {
    if (env->ExceptionCheck())
        throw std::runtime_error("Android post callback failed");
}

std::string stringValue(JNIEnv *env, jstring value) {
    if (!value)
        throw std::invalid_argument("Missing post setting");
    const char *text = env->GetStringUTFChars(value, nullptr);
    check(env);
    struct Release {
        JNIEnv *env;
        jstring value;
        const char *text;
        ~Release() { env->ReleaseStringUTFChars(value, text); }
    } release{env, value, text};
    return text;
}

// All fields belong to the @Keep NativePost snapshot for this shot.
struct Shot {
    JNIEnv *env;
    jobject object;
    jclass type;

    jfieldID field(const char *name, const char *signature) const {
        auto id = env->GetFieldID(type, name, signature);
        check(env);
        return id;
    }
    int integer(const char *name) const { return env->GetIntField(object, field(name, "I")); }
    bool flag(const char *name) const { return env->GetBooleanField(object, field(name, "Z")); }
    float number(const char *name) const { return env->GetFloatField(object, field(name, "F")); }
    jobject reference(const char *name, const char *signature) const {
        return env->GetObjectField(object, field(name, signature));
    }
    std::vector<float> floats(const char *name) const {
        auto a = static_cast<jfloatArray>(reference(name, "[F"));
        if (!a)
            return {};
        std::vector<float> result(env->GetArrayLength(a));
        if (!result.empty())
            env->GetFloatArrayRegion(a, 0, result.size(), result.data());
        check(env);
        env->DeleteLocalRef(a);
        return result;
    }
    template <size_t N> void fill(std::array<float, N> &dst, const char *name) const {
        auto values = floats(name);
        if (values.size() != N)
            throw std::invalid_argument(name);
        std::copy(values.begin(), values.end(), dst.begin());
    }
    PostPipelineSettings::Preferences preferences() const {
        auto a = static_cast<jobjectArray>(reference("preferences", "[Ljava/lang/String;"));
        PostPipelineSettings::Preferences result;
        const int count = env->GetArrayLength(a);
        if (count % 2)
            throw std::invalid_argument("Incomplete post preferences");
        for (int i = 0; i < count; i += 2) {
            auto key = static_cast<jstring>(env->GetObjectArrayElement(a, i));
            auto value = static_cast<jstring>(env->GetObjectArrayElement(a, i + 1));
            check(env);
            result.emplace(stringValue(env, key), stringValue(env, value));
            env->DeleteLocalRef(key);
            env->DeleteLocalRef(value);
        }
        return result;
    }
};

std::vector<uint32_t> packHalf(const std::vector<float> &values) {
    if (values.size() % 4)
        throw std::invalid_argument("Incomplete RGBA calibration grid");
    std::vector<uint32_t> packed(values.size() / 2);
    for (size_t i = 0; i < packed.size(); ++i)
        packed[i] = f32ToF16(values[2 * i]) | (uint32_t(f32ToF16(values[2 * i + 1])) << 16);
    return packed;
}

PostPipelineSettings captureSettings(const Shot &shot, bool mergedRgb) {
    PostPipelineSettings p;
    p.loadTunables(shot.preferences());
    p.sensorMode = shot.integer("sensorMode");
    p.mergedRgb = mergedRgb;
    p.linear.denoise = shot.flag("denoise");
    p.linear.noiseS = shot.number("noiseS");
    p.linear.noiseO = shot.number("noiseO");
    shot.fill(p.linear.whitePoint, "whitePoint");
    shot.fill(p.linear.monoBlackLevel, "blackLevel");
    p.bayer.cfaPattern = shot.integer("cfa");
    p.bayer.mapSize = {shot.integer("mapWidth"), shot.integer("mapHeight")};
    p.bayer.gainMap = packHalf(shot.floats("gainMap"));
    p.wideAspect = shot.flag("wideAspect");
    p.fullRawSize = {shot.integer("fullWidth"), shot.integer("fullHeight")};
    p.kernelSigma = shot.number("kernelSigma");
    p.display.rotationDegrees = shot.integer("rotation");
    p.display.mirror = shot.flag("mirror");
    p.display.sharpness = shot.number("sharpness");
    p.display.captureIntensity = shot.number("captureIntensity");
    p.display.captureRadius = shot.number("captureRadius");
    p.display.captureSharpening = p.display.captureIntensity != 0;
    auto aberration = shot.floats("aberration");
    if (!aberration.empty()) {
        if (aberration.size() != 8)
            throw std::invalid_argument("Invalid aberration coefficients");
        std::copy(aberration.begin(), aberration.end(), p.display.aberration.begin());
    }
    p.tone.sensorPixels = {shot.integer("sensorWidth"), shot.integer("sensorHeight")};
    shot.fill(p.tone.sensorToIntermediate, "sensorMatrix");
    shot.fill(p.tone.intermediateToSRGB, "displayMatrix");
    auto cube = shot.floats("cube");
    if (!cube.empty()) {
        if (cube.size() != 27)
            throw std::invalid_argument("Invalid correction cube");
        auto &matrices = p.tone.colorCube.emplace();
        for (int i = 0; i < 3; ++i)
            std::copy_n(cube.begin() + 9 * i, 9, matrices[i].begin());
    }
    p.tone.hsvMap = shot.floats("hsv");
    p.tone.hsvSize = {shot.integer("hsvWidth"), shot.integer("hsvHeight")};
    p.tone.saturation = shot.number("saturation");
    p.tone.contrast = shot.number("contrast");
    p.tone.shadows = shot.number("shadows");
    return p;
}

class BitmapPixels {
    JNIEnv *env;
    jobject bitmap;
    void *pixels = nullptr;

public:
    AndroidBitmapInfo info{};
    BitmapPixels(JNIEnv *e, jobject b) : env(e), bitmap(b) {
        if (!b || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
            info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
            throw std::runtime_error("Cannot access RGBA8 post bitmap");
    }
    ~BitmapPixels() { AndroidBitmap_unlockPixels(env, bitmap); }
    uint8_t *row(int y) { return static_cast<uint8_t *>(pixels) + size_t(y) * info.stride; }
};

void copyOutput(JNIEnv* env, jobject bitmap, Size size, const uint32_t* pixels) {
    BitmapPixels out(env, bitmap);
    if (out.info.width != uint32_t(size.x) || out.info.height != uint32_t(size.y))
        throw std::runtime_error("Post bitmap dimensions do not match the readback");
    for (int y = 0; y < size.y; ++y)
        std::memcpy(out.row(y), pixels + size_t(y) * size.x, size_t(size.x) * 4);
}

jobject outputBitmap(const Shot &shot, Size size, const uint32_t *pixels) {
    auto create = shot.env->GetStaticMethodID(shot.type, "bitmap", "(II)Landroid/graphics/Bitmap;");
    check(shot.env);
    auto bitmap = shot.env->CallStaticObjectMethod(shot.type, create, size.x, size.y);
    check(shot.env);
    copyOutput(shot.env, bitmap, size, pixels);
    return bitmap;
}
} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_particlesdevs_photoncamera_processing_postpipeline_NativePost_render(
    JNIEnv *env, jobject self, jobject raw, jobject kernels, jobject watermark, jobject lut, jfloat gainScale,
    jobject jpeg) {
    try {
        photon::CaptureTimings wall, gpu;
        Shot shot{env, self, env->GetObjectClass(self)};
        const Size size{shot.integer("width"), shot.integer("height")};
        const int64_t pixels = int64_t(size.x) * size.y;
        if (size.x <= 0 || size.y <= 0 || pixels > INT32_MAX / 2 || !raw)
            throw std::invalid_argument("Invalid capture dimensions");
        const auto bytes = env->GetDirectBufferCapacity(raw);
        const bool rgb = bytes == pixels * 6;
        auto *input = static_cast<const uint16_t *>(env->GetDirectBufferAddress(raw));
        if (!input || (!rgb && bytes != pixels * 2))
            throw std::invalid_argument("Invalid FP16 capture buffer");
        auto p = captureSettings(shot, rgb);
        p.timings = &wall;
        p.gpuTimings = &gpu;
        if (kernels) {
            p.kernelMap.size = {shot.integer("kernelWidth"), shot.integer("kernelHeight")};
            const auto texels = int64_t(p.kernelMap.size.x) * p.kernelMap.size.y;
            const auto *data = env->GetDirectBufferAddress(kernels);
            if (!data || p.kernelMap.size.x <= 0 || p.kernelMap.size.y <= 0 || texels > INT32_MAX / 8 ||
                env->GetDirectBufferCapacity(kernels) != texels * 4)
                throw std::invalid_argument("Invalid FP16 reference kernel map");
            p.denoiseSupport = photon::kernelSupportFor(data);
            p.kernelMap.pixels.resize(texels * 2);
            std::memcpy(p.kernelMap.pixels.data(), data, texels * 8);
        }
        if (watermark) {
            BitmapPixels src(env, watermark);
            p.display.watermark.size = {int(src.info.width), int(src.info.height)};
            auto &out = p.display.watermark.pixels;
            out.resize(size_t(src.info.width) * src.info.height * 2);
            for (unsigned y = 0; y < src.info.height; ++y) {
                const auto *row = src.row(y);
                for (size_t i = 0; i < size_t(src.info.width) * 2; ++i)
                    out[size_t(y) * src.info.width * 2 + i] =
                        f32ToF16(row[2 * i] / 255.f) | (uint32_t(f32ToF16(row[2 * i + 1] / 255.f)) << 16);
            }
        }
        if (lut) {
            BitmapPixels src(env, lut);
            p.tone.postLut.size = {int(src.info.width), int(src.info.height)};
            p.tone.postLut.pixels.resize(size_t(src.info.width) * src.info.height);
            for (unsigned y = 0; y < src.info.height; ++y)
                std::memcpy(p.tone.postLut.pixels.data() + size_t(y) * src.info.width, src.row(y),
                            src.info.width * 4);
        }
        const auto cache =
            stringValue(env, static_cast<jstring>(shot.reference("cache", "Ljava/lang/String;")));
        using photon::gpu::ComputeContext;
        wall.mark("metadataAndAssets");
        auto ctx = std::make_unique<ComputeContext>(cache, ComputeContext::QueuePriority::background);
        wall.mark("createContext");
        SdrImage gain;
        auto readback = renderPostReadback(*ctx, size, input, bytes / 2, p, shot.flag("hdr") ? &gain : nullptr, gainScale);
        wall.mark("rendererTeardown");
        auto outputs = env->NewObjectArray(2, env->FindClass("android/graphics/Bitmap"), nullptr);
        check(env);
        const bool nativeJpeg = jpeg && photon::android::NativeJpeg::available();
        if (!nativeJpeg) {
            env->SetObjectArrayElement(outputs, 0, outputBitmap(shot, readback.size, readback.pixels.get()));
            check(env);
            if (!gain.pixels.empty()) {
                env->SetObjectArrayElement(outputs, 1, outputBitmap(shot, gain.size, gain.pixels.data()));
                check(env);
            }
            wall.mark("copyBitmaps");
        }
        auto saveTiming = [&](const char* field, const photon::CaptureTimings& timing) {
            auto id = shot.field(field, "Ljava/lang/String;");
            auto value = env->NewStringUTF(timing.summary().c_str());
            check(env);
            env->SetObjectField(self, id, value);
            check(env);
        };
        saveTiming("wallStages", wall);
        saveTiming("gpuStages", gpu);
        __android_log_print(ANDROID_LOG_INFO, "PostPipeline", "C++ Vulkan rendered %dx%d, Ultra HDR=%d",
                            readback.size.x, readback.size.y, !gain.pixels.empty());
        if (nativeJpeg) {
            auto frame = std::make_unique<photon::android::NativeJpeg>(
                    std::move(ctx), std::move(readback), std::move(gain), gainScale);
            auto adopt = env->GetMethodID(env->GetObjectClass(jpeg), "adopt", "(JIIZ)V");
            check(env);
            env->CallVoidMethod(jpeg, adopt, reinterpret_cast<jlong>(frame.get()),
                                frame->base.size.x, frame->base.size.y, jboolean(!frame->gain.pixels.empty()));
            check(env);
            frame.release(); // Closed by the capture processor, including exceptional exits.
        }
        return outputs;
    } catch (const std::exception &e) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeJpeg_copyBase(JNIEnv* env, jclass, jlong handle,
                                                                          jobject bitmap) {
    try {
        const auto& base = reinterpret_cast<photon::android::NativeJpeg*>(handle)->base;
        copyOutput(env, bitmap, base.size, base.pixels.get());
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
    }
}
