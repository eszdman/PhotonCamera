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

Frame decodeStill(const uint8_t* pixels, size_t size, uint64_t frameBudgetBytes) {
    const auto info = craw::probeFrame(pixels, size);
    const uint64_t samples = uint64_t(info.width) * info.height;
    // Limit allocations before handing this archive's payload to the generic codec.
    require(info.codec == 1 && static_cast<unsigned>(info.cfa) < 4 && pixels[3] <= 1,
            "Unsupported PhotonCamera still CRAW codec");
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

void read(const std::string& path,const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame,
          const std::function<void(const FrameTiming&)>& timing, uint64_t availableBytes) {
    using Clock = std::chrono::steady_clock;
    auto ns = [](auto a, auto b) { return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(b-a).count()); };
    std::ifstream in(path,std::ios::binary|std::ios::ate);
    require(bool(in),"Cannot open CRAW");
    auto length=in.tellg(); require(length>=52,"Truncated CRAW"); in.seekg(0);
    std::array<uint8_t,16> header{};
    auto get=[&](void* dst,size_t n){if (n) require(bool(in.read(static_cast<char*>(dst),n)),"Truncated CRAW");};
    get(header.data(),16);
    require(!std::memcmp(header.data(),"CRAW\0\0\2\0",8),"Unsupported CRAW version");
    // The trailer locates the index (4-byte count and 24 bytes per frame).
    // Get the burst length before decoding; the full index and CRC are checked below.
    in.seekg(-16,std::ios::end); get(header.data(),16);
    const uint64_t indexPos=le64(header.data());
    require(!std::memcmp(header.data()+8,"CRAWEND\0",8) && indexPos>=16 &&
            indexPos<=uint64_t(length)-40,"Invalid CRAW trailer");
    const uint64_t entriesBytes=uint64_t(length)-indexPos-40;
    const uint64_t expectedFrames=entriesBytes/24;
    require(entriesBytes%24==0 && expectedFrames>=1 && expectedFrames<=128,"Invalid CRAW index length");
    in.seekg(16);
    bool meta=false; size_t frames=0; uint64_t retainedBytes=0; std::vector<uint64_t> offsets;
    std::vector<uint8_t> payload;
    while(true) {
        auto readStart=Clock::now();
        uint64_t pos=in.tellg(); get(header.data(),16); uint64_t n=le64(header.data()+8);
        bool m=!std::memcmp(header.data(),"META",4), f=!std::memcmp(header.data(),"FRAM",4), idx=!std::memcmp(header.data(),"INDX",4);
        require((!meta && m) || (meta && (f || idx)),"Not a PhotonCamera still burst");
        require(uint64_t(length)-pos>=20 && !le32(header.data()+4) &&
                n<=uint64_t(length)-pos-20 && n<=(f ? 256u<<20 : 4u<<20),"Invalid CRAW chunk length");
        if (n > payload.capacity()) {
            // Keep one compressed-frame buffer; don't double its capacity while decoded frames are retained.
            constexpr size_t quantum = 1u << 20;
            std::vector<uint8_t>().swap(payload);
            const size_t capacity=(size_t(n) + quantum - 1) & ~(quantum - 1);
            require(capacity<=availableBytes-retainedBytes,"Not enough available memory to load CRAW burst");
            payload.reserve(capacity);
        }
        payload.resize(n); get(payload.data(),n); uint8_t crc[4]; get(crc,4);
        auto checksumStart=Clock::now();
        require(checksum(payload.data(),n)==le32(crc),"CRAW chunk checksum mismatch");
        auto checksumEnd=Clock::now();
        if(m) { metadata(std::string(payload.begin(),payload.end())); meta=true; }
        else if(f) {
            require(frames<expectedFrames && n>=20 && le64(payload.data())==frames && le32(payload.data()+16)<=n-20,"Invalid CRAW frame sequence");
            size_t json=le32(payload.data()+16); require(json<=4u<<20,"Oversized CRAW frame metadata");
            auto decodeStart=Clock::now();
            // Gallery requires uniform frame geometry and retains every decoded frame.
            require(payload.capacity()<=availableBytes-retainedBytes,"Not enough available memory to load CRAW burst");
            const auto frameBudget=(availableBytes-retainedBytes-payload.capacity())/(expectedFrames-frames);
            auto decoded=decodeStill(payload.data()+20+json,n-20-json,frameBudget);
            if (timing) timing({ns(readStart,checksumStart), ns(checksumStart,checksumEnd), ns(decodeStart,Clock::now())});
            retainedBytes+=uint64_t(decoded.pixels.size())*sizeof(uint16_t); offsets.push_back(pos); ++frames;
            frame(std::string(payload.begin()+20,payload.begin()+20+json),std::move(decoded));
        } else {
            require(frames && n==4+24*frames && le32(payload.data())==frames,"Invalid CRAW index");
            for(size_t i=0;i<frames;++i) { auto e=payload.data()+4+24*i; require(!std::memcmp(e,"FRAM",4) && le64(e+8)==offsets[i],"Invalid CRAW frame index"); }
            get(header.data(),16);
            require(le64(header.data())==pos && !std::memcmp(header.data()+8,"CRAWEND\0",8) && in.tellg()==length,"Invalid CRAW trailer");
            return;
        }
    }
}
}
