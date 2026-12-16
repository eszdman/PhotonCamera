#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace photon::crawstill {
struct Frame {
    int width, height, cfa;
    std::vector<uint16_t> pixels;
};
// Repair only the decoded working copy, before alignment or frame reordering.
void repairHotPixels(Frame& frame, const std::vector<int>& sharedXY, const std::vector<int>& frameXY);
struct FrameTiming {
    uint64_t readNs, checksumNs, decodeNs;
};
// Enabled by the META callback only for PhotonCamera recordings. Keep just the
// latest LSHD: the writer emits the stored-frame map after the source map.
struct VideoInput {
    int bitDepth = 0;
    uint32_t shadingId = 0;
    int columns = 0, rows = 0;
    std::vector<float> gains;
};
// CRAW v0.2: Live (3), Dense (5) and legacy Balanced (1). Callbacks are synchronous.
// I/O and the chunk checksum are measured separately from pixel decoding.
void read(const std::string& path, const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame,
          const std::function<void(const FrameTiming&)>& timing = {}, uint64_t availableBytes = UINT64_MAX,
          VideoInput* video = nullptr);
}
