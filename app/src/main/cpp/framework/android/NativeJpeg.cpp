#include "NativeJpeg.hpp"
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

void encode(post::Size size, const uint32_t* pixels, int quality, void* sink, Write write) {
    AndroidBitmapInfo info{uint32_t(size.x), uint32_t(size.y), uint32_t(size.x) * 4,
                           ANDROID_BITMAP_FORMAT_RGBA_8888, ANDROID_BITMAP_FLAGS_ALPHA_PREMUL};
    auto compress = systemEncoder();
    if (!compress || compress(&info, ADATASPACE_SRGB, pixels, ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
                              quality, sink, write) != ANDROID_BITMAP_RESULT_SUCCESS)
        throw std::runtime_error("Android JPEG encoding failed");
}

struct FileSink {
    int fd;
    const std::vector<uint8_t>& app1;
    size_t soiBytes = 0;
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

    static bool write(void* opaque, const void* bytes, size_t count) {
        auto& sink = *static_cast<FileSink*>(opaque);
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

bool NativeJpeg::available() { return systemEncoder() != nullptr; }

void NativeJpeg::writeBase(int fd, int quality, const std::vector<uint8_t>& app1) const {
    FileSink sink{fd, app1};
    try {
        encode(base.size, base.pixels.get(), quality, &sink, FileSink::write);
    } catch (...) {
        if (sink.error) throw std::system_error(sink.error, std::generic_category(), "Writing JPEG");
        throw;
    }
    if (sink.error) throw std::system_error(sink.error, std::generic_category(), "Writing JPEG");
    if (!app1.empty() && sink.soiBytes != 2) throw std::runtime_error("Missing JPEG start marker");
}

void NativeJpeg::normalizeGain() {
    if (gainMax > 0) return;
    if (gain.pixels.empty()) throw std::runtime_error("Missing Ultra HDR gain map");
    unsigned peak = 0;
    for (auto pixel : gain.pixels) peak = std::max(peak, pixel & 255u);
    // Match GainMapComputer's red-channel normalization and Java Math.round.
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

using photon::android::NativeJpeg;

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeJpeg_release(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<NativeJpeg*>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeJpeg_writeBase(JNIEnv* env, jclass, jlong handle,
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
        reinterpret_cast<NativeJpeg*>(handle)->writeBase(fd, quality, app1);
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_particlesdevs_photoncamera_processing_encoder_NativeJpeg_hdrParts(JNIEnv* env, jclass, jlong handle,
                                                                          jint quality, jfloatArray gainMax) {
    auto& frame = *reinterpret_cast<NativeJpeg*>(handle);
    try {
        auto base = std::async(std::launch::async, [&] {
            return photon::android::encodeBytes(frame.base.size, frame.base.pixels.get(), quality);
        });
        frame.normalizeGain();
        auto gain = photon::android::encodeBytes(frame.gain.size, frame.gain.pixels.data(), quality);
        auto primary = base.get();
        auto parts = env->NewObjectArray(2, env->FindClass("[B"), nullptr);
        if (!parts) return nullptr;
        auto put = [&](int slot, const std::vector<uint8_t>& bytes) {
            if (bytes.size() > INT32_MAX) throw std::length_error("JPEG exceeds Java array limit");
            auto arr = env->NewByteArray(static_cast<jsize>(bytes.size()));
            if (!arr) return false;
            env->SetByteArrayRegion(arr, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte*>(bytes.data()));
            if (!env->ExceptionCheck()) env->SetObjectArrayElement(parts, slot, arr);
            env->DeleteLocalRef(arr);
            return !env->ExceptionCheck();
        };
        if (!put(0, primary) || !put(1, gain)) return nullptr;
        env->SetFloatArrayRegion(gainMax, 0, 1, &frame.gainMax);
        return parts;
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
        return nullptr;
    }
}
