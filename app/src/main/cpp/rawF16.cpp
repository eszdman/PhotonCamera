//
// Created by eszdman on 15.09.2026.
//

#include "rawF16.h"
#include "encodeRaw.hpp"
#include "normalizeRaw.hpp"
#include <jni.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include "android/log.h"

#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, "RawF16", __VA_ARGS__)

// Tracks the malloc'd bytes handed out through this file; declared in
// allocator.cpp so Allocator.getMemoryCount() stays a single total.
extern long memoryCount;

uint16_t *RawF16::normalize(const uint16_t *src, int width, int height,
                            float whiteLevel, const float blackLevel[4]) {
    if (src == nullptr || width <= 0 || height <= 0) return nullptr;
    size_t count = (size_t)width * (size_t)height;
    auto *dst = static_cast<uint16_t *>(malloc(count * sizeof(uint16_t)));
    if (dst == nullptr) {
        LOGD("normalize: failed to allocate %u half samples", (unsigned)count);
        return nullptr;
    }

    photon::normalizeRawPlane(src,dst,width,height,whiteLevel,blackLevel);
    return dst;
}

uint16_t *RawF16::encodeU16(const uint16_t *src, int width, int height,
                            float whiteLevel, const float blackLevel[4]) {
    if (src == nullptr || width <= 0 || height <= 0) return nullptr;
    size_t count = (size_t)width * (size_t)height;
    auto *dst = static_cast<uint16_t *>(malloc(count * sizeof(uint16_t)));
    if (dst == nullptr) {
        LOGD("encodeU16: failed to allocate %u samples", (unsigned)count);
        return nullptr;
    }
    photon::encodeRawPlane(src, dst, width, height, whiteLevel, blackLevel);
    return dst;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_createF16(JNIEnv *env, jclass clazz,
                                                             jobject originBuffer, jint width,
                                                             jint height, jint whiteLevel,
                                                             jfloatArray blackLevel) {
    const uint16_t *src = static_cast<const uint16_t *>(env->GetDirectBufferAddress(originBuffer));
    if (src == nullptr) {
        LOGD("createF16: origin buffer is not direct");
        return nullptr;
    }
    float bl[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (blackLevel != nullptr) {
        jsize len = env->GetArrayLength(blackLevel);
        if (len > 4) len = 4;
        if (len > 0) env->GetFloatArrayRegion(blackLevel, 0, len, bl);
    }
    // Bound the conversion by the buffer actually held: RAW10/RAW16 frames are
    // exactly width*height uint16 samples, but stay defensive against callers
    // passing a stride-padded size.
    jlong capacityBytes = env->GetDirectBufferCapacity(originBuffer);
    int rows = height;
    if (capacityBytes >= 0) {
        int maxRows = (int)(capacityBytes / 2) / (width > 0 ? width : 1);
        if (rows > maxRows) rows = maxRows;
    }
    uint16_t *out = RawF16::normalize(src, width, rows, (float)whiteLevel, bl);
    if (out == nullptr) return nullptr;
    int outputSize = width * rows * (int)sizeof(uint16_t);
    jobject buffer = env->NewDirectByteBuffer(out, outputSize);
    if (buffer == nullptr) {
        LOGD("createF16: failed to wrap %d bytes", outputSize);
        free(out);
        return nullptr;
    }
    memoryCount += outputSize;
    LOGD("createF16: %dx%d wl=%d bl=%.1f/%.1f/%.1f/%.1f, memory %ld MB",
         width, rows, whiteLevel, bl[0], bl[1], bl[2], bl[3], (memoryCount / 1024) / 1024);
    return buffer;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_createU16FromF16(JNIEnv *env, jclass clazz,
                                                                   jobject originBuffer, jint width,
                                                                   jint height, jint whiteLevel,
                                                                   jfloatArray blackLevel) {
    const uint16_t *src = static_cast<const uint16_t *>(env->GetDirectBufferAddress(originBuffer));
    if (src == nullptr) {
        LOGD("createU16FromF16: origin buffer is not direct");
        return nullptr;
    }
    float bl[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (blackLevel != nullptr) {
        jsize len = env->GetArrayLength(blackLevel);
        if (len > 4) len = 4;
        if (len > 0) env->GetFloatArrayRegion(blackLevel, 0, len, bl);
    }
    jlong capacityBytes = env->GetDirectBufferCapacity(originBuffer);
    int rows = height;
    if (capacityBytes >= 0) {
        int maxRows = (int)(capacityBytes / 2) / (width > 0 ? width : 1);
        if (rows > maxRows) rows = maxRows;
    }
    uint16_t *out = RawF16::encodeU16(src, width, rows, (float)whiteLevel, bl);
    if (out == nullptr) return nullptr;
    int outputSize = width * rows * (int)sizeof(uint16_t);
    jobject buffer = env->NewDirectByteBuffer(out, outputSize);
    if (buffer == nullptr) {
        LOGD("createU16FromF16: failed to wrap %d bytes", outputSize);
        free(out);
        return nullptr;
    }
    memoryCount += outputSize;
    LOGD("createU16FromF16: %dx%d wl=%d, memory %ld MB",
         width, rows, whiteLevel, (memoryCount / 1024) / 1024);
    return buffer;
}
