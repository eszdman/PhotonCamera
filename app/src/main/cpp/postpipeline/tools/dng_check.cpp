#include "android/MergedDng.hpp"
#include <cstdio>
#include <unistd.h>
#include "halfConvert.h"
#include <cmath>
#include <iostream>
#include <stdexcept>
void check(bool ok,const char* why){if(!ok)throw std::runtime_error(why);}
int main(int argc,char**argv) try {
    check(argc>=2,"usage: dng_check FIXTURE_DIRECTORY [REAL_DNG ...]");
    const std::string fixtures=argv[1];
    using namespace photon::post;
    const int rotation[]{0,0,180,180,0,90,90,270,270};
    for(int o=1;o<=8;++o) for(auto endian:{"le","be"}) {
        PostPipelineSettings p;
        MergedDngProfile profile;
        auto d=loadDng(fixtures+"/test-"+std::to_string(o)+"-"+endian+".dng",p,1,false,&profile);
        char output[]="/tmp/photon-merged-check-XXXXXX";
        int fd=mkstemp(output); check(fd>=0,"temporary DNG"); close(fd);
        struct Cleanup { const char* path; ~Cleanup(){std::remove(path);} } cleanup{output};
        writeMergedDng(output,d,p,profile,0.01,0.0001);
        PostPipelineSettings replay;
        auto saved=loadDng(output,replay,1);
        check(saved.pixels==d.pixels,"merged DNG must retain linear Bayer samples");
        check(replay.bayer.cfaPattern==p.bayer.cfaPattern && replay.linear.whitePoint==p.linear.whitePoint,
              "merged DNG CFA and white balance");
        check(replay.display.mirror==p.display.mirror && replay.display.rotationDegrees==p.display.rotationDegrees,
              "merged DNG orientation");
        if (o<=4) {
            auto capture=p;
            capture.bayer.cfaPattern=o-1;
            capture.bayer.mapSize={3,2};
            profile.gain.resize(3*2*4);
            for (size_t i=0;i<profile.gain.size();++i) profile.gain[i]=1.f+(i+1)/8.f;
            writeMergedDng(output,d,capture,profile,0.000025,0.00000008);
            PostPipelineSettings shaded;
            auto decoded=loadDng(output,shaded,2);
            check(decoded.pixels==d.pixels,"lens shading must not amplify Bayer samples before denoise");
            check(shaded.bayer.mapSize.x==3 && shaded.bayer.mapSize.y==2 && shaded.bayer.gainMap.size()==12,
                  "restore lens shading grid dimensions");
            for (size_t i=0;i<profile.gain.size();++i)
                check(uint16_t(shaded.bayer.gainMap[i/2] >> (16*(i%2)))==f32ToF16(profile.gain[i]),
                      "restore Camera2 channel order for each CFA");
            check(std::abs(shaded.linear.noiseS-5e-5f)<1e-10f && std::abs(shaded.linear.noiseO-1.6e-7f)<1e-12f,
                  "apply current noise strength once to the merged profile");
            PostPipelineSettings burst;
            auto baked=loadDng(output,burst,1,true);
            check(baked.pixels!=d.pixels && burst.bayer.mapSize.x==1 && burst.bayer.mapSize.y==1,
                  "ZIP burst frames still apply their individual shading before merging");
        }
        check(d.size.x==16&&d.size.y==16,"crop dimensions");check(p.bayer.cfaPattern==3,"odd crop CFA phase");
        check(d.pixels[0]==f32ToF16((512.f-3.5f)/(1023.f-3.5f)),"fractional black (first sample)");
        check(d.pixels[1]==f32ToF16((512.f-2.5f)/(1023.f-2.5f)),"fractional black (second sample)");
        check(p.display.rotationDegrees==rotation[o],"orientation rotation");
        check(p.display.mirror==(o==2||o==4||o==5||o==7),"orientation mirror");
        check(p.linear.whitePoint[0]==.5f&&p.linear.whitePoint[1]==1.f&&p.linear.whitePoint[2]==.75f,"white balance");
        float xyz[3]{},rgb[3]{};
        for(int y=0;y<3;++y)for(int x=0;x<3;++x)xyz[y]+=p.tone.sensorToIntermediate[y*3+x]*p.linear.whitePoint[x];
        for(int y=0;y<3;++y)for(int x=0;x<3;++x)rgb[y]+=p.tone.intermediateToSRGB[y*3+x]*xyz[x];
        for(float v:rgb)check(std::abs(v-1.f)<.001f,"neutral transforms to neutral sRGB");
    }
    bool failed=false;try{PostPipelineSettings p;loadDng(fixtures+"/invalid.dng",p,1);}catch(const std::exception&){failed=true;}check(failed,"invalid file rejection");
    std::cout<<"16 endian/orientation fixtures passed: fractional black, odd crop CFA, white balance, neutral color; invalid input rejected\n";
    for(int i=2;i<argc;++i){PostPipelineSettings p;auto d=loadDng(argv[i],p,1);std::cout<<argv[i]<<": "<<d.size.x<<"x"<<d.size.y<<" CFA="<<p.bayer.cfaPattern<<" rotation="<<p.display.rotationDegrees<<" samples="<<d.pixels.size()<<"\n";}
} catch(const std::exception&e){std::cerr<<e.what()<<"\n";return 1;}
