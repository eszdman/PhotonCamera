#include "StillReader.hpp"
#include "Crc32c.h"
#include <algorithm>
#include <array>
#include <cstring>
#include <fstream>
#include <stdexcept>

namespace photon::crawstill {
namespace {
void require(bool value, const char* why) { if (!value) throw std::runtime_error(why); }
uint32_t le16(const uint8_t* p) { return p[0] | uint32_t(p[1]) << 8; }
uint32_t le32(const uint8_t* p) { return le16(p) | le16(p+2) << 16; }
uint64_t le64(const uint8_t* p) { return le32(p) | uint64_t(le32(p+4)) << 32; }
struct Bits {
    const uint8_t* p; size_t limit, bit = 0;
    unsigned get(int n) {
        require(size_t(n) <= limit-bit,"Truncated CRAW tile");
        unsigned v=0;
        while (n) {
            int take=std::min(n, 8-int(bit%8));
            v=(v<<take) | ((p[bit/8]>>(8-bit%8-take)) & ((1u<<take)-1));
            bit+=take; n-=take;
        }
        return v;
    }
    unsigned rice(int k) {
        unsigned q=0;
        while(!get(1)) require(++q<=24,"Invalid CRAW Rice code");
        return q==24 ? get(24) : (q<<k) | get(k);
    }
};
void tile(const uint8_t* p, size_t size, Frame& f, int tx, int ty, int w, int h, int depth, int riceInit) {
    constexpr int layout[4][4]={{1,2,0,3},{0,3,1,2},{0,3,2,1},{1,2,3,0}};
    require(size && p[0]<=1,"Unsupported CRAW tile");
    bool stored=p[0]==1;
    if (stored) require(size==1+size_t(w)*h*8,"Invalid CRAW stored tile size");
    Bits bits{p+1,(size-1)*8};
    std::vector<int> plane(size_t(w)*h), green;
    const int max=(1<<depth)-1, blocks=(w+15)/16;
    for(int c=0;c<4;++c) {
        std::vector<int64_t> above(blocks, -1);
        const int cell=layout[f.cfa][c];
        for(int y=0;y<h;++y) {
            int64_t left=-1;
            for(int b=0;b<blocks;++b) {
                int n=std::min(16,w-b*16);
                int64_t up=above[b]>=0 ? above[b]*16/n : -1;
                int64_t sum=left>=0 ? (up>=0 ? left+up : 2*left) : (up>=0 ? 2*up : riceInit*32);
                unsigned mean=unsigned((sum*11)>>9)+1;
                int k=std::min(16,31-__builtin_clz(mean));
                sum=0;
                for(int x=b*16;x<b*16+n;++x) {
                    int i=y*w+x, sample;
                    if(stored) sample=le16(p+1+2*(size_t(c)*w*h+i));
                    else {
                        int l=x ? plane[i-1] : 0, u=y ? plane[i-w] : 0;
                        int pred=!x&&!y ? (c==0 ? 1<<(depth-1) : 0) : !y ? l : !x ? u :
                              std::clamp(l+u-plane[i-w-1],std::min(l,u),std::max(l,u));
                        unsigned z=bits.rice(k); sum+=z;
                        plane[i]=pred+((z&1) ? -int(z/2)-1 : int(z/2));
                        sample=plane[i]+(c ? green[i] : 0);
                    }
                    require(sample>=0 && sample<=max,"CRAW sample exceeds bit depth");
                    f.pixels[size_t(2*(ty+y)+cell/2)*f.width+2*(tx+x)+cell%2]=uint16_t(sample);
                }
                above[b]=left=sum;
            }
        }
        if(c==0 && !stored) green=plane;
    }
    if(!stored) require(bits.limit-bits.bit<8 && bits.get(int(bits.limit-bits.bit))==0,"Trailing CRAW tile data");
}
Frame decode(const uint8_t* p,size_t len,size_t remainingPixels) {
    require(len>=32 && p[0]==1 && p[1]>=1 && p[1]<=16 && p[2]<4 && p[3]<=1,"Unsupported still CRAW codec header");
    uint32_t w=le32(p+4),h=le32(p+8),t=le16(p+12),count=le32(p+20);
    require(w>=16 && h>=16 && w<=65536 && h<=65536 && !(w%2 || h%2) && uint64_t(w)*h<=100000000 && uint64_t(w)*h<=remainingPixels && t && t<=1024,"Invalid or oversized CRAW frame");
    unsigned nx=(w/2+t-1)/t, ny=(h/2+t-1)/t;
    uint64_t base=28+uint64_t(count)*4;
    require(count==nx*ny && base<=len && !le32(p+24) && le32(p+base-4)==len-base,"Invalid CRAW tile index");
    Frame f{int(w),int(h),p[2],std::vector<uint16_t>(size_t(w)*h)};
    for(unsigned i=0;i<count;++i) {
        size_t begin=le32(p+24+4*i), end=le32(p+28+4*i);
        require(begin<end && end<=len-base,"Invalid CRAW tile bounds");
        unsigned x=i%nx*t,y=i/nx*t;
        tile(p+base+begin,end-begin,f,x,y,std::min(t,w/2-x),std::min(t,h/2-y),p[1],le16(p+14));
    }
    if(!p[3]) require(craw::detail::crc32c(f.pixels.data(),f.pixels.size()*2)==le32(p+16),"CRAW pixel checksum mismatch");
    return f;
}
}
void read(const std::string& path,const std::function<void(const std::string&)>& metadata,
          const std::function<void(const std::string&, Frame&&)>& frame) {
    std::ifstream in(path,std::ios::binary|std::ios::ate);
    require(bool(in),"Cannot open CRAW");
    auto length=in.tellg(); require(length>=52,"Truncated CRAW"); in.seekg(0);
    std::array<uint8_t,16> header{};
    auto get=[&](void* dst,size_t n){require(bool(in.read(static_cast<char*>(dst),n)),"Truncated CRAW");};
    get(header.data(),16);
    require(!std::memcmp(header.data(),"CRAW\0\0\2\0",8),"Unsupported CRAW version");
    bool meta=false; size_t frames=0,pixels=0; std::vector<uint64_t> offsets;
    while(true) {
        uint64_t pos=in.tellg(); get(header.data(),16); uint64_t n=le64(header.data()+8);
        bool m=!std::memcmp(header.data(),"META",4), f=!std::memcmp(header.data(),"FRAM",4), idx=!std::memcmp(header.data(),"INDX",4);
        require((!meta && m) || (meta && (f || idx)),"Not a PhotonCamera still burst");
        require(!le32(header.data()+4) && n<=uint64_t(length)-pos-16 && n<=(f ? 256u<<20 : 4u<<20),"Invalid CRAW chunk length");
        std::vector<uint8_t> payload(n); get(payload.data(),n); uint8_t crc[4]; get(crc,4);
        require(craw::detail::crc32c(payload.data(),n)==le32(crc),"CRAW chunk checksum mismatch");
        if(m) { metadata(std::string(payload.begin(),payload.end())); meta=true; }
        else if(f) {
            require(frames<128 && n>=20 && le64(payload.data())==frames && le32(payload.data()+16)<=n-20,"Invalid CRAW frame sequence");
            size_t json=le32(payload.data()+16); require(json<=4u<<20,"Oversized CRAW frame metadata");
            auto decoded=decode(payload.data()+20+json,n-20-json,384000000-pixels);
            pixels+=decoded.pixels.size(); offsets.push_back(pos); ++frames;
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
