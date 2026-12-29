//
// Created by eszdman on 03.06.2025.
//

#include <jni.h>
#include <malloc.h>
#include <string.h>
#include "android/log.h"
#include "packedRaw.hpp"
#ifdef PHOTON_RAW_TELEMETRY
#include "android/RawProbe.hpp"
#endif
#include "android/KernelSupportOwner.hpp"
#include <mutex>
#include <unordered_map>

namespace photon {
namespace {
std::mutex supportMutex;
std::unordered_map<const void*, std::shared_ptr<const DenoiseSupport>> captureSupport;
}
void attachKernelSupport(const void* buffer, std::shared_ptr<const DenoiseSupport> support) {
    std::lock_guard<std::mutex> lock(supportMutex);
    if (support) captureSupport[buffer] = std::move(support);
    else captureSupport.erase(buffer);
}
std::shared_ptr<const DenoiseSupport> kernelSupportFor(const void* buffer) {
    std::lock_guard<std::mutex> lock(supportMutex);
    auto it = captureSupport.find(buffer);
    return it == captureSupport.end() ? nullptr : it->second;
}
}

#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, "Allocator", __VA_ARGS__)

long memoryCount = 0;

extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_allocate(JNIEnv *env, jclass clazz,
                                                            jint capacity) {
    // Allocate a direct ByteBuffer of the specified size
    if (capacity < 0) return nullptr;
    void* allocation = malloc(capacity);
    if (!allocation) return nullptr;
    jobject buffer = env->NewDirectByteBuffer(allocation, capacity);
    if (buffer == nullptr) {
        free(allocation);
        LOGD("Failed to allocate buffer of size %d", capacity);
        return nullptr;
    }
    memoryCount += capacity;
    return buffer;
}

// Copies a rectangular sub-region of a 2D image row by row. Supports an
// arbitrary XY offset (unlike allocateAndCopy which only shifts a single
// contiguous run), so an in-place digital-zoom crop can be taken directly
// from a RAW buffer that has stride padding.
//
// cropWidthBytes  - number of bytes to copy per output row (cropWidth * bpp)
// cropHeight      - number of rows to copy
// originBuffer    - source ByteBuffer (full frame)
// row_stride      - source row stride in bytes
// offset          - byte offset to the crop's top-left corner
//
// Output is tightly packed: cropWidthBytes * cropHeight (no padding).
extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_allocateAndCopyCrop(JNIEnv *env, jclass clazz,
                                                                      jint cropWidthBytes,
                                                                      jint cropHeight,
                                                                      jobject originBuffer,
                                                                      jint row_stride,
                                                                      jint offset, jint bits,
                                                                      jshortArray samples) {
    if (!originBuffer || cropWidthBytes <= 0 || cropHeight <= 0 || row_stride < cropWidthBytes ||
        offset < 0 || offset % row_stride > row_stride - cropWidthBytes ||
        int64_t(cropWidthBytes) * cropHeight > INT32_MAX) return nullptr;
    void* ptr = env->GetDirectBufferAddress(originBuffer);
    const jlong cap = env->GetDirectBufferCapacity(originBuffer);
    if (!ptr || offset + int64_t(cropHeight - 1) * row_stride + cropWidthBytes > cap) return nullptr;
    const int output_size = cropWidthBytes * cropHeight;
    void* allocation = malloc(output_size);
    if (!allocation) return nullptr;
    jobject buffer = env->NewDirectByteBuffer(allocation, output_size);
    if (!buffer) {
        free(allocation);
        return nullptr;
    }
    uint8_t* src = static_cast<uint8_t*>(ptr) + offset;
    uint8_t* dst = static_cast<uint8_t*>(allocation);
#ifdef PHOTON_RAW_TELEMETRY
    photon::rawprobe::Snapshots snapshots;
    const int width = bits == 10 || bits == 12 || bits == 14 ? cropWidthBytes / (bits / 2) * 4 : 0;
    const bool probe = samples && env->GetArrayLength(samples) == snapshots.size() &&
                       photon::rawprobe::supported(bits, width, cropHeight);
    if (probe) photon::rawprobe::sample(src, width, cropHeight, row_stride, bits, snapshots.data());
#endif
    if (cropWidthBytes == row_stride) {
        memcpy(dst, src, output_size);
    } else {
        for (int row = 0; row < cropHeight; ++row)
            memcpy(dst + size_t(row) * cropWidthBytes, src + size_t(row) * row_stride, cropWidthBytes);
    }
#ifdef PHOTON_RAW_TELEMETRY
    if (probe) {
        photon::rawprobe::sample(dst, width, cropHeight, cropWidthBytes, bits,
                                 snapshots.data() + photon::rawprobe::sites);
        env->SetShortArrayRegion(samples, 0, snapshots.size(), snapshots.data());
    }
#endif
    memoryCount += output_size;
    LOGD("allocateAndCopyCrop: %dx%d, memory %ld MB",
         cropWidthBytes, cropHeight, (memoryCount / 1024) / 1024);
    return buffer;
}

extern "C"
#pragma clang diagnostic push
#pragma ide diagnostic ignored "MemoryLeak"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_allocateAndCopy(JNIEnv *env, jclass clazz,
                                                            jint capacity, jobject originBuffer, jint offset) {
    // Allocate a direct ByteBuffer of the specified size
    void* allocation = malloc(capacity);
    jobject buffer = env->NewDirectByteBuffer(allocation, capacity);
    if (buffer == nullptr) {
        // Handle allocation failure
        LOGD("Failed to allocate buffer of size %ld", capacity);
        if (allocation != nullptr) {
            free(allocation);
        }
        return nullptr;
    }
    void* ptr = env->GetDirectBufferAddress(originBuffer);
    if (ptr == nullptr) {
        LOGD("Failed to get direct buffer address of originBuffer, disabling copying");
        return buffer;
    } else {
        // Copy the contents of the original buffer to the new buffer
        memcpy(allocation, reinterpret_cast<uint8_t*>(ptr) + offset, capacity);
        LOGD("Buffer allocated and copied successfully");
    }
    memoryCount += capacity;
    LOGD("Current memory count: %ld MB", (memoryCount/1024)/1024);
    return buffer;
}

// Helper: CFA-aware 2x2 binning matching dngCreator::applyBayerBinning
// (sum mode). R/B outputs sum 4 same-colour pixels from their own lattice;
// green outputs mix the two green phases 2+2 in a quincunx diamond around
// the output anchor, so G1/G2 sensitivity imbalance cannot print a
// checkerboard into the binned green channel. cfa uses the DngCreator enum
// (0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR); unknown values keep the legacy
// phase-pure behaviour for green as a safe fallback.
// input is width*height uint16_t (packed, no stride padding).
static void applyBayerBinning(const uint16_t* input, uint16_t* output,
                               int srcWidth, int srcHeight,
                               int outWidth, int outHeight, int cfa) {
    // Unknown patterns (negative or > 3) keep the legacy phase-pure
    // behaviour for every slot as a safe fallback.
    const bool knownCfa = (cfa >= 0 && cfa <= 3);
    const bool oddDiag = (cfa == 0 || cfa == 3);
    for (int oy = 0; oy < outHeight; oy++) {
        const int Y = 2 * oy + 1; // green anchor row (odd)
        for (int ox = 0; ox < outWidth; ox++) {
            const int X = 2 * ox + 1; // green anchor col (odd)
            const bool greenSlot = knownCfa && (oddDiag ? (oy % 2) != (ox % 2)
                                                        : (oy % 2) == (ox % 2));
            uint32_t sum;
            if (greenSlot && oddDiag) {
                // vertical pair on even-row greens (odd cols) +
                // horizontal pair on odd-row greens (even cols)
                int xp = (X + 1 < srcWidth - 1) ? X + 1 : srcWidth - 2;   // even col
                int yp = (Y + 1 < srcHeight - 1) ? Y + 1 : srcHeight - 2; // even row
                sum =
                    (uint32_t)input[(Y - 1) * srcWidth + X]        +
                    (uint32_t)input[yp        * srcWidth + X]      +
                    (uint32_t)input[ Y        * srcWidth + (X - 1)] +
                    (uint32_t)input[ Y        * srcWidth + xp];
            } else if (greenSlot) {
                // diagonal pair on (even,even) greens +
                // vertical pair on (odd,odd) greens
                int xp  = (X + 1 < srcWidth - 1) ? X + 1 : srcWidth - 2;   // even col
                int yp  = (Y + 1 < srcHeight - 1) ? Y + 1 : srcHeight - 2; // even row
                int ym  = (Y - 2 > 1) ? Y - 2 : 1;                         // odd row
                int yp2 = (Y + 2 < srcHeight) ? Y + 2 : srcHeight - 1;     // odd row
                sum =
                    (uint32_t)input[(Y - 1) * srcWidth + (X - 1)] +
                    (uint32_t)input[yp      * srcWidth + xp]      +
                    (uint32_t)input[ym      * srcWidth + X]       +
                    (uint32_t)input[yp2     * srcWidth + X];
            } else {
                // R/B: 4 same-colour taps arranged symmetrically about
                // the output anchor (X, Y) so every colour samples the
                // same sub-pixel position — a block-framed 2x2 box puts
                // the (1,1) slot half an output pixel off, which shows
                // as a diagonal red/blue shift on edges. The colour that
                // owns the anchor site gets a cross of its 4 nearest
                // sites; the others their nearest 4 around the anchor.
                const int dr = oy % 2, dc = ox % 2;
                if (dr == 0 && dc == 0) {
                    // (X±1, Y±1)
                    int c1 = (X - 1 > 0) ? X - 1 : 0,             c2 = (X + 1 < srcWidth - 2) ? X + 1 : srcWidth - 2;
                    int r1 = (Y - 1 > 0) ? Y - 1 : 0,             r2 = (Y + 1 < srcHeight - 2) ? Y + 1 : srcHeight - 2;
                    sum =
                        (uint32_t)input[r1 * srcWidth + c1] + (uint32_t)input[r1 * srcWidth + c2] +
                        (uint32_t)input[r2 * srcWidth + c1] + (uint32_t)input[r2 * srcWidth + c2];
                } else if (dr == 1 && dc == 1) {
                    // (X±2, Y) + (X, Y±2): cross around the anchor site
                    int c1 = (X - 2 > 1) ? X - 2 : 1,             c2 = (X + 2 < srcWidth - 1) ? X + 2 : srcWidth - 1;
                    int r1 = (Y - 2 > 1) ? Y - 2 : 1,             r2 = (Y + 2 < srcHeight - 1) ? Y + 2 : srcHeight - 1;
                    sum =
                        (uint32_t)input[Y  * srcWidth + c1] + (uint32_t)input[Y  * srcWidth + c2] +
                        (uint32_t)input[r1 * srcWidth + X ] + (uint32_t)input[r2 * srcWidth + X ];
                } else if (dr == 0) {
                    // (X±2, Y±1)
                    int c1 = (X - 2 > 1) ? X - 2 : 1,             c2 = (X + 2 < srcWidth - 1) ? X + 2 : srcWidth - 1;
                    int r1 = (Y - 1 > 0) ? Y - 1 : 0,             r2 = (Y + 1 < srcHeight - 2) ? Y + 1 : srcHeight - 2;
                    sum =
                        (uint32_t)input[r1 * srcWidth + c1] + (uint32_t)input[r1 * srcWidth + c2] +
                        (uint32_t)input[r2 * srcWidth + c1] + (uint32_t)input[r2 * srcWidth + c2];
                } else {
                    // (X±1, Y±2)
                    int c1 = (X - 1 > 0) ? X - 1 : 0,             c2 = (X + 1 < srcWidth - 2) ? X + 1 : srcWidth - 2;
                    int r1 = (Y - 2 > 1) ? Y - 2 : 1,             r2 = (Y + 2 < srcHeight - 1) ? Y + 2 : srcHeight - 1;
                    sum =
                        (uint32_t)input[r1 * srcWidth + c1] + (uint32_t)input[r1 * srcWidth + c2] +
                        (uint32_t)input[r2 * srcWidth + c1] + (uint32_t)input[r2 * srcWidth + c2];
                }
            }
            output[oy * outWidth + ox] = (uint16_t)(sum > 65535u ? 65535u : sum);
        }
    }
}

// Single shots and software binning need decoded samples. Burst copies of
// unbinned packed camera frames bypass this conversion entirely.
extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_decodeCameraRows(JNIEnv* env, jclass, jobject origin,
        jint width, jint height, jint stride, jint offset, jint bits, jboolean bin, jint cfa) {
    if (!origin || !photon::isCameraRaw(bits) || width <= 0 || (width & 3) || height <= 0 ||
        (bin && height < 4) || int64_t(width) * height > INT32_MAX / 2) return nullptr;
    const int rowBytes = width / 4 * (bits / 2);
    if (stride < rowBytes || offset < 0 || offset % stride > stride - rowBytes) return nullptr;
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(origin));
    if (!src || offset + int64_t(height - 1) * stride + rowBytes > env->GetDirectBufferCapacity(origin))
        return nullptr;
    int size = width * height * 2;
    auto* decoded = static_cast<uint16_t*>(malloc(size));
    if (!decoded) return nullptr;
    for (int y = 0; y < height; ++y)
        photon::unpackSensorSamples(src + offset + size_t(y) * stride, decoded + size_t(y) * width, width, bits);
    if (bin) {
        size = (width / 2) * (height / 2) * 2;
        auto* sums = static_cast<uint16_t*>(malloc(size));
        if (sums) applyBayerBinning(decoded, sums, width, height, width / 2, height / 2, cfa);
        free(decoded);
        if (!sums) return nullptr;
        decoded = sums;
    }
    jobject buffer = env->NewDirectByteBuffer(decoded, size);
    if (!buffer) free(decoded);
    else memoryCount += size;
    return buffer;
}

// Applies CFA-aware 2x2 sum binning on a cropped region of a RAW16 buffer.
// Equivalent to allocateAndCopyCrop followed by binning, but done in a single
// pass (only the cropped region is binned). offset points to the crop's
// top-left; cropWidth/cropHeight are the crop dimensions (full, un-binned).
// Output is (cropWidth/2)*(cropHeight/2)*sizeof(uint16_t).
extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_allocateAndCopyCropBinning(JNIEnv *env, jclass clazz,
                                                                              jint cropWidth, jint cropHeight,
                                                                              jobject originBuffer,
                                                                              jint row_stride, jint offset,
                                                                              jint cfa) {
    int out_width  = cropWidth  / 2;
    int out_height = cropHeight / 2;
    int output_size = out_width * out_height * (int)sizeof(uint16_t);
    if (out_width <= 0 || out_height <= 0) {
        LOGD("allocateAndCopyCropBinning: invalid crop %dx%d", cropWidth, cropHeight);
        return nullptr;
    }

    auto* allocation = static_cast<uint16_t*>(malloc(output_size));
    jobject buffer = env->NewDirectByteBuffer(allocation, output_size);
    if (buffer == nullptr) {
        LOGD("allocateAndCopyCropBinning: failed to allocate output");
        free(allocation);
        return nullptr;
    }

    void* ptr = env->GetDirectBufferAddress(originBuffer);
    if (ptr == nullptr) {
        LOGD("allocateAndCopyCropBinning: failed to get buffer address");
        free(allocation);
        return nullptr;
    }

    jlong cap = env->GetDirectBufferCapacity(originBuffer);
    if (offset < 0 || (int64_t)offset + (int64_t)(cropHeight - 1) * row_stride + cropWidth * sizeof(uint16_t) > cap) {
        LOGD("allocateAndCopyCropBinning: bounds violation cap=%lld offset=%d row_stride=%d crop=%dx%d", (long long)cap, offset, row_stride, cropWidth, cropHeight);
        free(allocation);
        return nullptr;
    }
    // The binning kernel touches rows Y-2..Y+2 per output row, so de-stride
    // the whole crop into a packed buffer first and run the shared kernel.
    auto* packed = static_cast<uint16_t*>(malloc((size_t)cropWidth * (size_t)cropHeight * sizeof(uint16_t)));
    if (packed == nullptr) {
        LOGD("allocateAndCopyCropBinning: failed to allocate crop buffer");
        free(allocation);
        return nullptr;
    }
    const uint8_t* src = static_cast<const uint8_t*>(ptr) + offset;
    for (int row = 0; row < cropHeight; row++) {
        memcpy(packed + (size_t)row * cropWidth,
               src + (size_t)row * row_stride,
               cropWidth * sizeof(uint16_t));
    }
    applyBayerBinning(packed, allocation, cropWidth, cropHeight,
                      out_width, out_height, cfa);
    free(packed);

    memoryCount += output_size;
    LOGD("allocateAndCopyCropBinning: %dx%d -> %dx%d, memory %ld MB",
         cropWidth, cropHeight, out_width, out_height, (memoryCount / 1024) / 1024);
    return buffer;
}

// Applies Bayer-aware 2x2 sum binning on a RAW16 (uint16_t) buffer.
// row_stride is in bytes; output is (width/2)*(height/2)*sizeof(uint16_t)
extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_allocateAndCopyBinning(JNIEnv *env, jclass clazz,
                                                                           jint capacity, jobject originBuffer,
                                                                           jint width, jint height, jint row_stride,
                                                                           jint cfa) {
    int out_width  = width  / 2;
    int out_height = height / 2;
    int output_size = out_width * out_height * (int)sizeof(uint16_t);

    auto* allocation = static_cast<uint16_t*>(malloc(output_size));
    jobject buffer = env->NewDirectByteBuffer(allocation, output_size);
    if (buffer == nullptr) {
        LOGD("allocateAndCopyBinning: failed to allocate output");
        free(allocation);
        return nullptr;
    }

    void* ptr = env->GetDirectBufferAddress(originBuffer);
    if (ptr == nullptr) {
        LOGD("allocateAndCopyBinning: failed to get buffer address");
        free(allocation);
        return nullptr;
    }

    // If row_stride matches width (no padding), bin directly
    int stride_pixels = row_stride / (int)sizeof(uint16_t);
    if (stride_pixels == width) {
        applyBayerBinning(static_cast<const uint16_t*>(ptr), allocation,
                          width, height, out_width, out_height, cfa);
    } else {
        // De-stride into a packed buffer first
        int full_size = width * height * (int)sizeof(uint16_t);
        auto* packed = static_cast<uint16_t*>(malloc(full_size));
        if (packed == nullptr) {
            LOGD("allocateAndCopyBinning: failed to allocate pack buffer");
            free(allocation);
            return nullptr;
        }
        const uint8_t* src = static_cast<const uint8_t*>(ptr);
        for (int row = 0; row < height; row++) {
            memcpy(packed + row * width, src + row * row_stride, width * sizeof(uint16_t));
        }
        applyBayerBinning(packed, allocation, width, height, out_width, out_height, cfa);
        free(packed);
    }

    memoryCount += output_size;
    LOGD("allocateAndCopyBinning: %dx%d -> %dx%d, memory %ld MB",
         width, height, out_width, out_height, (memoryCount / 1024) / 1024);
    return buffer;
}

#pragma clang diagnostic pop

extern "C"
JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_free(JNIEnv *env, jclass clazz,
                                                            jobject buffer) {
    if (buffer == nullptr) {
        LOGD("Buffer is null, nothing to free");
        return;
    }

    // Get the address of the allocated memory
    void* ptr = env->GetDirectBufferAddress(buffer);
    long capacity = env->GetDirectBufferCapacity(buffer);
    if (ptr == nullptr) {
        LOGD("Failed to get direct buffer address");
        return;
    }

    photon::attachKernelSupport(ptr, nullptr);
    // Free the allocated memory
    free(ptr);
    memoryCount -= capacity;
    LOGD("Buffer freed successfully");
}

extern "C"
JNIEXPORT jlong JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_getMemoryCount(JNIEnv *env, jclass clazz) {
    // Return the current memory count
    LOGD("Current memory count: %ld MB", (memoryCount/1024)/1024);
    return memoryCount;
}

// ---------------------------------------------------------------------------
// Pack 10/12-bit RAW_SENSOR directly from a padded camera plane. No intermediate
// uint16 copy. On overflow return null so the caller retains full precision.
extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_packCameraRows(JNIEnv* env, jclass, jobject origin,
        jint width, jint height, jint stride, jint offset, jint bits, jboolean verify) {
    if (!origin || (bits != 10 && bits != 12) || width <= 0 || (width & 3) || height <= 0 || offset < 0 ||
        stride < int64_t(width) * 2 || (stride & 1) || offset % stride > stride - width * 2 ||
        int64_t(width) * height > INT32_MAX / (bits / 2) * 4) return nullptr;
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(origin));
    if (!src || offset + int64_t(height - 1) * stride + width * 2 > env->GetDirectBufferCapacity(origin) ||
        (uintptr_t(src + offset) & 1)) return nullptr;
    const int rowBytes = width / 4 * (bits / 2);
    const int size = rowBytes * height;
    auto* dst = static_cast<uint8_t*>(malloc(size));
    if (!dst) return nullptr;
    for (int y = 0; y < height; ++y) {
        const auto* row = reinterpret_cast<const uint16_t*>(src + offset + size_t(y) * stride);
        auto* packed = dst + size_t(y) * rowBytes;
        if (!photon::packCameraRaw(row, packed, width, bits)) {
            free(dst);
            return nullptr;
        }
        if (verify) {
            for (int x = 0; x < width; ++x) {
                if (photon::packedSensorSample(packed, x, bits) != row[x]) {
                    free(dst);
                    return nullptr;
                }
            }
        }
    }
    jobject buffer = env->NewDirectByteBuffer(dst, size);
    if (!buffer) free(dst);
    else memoryCount += size;
    return buffer;
}

// Tight sensor samples: Android RAW10/12/14, LSB-first otherwise.
extern "C"
JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_packBits(JNIEnv *env, jclass clazz,
                                                            jobject srcBuffer, jint pixels,
                                                            jint bits, jboolean verify) {
    if (srcBuffer == nullptr || pixels <= 0 || bits <= 0 || bits >= 16) {
        LOGD("packBits: invalid args pixels=%d bits=%d", pixels, bits);
        return nullptr;
    }
    const uint8_t *src = static_cast<const uint8_t *>(env->GetDirectBufferAddress(srcBuffer));
    jlong srcCap = env->GetDirectBufferCapacity(srcBuffer);
    if (src == nullptr || srcCap < (jlong) pixels * 2) {
        LOGD("packBits: bad source capacity=%lld", (long long) srcCap);
        return nullptr;
    }
    int64_t packedSize = ((int64_t) pixels * bits + 7) / 8;
    uint8_t *dst = static_cast<uint8_t *>(malloc(packedSize));
    if (dst == nullptr) {
        LOGD("packBits: allocation of %lld failed", (long long) packedSize);
        return nullptr;
    }
    const auto* in = reinterpret_cast<const uint16_t*>(src);
    bool overflow = false;
    if (photon::isCameraRaw(bits)) {
        overflow = !photon::packCameraRaw(in, dst, pixels, bits);
    } else {
        const uint32_t mask = (1u << bits) - 1u;
        uint32_t acc = 0;
        int pending = 0;
        auto* p = dst;
        for (int i = 0; i < pixels; ++i) {
            if (in[i] > mask) {
                overflow = true;
                break;
            }
            acc |= uint32_t(in[i]) << pending;
            pending += bits;
            while (pending >= 8) {
                *p++ = uint8_t(acc);
                acc >>= 8;
                pending -= 8;
            }
        }
        if (pending) *p = uint8_t(acc);
    }
    if (overflow) {
        LOGD("packBits: sample above %d-bit range, keeping 16-bit buffer", bits);
        free(dst);
        return nullptr;
    }
    if (verify) {
        uint16_t *check = static_cast<uint16_t *>(malloc((size_t) pixels * 2));
        if (check == nullptr) {
            free(dst);
            return nullptr;
        }
        photon::unpackSensorSamples(dst, check, pixels, bits);
        const bool ok = memcmp(check, src, (size_t) pixels * 2) == 0;
        free(check);
        if (!ok) {
            LOGD("packBits: verification FAILED pixels=%d bits=%d", pixels, bits);
            free(dst);
            return nullptr;
        }
    }
    jobject buffer = env->NewDirectByteBuffer(dst, (jlong) packedSize);
    if (buffer == nullptr) {
        free(dst);
        return nullptr;
    }
    memoryCount += packedSize;
    LOGD("packBits: %d px %d-bit -> %lld bytes, memory %ld MB",
         pixels, bits, (long long) packedSize, (memoryCount / 1024) / 1024);
    return buffer;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_unpack16(JNIEnv *env, jclass clazz,
                                                            jobject dstBuffer, jobject packedBuffer,
                                                            jint pixels, jint bits) {
    if (dstBuffer == nullptr || packedBuffer == nullptr || pixels <= 0 || bits <= 0 || bits > 16) {
        LOGD("unpack16: invalid args pixels=%d bits=%d", pixels, bits);
        return;
    }
    uint8_t *dst = static_cast<uint8_t *>(env->GetDirectBufferAddress(dstBuffer));
    jlong dstCap = env->GetDirectBufferCapacity(dstBuffer);
    const uint8_t *packed =
            static_cast<const uint8_t *>(env->GetDirectBufferAddress(packedBuffer));
    jlong packedCap = env->GetDirectBufferCapacity(packedBuffer);
    int64_t needPacked = ((int64_t) pixels * bits + 7) / 8;
    if (dst == nullptr || packed == nullptr || dstCap < (jlong) pixels * 2
        || packedCap < needPacked) {
        LOGD("unpack16: buffer too small dst=%lld packed=%lld need=%lld",
             (long long) dstCap, (long long) packedCap, (long long) needPacked);
        return;
    }
    uint16_t *out = reinterpret_cast<uint16_t *>(dst);
    photon::unpackSensorSamples(packed, out, pixels, bits);
}
// Converts one tile of tightly packed RGBA8888 into 8-bit YUV420 full-range
// BT.709, writing the Y/U/V plane buffers of an encoder input Image. Strides
// are in bytes; edge tiles replicate the last valid row/column.
extern "C"
JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_rgbaToYuv420Tile(
        JNIEnv *env, jclass clazz, jobject srcBuffer,
        jint fullWidth, jint fullHeight,
        jint tileX, jint tileY, jint tileWidth, jint tileHeight,
        jobject yBuffer, jint yRowStride, jint yPixelStride,
        jobject uBuffer, jint uvRowStride, jint uPixelStride,
        jobject vBuffer, jint vRowStride, jint vPixelStride) {
    const uint8_t *src = static_cast<const uint8_t *>(env->GetDirectBufferAddress(srcBuffer));
    uint8_t *yPlane = static_cast<uint8_t *>(env->GetDirectBufferAddress(yBuffer));
    uint8_t *uPlane = static_cast<uint8_t *>(env->GetDirectBufferAddress(uBuffer));
    uint8_t *vPlane = static_cast<uint8_t *>(env->GetDirectBufferAddress(vBuffer));
    if (src == nullptr || yPlane == nullptr || uPlane == nullptr || vPlane == nullptr) {
        LOGD("rgbaToYuv420Tile: null buffer");
        return;
    }
    jlong srcCap = env->GetDirectBufferCapacity(srcBuffer);
    if (fullWidth <= 0 || fullHeight <= 0 || tileWidth <= 0 || tileHeight <= 0
        || srcCap < (jlong) fullWidth * fullHeight * 4) {
        LOGD("rgbaToYuv420Tile: bad size %dx%d tile %dx%d cap=%lld",
             fullWidth, fullHeight, tileWidth, tileHeight, (long long) srcCap);
        return;
    }
    auto clampCoord = [](int v, int max) { return v < max ? v : max - 1; };
    auto clamp8 = [](int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); };

    for (int r = 0; r < tileHeight; r++) {
        const int sy = clampCoord(tileY + r, fullHeight);
        const uint8_t *row = src + (size_t) sy * fullWidth * 4;
        uint8_t *yRow = yPlane + (size_t) r * yRowStride;
        for (int c = 0; c < tileWidth; c++) {
            const int sx = clampCoord(tileX + c, fullWidth);
            const uint8_t *p = row + (size_t) sx * 4;
            const int R = p[0], G = p[1], B = p[2];
            const int Y = (54 * R + 183 * G + 18 * B + 128) >> 8;
            yRow[(size_t) c * yPixelStride] = (uint8_t) clamp8(Y);
        }
    }

    for (int r = 0; r < tileHeight; r += 2) {
        const int sy0 = clampCoord(tileY + r, fullHeight);
        const int sy1 = clampCoord(tileY + r + 1, fullHeight);
        const uint8_t *row0 = src + (size_t) sy0 * fullWidth * 4;
        const uint8_t *row1 = src + (size_t) sy1 * fullWidth * 4;
        const int cy = r / 2;
        for (int c = 0; c < tileWidth; c += 2) {
            const int sx0 = clampCoord(tileX + c, fullWidth);
            const int sx1 = clampCoord(tileX + c + 1, fullWidth);
            const int R = (row0[sx0 * 4] + row0[sx1 * 4]
                           + row1[sx0 * 4] + row1[sx1 * 4] + 2) >> 2;
            const int G = (row0[sx0 * 4 + 1] + row0[sx1 * 4 + 1]
                           + row1[sx0 * 4 + 1] + row1[sx1 * 4 + 1] + 2) >> 2;
            const int B = (row0[sx0 * 4 + 2] + row0[sx1 * 4 + 2]
                           + row1[sx0 * 4 + 2] + row1[sx1 * 4 + 2] + 2) >> 2;
            const int Cb = 128 + ((-29 * R - 99 * G + 128 * B + 128) >> 8);
            const int Cr = 128 + ((128 * R - 116 * G - 12 * B + 128) >> 8);
            const int cc = c / 2;
            uPlane[(size_t) cy * uvRowStride + (size_t) cc * uPixelStride] =
                    (uint8_t) clamp8(Cb);
            vPlane[(size_t) cy * vRowStride + (size_t) cc * vPixelStride] =
                    (uint8_t) clamp8(Cr);
        }
    }
}

// Converts one tile of tightly packed RGBA8888 or RGBA1010102 into 10-bit
// P010 full-range BT.709. P010 is written as 16-bit words with the 10-bit
// sample in the high bits: Y plane pixel stride 2, interleaved UV stride 4.
// Edge tiles replicate the last valid row/column so the encoder's 512-grid
// padding is initialized rather than reading stale heap memory.
extern "C"
JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_util_Allocator_rgbaToP010Tile(
        JNIEnv *env, jclass clazz, jobject srcBuffer, jboolean src10Bit,
        jint fullWidth, jint fullHeight,
        jint tileX, jint tileY, jint tileWidth, jint tileHeight,
        jobject yBuffer, jint yRowStride, jint yPixelStride,
        jobject uBuffer, jint uvRowStride, jint uPixelStride,
        jobject vBuffer, jint vRowStride, jint vPixelStride) {
    const uint8_t *src = static_cast<const uint8_t *>(env->GetDirectBufferAddress(srcBuffer));
    uint8_t *yPlane = static_cast<uint8_t *>(env->GetDirectBufferAddress(yBuffer));
    uint8_t *uPlane = static_cast<uint8_t *>(env->GetDirectBufferAddress(uBuffer));
    uint8_t *vPlane = static_cast<uint8_t *>(env->GetDirectBufferAddress(vBuffer));
    if (src == nullptr || yPlane == nullptr || uPlane == nullptr || vPlane == nullptr) {
        LOGD("rgbaToP010Tile: null buffer");
        return;
    }
    jlong srcCap = env->GetDirectBufferCapacity(srcBuffer);
    if (fullWidth <= 0 || fullHeight <= 0 || tileWidth <= 0 || tileHeight <= 0
        || srcCap < (jlong) fullWidth * fullHeight * 4) {
        LOGD("rgbaToP010Tile: bad size %dx%d tile %dx%d cap=%lld",
             fullWidth, fullHeight, tileWidth, tileHeight, (long long) srcCap);
        return;
    }
    auto clampCoord = [](int v, int max) { return v < max ? v : max - 1; };
    auto clamp10 = [](int v) { return v < 0 ? 0 : (v > 1023 ? 1023 : v); };
    auto readRgb = [src10Bit](const uint8_t *p, int *r, int *g, int *b) {
        if (src10Bit) {
            uint32_t word;
            memcpy(&word, p, sizeof(word));
            *r = (int) (word & 0x3FF);
            *g = (int) ((word >> 10) & 0x3FF);
            *b = (int) ((word >> 20) & 0x3FF);
        } else {
            // 8-bit to 10-bit: bit-replication preserves black/white exactly.
            *r = (p[0] << 2) | (p[0] >> 6);
            *g = (p[1] << 2) | (p[1] >> 6);
            *b = (p[2] << 2) | (p[2] >> 6);
        }
    };

    for (int r = 0; r < tileHeight; r++) {
        const int sy = clampCoord(tileY + r, fullHeight);
        const uint8_t *row = src + (size_t) sy * fullWidth * 4;
        uint8_t *yRow = yPlane + (size_t) r * yRowStride;
        for (int c = 0; c < tileWidth; c++) {
            const int sx = clampCoord(tileX + c, fullWidth);
            int R, G, B;
            readRgb(row + (size_t) sx * 4, &R, &G, &B);
            const int Y = (54 * R + 183 * G + 18 * B + 128) >> 8;
            uint16_t *out = reinterpret_cast<uint16_t *>(
                    yRow + (size_t) c * yPixelStride);
            out[0] = (uint16_t) ((clamp10(Y)) << 6);
        }
    }

    for (int r = 0; r < tileHeight; r += 2) {
        const int sy0 = clampCoord(tileY + r, fullHeight);
        const int sy1 = clampCoord(tileY + r + 1, fullHeight);
        const uint8_t *row0 = src + (size_t) sy0 * fullWidth * 4;
        const uint8_t *row1 = src + (size_t) sy1 * fullWidth * 4;
        const int cy = r / 2;
        for (int c = 0; c < tileWidth; c += 2) {
            const int sx0 = clampCoord(tileX + c, fullWidth);
            const int sx1 = clampCoord(tileX + c + 1, fullWidth);
            int r00, g00, b00, r01, g01, b01, r10, g10, b10, r11, g11, b11;
            readRgb(row0 + (size_t) sx0 * 4, &r00, &g00, &b00);
            readRgb(row0 + (size_t) sx1 * 4, &r01, &g01, &b01);
            readRgb(row1 + (size_t) sx0 * 4, &r10, &g10, &b10);
            readRgb(row1 + (size_t) sx1 * 4, &r11, &g11, &b11);
            const int R = (r00 + r01 + r10 + r11 + 2) >> 2;
            const int G = (g00 + g01 + g10 + g11 + 2) >> 2;
            const int B = (b00 + b01 + b10 + b11 + 2) >> 2;
            const int Cb = 512 + ((-29 * R - 99 * G + 128 * B + 128) >> 8);
            const int Cr = 512 + ((128 * R - 116 * G - 12 * B + 128) >> 8);
            const int cc = c / 2;
            uint16_t *u = reinterpret_cast<uint16_t *>(
                    uPlane + (size_t) cy * uvRowStride + (size_t) cc * uPixelStride);
            uint16_t *v = reinterpret_cast<uint16_t *>(
                    vPlane + (size_t) cy * vRowStride + (size_t) cc * vPixelStride);
            u[0] = (uint16_t) ((clamp10(Cb)) << 6);
            v[0] = (uint16_t) ((clamp10(Cr)) << 6);
        }
    }
}
