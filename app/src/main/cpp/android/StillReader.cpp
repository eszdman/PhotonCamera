#ifndef _FILE_OFFSET_BITS
#define _FILE_OFFSET_BITS 64
#endif
#include "StillReader.hpp"
#include "CrawChecksum.hpp"
#include <craw/Decoder.h>
#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <stdexcept>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

namespace photon::crawstill {
namespace {
void require(bool value, const char* why) { if (!value) throw std::runtime_error(why); }
uint32_t le16(const uint8_t* p) { return p[0] | uint32_t(p[1]) << 8; }
uint32_t le32(const uint8_t* p) { return le16(p) | uint32_t(le16(p+2)) << 16; }
uint64_t le64(const uint8_t* p) { return le32(p) | uint64_t(le32(p+4)) << 32; }
constexpr auto memoryError = "Not enough available memory to load CRAW burst";
constexpr size_t framePrefix = 20, codecHeader = 24;

void readAt(int fd, uint64_t offset, void* dst, size_t size) {
    static_assert(sizeof(off_t) >= 8, "CRAW requires large file support");
    auto* p = static_cast<uint8_t*>(dst);
    while (size) {
        const auto n = pread(fd, p, size, off_t(offset));
        if (n < 0 && errno == EINTR) continue;
        require(n > 0, "Truncated CRAW");
        offset += n;
        p += n;
        size -= n;
    }
}

// Stream the directory twice: check its CRC and count frames before allocating
// descriptors, then walk the chunks in lockstep. Never retain IMU/audio entries.
template<class Visit>
void visitIndex(int fd, uint64_t pos, uint64_t count, Visit visit) {
    uint8_t header[20];
    readAt(fd, pos, header, sizeof(header));
    require(!std::memcmp(header,"INDX",4) && !le32(header+4) && le64(header+8)==4+24*count &&
            le32(header+16)==count, "Invalid CRAW index");
    uint32_t crc = checksum(header+16,4);
    pos += sizeof(header);
    uint8_t page[24*512];
    while (count) {
        const size_t n = std::min<uint64_t>(512,count);
        readAt(fd,pos,page,24*n);
        crc = craw::detail::crc32c(page,24*n,crc);
        for (size_t i=0; i<n; ++i) visit(page+24*i);
        pos += 24*n;
        count -= n;
    }
    readAt(fd,pos,header,4);
    require(crc==le32(header), "Invalid CRAW index checksum");
}

craw::FrameInfo probe(const uint8_t* pixels, int videoDepth) {
    const auto info = craw::probeFrame(pixels, codecHeader);
    require(!videoDepth || info.bitDepth == videoDepth, "Inconsistent CRAW video bit depth");
    require((info.codec == 1 || info.codec == 3 || info.codec == 5) &&
            static_cast<unsigned>(info.cfa) < 4 && pixels[3] <= 1, "Unsupported PhotonCamera CRAW codec");
    require(info.width >= 16 && info.height >= 16 && info.tile <= 1024 &&
            uint64_t(info.width) * info.height <= 100000000, "Invalid or oversized CRAW frame");
    return info;
}
}

void repairHotPixels(Frame& frame, const std::vector<int>& sharedXY, const std::vector<int>& frameXY) {
    repairHotPixels(frame.pixels,frame.width,frame.height,sharedXY,frameXY);
}

void repairHotPixels(std::vector<uint16_t>& pixels, int w, int h,
                     const std::vector<int>& sharedXY, const std::vector<int>& frameXY) {
    if (sharedXY.empty() && frameXY.empty()) return;
    require(w>0 && h>0 && uint64_t(w)*h==pixels.size() && pixels.size()<=INT32_MAX,"Invalid CRAW defect plane");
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
            if (!std::binary_search(sites.begin(), sites.end(), other)) neighbors[count++] = pixels[other];
        }
        if (count) {
            std::sort(neighbors.begin(), neighbors.begin() + count);
            pixels[site] = (neighbors[(count - 1) / 2] + neighbors[count / 2] + 1) / 2;
        }
    }
}

IndexedReader::IndexedReader(const std::string& path) : fd_(open(path.c_str(),O_RDONLY|O_CLOEXEC)) {
    require(fd_>=0,"Cannot open CRAW");
}
IndexedReader::IndexedReader(int fd) : fd_(fcntl(fd,F_DUPFD_CLOEXEC,0)) {
    require(fd_>=0,"Cannot duplicate CRAW descriptor");
    if (lseek(fd_,0,SEEK_CUR)<0) {
        close(fd_);
        throw std::runtime_error("CRAW descriptor is not seekable");
    }
}
IndexedReader::~IndexedReader() { close(fd_); }

void IndexedReader::scan(const std::function<void(const std::string&)>& metadata,
                         const std::function<void(const std::string&,size_t,int,int,int)>& frame,
                         uint64_t availableBytes, VideoInput* video) {
    std::vector<Entry>().swap(frames_);
    std::vector<uint8_t>().swap(payload_);
    maxPayload_=0;
    struct stat status{};
    require(fstat(fd_,&status)==0 && status.st_size>=52,"Truncated CRAW");
    const uint64_t length=status.st_size;
    uint8_t header[16];
    readAt(fd_,0,header,16);
    require(!std::memcmp(header,"CRAW\0\0\2\0",8),"Unsupported CRAW version");
    readAt(fd_,length-16,header,16);
    const uint64_t indexPos=le64(header);
    require(!std::memcmp(header+8,"CRAWEND\0",8) && indexPos>=36 && indexPos<=length-40,"Invalid CRAW trailer");
    const uint64_t entriesBytes=length-indexPos-40, entries=entriesBytes/24;
    require(entriesBytes%24==0 && entries<=UINT32_MAX && entries<=(indexPos-36)/20,"Invalid CRAW index length");
    uint64_t expected=0;
    visitIndex(fd_,indexPos,entries,[&](const uint8_t* e) {
        require(!le32(e+4),"Invalid CRAW index flags");
        if (!std::memcmp(e,"FRAM",4)) ++expected;
        else require(!std::memcmp(e,"IMU_",4) || !std::memcmp(e,"LSHD",4) || !std::memcmp(e,"THMB",4) ||
                     !std::memcmp(e,"AUDI",4),"Unsupported CRAW chunk");
    });
    // Cap directory storage even for callers without an Android memory budget.
    require(expected && expected<=(indexPos-36-20*entries)/(framePrefix+codecHeader),"Invalid CRAW frame count");
    const auto directoryBytes=expected*sizeof(Entry);
    require(directoryBytes<=std::min<uint64_t>(availableBytes,64u<<20),memoryError);
    frames_.resize(expected);
    availableBytes-=directoryBytes;

    uint64_t pos=16, planeBytes=0, mapBytes=0;
    size_t frames=0;
    std::array<int,3> geometry{};
    auto chunk=[&](const uint8_t* e) {
        require(indexPos-pos>=20,"Invalid CRAW chunk length");
        readAt(fd_,pos,header,16);
        require(e ? le64(e+8)==pos && !std::memcmp(header,e,4) && !le32(e+4) : !std::memcmp(header,"META",4),
                "Invalid CRAW chunk index");
        const bool raw=!std::memcmp(header,"FRAM",4);
        const uint64_t n=le64(header+8), offset=pos+16;
        require(!le32(header+4) && n<=indexPos-pos-20 && n<=(raw ? 256u<<20 : 4u<<20),"Invalid CRAW chunk length");
        pos+=20+n;
        // Broken optional previews cannot prevent replay of independently checksummed frames.
        if (!std::memcmp(header,"THMB",4)) return;
        require(n+mapBytes<=availableBytes,memoryError);
        const uint64_t timestamp=e ? le64(e+16) : 0;
        if (raw) {
            uint8_t prefix[framePrefix];
            require(frames<frames_.size() && n>=framePrefix+codecHeader,"Invalid CRAW frame length");
            readAt(fd_,offset,prefix,sizeof(prefix));
            const auto json=le32(prefix+16);
            require(le64(prefix)==frames && le64(prefix+8)==timestamp && json<=n-framePrefix-codecHeader,
                    "Invalid CRAW frame sequence");
            require(json<=4u<<20,"Oversized CRAW frame metadata");
            std::string data(json+codecHeader,'\0');
            readAt(fd_,offset+framePrefix,data.data(),data.size());
            const auto info=probe(reinterpret_cast<const uint8_t*>(data.data()+json),video ? video->bitDepth : 0);
            const std::array<int,3> current{int(info.width),int(info.height),int(info.cfa)};
            if (!frames) geometry=current;
            require(current==geometry,"Inconsistent CRAW frame geometry");
            planeBytes=uint64_t(info.width)*info.height*sizeof(uint16_t);
            maxPayload_=std::max(maxPayload_,size_t(n));
            require(maxPayload_+planeBytes+mapBytes<=availableBytes,memoryError);
            const auto crc=craw::detail::crc32c(data.data(),data.size(),checksum(prefix,sizeof(prefix)));
            frames_[frames]={offset,uint32_t(n),crc};
            data.resize(json);
            frame(data,frames,geometry[0],geometry[1],geometry[2]);
            ++frames;
            return;
        }
        std::string data(n,'\0');
        uint8_t crc[4];
        readAt(fd_,offset,data.data(),n);
        readAt(fd_,offset+n,crc,4);
        const auto* p=reinterpret_cast<const uint8_t*>(data.data());
        require(checksum(p,n)==le32(crc),"CRAW chunk checksum mismatch");
        if (!e) metadata(data);
        else if (!std::memcmp(e,"AUDI",4)) {
            require(video && video->bitDepth && n>20 && le64(p)==timestamp && p[8]==1 &&
                    p[9]>0 && !le16(p+10) && le32(p+12) && n==20+2ull*p[9]*le32(p+16),"Invalid CRAW audio");
        } else if (!std::memcmp(e,"IMU_",4)) {
            require(n>=28 && (le32(p)==1 || le32(p)==2) && n==8+20ull*le32(p+4) &&
                    le64(p+8)==timestamp,"Invalid CRAW IMU samples");
        } else {
            require(!std::memcmp(e,"LSHD",4) && n>16 && n==16+16ull*le16(p+12)*le16(p+14) &&
                    le64(p)==timestamp,"Invalid CRAW shading map");
            if (video && video->bitDepth) {
                if (n-16>mapBytes) {
                    mapBytes=n-16;
                    require(mapBytes<=262144*sizeof(float) && mapBytes+n<=availableBytes &&
                            maxPayload_+planeBytes+mapBytes<=availableBytes,"Oversized CRAW video shading map");
                    video->gains.reserve(mapBytes/sizeof(float));
                }
                video->shadingId=le32(p+8);
                video->columns=le16(p+12); video->rows=le16(p+14);
                video->gains.resize((n-16)/sizeof(float));
                std::memcpy(video->gains.data(),p+16,n-16);
            }
        }
    };
    try {
        chunk(nullptr); // META precedes the indexed chunks.
        visitIndex(fd_,indexPos,entries,chunk);
        require(pos==indexPos && frames==expected,"Invalid CRAW chunk index");
    } catch (...) {
        frames_.clear(); // Do not expose a partial directory after a failed scan.
        maxPayload_=0;
        throw;
    }
}

void IndexedReader::load(size_t index, std::vector<uint16_t>& destination, FrameTiming* timing) {
    using Clock = std::chrono::steady_clock;
    auto ns = [](auto a, auto b) { return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(b-a).count()); };
    require(index<frames_.size() && frames_[index].size,"Invalid CRAW frame index");
    const auto& f=frames_[index];
    const auto start=Clock::now();
    if (payload_.size()<maxPayload_) {
        std::vector<uint8_t>().swap(payload_);
        payload_.resize(maxPayload_);
    }
    auto* p=payload_.data();
    uint8_t crc[4];
    readAt(fd_,f.offset,p,f.size);
    readAt(fd_,f.offset+f.size,crc,4);
    const auto verify=Clock::now();
    require(checksum(p,f.size)==le32(crc),"CRAW chunk checksum mismatch");
    // A seekable provider may have changed even if it supplies a valid new CRC.
    const auto json=le32(p+16);
    require(json<=f.size-framePrefix-codecHeader && json<=4u<<20 &&
            checksum(p,framePrefix+json+codecHeader)==f.prefixCrc,"CRAW frame changed after scan");
    const auto decode=Clock::now();
    const auto* pixels=p+framePrefix+json;
    const auto info=probe(pixels,0);
    const unsigned samples=info.width*info.height;
    const unsigned workers=std::min({8u,std::max(1u,std::thread::hardware_concurrency()),1u+(samples-1)/262144});
    craw::decodeFrame(pixels,f.size-framePrefix-json,destination,workers);
    if (timing) *timing={ns(start,verify),ns(verify,decode),ns(decode,Clock::now())};
}

void read(const std::string& path,const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame,
          const std::function<void(const FrameTiming&)>& timing, uint64_t availableBytes, VideoInput* video) {
    IndexedReader reader(path);
    reader.scan(metadata,[&](const std::string& json,size_t index,int w,int h,int cfa) {
        // Compatibility clients can keep every delivered plane. Preserve their
        // original up-front budget, including MiB-rounded compressed storage.
        constexpr uint64_t quantum=1u<<20;
        const auto scratch=(reader.maxPayloadBytes()+quantum-1)&~(quantum-1);
        require(scratch+uint64_t(w)*h*2*reader.frameCount()+(video ? video->gains.capacity()*sizeof(float) : 0)
                <=availableBytes,memoryError);
        Frame decoded{w,h,cfa,{}};
        FrameTiming t;
        reader.load(index,decoded.pixels,&t);
        if (timing) timing(t);
        frame(json,std::move(decoded));
    },availableBytes,video);
}
}
