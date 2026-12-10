#pragma once

#include "Crc32c.h"

#if defined(__aarch64__) && defined(__linux__)
#include <arm_acle.h>
#include <asm/hwcap.h>
#include <sys/auxv.h>
#endif

namespace photon::crawstill {
#if defined(__aarch64__) && defined(__linux__)
// The app's arm64 ABI also runs on CPUs without CRC instructions. Dispatch on
// HWCAP rather than requiring a newer architecture for the entire decoder.
__attribute__((target("+crc"))) inline uint32_t hardwareChecksum(const void* data, size_t size) {
    auto* bytes = static_cast<const uint8_t*>(data);
    uint32_t crc = ~uint32_t{0};
    for (; size >= 8; size -= 8, bytes += 8) {
        uint64_t block;
        std::memcpy(&block, bytes, sizeof(block));
        crc = __crc32cd(crc, block);
    }
    for (; size; --size) crc = __crc32cb(crc, *bytes++);
    return ~crc;
}
#endif

inline uint32_t checksum(const void* data, size_t size) {
#if defined(__aarch64__) && defined(__linux__)
    static const bool hasCrc = (getauxval(AT_HWCAP) & HWCAP_CRC32) != 0;
    if (hasCrc) return hardwareChecksum(data, size);
#endif
    return craw::detail::crc32c(data, size);
}
}
