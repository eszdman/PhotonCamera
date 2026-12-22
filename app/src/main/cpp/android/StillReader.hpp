#pragma once

#include <cstddef>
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
void repairHotPixels(std::vector<uint16_t>& pixels, int width, int height,
                     const std::vector<int>& sharedXY, const std::vector<int>& frameXY);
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
// Owns a seekable file (or a duplicate of the caller's fd). All offsets are
// relative to the start of the file; positioned reads never move its cursor.
class IndexedReader {
public:
    explicit IndexedReader(const std::string& path);
    explicit IndexedReader(int fd);
    ~IndexedReader();
    IndexedReader(const IndexedReader&) = delete;
    IndexedReader& operator=(const IndexedReader&) = delete;

    // FRAM indices are in file order. The callback sees the current video map.
    // Pixel bytes and the full FRAM checksum are read only by load().
    void scan(const std::function<void(const std::string&)>& metadata,
              const std::function<void(const std::string&, size_t, int, int, int)>& frame,
              uint64_t availableBytes = UINT64_MAX, VideoInput* video = nullptr);
    // Serial calls reuse a single compressed buffer and the caller's plane.
    void load(size_t index, std::vector<uint16_t>& destination, FrameTiming* timing = nullptr);
    size_t maxPayloadBytes() const { return maxPayload_; }
    size_t frameCount() const { return frames_.size(); }

private:
    struct Entry { uint64_t offset; uint32_t size, prefixCrc; };
    int fd_;
    std::vector<Entry> frames_;
    std::vector<uint8_t> payload_;
    size_t maxPayload_ = 0;
};

// CRAW v0.2: Live (3), Dense (5) and legacy Balanced (1). Callbacks are synchronous.
// I/O and the chunk checksum are measured separately from pixel decoding.
void read(const std::string& path, const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame,
          const std::function<void(const FrameTiming&)>& timing = {}, uint64_t availableBytes = UINT64_MAX,
          VideoInput* video = nullptr);
}
