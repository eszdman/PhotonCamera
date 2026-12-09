//
// Created by eszdman on 19.11.2026.
//

#include "esd4d/Alignment.hpp"
#include "noise/NoiseNetwork.hpp"
#include "KernelSupportOwner.hpp"
#include "esd4d/Tunables.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include <cstring>
#include <jni.h>
#include <mutex>
#include <thread>
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
#include "halide/refineNet/refine_net.h"
#endif
#include <android/asset_manager_jni.h>
#include <stdexcept>

using namespace photon::esd4d;

namespace {
// This handle exists only during the synchronous Java collect() callback.
struct Capture {
    BurstOptions options;
    std::vector<BurstFrame> frames;
    // Guards indexed slot assignment during concurrent Java collect(); the
    // per-frame copies themselves happen outside this lock.
    std::mutex mutex;
};
Capture& capture(jlong handle) {
    if (!handle)
        throw std::invalid_argument("Missing burst");
    return *reinterpret_cast<Capture*>(handle);
}

void checkJava(JNIEnv* env) {
    if (env->ExceptionCheck())
        throw std::runtime_error("Camera callback failed");
}
void report(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}
void* buffer(JNIEnv* env, jobject object, std::size_t bytes) {
    if (object && env->GetDirectBufferCapacity(object) >= static_cast<jlong>(bytes)) {
        if (void* address = env->GetDirectBufferAddress(object))
            return address;
    }
    throw std::invalid_argument("Invalid direct camera buffer");
}
} // namespace

#ifdef PHOTON_BURST_REPLAY
#include "replayDiagnostics.hpp"
#endif

extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_processor_KomputeBurst_add(
    JNIEnv* env, jclass, jlong handle, jint index, jobject raw, jint bits, jboolean fp16, jfloat exposure, jint iso,
    jint x, jint y, jboolean binned, jfloatArray matrix) {
    try {
        auto& shot = capture(handle);
        auto& sensor = shot.options.sensor;
        const auto count = size_t(sensor.width) * sensor.height;
        BurstFrame frame;
        frame.layerMultiplier = exposure;
        frame.iso = iso;
        frame.cropOrigin = {x, y};
        frame.binned = binned;
        if (matrix) {
            frame.homography.emplace();
            env->GetFloatArrayRegion(matrix, 0, 9, frame.homography->data());
            checkJava(env);
        }
        if (bits) {
            if (bits < 1 || bits > 16 || fp16)
                throw std::invalid_argument("Invalid packed RAW format");
            size_t bytes = (uint64_t(count) * bits + 7) / 8;
            const auto* data = static_cast<const uint8_t*>(buffer(env, raw, bytes));
            if (bits == 10) {
                // Zero-copy: borrow the caller's buffer. Java keeps it alive
                // until the burst has been processed (merge() finally-close).
                frame.packedSpan = data;
                frame.packedSpanBytes = bytes;
            } else {
                frame.pixels = unpackSensorBits(sensor, data, bytes, bits);
            }
        } else {
            auto* data = buffer(env, raw, count * 2);
            frame.pixels.resize(count);
            std::memcpy(frame.pixels.data(), data, count * 2);
            if (fp16)
                frame.format = SampleFormat::NormalizedF16;
        }
        {
            std::lock_guard lock(shot.mutex);
            if (index < 0 || size_t(index) >= shot.frames.size()) shot.frames.resize(size_t(index) + 1);
            shot.frames[index] = std::move(frame);
        }
    } catch (const std::exception& e) {
        report(env, e);
    }
}

extern "C" JNIEXPORT jstring JNICALL Java_com_particlesdevs_photoncamera_processing_processor_KomputeBurst_mergeWithTunables(
    JNIEnv* env, jobject self, jint w, jint h, jint cfa, jint white, jfloatArray black, jdouble s, jdouble o,
    jboolean binned, jfloat strength, jdoubleArray tunables, jstring cache, jobject assets, jobject replay) {
    try {
        photon::CaptureTimings timing, gpu, alignmentWorker;
        Capture shot;
        auto& opt = shot.options;
        opt.timings = &timing;
        opt.mergeGpuTimings = &gpu;
        opt.alignmentWorkerTimings = &alignmentWorker;
        opt.sensor = {w, h, cfa, {}, float(white)};
        if (!black || !cache)
            throw std::invalid_argument("Missing capture metadata");
        env->GetFloatArrayRegion(black, 0, 4, opt.sensor.black.data());
        checkJava(env);
        auto geometry = geometryFor(opt.sensor);
        if (int64_t(w) * h * 2 > INT32_MAX ||
            int64_t(geometry.kernelWidth) * geometry.kernelHeight * 8 > INT32_MAX)
            throw std::invalid_argument("Burst exceeds Java buffer size");
        opt.binned = binned;
        opt.sensorNoise = {s, o};
        opt.mergeStrength = strength;
        std::array<double, Esd4dSchema::packedSize> values;
        if (!tunables || env->GetArrayLength(tunables) != static_cast<jsize>(values.size()))
            throw std::invalid_argument("Wrong ESD4D tunables array size");
        env->GetDoubleArrayRegion(tunables, 0, values.size(), values.data());
        checkJava(env);
        photon::tuning::inject(opt.tunables, values);
        auto path = env->GetStringUTFChars(cache, nullptr);
        if (!path)
            return nullptr;
        try {
            opt.pipelineCacheDirectory = path;
        } catch (...) {
            env->ReleaseStringUTFChars(cache, path);
            throw;
        }
        env->ReleaseStringUTFChars(cache, path);
        if (opt.tunables.alignerSelect == AlignerSelect::flownet && !opt.tunables.gyroOnly)
            opt.motion = makeFlowNetMotion(opt.sensor, AAssetManager_fromJava(env, assets));
        auto ctx = photon::gpu::ComputeContext::shared(opt.pipelineCacheDirectory);
        checkMergeLimits(*ctx, geometry, opt.tunables.mergeType == MergeType::cfaCoverage);
        auto cls = env->GetObjectClass(self);
        auto method = [&](const char* name, const char* signature) {
            auto id = env->GetMethodID(cls, name, signature);
            checkJava(env);
            return id;
        };
        auto collect = method("collect", "(JZ)V");
        auto calibration = method("calibration", "(ZDDF)[D");
        auto bayer = method("allocateBayer", "(I)Ljava/nio/ByteBuffer;");
        auto kernels = method("allocateKernels", "(IIF)Ljava/nio/ByteBuffer;");
        auto noise = method("appliedNoise", "(DD)V");
#ifdef PHOTON_BURST_REPLAY
        HotPixelStats hotPixelStats;
        if (replay) {
            configureReplay(env, replay, opt);
            opt.hotPixelStats = &hotPixelStats;
        }
#else
        if (replay) throw std::invalid_argument("Replay diagnostics require a debug build");
#endif
        timing.mark("contextAndMetadata");
        if (opt.tunables.enableAdaptiveNoise)
            noise::networkConfig(AAssetManager_fromJava(env, assets));
        const bool useGyro = opt.tunables.gyroOnly ||
                (opt.tunables.gyroPrealignment && opt.tunables.alignerSelect == AlignerSelect::halide);
        env->CallVoidMethod(self, collect, reinterpret_cast<jlong>(&shot), jboolean(useGyro));
        checkJava(env);
        timing.mark("collectAndUnpackRaw");
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
        if (opt.tunables.refineNet && usesHalideAlignment(opt, shot.frames.size()) &&
            !refine_net_load(AAssetManager_fromJava(env, assets)))
            throw std::runtime_error("Could not load refineNet model assets");
#endif
        auto estimate = [&](bool commit, NoiseModel n, float confidence) -> std::optional<NoiseModel> {
            auto values = static_cast<jdoubleArray>(
                env->CallObjectMethod(self, calibration, static_cast<jboolean>(commit), n.s, n.o, static_cast<jdouble>(confidence)));
            checkJava(env);
            if (!values)
                return {};
            double v[2];
            env->GetDoubleArrayRegion(values, 0, 2, v);
            checkJava(env);
            return NoiseModel{v[0], v[1]};
        };
        if (opt.tunables.enableAdaptiveNoise && opt.tunables.enableNoiseStore) {
            opt.calibration.prior = estimate(false, {}, 0);
            opt.calibration.commit = [&](NoiseModel n, float confidence) { return estimate(true, n, confidence); };
        }
        timing.mark("noiseHistory");
        {
            auto result = processBurst(opt, std::move(shot.frames), std::move(ctx));
#ifdef PHOTON_BURST_REPLAY
            if (replay && opt.tunables.enableHotPixelCorrection)
                reportDefects(env, replay, result.hotPixelSites, hotPixelStats);
#endif
            timing.mark("burstTeardown");
            size_t bytes = result.normalizedBayer.size() * 2;
            auto output = env->CallObjectMethod(self, bayer, static_cast<jint>(bytes));
            checkJava(env);
            std::memcpy(buffer(env, output, bytes), result.normalizedBayer.data(), bytes);
            timing.mark("copyBayerOutput");
            auto map = env->CallObjectMethod(self, kernels, geometry.kernelWidth, geometry.kernelHeight,
                                             static_cast<jdouble>(result.kernelSigma));
            checkJava(env);
            bytes = result.kernelMap.size() * sizeof(uint32_t);
            auto* mapAddress = buffer(env, map, bytes);
            std::memcpy(mapAddress, result.kernelMap.data(), bytes);
            if (result.denoiseSupport) photon::attachKernelSupport(mapAddress, std::move(result.denoiseSupport));
            if (opt.tunables.enableAdaptiveNoise)
                env->CallVoidMethod(self, noise, result.appliedNoise.s, result.appliedNoise.o);
            checkJava(env);
            timing.mark("copyKernelOutput");
            // Freeing the result vectors (normalized Bayer + kernel map)
            // costs ~100 ms in allocator teardown on this thread; the data
            // is already copied out, so destroy it on a detached thread
            // instead of blocking the capture path.
            try {
                std::thread([owned = std::move(result)]() mutable {}).detach();
            } catch (...) {
            }
        }
        timing.mark("releaseNativeOutput");
        auto summary = timing.summary();
        const auto gpuStages = gpu.summary();
        if (!gpuStages.empty()) summary += "\n VulkanMergeGpuMs=" + gpuStages;
        const auto worker = alignmentWorker.summary();
        if (!worker.empty()) summary += "\n HalideWorkerOverlapMs=" + worker;
        return env->NewStringUTF(summary.c_str());
    } catch (const std::exception& e) {
        report(env, e);
        return nullptr;
    }
}
