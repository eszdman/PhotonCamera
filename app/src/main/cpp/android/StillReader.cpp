#include "StillReader.hpp"
#include "CrawChecksum.hpp"
#include <craw/Decoder.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cstring>
#include <fstream>
#include <stdexcept>
#include <thread>

namespace photon::crawstill {
namespace {
void require(bool value, const char* why) { if (!value) throw std::runtime_error(why); }
uint32_t le16(const uint8_t* p) { return p[0] | uint32_t(p[1]) << 8; }
uint32_t le32(const uint8_t* p) { return le16(p) | uint32_t(le16(p+2)) << 16; }
uint64_t le64(const uint8_t* p) { return le32(p) | uint64_t(le32(p+4)) << 32; }

Frame decodeStill(const uint8_t* pixels, size_t size, uint64_t frameBudgetBytes, int videoDepth) {
    const auto info = craw::probeFrame(pixels, size);
    require(!videoDepth || info.bitDepth == videoDepth, "Inconsistent CRAW video bit depth");
    const uint64_t samples = uint64_t(info.width) * info.height;
    // Limit allocations before handing this archive's payload to the generic codec.
    require((info.codec == 1 || info.codec == 3 || info.codec == 5) &&
            static_cast<unsigned>(info.cfa) < 4 && pixels[3] <= 1, "Unsupported PhotonCamera CRAW codec");
    require(info.width >= 16 && info.height >= 16 && info.tile <= 1024 &&
            samples <= 100000000, "Invalid or oversized CRAW frame");
    require(samples <= frameBudgetBytes / sizeof(uint16_t), "Not enough available memory to load CRAW burst");
    const unsigned workers = std::min({8u, std::max(1u, std::thread::hardware_concurrency()),
                                       1u + unsigned((samples - 1) / 262144)});
    Frame frame{int(info.width), int(info.height), int(info.cfa), {}};
    craw::decodeFrame(pixels, size, frame.pixels, workers);
    return frame;
}
}

void repairHotPixels(Frame& frame, const std::vector<int>& sharedXY, const std::vector<int>& frameXY) {
    if (sharedXY.empty() && frameXY.empty()) return;
    const int w = frame.width, h = frame.height;
    std::vector<int> sites;
    sites.reserve((sharedXY.size() + frameXY.size()) / 2);
    for (const auto* xy : {&sharedXY, &frameXY}) {
        for (size_t i = 0; i + 1 < xy->size(); i += 2) {
            const int x = (*xy)[i], y = (*xy)[i + 1];
            if (x >= 0 && x < w && y >= 0 && y < h) sites.push_back(y * w + x);
        }
    }
    std::sort(sites.begin(), sites.end());
    sites.erase(std::unique(sites.begin(), sites.end()), sites.end());
    for (int site : sites) {
        // Same Bayer phase, including at borders. Exclude every marked site so
        // neighboring defects never feed one another, regardless of list order.
        std::array<uint16_t, 8> neighbors;
        int count = 0;
        for (int dy : {-2, 0, 2}) for (int dx : {-2, 0, 2}) {
            int x = site % w + dx, y = site / w + dy;
            if ((!dx && !dy) || x < 0 || x >= w || y < 0 || y >= h) continue;
            int other = y * w + x;
            if (!std::binary_search(sites.begin(), sites.end(), other)) neighbors[count++] = frame.pixels[other];
        }
        if (count) {
            std::sort(neighbors.begin(), neighbors.begin() + count);
            frame.pixels[site] = (neighbors[(count - 1) / 2] + neighbors[count / 2] + 1) / 2;
        }
    }
}

void read(const std::string& path,const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame,
          const std::function<void(const FrameTiming&)>& timing, uint64_t availableBytes, VideoInput* video) {
    using Clock = std::chrono::steady_clock;
    auto ns = [](auto a, auto b) { return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(b-a).count()); };
    std::ifstream in(path,std::ios::binary|std::ios::ate);
    require(bool(in),"Cannot open CRAW");
    auto length=in.tellg(); require(length>=52,"Truncated CRAW"); in.seekg(0);
    std::array<uint8_t,16> header{};
    auto get=[&](void* dst,size_t n){if (n) require(bool(in.read(static_cast<char*>(dst),n)),"Truncated CRAW");};
    get(header.data(),16);
    require(!std::memcmp(header.data(),"CRAW\0\0\2\0",8),"Unsupported CRAW version");
    // Validate the index first: only FRAM entries contribute to the decoded burst budget.
    // A recording can interleave two IMU streams, audio and two shading maps per frame.
    constexpr size_t maxFrames=128, maxEntries=16*maxFrames;
    in.seekg(-16,std::ios::end); get(header.data(),16);
    const uint64_t indexPos=le64(header.data());
    require(!std::memcmp(header.data()+8,"CRAWEND\0",8) && indexPos>=16 &&
            indexPos<=uint64_t(length)-40,"Invalid CRAW trailer");
    const uint64_t entriesBytes=uint64_t(length)-indexPos-40;
    require(entriesBytes%24==0 && entriesBytes<=24*maxEntries,"Invalid CRAW index length");
    const size_t entries=entriesBytes/24;
    in.seekg(indexPos); get(header.data(),16);
    require(!std::memcmp(header.data(),"INDX",4) && !le32(header.data()+4) &&
            le64(header.data()+8)==4+entriesBytes,"Invalid CRAW index");
    std::vector<uint8_t> index(4+entriesBytes);
    get(index.data(),index.size());
    uint8_t crc[4]; get(crc,4);
    require(checksum(index.data(),index.size())==le32(crc) && le32(index.data())==entries,"Invalid CRAW index");
    auto entry=[&](size_t i){ return index.data()+4+24*i; };
    size_t expectedFrames=0;
    for (size_t i=0;i<entries;++i) {
        const auto e=entry(i);
        require(!le32(e+4),"Invalid CRAW index flags");
        if (!std::memcmp(e,"FRAM",4)) ++expectedFrames;
        else require(!std::memcmp(e,"IMU_",4) || !std::memcmp(e,"LSHD",4) || !std::memcmp(e,"THMB",4) ||
                     !std::memcmp(e,"AUDI",4), "Unsupported CRAW chunk");
    }
    require(expectedFrames>=1 && expectedFrames<=maxFrames,"CRAW photo merge requires 1 to 128 frames");

    in.seekg(16);
    size_t frames=0;
    std::array<int,3> geometry{};
    uint64_t retainedBytes=0, mapBytes=0;
    std::vector<uint8_t> payload;
    // META is unindexed. All subsequent chunks must fill the indexed spans exactly.
    for (size_t i=0;i<=entries;++i) {
        auto readStart=Clock::now();
        const uint64_t pos=in.tellg(), end=i<entries ? le64(entry(i)+8) : indexPos;
        get(header.data(),16);
        const auto e=i ? entry(i-1) : nullptr;
        require(e ? le64(e+8)==pos && !std::memcmp(header.data(),e,4) : !std::memcmp(header.data(),"META",4),
                "Invalid CRAW chunk index");
        const bool f=!std::memcmp(header.data(),"FRAM",4);
        const uint64_t n=le64(header.data()+8);
        require(end<=indexPos && end>=pos+20 && !le32(header.data()+4) &&
                n==end-pos-20 && n<=(f ? 256u<<20 : 4u<<20),"Invalid CRAW chunk length");
        // THMB is optional: validate its indexed span, but even a bad preview CRC
        // must not prevent replay of the independently checksummed RAW frames.
        if (!std::memcmp(header.data(),"THMB",4)) {
            in.seekg(end);
            continue;
        }
        if (n > payload.capacity()) {
            // Keep one compressed-frame buffer; don't double its capacity while decoded frames are retained.
            constexpr size_t quantum = 1u << 20;
            std::vector<uint8_t>().swap(payload);
            const size_t capacity=(size_t(n) + quantum - 1) & ~(quantum - 1);
            require(capacity<=availableBytes-retainedBytes,"Not enough available memory to load CRAW burst");
            payload.reserve(capacity);
        }
        payload.resize(n); get(payload.data(),n); get(crc,4);
        auto checksumStart=Clock::now();
        require(checksum(payload.data(),n)==le32(crc),"CRAW chunk checksum mismatch");
        auto checksumEnd=Clock::now();
        if (!e) {
            metadata(std::string(payload.begin(),payload.end()));
            require((video && video->bitDepth) || entries<=4*maxFrames,"Invalid CRAW still index length");
            continue;
        }
        const auto p=payload.data();
        const uint64_t timestamp=le64(e+16);
        if (!std::memcmp(e,"AUDI",4)) {
            // PhotonCamera records interleaved S16 PCM. Verify it but don't retain audio.
            require(video && video->bitDepth && n>20 && le64(p)==timestamp && p[8]==1 &&
                    p[9]>0 && !le16(p+10) && le32(p+12) && n==20+2ull*p[9]*le32(p+16),
                    "Invalid CRAW audio");
        } else if (!std::memcmp(e,"IMU_",4)) {
            // Sensor and three reserved bytes, then count and (time, x, y, z) records.
            require(n>=28 && (le32(p)==1 || le32(p)==2) && n==8+20ull*le32(p+4) &&
                    le64(p+8)==timestamp,"Invalid CRAW IMU samples");
        } else if (!std::memcmp(e,"LSHD",4)) {
            // Four float gains per map position. Widen before multiplying untrusted dimensions.
            require(n>16 && n==16+16ull*le16(p+12)*le16(p+14) && le64(p)==timestamp,
                    "Invalid CRAW shading map");
            if (video && video->bitDepth) {
                // Charge the one cached grid against the same budget as decoded pixels.
                if (n-16>mapBytes) {
                    require(n-16<=262144*sizeof(float) && n-16-mapBytes<=availableBytes-retainedBytes-payload.capacity(),
                            "Oversized CRAW video shading map");
                    retainedBytes+=n-16-mapBytes;
                    mapBytes=n-16;
                    video->gains.reserve(mapBytes/sizeof(float));
                }
                video->shadingId=le32(p+8);
                video->columns=le16(p+12); video->rows=le16(p+14);
                video->gains.resize((n-16)/sizeof(float));
                // Android ABIs store IEEE-754 floats little-endian, like LSHD.
                std::memcpy(video->gains.data(),p+16,n-16);
            }
        } else {
            require(n>=20 && le64(p)==frames && le64(p+8)==timestamp && le32(p+16)<=n-20,"Invalid CRAW frame sequence");
            size_t json=le32(payload.data()+16); require(json<=4u<<20,"Oversized CRAW frame metadata");
            auto decodeStart=Clock::now();
            // Gallery requires uniform frame geometry and retains every decoded frame.
            require(payload.capacity()<=availableBytes-retainedBytes,"Not enough available memory to load CRAW burst");
            const auto frameBudget=(availableBytes-retainedBytes-payload.capacity())/(expectedFrames-frames);
            auto decoded=decodeStill(payload.data()+20+json,n-20-json,frameBudget,video ? video->bitDepth : 0);
            const std::array<int,3> current{decoded.width,decoded.height,decoded.cfa};
            if (!frames) geometry=current;
            require(current==geometry,"Inconsistent CRAW frame geometry");
            if (timing) timing({ns(readStart,checksumStart), ns(checksumStart,checksumEnd), ns(decodeStart,Clock::now())});
            retainedBytes+=uint64_t(decoded.pixels.size())*sizeof(uint16_t); ++frames;
            frame(std::string(payload.begin()+20,payload.begin()+20+json),std::move(decoded));
        }
    }
}
}
