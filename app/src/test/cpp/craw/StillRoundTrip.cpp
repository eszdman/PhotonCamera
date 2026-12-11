#include "StillReader.hpp"
#include <craw/Writer.h>
#include <fstream>
#include <iterator>
#include <random>
#include <stdexcept>

namespace {
void parallelCorruptionTest(const char* path) {
    craw::FrameDesc d;
    d.width=1024; d.height=768; d.tile=64; d.bitDepth=12; d.frameCrc=true;
    std::vector<uint16_t> pixels(d.width*d.height);
    for (size_t i=0; i<pixels.size(); ++i) pixels[i]=uint16_t(300+i/d.width+i%d.width);
    {
        craw::Writer writer(path,"meta",1);
        writer.addFrame(pixels.data(),d.width,d,1,"{}");
        writer.close();
    }
    unsigned timings=0;
    photon::crawstill::read(path,[](const auto&){},[&](const auto&,auto frame) {
        if (frame.pixels!=pixels) throw std::runtime_error("Parallel decode differs from input");
    },[&](const photon::crawstill::FrameTiming& timing) {
        if (!timing.decodeNs) throw std::runtime_error("Missing decode timing");
        ++timings;
    });
    if (timings!=1) throw std::runtime_error("Missing frame timing callback");

    // Break a compressed tile after several valid tiles and repair the FRAM
    // CRC, so the first failure comes from a decoder worker, not the reader.
    std::ifstream in(path,std::ios::binary);
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(in)), {});
    in.close();
    auto le32=[&](size_t offset) {
        uint32_t value=0;
        for (unsigned i=0;i<4;++i) value |= uint32_t(bytes.at(offset+i)) << (8*i);
        return value;
    };
    const size_t fram=16+16+le32(24)+4, payload=fram+16, payloadSize=le32(fram+8);
    const size_t codec=payload+20+le32(payload+16), tileData=codec+28+4*le32(codec+20);
    const size_t tile=tileData+le32(codec+24+4*9);
    if (bytes.at(tile)!=0) throw std::runtime_error("Fixture must use Rice tiles");
    bytes.at(tile)=2;
    uint32_t crc=~uint32_t{0};
    for (size_t i=0;i<payloadSize;++i) {
        crc ^= bytes.at(payload+i);
        for (int bit=0;bit<8;++bit) crc=(crc>>1)^((crc&1) ? 0x82f63b78u : 0);
    }
    for (unsigned i=0;i<4;++i) bytes.at(payload+payloadSize+i)=uint8_t((~crc)>>(8*i));
    {
        std::ofstream out(path,std::ios::binary|std::ios::trunc);
        out.write(reinterpret_cast<const char*>(bytes.data()),bytes.size());
    }
    try {
        photon::crawstill::read(path,[](const auto&){},[](const auto&,auto){});
    } catch (const std::runtime_error& e) {
        if (std::string(e.what())=="craw: unknown tile mode") return;
        throw;
    }
    throw std::runtime_error("Parallel decoder accepted corrupt tile");
}
}

int main(int argc,char** argv) {
    if(argc!=2) return 2;
    std::mt19937 rng(17);
    for(int phase=0;phase<4;++phase) {
        craw::FrameDesc d; d.width=102; d.height=74; d.tile=32; d.bitDepth=16; d.cfa=craw::Cfa(phase);
        std::vector<std::vector<uint16_t>> raw(2,std::vector<uint16_t>(d.width*d.height));
        craw::Writer out(argv[1],"container",1);
        for(int i=0;i<2;++i) {
            for(size_t j=0;j<raw[i].size();++j) raw[i][j]=i ? uint16_t(rng()) : uint16_t(50000+j/3);
            out.addFrame(raw[i].data(),d.width,d,i+1,"frame");
        }
        out.close(); size_t i=0;
        photon::crawstill::read(argv[1],[](const auto& s){ if(s!="container") throw std::runtime_error("META"); },
            [&](const auto& s,auto f){if(s!="frame" || f.cfa!=phase || raw.at(i++)!=f.pixels) throw std::runtime_error("FRAM");});
        if(i!=2) return 3;
        // The reader keeps a 1 MiB compressed buffer for this small fixture.
        // Both decoded frames must fit before it delivers the first one.
        const uint64_t required=(1u<<20)+2*raw[0].size()*sizeof(uint16_t);
        size_t delivered=0;
        const auto count=[&](const auto&,auto){ ++delivered; };
        try {
            photon::crawstill::read(argv[1],[](const auto&){},count,{},required-1);
            throw std::runtime_error("Insufficient memory accepted");
        } catch (const std::runtime_error& e) {
            if (std::string(e.what())!="Not enough available memory to load CRAW burst" || delivered) throw;
        }
        photon::crawstill::read(argv[1],[](const auto&){},count,{},required);
        if (delivered!=2) return 5;
    }
    std::fstream corrupt(argv[1],std::ios::in|std::ios::out|std::ios::binary); corrupt.seekp(32); corrupt.put('!'); corrupt.close();
    bool rejected=false;
    try { photon::crawstill::read(argv[1],[](const auto&){},[](const auto&,auto){}); }
    catch(const std::runtime_error&) { rejected=true; }
    if (!rejected) return 4;
    parallelCorruptionTest(argv[1]);
    return 0;
}
