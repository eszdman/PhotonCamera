#include "NativeFrame.hpp"
#include <android/bitmap.h>
#include <android/data_space.h>
#include <jni.h>
#include <dlfcn.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <future>
#include <stdexcept>
#include <string_view>
#include <system_error>

#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include <stb_image_write.h>

namespace photon::android {
namespace {
using Write = bool (*)(void*, const void*, size_t);
using Compress = int (*)(const AndroidBitmapInfo*, int32_t, const void*, int32_t, int32_t, void*, Write);

Compress systemEncoder() {
    // libjnigraphics is a linked NDK library. Resolve its API 30 entry point
    // at runtime so API 26–29 can still load the rest of the capture library.
    static auto fn = []() -> Compress {
        void* library = dlopen("libjnigraphics.so", RTLD_NOW | RTLD_LOCAL);
        return library ? reinterpret_cast<Compress>(dlsym(library, "AndroidBitmap_compress")) : nullptr;
    }();
    return fn;
}

void encodeSoftware(post::Size size, const uint32_t* pixels, int quality, void* sink, Write write) {
    // The software encoder emits small chunks. Buffer them before invoking the sink.
    struct Buffered {
        void* sink;
        Write write;
        std::array<uint8_t, 16384> data{};
        size_t used = 0;
        bool ok = true;
        void flush() {
            if (ok && used) ok = write(sink, data.data(), used);
            used = 0;
        }
    } out{sink, write};
    auto append = [](void* opaque, void* bytes, int size) {
        auto& b = *static_cast<Buffered*>(opaque);
        auto p = static_cast<uint8_t*>(bytes);
        while (size > 0 && b.ok) {
            int n = std::min<int>(size, b.data.size() - b.used);
            std::memcpy(b.data.data() + b.used, p, n);
            b.used += n;
            p += n;
            size -= n;
            if (b.used == b.data.size()) b.flush();
        }
    };
    if (!stbi_write_jpg_to_func(append, &out, size.x, size.y, 4, pixels, quality))
        throw std::runtime_error("JPEG encoding failed");
    out.flush();
    if (!out.ok) throw std::runtime_error("JPEG output failed");
}

void encode(post::Size size, const uint32_t* pixels, int quality, void* sink, Write write) {
    auto compress = systemEncoder();
    if (!compress) return encodeSoftware(size, pixels, quality, sink, write);
    AndroidBitmapInfo info{uint32_t(size.x), uint32_t(size.y), uint32_t(size.x) * 4,
                           ANDROID_BITMAP_FORMAT_RGBA_8888, ANDROID_BITMAP_FLAGS_ALPHA_PREMUL};
    if (compress(&info, ADATASPACE_SRGB, pixels, ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
                              quality, sink, write) != ANDROID_BITMAP_RESULT_SUCCESS)
        throw std::runtime_error("Android JPEG encoding failed");
}

struct OutputFile {
    int fd;
    int error = 0;

    bool writeAll(const uint8_t* p, size_t count) {
        while (count) {
            auto n = ::write(fd, p, count);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) {
                error = n < 0 ? errno : EIO;
                return false;
            }
            p += n;
            count -= size_t(n);
        }
        return true;
    }

};

struct JpegSink : OutputFile {
    const std::vector<uint8_t>& app1;
    size_t soiBytes = 0;

    static bool write(void* opaque, const void* bytes, size_t count) {
        auto& sink = *static_cast<JpegSink*>(opaque);
        if (sink.error) return false;
        auto p = static_cast<const uint8_t*>(bytes);
        // AndroidX places EXIF immediately after SOI. Codec callbacks can split
        // the two SOI bytes or deliver the entire JPEG in one chunk.
        constexpr uint8_t soi[] = {0xff, 0xd8};
        if (!sink.app1.empty() && count && sink.soiBytes < sizeof(soi)) {
            const auto n = std::min(count, sizeof(soi) - sink.soiBytes);
            if (std::memcmp(p, soi + sink.soiBytes, n) != 0) {
                sink.error = EINVAL;
                return false;
            }
            if (!sink.writeAll(p, n)) return false;
            sink.soiBytes += n;
            if (sink.soiBytes == sizeof(soi) && !sink.writeAll(sink.app1.data(), sink.app1.size()))
                return false;
            p += n;
            count -= n;
        }
        return sink.writeAll(p, count);
    }
};

std::vector<uint8_t> encodeBytes(post::Size size, const uint32_t* pixels, int quality) {
    std::vector<uint8_t> result;
    auto append = [](void* opaque, const void* data, size_t n) -> bool {
        auto& out = *static_cast<std::vector<uint8_t>*>(opaque);
        auto p = static_cast<const uint8_t*>(data);
        try {
            out.insert(out.end(), p, p + n);
            return true;
        } catch (...) { return false; } // Do not unwind through the platform codec.
    };
    encode(size, pixels, quality, &result, append);
    return result;
}
// Return the first APP1 marker's size, including its marker and length field.
size_t app1Size(const uint8_t* data, size_t available, std::string_view identifier) {
    if (available < 4 || data[0] != 0xff || data[1] != 0xe1)
        throw std::invalid_argument("Missing JPEG APP1 marker");
    const size_t size = 2 + (size_t(data[2]) << 8) + data[3];
    if (size < 4 + identifier.size() || size > available ||
        std::memcmp(data + 4, identifier.data(), identifier.size()) != 0)
        throw std::invalid_argument("Invalid JPEG APP1 segment");
    return size;
}
} // namespace

const uint32_t* NativeFrame::base8() const {
    if (!base.tenBit) return base.pixels.get();
    if (base8Cache.size() != size_t(base.size.x) * base.size.y) {
        base8Cache.resize(size_t(base.size.x) * base.size.y);
        for (size_t i = 0; i < base8Cache.size(); ++i) {
            const uint32_t v = base.pixels.get()[i];
            const uint32_t r = (v & 1023u) * 255u + 511u;
            const uint32_t g = ((v >> 10) & 1023u) * 255u + 511u;
            const uint32_t b = ((v >> 20) & 1023u) * 255u + 511u;
            base8Cache[i] = (r / 1023u) | ((g / 1023u) << 8) | ((b / 1023u) << 16) | 0xff000000u;
        }
    }
    return base8Cache.data();
}

void NativeFrame::writeBase(int fd, int quality, const std::vector<uint8_t>& app1) const {
    JpegSink sink{{fd}, app1};
    try {
        encode(base.size, base8(), quality, &sink, JpegSink::write);
    } catch (const std::runtime_error&) {
        if (sink.error) throw std::system_error(sink.error, std::generic_category(), "Writing JPEG");
        // A platform encoder can fail after emitting a partial image.
        if (!systemEncoder() || lseek(fd, 0, SEEK_SET) < 0 || ftruncate(fd, 0) < 0) throw;
        sink.soiBytes = 0;
        encodeSoftware(base.size, base8(), quality, &sink, JpegSink::write);
    }
    if (sink.error) throw std::system_error(sink.error, std::generic_category(), "Writing JPEG");
    if (!app1.empty() && sink.soiBytes != 2) throw std::runtime_error("Missing JPEG start marker");
}

void NativeFrame::normalizeGain() {
    if (gainMax > 0) return;
    if (gain.pixels.empty()) throw std::runtime_error("Missing Ultra HDR gain map");
    unsigned peak = 0;
    for (auto pixel : gain.pixels) peak = std::max(peak, pixel & 255u);
    // Scale the red channel into the declared log2 boost range.
    const float boost = std::max(1e-3f, (float(peak) / 255.f) * gainScale);
    gainMax = boost + std::max(1e-3f, boost * .02f);
    std::array<uint32_t, 256> lut{};
    for (unsigned i = 0; i < lut.size(); ++i) {
        const float v = std::clamp(((float(i) / 255.f) * gainScale) / gainMax, 0.f, 1.f);
        const auto gray = uint32_t(std::lround(v * 255.f));
        lut[i] = 0xff000000u | gray * 0x010101u;
    }
    for (auto& pixel : gain.pixels) pixel = lut[pixel & 255u];
}
} // namespace photon::android

using photon::android::NativeFrame;

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_release(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<NativeFrame*>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_writeBase(JNIEnv* env, jclass, jlong handle,
                                                                           jint fd, jint quality, jbyteArray segment) {
    try {
        std::vector<uint8_t> app1;
        if (segment) {
            const auto n = env->GetArrayLength(segment);
            // One EXIF APP1 followed by an optional standard XMP APP1.
            if (n < 10 || n > 2 * 65537) throw std::invalid_argument("Invalid JPEG metadata size");
            app1.resize(n);
            env->GetByteArrayRegion(segment, 0, n, reinterpret_cast<jbyte*>(app1.data()));
            if (env->ExceptionCheck()) return;
            size_t size = photon::android::app1Size(app1.data(), app1.size(), {"Exif\0\0", 6});
            if (size < app1.size()) {
                constexpr char xmp[] = "http://ns.adobe.com/xap/1.0/";
                size += photon::android::app1Size(app1.data() + size, app1.size() - size, {xmp, sizeof(xmp)});
            }
            if (size != app1.size()) throw std::invalid_argument("Trailing JPEG metadata");
        }
        reinterpret_cast<NativeFrame*>(handle)->writeBase(fd, quality, app1);
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_writeHdr(JNIEnv* env, jclass, jlong handle,
        jint fd, jint quality, jbyteArray exif, jstring timing) {
    using namespace photon::android;
    try {
        auto& frame = *reinterpret_cast<NativeFrame*>(handle);
        auto primaryJob = std::async(std::launch::async, [&] {
            return encodeBytes(frame.base.size, frame.base8(), quality);
        });
        frame.normalizeGain();
        auto gain = encodeBytes(frame.gain.size, frame.gain.pixels.data(), quality);
        auto primary = primaryJob.get();
        size_t pos = 2;
        while (pos + 4 <= primary.size() && primary[pos] == 0xff) {
            unsigned marker = primary[pos + 1];
            if ((marker < 0xe0 || marker > 0xef) && marker != 0xfe) break;
            size_t length = (size_t(primary[pos + 2]) << 8) + primary[pos + 3];
            if (length < 2 || length > primary.size() - pos - 2) throw std::runtime_error("Invalid JPEG marker");
            pos += 2 + length;
        }
        const int exifSize = exif ? env->GetArrayLength(exif) : 0;
        if (primary.size() < 2 || gain.size() < 2 || uint64_t(primary.size()) + gain.size() + exifSize + 196608 > INT32_MAX)
            throw std::runtime_error("Invalid Ultra HDR JPEG size");
        auto type = env->FindClass("com/particlesdevs/photoncamera/processing/ultrahdr/UltraHdrContainer");
        if (!type) return;
        auto method = env->GetStaticMethodID(type, "markers", "(IIIFFFLjava/lang/String;)[[B");
        if (!method) return;
        auto markers = static_cast<jobjectArray>(env->CallStaticObjectMethod(type, method,
                jint(primary.size() + exifSize), jint(pos + exifSize), jint(gain.size()),
                0.f, frame.gainMax, frame.gainMax, timing));
        if (env->ExceptionCheck()) return;
        OutputFile sink{fd};
        auto write = [&](const uint8_t* p, size_t n) {
            if (!sink.writeAll(p, n)) throw std::system_error(sink.error, std::generic_category(), "Writing Ultra HDR JPEG");
        };
        auto segment = [&](jbyteArray array) {
            if (!array) return;
            std::vector<uint8_t> bytes(env->GetArrayLength(array));
            env->GetByteArrayRegion(array, 0, bytes.size(), reinterpret_cast<jbyte*>(bytes.data()));
            if (env->ExceptionCheck()) throw std::runtime_error("Invalid JPEG metadata");
            write(bytes.data(), bytes.size());
        };
        auto marker = [&](int i) { segment(static_cast<jbyteArray>(env->GetObjectArrayElement(markers, i))); };
        write(primary.data(), 2);
        segment(exif);
        write(primary.data() + 2, pos - 2);
        marker(0);
        marker(1);
        write(primary.data() + pos, primary.size() - pos);
        write(gain.data(), 2);
        marker(2);
        write(gain.data() + 2, gain.size() - 2);
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_pixels(JNIEnv* env, jclass, jlong handle, jboolean gain) {
    auto& frame = *reinterpret_cast<NativeFrame*>(handle);
    if (gain && frame.gain.pixels.empty()) return nullptr;
    auto size = gain ? frame.gain.size : frame.base.size;
    return env->NewDirectByteBuffer(const_cast<uint32_t*>(gain ? frame.gain.pixels.data() : frame.base.pixels.get()),
                                    jlong(size.x) * size.y * 4);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_pixels8(JNIEnv* env, jclass, jlong handle) {
    auto& frame = *reinterpret_cast<NativeFrame*>(handle);
    if (frame.base.size.x <= 0 || frame.base.size.y <= 0) return nullptr;
    return env->NewDirectByteBuffer(const_cast<uint32_t*>(frame.base8()),
                                    jlong(frame.base.size.x) * frame.base.size.y * 4);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_normalizeGain(JNIEnv* env, jclass, jlong handle) {
    try {
        auto& frame = *reinterpret_cast<NativeFrame*>(handle);
        frame.normalizeGain();
        return frame.gainMax;
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_writeChunks(JNIEnv* env, jclass, jint fd,
                                                                               jobjectArray parts) {
    photon::android::OutputFile sink{fd};
    std::array<uint8_t, 32768> buffer;
    const auto count = env->GetArrayLength(parts);
    for (jsize i = 0; i < count; ++i) {
        auto part = static_cast<jbyteArray>(env->GetObjectArrayElement(parts, i));
        if (env->ExceptionCheck()) return;
        const auto length = env->GetArrayLength(part);
        for (jsize pos = 0; pos < length;) {
            auto n = std::min<jsize>(length - pos, buffer.size());
            env->GetByteArrayRegion(part, pos, n, reinterpret_cast<jbyte*>(buffer.data()));
            if (env->ExceptionCheck()) return;
            if (!sink.writeAll(buffer.data(), n)) {
                env->ThrowNew(env->FindClass("java/io/IOException"), strerror(sink.error));
                return;
            }
            pos += n;
        }
        env->DeleteLocalRef(part);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeFrame_writePixels(JNIEnv* env, jclass, jlong handle,
                                                                               jint fd, jboolean gain) {
    const auto& frame = *reinterpret_cast<NativeFrame*>(handle);
    const auto size = gain ? frame.gain.size : frame.base.size;
    const auto* pixels = gain ? frame.gain.pixels.data() : frame.base.pixels.get();
    if (!pixels || size.x <= 0 || size.y <= 0) {
        env->ThrowNew(env->FindClass("java/io/IOException"), "Missing render pixels");
        return;
    }
    photon::android::OutputFile sink{fd};
    if (!sink.writeAll(reinterpret_cast<const uint8_t*>(pixels), size_t(size.x) * size.y * 4))
        env->ThrowNew(env->FindClass("java/io/IOException"), strerror(sink.error));
}
