#include <jni.h>
#include <craw/Writer.h>
#include "CrawRawInput.hpp"
#include "CrawOutput.hpp"
#include "CrawPreview.hpp"
#include "TunablePreferences.hpp"
#include <android/log.h>
#include <memory>
#include <string>

namespace {
void fail(JNIEnv* env, const std::exception& e) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
}
std::string string(JNIEnv* env, jstring input) {
    if (!input) return "{}";
    const char* value = env->GetStringUTFChars(input, nullptr);
    if (!value) throw std::runtime_error("Cannot read metadata");
    std::string result(value);
    env->ReleaseStringUTFChars(input, value);
    return result;
}
craw::Writer& writer(jlong handle) {
    if (!handle) throw std::invalid_argument("CRAW writer closed");
    return *reinterpret_cast<craw::Writer*>(handle);
}
template<class T> void checkArray(JNIEnv* env, T array, size_t count) {
    if (!array || size_t(env->GetArrayLength(array)) != count)
        throw std::invalid_argument("Invalid CRAW array length");
}
std::vector<uint8_t> previewBytes(JNIEnv* env, jdoubleArray values, const uint16_t* pixels,
                                  const craw::FrameDesc& desc, jobjectArray pairs,
                                  jfloatArray controls, jfloatArray shading, jint columns, jint rows) {
    photon::PreviewCalibration calibration;
    checkArray(env, values, calibration.size());
    env->GetDoubleArrayRegion(values, 0, calibration.size(), calibration.data());
    if (env->ExceptionCheck()) throw std::runtime_error("Cannot read preview calibration");
    jfloat tone[4] = {1, 0, 0, 0};
    if (controls) {
        checkArray(env, controls, 4);
        env->GetFloatArrayRegion(controls, 0, 4, tone);
        if (env->ExceptionCheck()) throw std::runtime_error("Cannot read preview controls");
    }
    // Independent one-shot development: no live camera context or viewfinder fit.
    // No LUT loader: archived RAW thumbnails are independent of creative looks.
    try {
        photon::microPipeline::MicroPipeline pipeline;
        if (pairs) {
            try {
                pipeline.loadTunables(photon::tuning::readPreferences(env, pairs));
            } catch (const std::exception& e) {
                if (env->ExceptionCheck()) throw;
                __android_log_print(ANDROID_LOG_WARN, "CrawPreview", "Using default tuning: %s", e.what());
            }
        }
        std::vector<float> factors;
        photon::preview::ShadingMap map{};
        if (shading && columns > 0 && columns <= 64 && rows > 0 && rows <= 64 &&
                env->GetArrayLength(shading) == columns * rows * 4) {
            factors.resize(columns * rows * 4);
            env->GetFloatArrayRegion(shading, 0, columns * rows * 4, factors.data());
            if (env->ExceptionCheck()) throw std::runtime_error("Cannot read preview lens shading");
            map = {factors.data(), columns, rows, 0, 0, float(desc.width - 1), float(desc.height - 1)};
        }
        return photon::encodePreview(pixels, desc, calibration, pipeline,
                {{}, {}, tone[0], tone[1], tone[2], tone[3]}, map);
    } catch (const std::exception& e) {
        if (env->ExceptionCheck()) throw;
        __android_log_print(ANDROID_LOG_WARN, "CrawPreview", "Skipping thumbnail: %s", e.what());
        return {};
    }
}
std::vector<uint8_t> pictureBytes(JNIEnv* env, jbyteArray picture) {
    if (!picture || env->GetArrayLength(picture) > (4 << 20))
        throw std::invalid_argument("Invalid CRAW preview size");
    std::vector<uint8_t> bytes(env->GetArrayLength(picture));
    env->GetByteArrayRegion(picture, 0, bytes.size(), reinterpret_cast<jbyte*>(bytes.data()));
    if (env->ExceptionCheck()) throw std::runtime_error("Cannot read preview");
    return bytes;
}
}
#define JNI(name) Java_com_particlesdevs_photoncamera_util_CrawWriter_##name
extern "C" {
JNIEXPORT jintArray JNICALL Java_com_particlesdevs_photoncamera_gallery_helper_CrawPreview_nativeDecode(
        JNIEnv* env, jclass, jbyteArray payload, jint crc, jintArray dimensions) {
    try {
        checkArray(env, dimensions, 2);
        auto bytes = pictureBytes(env, payload);
        auto image = photon::decodePreview(bytes.data(), bytes.size(), crc);
        const jint size[] = {image.width, image.height};
        env->SetIntArrayRegion(dimensions, 0, 2, size);
        auto pixels = env->NewIntArray(image.argb.size());
        if (pixels) env->SetIntArrayRegion(pixels, 0, image.argb.size(), image.argb.data());
        return pixels;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}
JNIEXPORT jlong JNICALL JNI(nativeCreate)(JNIEnv* env, jclass, jint fd, jstring meta) {
    try { return reinterpret_cast<jlong>(photon::openCrawWriter(fd, string(env, meta)).release()); }
    catch (const std::exception& e) { fail(env, e); return 0; }
}
JNIEXPORT jint JNICALL JNI(nativeEncode)(JNIEnv* env, jclass, jobject plane,
        jint width, jint height, jint stride, jboolean raw10, jint top, jint rows,
        jboolean bin, jint cfa, jint codec, jobject output, jdoubleArray calibration, jobjectArray preview,
        jobjectArray pairs, jfloatArray controls, jfloatArray shading, jint mapColumns, jint mapRows) {
    try {
        auto raw = static_cast<const uint8_t*>(env->GetDirectBufferAddress(plane));
        auto dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(output));
        jlong size = env->GetDirectBufferCapacity(plane), capacity = env->GetDirectBufferCapacity(output);
        if (!raw || !dst || size <= 0 || capacity <= 0)
            throw std::invalid_argument("CRAW needs direct buffers");
        thread_local std::vector<uint16_t> pixels;
        auto desc = photon::prepareRaw(raw, size, width, height, stride, raw10,
                top, rows, bin, cfa, codec, pixels);
        if (preview) {
            checkArray(env, preview, 1);
            auto bytes = previewBytes(env, calibration, pixels.data(), desc, pairs, controls,
                                      shading, mapColumns, mapRows);
            if (!bytes.empty()) {
                auto picture = env->NewByteArray(bytes.size());
                if (!picture) return 0;
                env->SetByteArrayRegion(picture, 0, bytes.size(), reinterpret_cast<const jbyte*>(bytes.data()));
                env->SetObjectArrayElement(preview, 0, picture);
            }
        }
        return craw::encodeFrame(pixels.data(), desc.width, desc, dst, capacity);
    } catch (const std::exception& e) { fail(env, e); return 0; }
}
JNIEXPORT void JNICALL JNI(nativeWriteRaw16Frame)(JNIEnv* env, jclass, jlong handle,
        jobject plane, jint width, jint height, jint cfa, jint codec, jint bitDepth,
        jlong ts, jstring meta, jdoubleArray calibration,
        jobjectArray pairs, jfloatArray controls, jfloatArray shading, jint mapColumns, jint mapRows) {
    try {
        auto pixels = static_cast<const uint16_t*>(env->GetDirectBufferAddress(plane));
        if (!pixels || reinterpret_cast<uintptr_t>(pixels) % alignof(uint16_t) || width <= 0
                || height <= 0 || width > 65536 || height > 65536 || ((width | height) & 1)
                || cfa < 0 || cfa > 3 || bitDepth < 1 || bitDepth > 16 || codec != 3
                || env->GetDirectBufferCapacity(plane) < 2LL * width * height)
            throw std::invalid_argument("Invalid CRAW burst plane");
        craw::FrameDesc desc;
        desc.width = width;
        desc.height = height;
        desc.bitDepth = bitDepth;
        desc.cfa = static_cast<craw::Cfa>(cfa);
        desc.codec = codec;
        desc.frameCrc = false;
        if (calibration) {
            auto bytes = previewBytes(env, calibration, pixels, desc, pairs, controls,
                                      shading, mapColumns, mapRows);
            if (!bytes.empty()) writer(handle).addThumbnail(ts, bytes.data(), bytes.size());
        }
        writer(handle).addFrame(pixels, width, desc, ts, string(env, meta));
    } catch (const std::exception& e) { fail(env, e); }
}
JNIEXPORT void JNICALL JNI(nativeWritePreview)(JNIEnv* env, jclass, jlong handle, jbyteArray picture, jlong ts) {
    try {
        auto bytes = pictureBytes(env, picture);
        writer(handle).addThumbnail(ts, bytes.data(), bytes.size());
    } catch (const std::exception& e) { fail(env, e); }
}
JNIEXPORT void JNICALL JNI(nativeWriteFrame)(JNIEnv* env, jclass, jlong handle,
        jobject data, jint length, jlong ts, jstring meta) {
    try {
        auto bytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(data));
        if (!bytes || length <= 0 || length > env->GetDirectBufferCapacity(data))
            throw std::invalid_argument("Invalid CRAW frame buffer");
        writer(handle).addEncodedFrame(bytes, length, ts, string(env, meta));
    } catch (const std::exception& e) { fail(env, e); }
}
JNIEXPORT void JNICALL JNI(nativeWriteAudio)(JNIEnv* env, jclass, jlong handle,
        jshortArray samples, jlong ts, jint channels, jint rate) {
    try {
        if (!samples || channels <= 0 || channels > 255 || rate <= 0)
            throw std::invalid_argument("Invalid CRAW audio format");
        int count = env->GetArrayLength(samples);
        if (count % channels) throw std::invalid_argument("Partial audio frame");
        std::vector<jshort> pcm(count);
        env->GetShortArrayRegion(samples, 0, count, pcm.data());
        if (env->ExceptionCheck()) return;
        writer(handle).addAudio(ts, craw::AudioFormat::S16, channels, rate, pcm.data(), count / channels);
    } catch (const std::exception& e) { fail(env, e); }
}
JNIEXPORT void JNICALL JNI(nativeWriteImu)(JNIEnv* env, jclass, jlong handle,
        jint sensor, jlongArray timestamps, jfloatArray xyz) {
    try {
        if (!timestamps || (sensor != 1 && sensor != 2)) throw std::invalid_argument("Invalid IMU sensor");
        size_t count = env->GetArrayLength(timestamps);
        checkArray(env, xyz, count * 3);
        if (!count) return;
        std::vector<jlong> ts(count);
        std::vector<jfloat> values(count * 3);
        env->GetLongArrayRegion(timestamps, 0, count, ts.data());
        env->GetFloatArrayRegion(xyz, 0, count * 3, values.data());
        if (env->ExceptionCheck()) return;
        std::vector<craw::ImuSample> samples(count);
        for (size_t i = 0; i < count; ++i)
            samples[i] = {ts[i], values[i * 3], values[i * 3 + 1], values[i * 3 + 2]};
        writer(handle).addImu(static_cast<craw::ImuSensor>(sensor), samples.data(), count);
    } catch (const std::exception& e) { fail(env, e); }
}
JNIEXPORT void JNICALL JNI(nativeWriteShading)(JNIEnv* env, jclass, jlong handle,
        jlong ts, jint id, jint columns, jint rows, jfloatArray gains) {
    try {
        if (columns <= 0 || rows <= 0 || columns > 65535 || rows > 65535 || id < 0)
            throw std::invalid_argument("Invalid shading geometry");
        size_t count = size_t(columns) * rows * 4;
        checkArray(env, gains, count);
        std::vector<jfloat> values(count);
        env->GetFloatArrayRegion(gains, 0, count, values.data());
        if (env->ExceptionCheck()) return;
        writer(handle).addShading(ts, id, columns, rows, values.data());
    } catch (const std::exception& e) { fail(env, e); }
}
JNIEXPORT jlong JNICALL JNI(nativeFrameCount)(JNIEnv* env, jclass, jlong handle) {
    try { return writer(handle).frameCount(); }
    catch (const std::exception& e) { fail(env, e); return 0; }
}
JNIEXPORT void JNICALL JNI(nativeClose)(JNIEnv* env, jclass, jlong handle) {
    std::unique_ptr<craw::Writer> closing(reinterpret_cast<craw::Writer*>(handle));
    try { if (closing) closing->close(); }
    catch (const std::exception& e) { fail(env, e); }
}
}
