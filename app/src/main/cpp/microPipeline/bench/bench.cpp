// One pinned thread; input generation, validation and reporting are untimed.
#include <HalideRuntime.h>
#include "llf_root.h"
#include "llf_slide.h"
#include "llf_hybrid.h"
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstdint>
#include <sched.h>
#include <vector>

namespace {
constexpr int W=320, H=240, K=24, N=512, scenes=3;
using Image=std::array<uint32_t,W*H>;
alignas(64) Image inputs[scenes], outputs[2];
alignas(64) float table[K*N];
const char* names[]={"gradient","interior","noise"};
const char* variants[]={"root","slide"};
using Kernel=int (*)(halide_buffer_t*,halide_buffer_t*,halide_buffer_t*);
Kernel kernels[]={llf_root,llf_slide};
void require(bool ok, const char* reason) {
    if (!ok) { std::fprintf(stderr,"FAIL %s\n",reason); std::exit(1); }
}
// Reserve once and recycle the same blocks for every call. Report the peak
// live requested heap bytes, not the arena size or total process RSS.
struct Scratch {
    struct Block { void* data=nullptr; size_t size=0; bool live=false; };
    Block blocks[80]{};
    size_t count=0, active=0, peak=0;
    bool frozen=false;
    void* get(size_t bytes) {
        Block* b=nullptr;
        for(size_t i=0;i<count;i++) if(!blocks[i].live && blocks[i].size==bytes){b=blocks+i;break;}
        if(!b){
            require(!frozen && count<80,"unexpected allocation");
            b=blocks+count++;
            void* base=nullptr;
            require(posix_memalign(&base,128,bytes+256)==0,"scratch");
            b->data=static_cast<char*>(base)+128;
            b->size=bytes;
        }
        active+=bytes;
        peak=std::max(active,peak);
        b->live=true;
        return b->data;
    }
    void put(void* ptr){
        if(!ptr)return;
        for(auto& b:blocks) if(b.data==ptr && b.live){active-=b.size;b.live=false;return;}
        require(false,"unmatched free");
    }
    ~Scratch(){for(auto& b:blocks) if(b.data)std::free(static_cast<char*>(b.data)-128);}
} scratch[2];
Scratch* pool;
void* allocate(void*,size_t bytes){return pool->get(bytes);}
void release(void*,void* p){pool->put(p);}
struct Plane {
    halide_dimension_t dims[2];
    halide_buffer_t buf{};
    template<class T> Plane(T* p,int w,int h) : dims{{0,w,1,0},{0,h,w,0}} {
        buf.host=reinterpret_cast<uint8_t*>(p);buf.type=halide_type_of<T>();
        buf.dimensions=2;buf.dim=dims;
    }
};
Plane lut(table,N,K);
void generate(){
    // LocalLaplacian2::remapLut, default detail=.20, midtone=.5, slopes=0.
    constexpr float sigma=.5f;
    for(int k=0;k<K;++k)for(int i=0;i<N;++i){
        float a=(k+.5f)/K, c=float(i)/(N-1)-a, w=std::abs(c)/(2*sigma);
        float v=sigma*2*(1-w)*w+w*w*sigma;
        table[k*N+i]=a+(c>0?v:-v)+.2f*c*std::exp(-c*c/(2*sigma*sigma/3));
    }
    uint32_t rng=0x5f327b91;
    auto byte=[](float v){return uint32_t(std::clamp(v*255.f+.5f,0.f,255.f));};
    for(int y=0;y<H;y++) for(int x=0;x<W;x++){
        int i=y*W+x;
        float u=x/319.f, v=y/239.f;
        inputs[0][i]=byte(u)|(byte(v)<<8)|(byte(.5f*(u+v))<<16)|0xff000000u;
        float d=(u-.5f)*(u-.5f)+(v-.38f)*(v-.38f);
        float p=.04f+.8f*std::exp(-d*10.f);
        if(y>168+x/16) p*=.4f;
        if((x%37<4 && y>70 && y<150) || (x>148 && x<172 && y<120))p*=.35f;
        if(d<.002f || (y%49<6 && x%47<6 && d<.08f))p=1.15f;
        inputs[1][i]=byte(p)|(byte(.94f*p)<<8)|(byte(.87f*p)<<16)|0xff000000u;
        rng^=rng<<13;rng^=rng>>17;rng^=rng<<5;
        inputs[2][i]=rng|0xff000000u;
    }
}
long long run(int mode,int scene){
    Plane src(inputs[scene].data(),W,H),dst(outputs[mode].data(),W,H);
    pool=&scratch[mode];
    auto t=std::chrono::steady_clock::now();
    int rc=kernels[mode](&src.buf,&lut.buf,&dst.buf);
    auto end=std::chrono::steady_clock::now();
    require(!rc && pool->active==0,"kernel");
    return std::chrono::duration_cast<std::chrono::nanoseconds>(end-t).count();
}
void validate(){
    for(int scene=0;scene<scenes;scene++){
        run(0,scene);run(1,scene);
        int changed=0,maxDelta=0;
        for(int i=0;i<W*H;i++){
            auto a=outputs[0][i],b=outputs[1][i];
            require((a>>24)==255 && (b>>24)==255,"alpha");
            changed+=a!=inputs[scene][i];
            for(int c:{0,8,16})maxDelta=std::max(maxDelta,std::abs(int((a>>c)&255)-int((b>>c)&255)));
        }
        std::fprintf(stderr,"%s changed=%d maxDiff=%d\n",names[scene],changed,maxDelta);
        require(changed>100 && !maxDelta,"schedule mismatch or no-op");
    }
    for(int i:{0,1}){
        scratch[i].frozen=true;
        std::fprintf(stderr,"%s heap_peak=%zu\n",variants[i],scratch[i].peak);
    }
}
} // namespace

int main(int argc,char** argv){
    int pairs=argc>1?std::atoi(argv[1]):120;
    int cpu=argc>2?std::atoi(argv[2]):sched_getcpu();
    if(argc>3 && std::atoi(argv[3])==1){
        kernels[1]=llf_hybrid;
        variants[1]="hybrid";
    }
    require(cpu>=0 && cpu<CPU_SETSIZE,"invalid CPU");
    cpu_set_t mask;
    CPU_ZERO(&mask); CPU_SET(cpu,&mask);
    auto pin=[&]{return sched_setaffinity(0,sizeof(mask),&mask)==0 && sched_getcpu()==cpu;};
    auto pinned=[&]{cpu_set_t actual;return sched_getaffinity(0,sizeof(actual),&actual)==0 &&
                        CPU_EQUAL(&mask,&actual) && sched_getcpu()==cpu;};
    require(pin(),"requested core not available");
    generate();
    halide_set_custom_malloc(allocate);halide_set_custom_free(release);
    validate();
    for(int i=0;i<48;++i)run(i%2,(i/2)%scenes);
    std::printf("cpu,pair,scene,first,root_ns,%s_ns\n",variants[1]);
    int discarded=0;
    for(int i=0;i<pairs;i++)for(int j=0;j<scenes;j++){
        int scene=(i+j)%scenes, first=(i+scene)&1;
        long long ns[2];
        for(;;){
            if(!pinned())require(pin(),"requested core lost");
            ns[first]=run(first,scene);
            if(pinned()){
                ns[1-first]=run(1-first,scene);
                if(pinned())break;
            }
            require(++discarded<=pairs,"excessive migration");
        }
        std::printf("%d,%d,%s,%s,%lld,%lld\n",cpu,i,names[scene],variants[first],ns[0],ns[1]);
    }
    std::fprintf(stderr,"cpu=%d migration_discards=%d\n",cpu,discarded);
    validate();
}
