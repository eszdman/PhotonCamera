#include "DngInput.hpp"
#include "halfConvert.h"
#include <tinydng.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <set>
#include <stdexcept>

namespace photon::post {
namespace {
void require(bool ok, const char* message) { if (!ok) throw std::runtime_error(message); }
struct Document {
    tinydng_context* context = nullptr;
    tinydng_document* doc = nullptr;
    tinydng_pixels pixels{};
    ~Document() {
        if (context) {
            tinydng_pixels_free(context, &pixels);
            if (doc) tinydng_document_destroy(context, doc);
            tinydng_context_destroy(context);
        }
    }
};
void checked(tinydng_status status, const tinydng_error& error) {
    if (status != TINYDNG_OK)
        throw std::runtime_error(std::string("TinyDNG: ") + error.message + " (" + tinydng_status_string(status) + ")");
}

// TinyDNG's public black levels are integral and it does not expose DefaultCrop.
// Read only those tags from bounded classic TIFF IFDs, retaining fractional levels.
struct Metadata {
    std::vector<double> black, repeat, deltaH, deltaV, cropOrigin, cropSize;
};
struct TiffMetadata {
    std::ifstream file;
    uint64_t length;
    bool little;
    std::set<uint32_t> visited;
    explicit TiffMetadata(const std::string& path) : file(path, std::ios::binary) {
        require(bool(file), "Cannot open DNG metadata");
        file.seekg(0, std::ios::end); length = uint64_t(file.tellg());
        auto header = bytes(0, 8);
        little = header[0] == 'I' && header[1] == 'I';
        require(little || (header[0] == 'M' && header[1] == 'M'), "Invalid TIFF byte order");
        require(integer(header.data()+2, 2) == 42, "Only classic TIFF DNG is supported");
    }
    std::vector<uint8_t> bytes(uint64_t offset, size_t count) {
        require(offset <= length && count <= length - offset, "DNG metadata is outside the file");
        std::vector<uint8_t> data(count);
        file.seekg(offset); file.read(reinterpret_cast<char*>(data.data()), count);
        require(bool(file), "Cannot read DNG metadata");
        return data;
    }
    uint64_t integer(const uint8_t* p, unsigned n) const {
        uint64_t value = 0;
        for (unsigned i=0; i<n; ++i) value |= uint64_t(p[i]) << (8*(little ? i : n-1-i));
        return value;
    }
    std::vector<double> values(const uint8_t* entry) {
        unsigned type = integer(entry+2,2), count = integer(entry+4,4);
        unsigned unit = type==3 ? 2 : (type==4 || type==9 || type==11) ? 4 : (type==5 || type==10 || type==12) ? 8 : type==1 ? 1 : 0;
        require(unit && count <= 1000000, "Unsupported DNG metadata field");
        auto data = unit*uint64_t(count)>4 ? bytes(integer(entry+8,4), size_t(unit)*count) : std::vector<uint8_t>(entry+8,entry+12);
        std::vector<double> result(count);
        for (unsigned i=0;i<count;++i) {
            const auto* p = data.data()+i*unit;
            if (type==5 || type==10) {
                double a = type==10 ? double(int32_t(integer(p,4))) : double(integer(p,4));
                double b = type==10 ? double(int32_t(integer(p+4,4))) : double(integer(p+4,4));
                require(b!=0, "Invalid DNG rational denominator"); result[i]=a/b;
            } else if (type==11) {
                uint32_t bits=integer(p,4); float f; std::memcpy(&f,&bits,4); result[i]=f;
            } else if(type==12) {
                uint64_t bits=integer(p,8); double d; std::memcpy(&d,&bits,8); result[i]=d;
            } else result[i]=type==9 ? double(int32_t(integer(p,4))) : double(integer(p,unit));
            require(std::isfinite(result[i]), "Nonfinite DNG metadata");
        }
        return result;
    }
    bool scan(uint32_t offset, uint32_t width, uint32_t height, Metadata& out, unsigned depth=0) {
        if (!offset) return false;
        require(depth<16 && visited.size()<256 && visited.insert(offset).second, "Invalid DNG IFD chain");
        auto n=bytes(offset,2); unsigned count=integer(n.data(),2);
        require(count<=4096, "Too many DNG metadata entries");
        auto entries=bytes(uint64_t(offset)+2, size_t(count)*12+4);
        Metadata local; uint32_t w=0,h=0; bool cfa=false; std::vector<uint32_t> children;
        for(unsigned i=0;i<count;++i) {
            auto* e=entries.data()+12*i; unsigned tag=integer(e,2);
            if(tag==256) w=values(e).at(0);
            else if(tag==257) h=values(e).at(0);
            else if(tag==33422) cfa=true;
            else if(tag==330) for(double v:values(e)) children.push_back(uint32_t(v));
            else if(tag==50713) local.repeat=values(e);
            else if(tag==50714) local.black=values(e);
            else if(tag==50715) local.deltaH=values(e);
            else if(tag==50716) local.deltaV=values(e);
            else if(tag==50719) local.cropOrigin=values(e);
            else if(tag==50720) local.cropSize=values(e);
        }
        if(cfa && w==width && h==height) { out=std::move(local); return true; }
        for(auto child:children) if(scan(child,width,height,out,depth+1)) return true;
        return scan(integer(entries.data()+12*count,4),width,height,out,depth+1);
    }
    Metadata get(uint32_t w,uint32_t h) {
        auto offset=bytes(4,4); Metadata result;
        require(scan(integer(offset.data(),4),w,h,result), "Cannot locate DNG RAW metadata");
        return result;
    }
};
using Matrix = std::array<double,9>;
Matrix multiply(const Matrix& a,const Matrix& b) {
    Matrix c{}; for(int y=0;y<3;++y) for(int x=0;x<3;++x) for(int k=0;k<3;++k) c[y*3+x]+=a[y*3+k]*b[k*3+x]; return c;
}
Matrix inverse(const Matrix& a) {
    Matrix b{a[4]*a[8]-a[5]*a[7],a[2]*a[7]-a[1]*a[8],a[1]*a[5]-a[2]*a[4],
             a[5]*a[6]-a[3]*a[8],a[0]*a[8]-a[2]*a[6],a[2]*a[3]-a[0]*a[5],
             a[3]*a[7]-a[4]*a[6],a[1]*a[6]-a[0]*a[7],a[0]*a[4]-a[1]*a[3]};
    double d=a[0]*b[0]+a[1]*b[3]+a[2]*b[6];
    require(std::isfinite(d) && std::abs(d)>1e-12, "Invalid DNG color matrix");
    for(auto& v:b) v/=d;
    return b;
}
void color(const tinydng_raw_info& r, PostPipelineSettings& p) {
    require(r.has_as_shot_neutral && r.color_matrix_present, "DNG is missing white balance or color matrix");
    double maxNeutral=0; for(double n:r.as_shot_neutral) { require(std::isfinite(n)&&n>0,"Invalid DNG white balance"); maxNeutral=std::max(maxNeutral,n); }
    Matrix neutral{}; for(int i=0;i<3;++i) { p.linear.whitePoint[i]=r.as_shot_neutral[i]/maxNeutral; neutral[i*3+i]=p.linear.whitePoint[i]; }
    // Prefer the daylight matrix; adapt the inferred scene white to D65 with Bradford.
    Matrix cm{}; const double* source = r.calibration_illuminant2 ? r.color_matrix2 : r.color_matrix1;
    std::copy(source,source+9,cm.begin());
    for(double v:cm) require(std::isfinite(v),"Nonfinite DNG color matrix");
    Matrix calibration{1,0,0,0,1,0,0,0,1};
    if(r.camera_calibration_present) {
        source=r.calibration_illuminant2 ? r.camera_calibration2 : r.camera_calibration1;
        std::copy(source,source+9,calibration.begin());
    }
    if(r.has_analog_balance) for(int y=0;y<3;++y) for(int x=0;x<3;++x) calibration[y*3+x]*=r.analog_balance[y];
    Matrix cameraToXyz=inverse(multiply(calibration,cm));
    // Tone shaders undo the demosaicer white balance before applying this matrix.
    // Use the neutral to infer the illuminant, not as an extra matrix column gain.
    auto balanced=multiply(cameraToXyz,neutral);
    std::array<double,3> white{}; for(int y=0;y<3;++y) for(int x=0;x<3;++x) white[y]+=balanced[y*3+x];
    require(white[1]>0 && std::isfinite(white[1]),"Invalid DNG scene white");
    for(auto& v:cameraToXyz) v/=white[1];
    for(int i=0;i<3;++i) if(i!=1) white[i]/=white[1];
    white[1]=1;
    const Matrix bradford{.8951,.2664,-.1614,-.7502,1.7135,.0367,.0389,-.0685,1.0296};
    const double d65[]{.95047,1,1.08883}; Matrix scale{};
    for(int y=0;y<3;++y) {
        double from=0,to=0; for(int x=0;x<3;++x) { from+=bradford[3*y+x]*white[x]; to+=bradford[3*y+x]*d65[x]; }
        require(std::isfinite(from)&&from>0,"Invalid DNG chromatic adaptation"); scale[y*3+y]=to/from;
    }
    auto transform=multiply(multiply(multiply(inverse(bradford),scale),bradford),cameraToXyz);
    for(int i=0;i<9;++i) p.tone.sensorToIntermediate[i]=transform[i];
    p.tone.intermediateToSRGB={3.2404542f,-1.5371385f,-.4985314f,-.9692660f,1.8760108f,.0415560f,.0556434f,-.2040259f,1.0572252f};
}
float gain(const tinydng_gainmap& m,uint32_t x,uint32_t y,uint32_t width,uint32_t height) {
    if(x<m.left || x>=m.right || y<m.top || y>=m.bottom || (x-m.left)%m.col_pitch || (y-m.top)%m.row_pitch) return 1;
    double px=std::clamp(((x+.5)/width-m.map_origin_h)/m.map_spacing_h,0.,double(m.map_points_h-1));
    double py=std::clamp(((y+.5)/height-m.map_origin_v)/m.map_spacing_v,0.,double(m.map_points_v-1));
    unsigned x0=px,y0=py,x1=std::min(x0+1,m.map_points_h-1),y1=std::min(y0+1,m.map_points_v-1);
    auto at=[&](unsigned a,unsigned b){return m.pixels[(size_t(b)*m.map_points_h+a)*m.map_planes];};
    return (at(x0,y0)*(1-(px-x0))+at(x1,y0)*(px-x0))*(1-(py-y0))+(at(x0,y1)*(1-(px-x0))+at(x1,y1)*(px-x0))*(py-y0);
}
} // namespace
DngInput loadDng(const std::string& path,PostPipelineSettings& p,float noiseMultiplier) {
    Document d; tinydng_error error{}; tinydng_config config{};
    config.max_image_pixels=100000000; config.max_images=128;
    d.context=tinydng_context_create(&config,&error); require(d.context,"Cannot allocate TinyDNG context");
    tinydng_open_options open{}; open.flags=TINYDNG_OPEN_PARSE_SUBIFDS|TINYDNG_OPEN_METADATA_ONLY;
    checked(tinydng_open_file(d.context,path.c_str(),&open,&d.doc,&error),error);
    size_t selected=0; const tinydng_image_info* image=nullptr;
    for(size_t i=0;i<tinydng_image_count(d.doc);++i) {
        auto* candidate=tinydng_image_get(d.doc,i);
        if(candidate->cfa.present && (!image || uint64_t(candidate->width)*candidate->height>uint64_t(image->width)*image->height)) { image=candidate; selected=i; }
    }
    require(image,"No Bayer RAW image found in DNG (linear RGB DNG is unsupported)");
    const auto& r=image->raw; const auto& c=image->cfa;
    require(image->samples_per_pixel==1 && image->sample_format==TINYDNG_SAMPLEFORMAT_UINT && image->bits_per_sample<=16,"Only unsigned Bayer DNG up to 16 bits is supported");
    require(c.pattern_dim[0]==2 && c.pattern_dim[1]==2 && c.pattern_size==4 && c.layout<=1,"Unsupported DNG CFA layout");
    int pattern=-1; constexpr int expected[]{0,1,1,2};
    for(int phase=0;phase<4;++phase) {
        bool match=true; for(int j=0;j<4;++j) { unsigned v=c.pattern[j]; if(c.plane_color_count) { require(v<c.plane_color_count,"Invalid CFA plane"); v=c.plane_color[v]; } match &= v==unsigned(expected[j^phase]); }
        if(match) pattern=phase;
    }
    require(pattern>=0,"DNG CFA is not RGB Bayer");
    Metadata meta=TiffMetadata(path).get(image->width,image->height);
    unsigned left=0,top=0,right=image->width,bottom=image->height;
    if(r.has_active_area) { top=r.active_area[0]; left=r.active_area[1]; bottom=r.active_area[2]; right=r.active_area[3]; }
    require(left<right && top<bottom && right<=image->width && bottom<=image->height,"Invalid DNG active area");
    unsigned activeLeft=left,activeTop=top,activeW=right-left,activeH=bottom-top;
    if(!meta.cropOrigin.empty() || !meta.cropSize.empty()) {
        require(meta.cropOrigin.size()==2 && meta.cropSize.size()==2,"Incomplete DNG default crop");
        for(double v:meta.cropOrigin) require(v>=0 && v==std::floor(v),"Fractional DNG crop is unsupported");
        for(double v:meta.cropSize) require(v>0 && v==std::floor(v),"Invalid DNG crop size");
        require(meta.cropOrigin[0]+meta.cropSize[0]<=activeW && meta.cropOrigin[1]+meta.cropSize[1]<=activeH,"DNG crop outside active area");
        left+=unsigned(meta.cropOrigin[0]); top+=unsigned(meta.cropOrigin[1]); right=left+unsigned(meta.cropSize[0]); bottom=top+unsigned(meta.cropSize[1]);
    }
    DngInput result; result.size={int(right-left),int(bottom-top)};
    require(result.size.x>=16 && result.size.y>=16 && result.size.x%2==0 && result.size.y%2==0,"DNG crop must have even Bayer dimensions of at least 16 pixels");
    p.sensorMode=0; p.bayer.cfaPattern=pattern ^ int(left&1) ^ int((top&1)*2);
    // DNG color/profile tags are commonly stored in IFD0, while the CFA raster
    // and sensor levels live in a SubIFD (for example Google's Pixel DNGs).
    auto colorInfo = r;
    const auto* primary = tinydng_image_get(d.doc, 0);
    if (primary && primary != image) {
        const auto& base = primary->raw;
        if (!colorInfo.color_matrix_present && base.color_matrix_present) {
            std::copy(base.color_matrix1, base.color_matrix1+9, colorInfo.color_matrix1);
            std::copy(base.color_matrix2, base.color_matrix2+9, colorInfo.color_matrix2);
            colorInfo.color_matrix_present = base.color_matrix_present;
            colorInfo.calibration_illuminant1 = base.calibration_illuminant1;
            colorInfo.calibration_illuminant2 = base.calibration_illuminant2;
        }
        if (!colorInfo.camera_calibration_present && base.camera_calibration_present) {
            std::copy(base.camera_calibration1, base.camera_calibration1+9, colorInfo.camera_calibration1);
            std::copy(base.camera_calibration2, base.camera_calibration2+9, colorInfo.camera_calibration2);
            colorInfo.camera_calibration_present = base.camera_calibration_present;
        }
        if (!colorInfo.has_as_shot_neutral && base.has_as_shot_neutral) {
            std::copy(base.as_shot_neutral, base.as_shot_neutral+3, colorInfo.as_shot_neutral);
            colorInfo.has_as_shot_neutral = 1;
        }
        if (!colorInfo.has_analog_balance && base.has_analog_balance) {
            std::copy(base.analog_balance, base.analog_balance+3, colorInfo.analog_balance);
            colorInfo.has_analog_balance = 1;
        }
    }
    color(colorInfo,p); p.tone.sensorPixels=result.size;
    const auto* exif=tinydng_document_exif(d.doc); unsigned orientation=image->exif.orientation;
    if(!orientation && exif) orientation=exif->orientation;
    require(orientation<=8,"Invalid DNG orientation");
    // Display mirror flips the source Y axis, not the destination X axis.
    constexpr int rotations[]{0,0,180,180,0,90,90,270,270};
    p.display.rotationDegrees=rotations[orientation];
    p.display.mirror=orientation==2 || orientation==4 || orientation==5 || orientation==7;
    p.linear.noiseS=0; p.linear.noiseO=0;
    if(r.noise_profile_count) {
        require(r.noise_profile_count%2==0,"Invalid DNG noise profile");
        for(unsigned i=0;i<r.noise_profile_count;i+=2) {
            require(std::isfinite(r.noise_profile[i])&&std::isfinite(r.noise_profile[i+1]),"Invalid DNG noise profile");
            p.linear.noiseS+=std::max(0.,r.noise_profile[i]); p.linear.noiseO+=std::max(0.,r.noise_profile[i+1]);
        }
        p.linear.noiseS*=noiseMultiplier/(r.noise_profile_count/2); p.linear.noiseO*=noiseMultiplier/(r.noise_profile_count/2);
    }
    for(size_t i=0;i<r.opcode_count;++i) require((r.opcodes[i].id==9 && r.opcodes[i].list==2) || (r.opcodes[i].flags&1),"DNG contains an unsupported mandatory opcode");
    for(size_t i=0;i<r.gainmap_count;++i) {
        const auto& m=r.gainmaps[i];
        require(m.opcode_list==2 && m.map_planes==1 && m.plane==0 && m.planes==1 && m.row_pitch && m.col_pitch && m.map_points_h && m.map_points_v && m.map_spacing_h>0 && m.map_spacing_v>0 && std::isfinite(m.map_spacing_h)&&std::isfinite(m.map_spacing_v)&&std::isfinite(m.map_origin_h)&&std::isfinite(m.map_origin_v)&&m.pixel_count==uint64_t(m.map_points_h)*m.map_points_v,"Unsupported DNG gain map");
        for(size_t j=0;j<m.pixel_count;++j) require(std::isfinite(m.pixels[j])&&m.pixels[j]>0,"Invalid DNG gain value");
    }
    if(meta.black.empty()) for(auto v:r.black_level) meta.black.push_back(v);
    unsigned rows=1,cols=1;
    if(!meta.repeat.empty()) { require(meta.repeat.size()==2 && meta.repeat[0]>=1 && meta.repeat[0]<=2 && meta.repeat[1]>=1 && meta.repeat[1]<=2,"Unsupported DNG black repeat"); rows=meta.repeat[0]; cols=meta.repeat[1]; }
    else if(meta.black.size()==4) rows=cols=2;
    require(meta.black.size()>=rows*cols,"Incomplete DNG black levels");
    require(meta.deltaH.empty()||meta.deltaH.size()==activeW,"Invalid DNG horizontal black delta");
    require(meta.deltaV.empty()||meta.deltaV.size()==activeH,"Invalid DNG vertical black delta");
    tinydng_decode_options decode{}; decode.num_threads=4;
    checked(tinydng_decode_image(d.context,d.doc,selected,&decode,&d.pixels,&error),error);
    require(d.pixels.data && (d.pixels.bits_per_sample==8 || d.pixels.bits_per_sample==16) && d.pixels.width==image->width && d.pixels.height==image->height && d.pixels.size>=uint64_t(image->width)*image->height*(d.pixels.bits_per_sample/8),"Invalid decoded DNG raster");
    result.pixels.resize(size_t(result.size.x)*result.size.y);
    for(unsigned y=top;y<bottom;++y) for(unsigned x=left;x<right;++x) {
        size_t index=size_t(y)*image->width+x; uint16_t sample;
        if(d.pixels.bits_per_sample==8) sample=d.pixels.data[index]; else std::memcpy(&sample,d.pixels.data+2*index,2);
        if(r.linearization_table_count) { require(sample<r.linearization_table_count,"DNG sample outside linearization table"); sample=r.linearization_table[sample]; }
        double black=meta.black[((y-activeTop)%rows)*cols+(x-activeLeft)%cols];
        if(!meta.deltaH.empty()) black+=meta.deltaH[x-activeLeft];
        if(!meta.deltaV.empty()) black+=meta.deltaV[y-activeTop];
        double white=r.white_level_present ? r.white_level[0] : (1u<<image->bits_per_sample)-1;
        require(white>black && std::isfinite(black),"Invalid DNG black/white range");
        float value=std::max(0.,(sample-black)/(white-black));
        for(size_t i=0;i<r.gainmap_count;++i) value*=gain(r.gainmaps[i],x,y,image->width,image->height);
        require(std::isfinite(value),"Nonfinite calibrated DNG sample");
        result.pixels[size_t(y-top)*result.size.x+x-left]=f32ToF16(std::min(value,65504.f));
    }
    return result;
}
} // namespace photon::post
