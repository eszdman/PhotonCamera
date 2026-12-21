#include "KernelSupportOwner.hpp"
#include "framework/DenoiseSupport.hpp"
#include "halfConvert.h"
#include "NativeFrame.hpp"
#include "ArchiveInput.hpp"
#include "postpipeline/PostPipeline.hpp"
#include <algorithm>
#include <android/asset_manager_jni.h>
#define STB_IMAGE_STATIC
#define STBI_ONLY_PNG
#define STB_IMAGE_IMPLEMENTATION
#include <stb_image.h>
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
    p.linear.noiseMultiplier = shot.number("noiseMultiplier");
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
    p.tone.displayP3 = shot.flag("displayP3");
    p.tenBitOutput = shot.flag("tenBit");
    shot.fill(p.tone.sensorToIntermediate, "sensorMatrix");
    shot.fill(p.tone.intermediateToSRGB, "displayMatrix");
    p.tone.hsvMap = shot.floats("hsv");
    p.tone.hsvSize = {shot.integer("hsvWidth"), shot.integer("hsvHeight")};
    p.tone.saturation = shot.number("saturation");
    p.tone.contrast = shot.number("contrast");
    p.tone.shadows = shot.number("shadows");
    return p;
}

// Android's bitmap decoder supplied premultiplied RGBA to both texture inputs.
SdrImage readTexture(JNIEnv* env, jobject assets, jbyteArray filename) {
    if (!filename) return {};
    std::string path(env->GetArrayLength(filename), '\0');
    env->GetByteArrayRegion(filename, 0, path.size(), reinterpret_cast<jbyte*>(path.data()));
    check(env);
    int w = 0, h = 0;
    stbi_uc* data;
    if (path.empty()) {
        auto manager = AAssetManager_fromJava(env, assets);
        std::unique_ptr<AAsset, decltype(&AAsset_close)> asset(
                AAssetManager_open(manager, "watermark/photoncamera_watermark.png", AASSET_MODE_BUFFER), AAsset_close);
        if (!asset) throw std::runtime_error("Missing watermark asset");
        auto buffer = static_cast<const stbi_uc*>(AAsset_getBuffer(asset.get()));
        if (!buffer) throw std::runtime_error("Cannot read watermark asset");
        data = stbi_load_from_memory(buffer,
                                     AAsset_getLength(asset.get()), &w, &h, nullptr, 4);
    } else {
        data = stbi_load(path.c_str(), &w, &h, nullptr, 4);
    }
    if (!data) return {};
    std::unique_ptr<stbi_uc, decltype(&stbi_image_free)> owner(data, stbi_image_free);
    SdrImage image;
    image.size = {w, h};
    image.pixels.resize(size_t(w) * h);
    for (auto& pixel : image.pixels) {
        const unsigned a = data[3];
        auto channel = [a](unsigned c) { return (c * a + 127) / 255; };
        pixel = channel(data[0]) | (channel(data[1]) << 8) | (channel(data[2]) << 16) | (a << 24);
        data += 4;
    }
    return image;
}
} // namespace

static void render(
    JNIEnv *env, jobject self, jobject raw, jobject kernels, jobject assets, jbyteArray watermark, jbyteArray lut, jobject output,
    jbyteArray dng = nullptr, jobject archive = nullptr) {
    try {
        Shot shot{env, self, env->GetObjectClass(self)};
        Size size{shot.integer("width"), shot.integer("height")};
        jlong bytes = 0;
        const uint16_t* input = nullptr;
        auto p = captureSettings(shot, false);
        const auto replayDisplay = p.tone.intermediateToSRGB;
        DngInput decoded;
        if (archive) {
            auto cache = stringValue(env, static_cast<jstring>(shot.reference("cache", "Ljava/lang/String;")));
            auto mergeSettings = static_cast<jdoubleArray>(shot.reference("replayMergeSettings", "[D"));
            decoded = mergeArchive(env, archive, assets, cache, p, mergeSettings);
            if (!output) return; // DNG-only replay ends at the pre-tone-map merge.
            size = decoded.size;
            input = decoded.pixels.data();
            bytes = decoded.pixels.size() * 2;
        } else if (dng) {
            std::string path(env->GetArrayLength(dng), '\0');
            env->GetByteArrayRegion(dng, 0, path.size(), reinterpret_cast<jbyte*>(path.data()));
            check(env);
            if (path.empty() || path.find('\0') != std::string::npos)
                throw std::invalid_argument("Invalid DNG path");
            decoded = loadDng(path, p, p.linear.noiseMultiplier);
            size = decoded.size;
            input = decoded.pixels.data();
            bytes = decoded.pixels.size() * 2;
        } else {
            const int64_t pixels = int64_t(size.x) * size.y;
            if (size.x <= 0 || size.y <= 0 || pixels > INT32_MAX / 2 || !raw)
                throw std::invalid_argument("Invalid capture dimensions");
            bytes = env->GetDirectBufferCapacity(raw);
            p.mergedRgb = bytes == pixels * 6;
            input = static_cast<const uint16_t *>(env->GetDirectBufferAddress(raw));
            if (!input || (!p.mergedRgb && bytes != pixels * 2))
                throw std::invalid_argument("Invalid FP16 capture buffer");
            p.denoiseSupport = photon::kernelSupportFor(input);
        }
        const auto* support = p.denoiseSupport.get();
        const auto variance = p.linear.denoiseVariance(support);
        // Sample the map for diagnostics without scanning the entire RAW plane.
        double effective = 0;
        size_t samples = 0;
        if (support) {
            for (size_t i = 0; i < support->effective.size(); i += 1009) {
                effective += support->effective[i];
                ++samples;
            }
        }
        __android_log_print(ANDROID_LOG_DEBUG, "PostNoise",
                "%s mergedS=%g mergedO=%g filterS=%g filterO=%g supportFrames=%d meanEffective=%.2f",
                archive ? "burst" : dng ? "DNG" : "live", p.linear.noiseS, p.linear.noiseO,
                variance[0], variance[1], support ? support->frames : 0, samples ? effective / samples : 0.);
        if ((archive || dng) && p.tone.displayP3) {
            // File calibration targets sRGB. Convert only the render, after any merged DNG was written.
            const auto srgb = p.tone.intermediateToSRGB;
            for (int row = 0; row < 9; row += 3) {
                for (int col = 0; col < 3; ++col) {
                    p.tone.intermediateToSRGB[row + col] = replayDisplay[row] * srgb[col]
                            + replayDisplay[row + 1] * srgb[col + 3] + replayDisplay[row + 2] * srgb[col + 6];
                }
            }
        }
        if (kernels) {
            p.kernelMap.size = {shot.integer("kernelWidth"), shot.integer("kernelHeight")};
            const auto texels = int64_t(p.kernelMap.size.x) * p.kernelMap.size.y;
            const auto *data = env->GetDirectBufferAddress(kernels);
            if (!data || p.kernelMap.size.x <= 0 || p.kernelMap.size.y <= 0 || texels > INT32_MAX / 8 ||
                env->GetDirectBufferCapacity(kernels) != texels * 4)
                throw std::invalid_argument("Invalid FP16 reference kernel map");
            p.kernelMap.pixels.resize(texels * 2);
            std::memcpy(p.kernelMap.pixels.data(), data, texels * 8);
        }
        if (watermark) {
            auto image = readTexture(env, assets, watermark);
            p.display.watermark.size = image.size;
            p.display.watermark.pixels.reserve(image.pixels.size() * 2);
            for (uint32_t pixel : image.pixels) {
                for (int shift : {0, 16})
                    p.display.watermark.pixels.push_back(f32ToF16(((pixel >> shift) & 255) / 255.f) |
                            (uint32_t(f32ToF16(((pixel >> (shift + 8)) & 255) / 255.f)) << 16));
            }
        }
        p.tone.postLut = readTexture(env, assets, lut);
        constexpr float gainScale = 6.f;
        const auto cache =
            stringValue(env, static_cast<jstring>(shot.reference("cache", "Ljava/lang/String;")));
        using photon::gpu::ComputeContext;
        auto ctx = std::make_unique<ComputeContext>(cache, ComputeContext::QueuePriority::background);
        photon::CaptureTimings wall, gpu;
        p.timings = &wall;
        p.gpuTimings = &gpu;
        SdrImage gain{};
        auto readback = renderPostReadback(*ctx, size, input, bytes / 2, p, shot.flag("hdr") ? &gain : nullptr, gainScale);
        env->SetLongField(self, shot.field("postProcessingNs", "J"), wall.total().count());
        check(env);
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
        auto frame = std::make_unique<photon::android::NativeFrame>(
                std::move(ctx), std::move(readback), std::move(gain), gainScale);
        auto adopt = env->GetMethodID(env->GetObjectClass(output), "adopt", "(JIIIIZZ)V");
        check(env);
        env->CallVoidMethod(output, adopt, reinterpret_cast<jlong>(frame.get()), frame->base.size.x,
                            frame->base.size.y, frame->gain.size.x, frame->gain.size.y,
                            jboolean(frame->tenBit()), jboolean(p.tone.displayP3));
        check(env);
        frame.release();
    } catch (const std::exception &e) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass((dng || archive) ? "java/io/IOException" : "java/lang/IllegalStateException"), e.what());
    } catch (...) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass((dng || archive) ? "java/io/IOException" : "java/lang/IllegalStateException"), "Unknown native postprocessing failure");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_postpipeline_NativePost_render(
    JNIEnv* env, jobject self, jobject raw, jobject kernels, jobject assets,
    jbyteArray watermark, jbyteArray lut, jobject output) {
    render(env, self, raw, kernels, assets, watermark, lut, output);
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_postpipeline_NativePost_renderFile(
    JNIEnv* env, jobject self, jbyteArray path, jobject archive, jobject assets,
    jbyteArray watermark, jbyteArray lut, jobject output) {
    if (!path && !archive) {
        env->ThrowNew(env->FindClass("java/io/IOException"), "Missing RAW input");
        return;
    }
    render(env, self, nullptr, nullptr, assets, watermark, lut, output, path, archive);
}
