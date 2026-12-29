//
// Created by eszdman on 19.11.2026.
//

#include "esd4d/Alignment.hpp"
#include "esd4d/HotPixelMap.hpp"
#include "noise/NoiseNetwork.hpp"
#include "KernelSupportOwner.hpp"
#ifdef PHOTON_RAW_TELEMETRY
#include "RawProbe.hpp"
#endif
#include "esd4d/Tunables.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include <cstring>
#include <jni.h>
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
#ifdef PHOTON_RAW_TELEMETRY
    photon::rawprobe::Burst probe;
    int probeBits = 0;
#endif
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
void readTunables(JNIEnv* env, jdoubleArray tunables, Esd4dTunables& settings) {
    std::array<double, Esd4dSchema::packedSize> values;
    if (!tunables || env->GetArrayLength(tunables) != static_cast<jsize>(values.size()))
        throw std::invalid_argument("Wrong ESD4D tunables array size");
    env->GetDoubleArrayRegion(tunables, 0, values.size(), values.data());
    checkJava(env);
    photon::tuning::inject(settings, values);
}
std::filesystem::path directory(JNIEnv* env, jstring value) {
    if (!value) throw std::invalid_argument("Missing directory");
    auto path = env->GetStringUTFChars(value, nullptr);
    checkJava(env);
    try {
        std::filesystem::path result(path);
        env->ReleaseStringUTFChars(value, path);
        return result;
    } catch (...) {
        env->ReleaseStringUTFChars(value, path);
        throw;
    }
}
} // namespace

extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_settings_HotPixelStore_repairStack(
        JNIEnv* env, jclass, jstring path, jint width, jint height, jint cfa, jlong exposureNs,
        jdouble s, jdouble o, jdoubleArray tunables, jobject output) {
    try {
        BurstOptions opt;
        readTunables(env, tunables, opt.tunables);
        if (!opt.tunables.enableHotPixelCorrection) return;
        if (width <= 0 || height <= 0 || int64_t(width) * height > INT32_MAX / 2)
            throw std::invalid_argument("Invalid Unlimited RAW dimensions");
        opt.sensor = {width, height, cfa};
        opt.sensorNoise = {s, o};
        opt.hotPixelDirectory = directory(env, path);
        auto* pixels = static_cast<uint16_t*>(buffer(env, output, size_t(width) * height * 2));
        repairMappedStack(opt, exposureNs, pixels);
    } catch (const std::exception& e) { report(env, e); }
}

// Snapshot once per recording, under the same lock as live merges and reset.
extern "C" JNIEXPORT jlongArray JNICALL Java_com_particlesdevs_photoncamera_settings_HotPixelStore_snapshot(
        JNIEnv* env, jclass, jstring path, jint width, jint height, jint cfa, jint x, jint y, jboolean bin) {
    try {
        BurstOptions opt;
        opt.sensor = {width, height, cfa};
        opt.hotPixelDirectory = directory(env, path);
        BurstFrame frame;
        frame.cropOrigin = {x, y};
        frame.binned = bin;
        HotPixelMap map;
        {
            std::lock_guard lock(hotPixelStorageMutex);
            map = loadHotPixels(opt, frame);
        }
        std::vector<jlong> entries;
        entries.reserve(3 * map.size());
        for (const auto& p : map) {
            if (p.trusted()) entries.insert(entries.end(), {p.x, p.y, p.minExposureNs()});
        }
        auto array = env->NewLongArray(entries.size());
        checkJava(env);
        if (!entries.empty()) env->SetLongArrayRegion(array, 0, entries.size(), entries.data());
        return array;
    } catch (const std::exception& e) { report(env, e); }
    return nullptr;
}

extern "C" JNIEXPORT jlong JNICALL Java_com_particlesdevs_photoncamera_settings_HotPixelStore_savedHotPixels(
    JNIEnv* env, jclass, jstring root, jboolean reset) {
    try {
        auto path = directory(env, root);
        if (!reset) return static_cast<jlong>(countSavedHotPixels(path));
        resetHotPixelMaps(path);
    } catch (const std::exception& e) {
        report(env, e);
    }
    return 0;
}

#ifdef PHOTON_BURST_REPLAY
#include "replayDiagnostics.hpp"
#endif

extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_processor_KomputeBurst_add(
    JNIEnv* env, jclass, jlong handle, jobject raw, jint bits, jboolean fp16, jfloat exposure, jint iso,
    jlong exposureNs, jint x, jint y, jboolean binned, jfloatArray matrix, jshortArray samples) {
    try {
        auto& shot = capture(handle);
        auto& sensor = shot.options.sensor;
        const auto count = size_t(sensor.width) * sensor.height;
        BurstFrame frame;
        frame.layerMultiplier = exposure;
        frame.iso = iso;
        frame.exposureNs = exposureNs;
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
            // Java keeps packed buffers alive until merge() finishes.
            frame.packedBits = bits;
            frame.packedSpan = static_cast<const uint8_t*>(buffer(env, raw, bytes));
            frame.packedSpanBytes = bytes;
#ifdef PHOTON_RAW_TELEMETRY
            if (samples && photon::rawprobe::supported(bits, sensor.width, sensor.height) &&
                env->GetArrayLength(samples) == 2 * photon::rawprobe::sites) {
                photon::rawprobe::Snapshots snapshots;
                env->GetShortArrayRegion(samples, 0, snapshots.size(), snapshots.data());
                checkJava(env);
                if (shot.frames.empty()) shot.probeBits = bits;
                shot.probe.add(snapshots, frame.packedSpan, sensor.width, sensor.height, bits);
            }
#endif
        } else {
            auto* data = buffer(env, raw, count * 2);
            frame.pixels.resize(count);
            std::memcpy(frame.pixels.data(), data, count * 2);
            if (fp16)
                frame.format = SampleFormat::NormalizedF16;
        }
        shot.frames.push_back(std::move(frame));
    } catch (const std::exception& e) {
        report(env, e);
    }
}

extern "C" JNIEXPORT jstring JNICALL Java_com_particlesdevs_photoncamera_processing_processor_KomputeBurst_mergeWithTunables(
    JNIEnv* env, jobject self, jint w, jint h, jint cfa, jint white, jfloatArray black, jdouble s, jdouble o,
    jboolean binned, jdoubleArray tunables, jstring cache, jobject assets, jobject replay) {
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
        readTunables(env, tunables, opt.tunables);
        opt.pipelineCacheDirectory = directory(env, cache);
#if ESD4D_FLOWNET
        if (opt.tunables.alignerSelect == AlignerSelect::flownet && !opt.tunables.gyroOnly)
            opt.motion = makeFlowNetMotion(opt.sensor, AAssetManager_fromJava(env, assets));
#endif
        auto ctx = std::make_shared<photon::gpu::ComputeContext>(opt.pipelineCacheDirectory);
        checkMergeLimits(*ctx, geometry, opt.tunables.mergeType != MergeType::current);
        auto cls = env->GetObjectClass(self);
        auto method = [&](const char* name, const char* signature) {
            auto id = env->GetMethodID(cls, name, signature);
            checkJava(env);
            return id;
        };
        if (opt.tunables.enableHotPixelCorrection && !replay) {
            auto dir = static_cast<jstring>(env->CallObjectMethod(self, method("hotPixelDirectory", "()Ljava/lang/String;")));
            checkJava(env);
            if (dir) opt.hotPixelDirectory = directory(env, dir);
        }
        auto collect = method("collect", "(JZ)V");
        auto calibration = method("calibration", "(ZDDF)[D");
        auto bayer = method("allocateBayer", "(I)Ljava/nio/ByteBuffer;");
        auto kernels = method("allocateKernels", "(IIF)Ljava/nio/ByteBuffer;");
        auto noise = method("appliedNoise", "(DD)V");
        HotPixelStats hotPixelStats;
        if (opt.tunables.enableHotPixelCorrection) opt.hotPixelStats = &hotPixelStats;
#ifdef PHOTON_BURST_REPLAY
        if (replay) configureReplay(env, replay, opt);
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
            // Empty history or no sample within one stop: use a narrow-range
            // guide for this shot only. It is never eligible for commit.
            opt.calibration.allowLowCoverage = !opt.calibration.prior;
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
            const size_t bytes = result.normalizedBayer.size() * 2;
            auto output = env->CallObjectMethod(self, bayer, static_cast<jint>(bytes));
            checkJava(env);
            auto* bayerAddress = buffer(env, output, bytes);
            std::memcpy(bayerAddress, result.normalizedBayer.data(), bytes);
            if (result.denoiseSupport) photon::attachKernelSupport(bayerAddress, std::move(result.denoiseSupport));
            timing.mark("copyBayerOutput");
#ifdef PHOTON_RAW_TELEMETRY
            if (shot.probeBits && result.normalizedBayer.size() == size_t(w) * h) {
                const auto summary = shot.probe.summary(result.normalizedBayer.data(), w, h, shot.probeBits);
                auto log = method("logRawProbe", "(Ljava/lang/String;)V");
                auto message = env->NewStringUTF(summary.c_str());
                checkJava(env);
                env->CallVoidMethod(self, log, message);
                checkJava(env);
            }
#endif
            if (!result.kernelMap.empty()) {
                if (result.kernelMap.size() != size_t(geometry.kernelWidth) * geometry.kernelHeight * 2)
                    throw std::runtime_error("Invalid burst kernel map size");
                auto map = env->CallObjectMethod(self, kernels, geometry.kernelWidth, geometry.kernelHeight,
                                                 static_cast<jdouble>(result.kernelSigma));
                checkJava(env);
                const size_t mapBytes = result.kernelMap.size() * sizeof(uint32_t);
                std::memcpy(buffer(env, map, mapBytes), result.kernelMap.data(), mapBytes);
            }
            if (opt.tunables.enableAdaptiveNoise)
                env->CallVoidMethod(self, noise, result.appliedNoise.s, result.appliedNoise.o);
            checkJava(env);
            timing.mark("copyKernelOutput");
        }
        timing.mark("releaseNativeOutput");
        auto summary = timing.summary();
        if (opt.hotPixelStats) {
            const auto& counts = hotPixelStats.correctedPerFrame;
            summary += "\n HotPixels: detection=" + std::to_string(opt.tunables.enableHotPixelDetection) +
                       " candidates=" + std::to_string(hotPixelStats.candidates) +
                       " checked=" + std::to_string(hotPixelStats.verifiedCandidates) +
                       " overfull=" + std::to_string(hotPixelStats.rejectedOverfull) +
                       " correctedRef=" + std::to_string(counts.empty() ? 0 : counts.front()) +
                       " sensorS=" + std::to_string(opt.sensorNoise.s) + " sensorO=" + std::to_string(opt.sensorNoise.o);
        }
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
