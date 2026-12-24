#pragma once

#include "Burst.hpp"
#include <mutex>

namespace photon::esd4d {
// Coordinates are relative to the exact sensor crop, before CFA padding or alignment.
struct HotPixel {
    std::int64_t exposureNs;
    std::uint32_t x, y;
    float confidence;
    int iso;

    bool trusted() const { return confidence >= .6f; }
    std::size_t site(int width) const { return std::size_t(y) * width + x; }
    // Start one stop before the shortest confirmed shutter, independent of
    // the instantaneous brightness of the bad sample. Zero is live-only.
    std::int64_t minExposureNs() const { return exposureNs - exposureNs / 2; }
};
using HotPixelMap = std::vector<HotPixel>;
inline constexpr std::size_t maxHotPixelEntries = 16000;

// Capture holds this across load/learn/save. Settings operations lock it internally.
extern std::mutex hotPixelStorageMutex;
std::uint64_t countSavedHotPixels(const std::filesystem::path& root);
void resetHotPixelMaps(const std::filesystem::path& root);

// In-place correction of an uncropped, unbinned, normalized U16 Bayer average.
void repairMappedStack(const BurstOptions&, std::int64_t exposureNs, std::uint16_t* pixels);
HotPixelMap loadHotPixels(const BurstOptions&, const BurstFrame&);
void saveHotPixels(const BurstOptions&, const BurstFrame&, const HotPixelMap&);
} // namespace photon::esd4d
