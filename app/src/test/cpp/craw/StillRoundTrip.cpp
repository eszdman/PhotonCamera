#include "StillReader.hpp"
#include "CrawPreview.hpp"
#include "CrawRawInput.hpp"
#include <algorithm>
#include <chrono>
#include <iostream>
#include <craw/Writer.h>
#include <fcntl.h>
#include <fstream>
#include <unistd.h>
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
    // Cross both old count limits and several index pages, including non-frame chunks.
    constexpr size_t count=1025;
    write(count);
    size_t frames=0, timings=0;
    const uint64_t budget=(1u<<20)+count*pixels.size()*sizeof(uint16_t);
    photon::crawstill::read(path,[](const auto& s){if(s!="meta") throw std::runtime_error("META");},
        [&](const auto& s,auto f){
            if(s!=std::to_string(frames++) || f.pixels!=pixels) throw std::runtime_error("Mixed FRAM");
        },[&](const auto&){++timings;},budget);
    if (frames!=count || timings!=count) throw std::runtime_error("Mixed frame count");
    photon::crawstill::IndexedReader indexed(path);
    indexed.scan([](const auto&){},[](const auto&,auto...){},32u<<10);
    std::vector<uint16_t> last;
    indexed.load(count-1,last);
    if (last!=pixels) throw std::runtime_error("Large indexed burst");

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

template<class F> void mustFail(F operation, const char* message) {
    try { operation(); } catch (const std::runtime_error&) { return; }
    throw std::runtime_error(message);
}

void indexedTest(const char* path) {
    using namespace photon::crawstill;
    craw::FrameDesc d;
    d.width=64; d.height=32; d.tile=32; d.bitDepth=12; d.cfa=craw::Cfa::GBRG;
    std::vector<uint16_t> plane(d.width*d.height);
    auto* storage=plane.data();
    craw::Writer writer(path,"meta",1);
    for (unsigned i=0; i<3; ++i) {
        std::fill(plane.begin(),plane.end(),300+i);
        writer.addFrame(plane.data(),d.width,d,10+i,std::to_string(i));
    }
    writer.close();
    std::ifstream in(path,std::ios::binary);
    Bytes bytes((std::istreambuf_iterator<char>(in)),{});
    in.close();
    const size_t index=le32(bytes,bytes.size()-16);
    const auto offset=[&](size_t i){return le32(bytes,index+28+i*24);};
    const auto payload=std::max({le32(bytes,offset(0)+8),le32(bytes,offset(1)+8),le32(bytes,offset(2)+8)});
    const auto meta=[](const auto& s){if (s!="meta") throw std::runtime_error("Indexed META");};
    size_t seen=0;
    auto info=[&](const auto& s,size_t i,int w,int h,int cfa) {
        if (s!=std::to_string(i) || seen++!=i || w!=64 || h!=32 || cfa!=int(d.cfa))
            throw std::runtime_error("Indexed frame description");
    };
    const auto budget=plane.size()*sizeof(uint16_t)+payload+3*16;
    int fd=open(path,O_RDONLY);
    if (fd<0 || lseek(fd,7,SEEK_SET)!=7) throw std::runtime_error("Fixture open");
    IndexedReader reader(fd);
    reader.scan(meta,info,budget);
    if (reader.maxPayloadBytes()!=payload || seen!=3 || lseek(fd,0,SEEK_CUR)!=7)
        throw std::runtime_error("Index size or descriptor cursor");
    close(fd); // Reader must own its descriptor independently.
    for (int i:{2,0,1,0}) {
        FrameTiming timing{};
        reader.load(i,plane,&timing);
        if (plane.data()!=storage || !timing.decodeNs ||
            !std::all_of(plane.begin(),plane.end(),[&](auto v){return v==300+i;}))
            throw std::runtime_error("Random access or decoder allocation");
    }
    mustFail([&]{reader.load(3,plane);},"Invalid frame index accepted");
    mustFail([&]{IndexedReader(path).scan(meta,[](const auto&,auto...){},budget-1);},"Indexed budget ignored");
    int pipes[2];
    if (pipe(pipes)) throw std::runtime_error("Fixture pipe");
    mustFail([&]{IndexedReader input(pipes[0]);},"Non-seekable input accepted");
    close(pipes[0]); close(pipes[1]);

    // Corrupt only the compressed tail of frame 1; scanning and other loads still succeed.
    const auto damaged=offset(1)+16+le32(bytes,offset(1)+8)-1;
    auto update=[&] {
        std::ofstream(path,std::ios::binary|std::ios::trunc).write(reinterpret_cast<const char*>(bytes.data()),bytes.size());
    };
    bytes.at(damaged)^=1;
    update();
    seen=0;
    IndexedReader deferred(path);
    deferred.scan(meta,info);
    deferred.load(2,plane);
    mustFail([&]{deferred.load(1,plane);},"Deferred FRAM corruption undetected");
    // A provider rewriting metadata with a matching new CRC must not silently
    // feed pixels to the previously selected exposure/calibration.
    bytes.at(offset(0)+16+20)^=1;
    repairCrc(bytes,offset(0));
    update();
    mustFail([&]{deferred.load(0,plane);},"Changed metadata accepted after scan");
}

void defectTest() {
    using namespace photon::crawstill;
    Frame raw{16,16,0,std::vector<uint16_t>(256,3072)};
    for (int y=0; y<16; y+=2) for (int x=0; x<16; x+=2) raw.pixels[y*16+x]=120;
    raw.pixels[0]=raw.pixels[2]=raw.pixels[32]=raw.pixels[99]=65535;
    const std::vector<int> shared{0,0, 2,0, -1,1, 16,1, 0,16};
    auto a=raw, b=raw;
    repairHotPixels(a,shared,{0,2, 0,0, 3,6, 3,6});
    repairHotPixels(b.pixels,b.width,b.height,shared,{});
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
    writer.addShading(10,8,1,1,gains);
    writer.addFrame(pixels.data(),32,d,10,"second");
    writer.close();
    expectRejected(path); // still-only clients must not accept audio
    auto replay=[&](int depth) {
        photon::crawstill::VideoInput video;
        int count=0;
        photon::crawstill::read(path,[&](const auto&){video.bitDepth=depth;},[&](const auto&,auto f){
            if (f.pixels!=pixels || video.shadingId!=7u+count || video.gains!=std::vector<float>(gains,gains+4))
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
    // Compare the complete thumbnail (including LLF and exposure) against direct
    // microPipeline development of the same known, white-balanced color patches.
    const uint16_t sites[][4]={{360,720,720,180},{400,400,400,40},{4,8,8,2}};
    photon::microPipeline::MicroPipeline pipeline;
    const photon::microPipeline::Frame tone{{2.5,-.25,0, 0,1,0, 0,-.5,6}, {2,1,4}, 1,.05f,.1f};
    std::vector<uint16_t> linear(320*240*4);
    std::vector<uint8_t> expected(linear.size());
    for (int i=0;i<320*240;++i) {
        const auto& v=sites[(i%320/10)%3];
        for (int c=0;c<3;++c) linear[i*4+c]=f32ToF16(v[c==2?3:c]/4000.f);
        linear[i*4+3]=f32ToF16(1);
    }
    if (pipeline.develop(linear.data(),tone,expected.data())) throw std::runtime_error("Reference development failed");
    // The still matrix includes WB; the video matrix follows separate R=2, B=4 gains.
    const photon::PreviewCalibration still{0,4064,64,64,64,64,.5,1,.25, 2.5,-.25,0, 0,1,0, 0,-.5,6, 2};
    const photon::PreviewCalibration video{0,4064,64,64,64,64,.5,1,.25, 1.25,-.25,0, 0,1,0, 0,-.5,1.5, 1};
    std::vector<uint16_t> raw(d.width*d.height);
    for (unsigned phase=0;phase<4;++phase) {
        d.cfa=static_cast<craw::Cfa>(phase);
        for (unsigned y=0;y<d.height;++y) for (unsigned x=0;x<d.width;++x)
            raw[y*d.width+x]=64+sites[(x/2)%3][((y%2)*2+x%2)^phase];
        for (const auto& cal : {still,video}) {
            auto bytes=photon::encodePreview(raw.data(),d,cal,pipeline,{{},{},1,.05f,.1f});
            bytes.insert(bytes.begin(),8,0); // THMB timestamp
            auto image=photon::decodePreview(bytes.data(),bytes.size(),photon::crawstill::checksum(bytes.data(),bytes.size()));
            if (image.width!=32 || image.height!=16) throw std::runtime_error("Unexpected preview size");
            for (int y=0;y<16;++y) for (int x=0;x<32;++x) for (int c=0;c<3;++c) {
                int value=(uint32_t(image.argb.at(y*32+x))>>(16-8*c))&255;
                int i=((y*15+7)*320+x*10+4)*4+c;
                int reference=(expected[i]+expected[i+4]+1)/2;
                if (std::abs(value-reference)>1) throw std::runtime_error("Preview WB, metering or development mismatch");
            }
        }
    }
}

void previewIgnoresCreativeLookTest() {
    // Match nativeEncode: crop the padded RAW10 plane, then bin before sampling.
    constexpr int width=1280, height=960, top=120, rows=720, stride=width/4*5+16;
    Bytes plane(height*stride,0);
    for (int y=top;y<top+rows;++y) for (int x=0;x<width;++x) {
        const int site=(x&1)+2*(y&1);
        const int v=site==(x<width/2?0:3)?923:64;
        auto* group=plane.data()+y*stride+x/4*5;
        group[x%4]=v>>2;
        group[4]|=(v&3)<<(2*(x%4));
    }
    std::vector<uint16_t> raw;
    const auto d=photon::prepareRaw(plane.data(),plane.size(),width,height,stride,true,
                                    top,rows,true,0,3,raw);
    const auto original=raw;
    photon::microPipeline::MicroPipeline pipeline;
    // A linear channel swap needs only 2x2 tiles of 4x4.
    auto pixels=std::shared_ptr<uint8_t>(new uint8_t[8*8*4],std::default_delete<uint8_t[]>());
    for (int b=0;b<4;++b) for (int g=0;g<4;++g) for (int r=0;r<4;++r) {
        auto p=pixels.get()+4*((b/2*4+g)*8+b%2*4+r);
        p[0]=85*b; p[1]=85*g; p[2]=85*r; p[3]=255;
    }
    for (int rot : {0,90,180,270}) {
        const photon::PreviewCalibration cal{double(rot),1023,64,64,64,64,1,1,1, 1,0,0,0,1,0,0,0,1, 1};
        auto render=[&] {
            auto bytes=photon::encodePreview(raw.data(),d,cal,pipeline,{{},{},1,0,0});
            bytes.insert(bytes.begin(),8,0);
            return photon::decodePreview(bytes.data(),bytes.size(),photon::crawstill::checksum(bytes.data(),bytes.size()));
        };
        pipeline.loadTunables({});
        const auto plain=render();
        if (plain.width!=(rot%180?180:320) || plain.height!=(rot%180?320:180))
            throw std::runtime_error("16:9 thumbnail aspect changed");
        const uint32_t first=plain.argb.front();
        if (((first>>16 & 255) > (first & 255)) != (rot<180)) throw std::runtime_error("Wrong thumbnail turn");
        pipeline.loadTunables({{"pref_tunable_initial_postlut","swap.png"}},
                [&]{ return photon::microPipeline::PostLut(pixels,8,8); });
        // Even a pipeline with a working grade loaded must embed the ungraded pixels.
        Bytes probe(4 * photon::microPipeline::PostLut::colors);
        probe[0]=255;
        if (!pipeline.applyPostLut(probe.data()) || probe[0]!=0 || probe[2]!=255)
            throw std::runtime_error("Channel swap was not active");
        if (render().argb!=plain.argb) throw std::runtime_error("Creative LUT leaked into CRAW preview");
    }
    if (raw!=original) throw std::runtime_error("Thumbnail changed the source RAW");
}

void previewShadingTest() {
    // A flat field attenuated by a known, channel-dependent radial profile.
    // The two greens have different gains, so mixing them before correction fails.
    constexpr int w=640, h=480;
    craw::FrameDesc d;
    d.width=w; d.height=h; d.bitDepth=14;
    photon::microPipeline::MicroPipeline pipeline;
    const photon::PreviewCalibration cal{90,16064,64,64,64,64,1,1,1, 1,0,0,0,1,0,0,0,1, 1};
    float gains[3*3*4];
    const float strength[]={1.f,.25f,1.5f,.5f};
    for (int y=0;y<3;++y) for (int x=0;x<3;++x) for (int c=0;c<4;++c)
        gains[(y*3+x)*4+c]=1+.5f*(std::abs(x-1)+std::abs(y-1))*strength[c];
    const photon::preview::ShadingMap map{gains,3,3,0,0,w-1,h-1};
    for (int cfa=0;cfa<4;++cfa) {
        d.cfa=static_cast<craw::Cfa>(cfa);
        std::vector<uint16_t> raw(w*h);
        for (int y=0;y<h;++y) for (int x=0;x<w;++x) {
            const int lane=((y&1)*2+(x&1))^cfa;
            const int c=lane==0?0:lane==3?3:1+(y&1);
            const float edge=.5f*(std::abs(2.f*x/(w-1)-1)+std::abs(2.f*y/(h-1)-1));
            raw[y*w+x]=64+std::lround(3200.f/(1+edge*strength[c]));
        }
        const auto original=raw;
        auto render=[&](photon::preview::ShadingMap shading) {
            auto bytes=photon::encodePreview(raw.data(),d,cal,pipeline,{{},{},1,0,0},shading);
            bytes.insert(bytes.begin(),8,0);
            return photon::decodePreview(bytes.data(),bytes.size(),photon::crawstill::checksum(bytes.data(),bytes.size()));
        };
        pipeline.loadTunables({{"pref_tunable_postpipeline_tonepipeline","off"},
                               {"pref_tunable_locallaplacian2_enabled","false"}});
        const auto uncorrected=render({});
        const auto flat=render(map);
        if (flat.width!=240 || flat.height!=320 || ((uncorrected.argb.front()>>16)&255)>30)
            throw std::runtime_error("Vignette fixture or thumbnail orientation invalid");
        for (auto pixel:flat.argb) for (int shift:{0,8,16})
            if (std::abs(((pixel>>shift)&255)-51)>1) throw std::runtime_error("Incorrect flat-field shading");
        if (cfa==0) {
            pipeline.loadTunables({});
            auto contrast=[](const photon::PreviewBitmap& image) {
                auto red=[&](int i){ return (image.argb[i]>>16)&255; };
                return std::abs(red(160*240+120)-red(0));
            };
            int before=contrast(render({})), after=contrast(render(map));
            std::cout << "Default CRAW corner-to-center red difference: " << before << " -> " << after << '\n';
            if (before<=after) throw std::runtime_error("Shading did not improve the default thumbnail");
            gains[0]=0;
            if (render(map).argb!=render({}).argb) throw std::runtime_error("Invalid gain map not ignored");
            gains[0]=2;
        }
        if (raw!=original) throw std::runtime_error("Shading changed RAW archive data");
    }
}

void previewTest(const char* path) {
    previewShadingTest();
    previewColorTest();
    previewIgnoresCreativeLookTest();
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
    photon::microPipeline::MicroPipeline pipeline;
    const auto encoded=photon::encodePreview(raw.data(),d,cal,pipeline,{{},{},1,0,0});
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
    const uint32_t corner=image.argb.at(239);
    if (image.width!=240 || image.height!=320 || (corner>>16&255)<=std::max(corner>>8&255,corner&255))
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
    indexedTest(argv[1]);
    defectTest();
    videoTest(argv[1]);
    parallelCorruptionTest(argv[1]);
    return 0;
}
