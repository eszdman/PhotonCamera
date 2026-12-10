#include "StillReader.hpp"
#include <craw/Writer.h>
#include <fstream>
#include <random>
#include <stdexcept>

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
    }
    std::fstream corrupt(argv[1],std::ios::in|std::ios::out|std::ios::binary); corrupt.seekp(32); corrupt.put('!'); corrupt.close();
    try { photon::crawstill::read(argv[1],[](const auto&){},[](const auto&,auto){}); } catch(const std::runtime_error&) { return 0; }
    return 4;
}
