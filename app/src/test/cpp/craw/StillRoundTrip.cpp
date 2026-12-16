#include "StillReader.hpp"
#include "CrawPreview.hpp"
#include <chrono>
#include <iostream>
#include <craw/Writer.h>
#include <fstream>
#include <iterator>
#include <random>
#include <stdexcept>

namespace {
using Bytes=std::vector<uint8_t>;

uint32_t le32(const Bytes& bytes,size_t offset) {
    uint32_t value=0;
    for (unsigned i=0;i<4;++i) value |= uint32_t(bytes.at(offset+i)) << (8*i);
    return value;
}

void repairCrc(Bytes& bytes,size_t chunk) {
    const size_t payload=chunk+16, payloadSize=le32(bytes,chunk+8);
    uint32_t crc=~uint32_t{0};
    for (size_t i=0;i<payloadSize;++i) {
        crc ^= bytes.at(payload+i);
        for (int bit=0;bit<8;++bit) crc=(crc>>1)^((crc&1) ? 0x82f63b78u : 0);
    }
    for (unsigned i=0;i<4;++i) bytes.at(payload+payloadSize+i)=uint8_t((~crc)>>(8*i));
}

void expectRejected(const char* path) {
    try { photon::crawstill::read(path,[](const auto&){},[](const auto&,auto){}); }
    catch(const std::runtime_error&) { return; }
    throw std::runtime_error("Accepted malformed still burst");
}

void mixedIndexTest(const char* path) {
    craw::FrameDesc d;
    d.width=32; d.height=32; d.tile=32; d.bitDepth=12;
    std::vector<uint16_t> pixels(d.width*d.height,301);
    const float gains[]={1,2,3,4};
    const craw::ImuSample samples[]={{9,1,2,3},{11,4,5,6}};
    auto write=[&](size_t count) {
        craw::Writer writer(path,"meta",1);
        writer.addImu(craw::ImuSensor::Gyroscope,samples,2);
        for (size_t i=0;i<count;++i) {
            writer.addShading(10+i,i,1,1,gains);
            writer.addFrame(pixels.data(),d.width,d,10+i,std::to_string(i));
        }
        writer.addImu(craw::ImuSensor::Accelerometer,samples,1);
        writer.close();
    };
    write(0); expectRejected(path);
    write(129); expectRejected(path);
    write(128);
    size_t frames=0, timings=0;
    // More than 128 entries, but only the frames consume decoded memory.
    const uint64_t budget=(1u<<20)+128*pixels.size()*sizeof(uint16_t);
    photon::crawstill::read(path,[](const auto& s){if(s!="meta") throw std::runtime_error("META");},
        [&](const auto& s,auto f){
            if(s!=std::to_string(frames++) || f.pixels!=pixels) throw std::runtime_error("Mixed FRAM");
        },[&](const auto&){++timings;},budget);
    if (frames!=128 || timings!=128) throw std::runtime_error("Mixed frame count");

    write(2);
    std::ifstream in(path,std::ios::binary);
    const Bytes original((std::istreambuf_iterator<char>(in)), {});
    in.close();
    const size_t index=le32(original,original.size()-16), first=index+20;
    const size_t imu=le32(original,first+8), shading=le32(original,first+24+8);
    auto corrupt=[&](size_t offset,size_t repair=0) {
        auto bytes=original;
        bytes.at(offset)^=1;
        if (repair) repairCrc(bytes,repair);
        std::ofstream out(path,std::ios::binary|std::ios::trunc);
        out.write(reinterpret_cast<const char*>(bytes.data()),bytes.size());
        out.close();
        expectRejected(path);
    };
    corrupt(imu+16,imu);          // sensor
    corrupt(imu+17,imu);          // reserved
    corrupt(imu+20,imu);          // sample count
    corrupt(imu+32);              // sample CRC
    corrupt(shading+28,shading);  // map width
    corrupt(shading+32);          // gain CRC
    corrupt(first,index);         // unsupported type
    corrupt(first+8,index);       // offset
    corrupt(first+16,index);      // IMU timestamp
    corrupt(first+24+16,index);   // shading timestamp
    corrupt(first+48+16,index);   // frame timestamp
    corrupt(index+16,index);      // entry count
    corrupt(original.size()-20);  // index CRC
}

void defectTest() {
    using namespace photon::crawstill;
    Frame raw{16,16,0,std::vector<uint16_t>(256,3072)};
    for (int y=0; y<16; y+=2) for (int x=0; x<16; x+=2) raw.pixels[y*16+x]=120;
    raw.pixels[0]=raw.pixels[2]=raw.pixels[32]=raw.pixels[99]=65535;
    const std::vector<int> shared{0,0, 2,0, -1,1, 16,1, 0,16};
    auto a=raw, b=raw;
    repairHotPixels(a,shared,{0,2, 0,0, 3,6, 3,6});
    repairHotPixels(b,shared,{});
    if (a.pixels[0]!=120 || a.pixels[2]!=120 || a.pixels[32]!=120 || a.pixels[99]!=3072
            || b.pixels[2]!=120 || b.pixels[32]!=65535 || b.pixels[99]!=65535 || raw.pixels[0]!=65535)
        throw std::runtime_error("CRAW map union, borders, Bayer phase or frame scope");
    // Median of even support, ignoring the two extreme neighbors.
    a.pixels[0]=0; a.pixels[2]=10; a.pixels[4]=20; a.pixels[32]=30;
    a.pixels[36]=40; a.pixels[64]=50; a.pixels[66]=60; a.pixels[68]=65535;
    repairHotPixels(a,{}, {2,2});
    if (a.pixels[34]!=35) throw std::runtime_error("CRAW median repair");
}

void videoTest(const char* path) {
    craw::FrameDesc d;
    d.width=32; d.height=32; d.tile=32; d.bitDepth=10; d.codec=3;
    std::vector<uint16_t> pixels(32*32,301);
    const int16_t pcm[]={1,-2,3,-4};
    const float gains[]={1,1,1,1.5f};
    craw::Writer writer(path,"video",1);
    writer.addAudio(-10,craw::AudioFormat::S16,2,48000,pcm,2);
    writer.addShading(0,7,1,1,gains);
    writer.addFrame(pixels.data(),32,d,0,"first");
    writer.addAudio(5,craw::AudioFormat::S16,2,48000,pcm,2);
    writer.addFrame(pixels.data(),32,d,10,"second");
    writer.close();
    expectRejected(path); // still-only clients must not accept audio
    auto replay=[&](int depth) {
        photon::crawstill::VideoInput video;
        int count=0;
        photon::crawstill::read(path,[&](const auto&){video.bitDepth=depth;},[&](const auto&,auto f){
            if (f.pixels!=pixels || video.shadingId!=7 || video.gains!=std::vector<float>(gains,gains+4))
                throw std::runtime_error("Incorrect video frame or shading");
            ++count;
        },{},UINT64_MAX,&video);
        if (count!=2) throw std::runtime_error("Incorrect video frame count");
    };
    replay(10);
    auto reject=[&](int depth) {
        try { replay(depth); } catch (const std::runtime_error&) { return; }
        throw std::runtime_error("Accepted malformed video");
    };
    reject(16);
    std::ifstream in(path,std::ios::binary);
    const Bytes original((std::istreambuf_iterator<char>(in)), {});
    in.close();
    const size_t audio=le32(original,le32(original,original.size()-16)+28);
    for (size_t offset:{16,24,25,26,32,36}) {
        auto bytes=original;
        bytes.at(audio+offset)^=1;
        if (offset!=36) repairCrc(bytes,audio); // timestamp, format, channels, reserved, count or bad PCM CRC
        std::ofstream(path,std::ios::binary|std::ios::trunc).write(reinterpret_cast<const char*>(bytes.data()),bytes.size());
        reject(10);
    }
}

void previewColorTest() {
    craw::FrameDesc d;
    d.width=64; d.height=32; d.bitDepth=12;
    // 18% gray, a mixed color and a shadow in the linear toe of the sRGB curve.
    const uint16_t sites[][4]={{360,720,720,180},{400,400,400,40},{4,8,8,2}};
    const int expected[][3]={{118,118,118},{130,89,25},{7,7,7}};
    // The still matrix includes WB; the video matrix follows separate R=2, B=4 gains.
    const photon::PreviewCalibration still{0,4064,64,64,64,64,1,1,1, 2.5,-.25,0, 0,1,0, 0,-.5,6, 1};
    const photon::PreviewCalibration video{0,4064,64,64,64,64,.5,1,.25, 1.25,-.25,0, 0,1,0, 0,-.5,1.5, 1};
    std::vector<uint16_t> raw(d.width*d.height);
    for (unsigned phase=0;phase<4;++phase) {
        d.cfa=static_cast<craw::Cfa>(phase);
        for (unsigned y=0;y<d.height;++y) for (unsigned x=0;x<d.width;++x)
            raw[y*d.width+x]=64+sites[(x/2)%3][((y%2)*2+x%2)^phase];
        for (const auto& cal : {still,video}) {
            auto bytes=photon::encodePreview(raw.data(),d,cal);
            bytes.insert(bytes.begin(),8,0); // THMB timestamp
            auto image=photon::decodePreview(bytes.data(),bytes.size(),photon::crawstill::checksum(bytes.data(),bytes.size()));
            for (int x=0;x<3;++x) for (int c=0;c<3;++c) {
                int value=(uint32_t(image.argb.at(x))>>(16-8*c))&255;
                if (std::abs(value-expected[x][c])>1) throw std::runtime_error("Incorrect preview WB, matrix or sRGB transfer");
            }
        }
    }
}

void previewTest(const char* path) {
    previewColorTest();
    craw::FrameDesc d;
    d.width=4000; d.height=3000; d.bitDepth=12; d.cfa=craw::Cfa::RGGB;
    std::vector<uint16_t> raw(d.width*d.height);
    std::mt19937 rng(4);
    for (auto& value: raw) value=64+(rng() % 4032);
    // Bright red across the top must move to the right after a clockwise turn.
    for (size_t y=0;y<100;++y) for (size_t x=0;x<d.width;++x)
        raw[y*d.width+x]=(x%2 || y%2) ? 64 : 4095;
    const photon::PreviewCalibration cal{90,4095,64,64,64,64,1,1,1};
    const auto start=std::chrono::steady_clock::now();
    const auto encoded=photon::encodePreview(raw.data(),d,cal);
    const auto elapsed=std::chrono::steady_clock::now()-start;
    std::cout << "12 MP to CRAW preview: " << std::chrono::duration<double,std::milli>(elapsed).count()
              << " ms, " << encoded.size() << " bytes\n";
    if (encoded.at(0)!=5) throw std::runtime_error("Expected Dense thumbnail");
    craw::Writer writer(path,"meta",1);
    writer.addThumbnail(0,encoded.data(),encoded.size());
    d.width=32; d.height=32; d.codec=3; d.frameCrc=false;
    writer.addFrame(raw.data(),d.width,d,0,"frame");
    writer.close();
    std::ifstream in(path,std::ios::binary);
    Bytes bytes((std::istreambuf_iterator<char>(in)), {});
    in.close();
    const size_t thumb=36+le32(bytes,24), payload=thumb+16, n=le32(bytes,thumb+8);
    if (std::memcmp(bytes.data()+thumb,"THMB",4) || n!=encoded.size()+8)
        throw std::runtime_error("Missing preview before FRAM");
    const auto crc=le32(bytes,payload+n);
    const auto image=photon::decodePreview(bytes.data()+payload,n,crc);
    if (image.width!=240 || image.height!=320 || uint32_t(image.argb.at(239))!=0xffff0000u)
        throw std::runtime_error("Invalid preview orientation or colour");
    bytes[payload+12]^=1;
    try {
        photon::decodePreview(bytes.data()+payload,n,crc);
        throw std::runtime_error("Preview corruption undetected");
    } catch (const craw::DecodeError&) {}
    std::ofstream out(path,std::ios::binary|std::ios::trunc);
    out.write(reinterpret_cast<const char*>(bytes.data()),bytes.size());
    out.close();
    int frames=0;
    photon::crawstill::read(path,[](const auto&){},[&](const auto&,auto frame) {
        if (!std::equal(frame.pixels.begin(),frame.pixels.end(),raw.begin())) throw std::runtime_error("RAW changed");
        ++frames;
    });
    if (frames!=1) throw std::runtime_error("Preview affected replay");
}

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
    const size_t fram=16+16+le32(bytes,24)+4, payload=fram+16;
    const size_t codec=payload+20+le32(bytes,payload+16), tileData=codec+28+4*le32(bytes,codec+20);
    const size_t tile=tileData+le32(bytes,codec+24+4*9);
    if (bytes.at(tile)!=0) throw std::runtime_error("Fixture must use Rice tiles");
    bytes.at(tile)=2;
    repairCrc(bytes,fram);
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
    for(int codec : {1,3,5}) for(int bits : {10,12,16}) for(int phase=0;phase<4;++phase) {
        craw::FrameDesc d; d.width=102; d.height=74; d.tile=32; d.bitDepth=bits; d.cfa=craw::Cfa(phase);
        d.codec=codec; d.frameCrc=false;
        std::vector<std::vector<uint16_t>> raw(2,std::vector<uint16_t>(d.width*d.height));
        craw::Writer out(argv[1],"container",4);
        for(int i=0;i<2;++i) {
            for(size_t j=0;j<raw[i].size();++j) raw[i][j]=(i ? rng() : 50000+j/3) & ((1u<<bits)-1);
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
    expectRejected(argv[1]);
    previewTest(argv[1]);
    mixedIndexTest(argv[1]);
    defectTest();
    videoTest(argv[1]);
    parallelCorruptionTest(argv[1]);
    return 0;
}
