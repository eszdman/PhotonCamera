#include "MergedDng.hpp"
#include "DngGainMaps.hpp"
#include "encodeRaw.hpp"
#include "halfConvert.h"
#include <tinydng.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <cstdlib>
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
} // namespace
void applyDngColor(const tinydng_raw_info& r, PostPipelineSettings& p) {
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
namespace {
float gain(const tinydng_gainmap& m,uint32_t x,uint32_t y,uint32_t width,uint32_t height) {
    if(x<m.left || x>=m.right || y<m.top || y>=m.bottom || (x-m.left)%m.col_pitch || (y-m.top)%m.row_pitch) return 1;
    double px=std::clamp(((x+.5)/width-m.map_origin_h)/m.map_spacing_h,0.,double(m.map_points_h-1));
    double py=std::clamp(((y+.5)/height-m.map_origin_v)/m.map_spacing_v,0.,double(m.map_points_v-1));
    unsigned x0=px,y0=py,x1=std::min(x0+1,m.map_points_h-1),y1=std::min(y0+1,m.map_points_v-1);
    auto at=[&](unsigned a,unsigned b){return m.pixels[(size_t(b)*m.map_points_h+a)*m.map_planes];};
    return (at(x0,y0)*(1-(px-x0))+at(x1,y0)*(px-x0))*(1-(py-y0))+(at(x0,y1)*(1-(px-x0))+at(x1,y1)*(px-x0))*(py-y0);
}

struct GainAxis {
    unsigned first, second;
    double fraction;
};
GainAxis gainAxis(unsigned coord, unsigned extent, double origin, double spacing, unsigned points) {
    const double p=std::clamp(((coord+.5)/extent-origin)/spacing,0.,double(points-1));
    const unsigned first=p;
    return {first,std::min(first+1,points-1),p-first};
}
struct GainRow {
    const float* first=nullptr;
    const float* second=nullptr;
    double fraction=0;
    float at(const GainAxis& x) const {
        // Same expression and final float rounding as gain(). Do not swap axes.
        return (first[x.first]*(1-x.fraction)+first[x.second]*x.fraction)*(1-fraction)
             + (second[x.first]*(1-x.fraction)+second[x.second]*x.fraction)*fraction;
    }
};
using PhaseMaps = std::array<const tinydng_gainmap*,4>;
bool getPhaseMaps(const tinydng_raw_info& raw, unsigned left, unsigned top, unsigned right, unsigned bottom,
                  PhaseMaps& maps) {
    // Bound the size of the column tables; unusual geometries use the generic loop.
    if(raw.gainmap_count>maps.size() || (raw.gainmap_count && right-left>16384)) return false;
    for(size_t i=0;i<raw.gainmap_count;++i) {
        const auto& m=raw.gainmaps[i];
        const unsigned xParity=(m.left^left)&1, yParity=(m.top^top)&1;
        auto& slot=maps[yParity*2+xParity];
        // The crop has even dimensions. Check both ends of this crop-relative
        // phase so no bounds or pitch tests are needed inside the pixel loop.
        if(slot || m.col_pitch!=2 || m.row_pitch!=2 || m.left>left+xParity || m.top>top+yParity ||
           m.right<=right-2+xParity || m.bottom<=bottom-2+yParity) return false;
        slot=&m;
    }
    return true;
}

// Reverse buildDngGainMaps only for complete, uncropped Camera2 grids. The
// saved NoiseProfile describes unshaded Bayer samples: live post applies only
// chromatic shading before denoise and the common gain during tone mapping.
bool restoreShadingGrid(const PhaseMaps& maps, BayerSettings& bayer, MergedDngProfile* profile) {
    if (!maps[0]) return false;
    const auto w=maps[0]->map_points_h, h=maps[0]->map_points_v;
    if (w>4096 || h>4096 || uint64_t(w)*h>65536) return false;
    for (const auto* m:maps) {
        if (!m || m->map_points_h!=w || m->map_points_v!=h || m->map_origin_h!=0 || m->map_origin_v!=0 ||
            m->map_spacing_h!=1./std::max(w-1,1u) || m->map_spacing_v!=1./std::max(h-1,1u)) return false;
    }
    const auto& phase=dngGainPhase[bayer.cfaPattern];
    std::vector<float> grid(size_t(w)*h*4);
    for (size_t i=0;i<grid.size();++i) {
        float v=maps[phase[i%4]]->pixels[i/4];
        if (v>65504.f || f32ToF16(v)==0) return false;
        grid[i]=v;
    }
    bayer.mapSize={int(w),int(h)};
    bayer.gainMap.resize(grid.size()/2);
    for (size_t i=0;i<grid.size();i+=2)
        bayer.gainMap[i/2]=f32ToF16(grid[i]) | uint32_t(f32ToF16(grid[i+1]))<<16;
    if (profile) profile->gain=std::move(grid);
    return true;
}
} // namespace
DngInput loadDng(const std::string& path,PostPipelineSettings& p,float noiseMultiplier,bool readBurstExposure,MergedDngProfile* profile) {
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
    applyDngColor(colorInfo,p); p.tone.sensorPixels=result.size;
    const auto* exif=tinydng_document_exif(d.doc); unsigned orientation=image->exif.orientation;
    if(!orientation && exif) orientation=exif->orientation;
    const auto& exposure = image->exif.has_iso || !exif ? image->exif : *exif;
    if(exposure.has_iso && exposure.iso > 0 && exposure.iso <= INT32_MAX) result.iso = int(exposure.iso);
    const char* description = image->exif.image_description;
    if (!description && exif) description = exif->image_description;
    if (readBurstExposure && description) {
        const char* layer = std::strstr(description, "layerMpy=");
        if (layer) {
            char* end = nullptr;
            result.layerMultiplier = std::strtof(layer + 9, &end);
            require(end != layer+9 && std::isfinite(result.layerMultiplier) && result.layerMultiplier>0, "Invalid DNG burst exposure");
        }
    }
    require(orientation<=8,"Invalid DNG orientation");
    if (profile) {
        auto& out = profile->color;
        auto copy = [](const auto& src, auto& dst) { std::copy(std::begin(src),std::end(src),std::begin(dst)); };
        copy(colorInfo.color_matrix1, out.color_matrix1); copy(colorInfo.color_matrix2, out.color_matrix2);
        copy(colorInfo.camera_calibration1, out.camera_calibration1); copy(colorInfo.camera_calibration2, out.camera_calibration2);
        copy(colorInfo.forward_matrix1, out.forward_matrix1); copy(colorInfo.forward_matrix2, out.forward_matrix2);
        copy(colorInfo.analog_balance, out.analog_balance); copy(colorInfo.as_shot_neutral, out.as_shot_neutral);
        out.color_matrix_present = colorInfo.color_matrix_present;
        out.camera_calibration_present = colorInfo.camera_calibration_present;
        out.has_analog_balance = colorInfo.has_analog_balance; out.has_as_shot_neutral = colorInfo.has_as_shot_neutral;
        out.calibration_illuminant1 = colorInfo.calibration_illuminant1;
        out.calibration_illuminant2 = colorInfo.calibration_illuminant2;
        profile->orientation = orientation ? orientation : 1;
        if (exif && exif->make) profile->make = exif->make;
        if (exif && exif->model) profile->model = exif->model;
        if (exposure.has_exposure_time && exposure.exposure_time[1] > 0)
            profile->exposure = double(exposure.exposure_time[0]) / exposure.exposure_time[1];
    }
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
    PhaseMaps phaseMaps{};
    const bool phaseOnly=getPhaseMaps(r,left,top,right,bottom,phaseMaps);
    const char* software=image->exif.software;
    if (!software && exif) software=exif->software;
    // ZIP frames can carry different maps, so keep applying those per frame.
    if (!readBurstExposure && phaseOnly && r.gainmap_count==4 && software &&
        std::strncmp(software,"PhotonCamera",12)==0 && left==0 && top==0 &&
        right==image->width && bottom==image->height && restoreShadingGrid(phaseMaps,p.bayer,profile)) {
        phaseMaps.fill(nullptr); // Post now owns the correction; don't apply it twice.
    }
    std::array<std::vector<GainAxis>,4> gainColumns;
    if(phaseOnly) for(unsigned phase=0;phase<phaseMaps.size();++phase) if(const auto* m=phaseMaps[phase]) {
        auto& columns=gainColumns[phase];
        columns.reserve(result.size.x/2);
        for(unsigned x=left+(phase&1);x<right;x+=2)
            columns.push_back(gainAxis(x,image->width,m->map_origin_h,m->map_spacing_h,m->map_points_h));
    }

    result.pixels.resize(size_t(result.size.x)*result.size.y);
    const double white=r.white_level_present ? r.white_level[0] : (1u<<image->bits_per_sample)-1;
    const bool hasDeltaH=!meta.deltaH.empty(), hasDeltaV=!meta.deltaV.empty();
    const unsigned sampleBytes=d.pixels.bits_per_sample/8;
    for(unsigned y=top;y<bottom;++y) {
        const unsigned rowPhase=((y-top)&1)*2;
        GainRow gains[2];
        if(phaseOnly) for(unsigned xParity=0;xParity<2;++xParity) if(const auto* m=phaseMaps[rowPhase+xParity]) {
            const auto axis=gainAxis(y,image->height,m->map_origin_v,m->map_spacing_v,m->map_points_v);
            gains[xParity]={m->pixels+size_t(axis.first)*m->map_points_h,
                            m->pixels+size_t(axis.second)*m->map_points_h,axis.fraction};
        }
        const double* blackRow=meta.black.data()+((y-activeTop)%rows)*cols;
        const double deltaV=hasDeltaV ? meta.deltaV[y-activeTop] : 0.;
        // Without horizontal deltas, each row has at most two distinct levels.
        double rowBlack[2]{}, rowRange[2]{};
        if(!hasDeltaH) for(unsigned col=0;col<cols;++col) {
            rowBlack[col]=blackRow[col];
            if(hasDeltaV) rowBlack[col]+=deltaV;
            rowRange[col]=white-rowBlack[col];
        }
        const auto* src=d.pixels.data+(size_t(y)*image->width+left)*sampleBytes;
        auto* dst=result.pixels.data()+size_t(y-top)*result.size.x;
        for(unsigned x=0;x<unsigned(result.size.x);++x) {
            uint16_t sample;
            if(sampleBytes==1) sample=src[x]; else std::memcpy(&sample,src+2*size_t(x),2);
            if(r.linearization_table_count) { require(sample<r.linearization_table_count,"DNG sample outside linearization table"); sample=r.linearization_table[sample]; }
            const unsigned col=(x+left-activeLeft)&(cols-1);
            double black,range;
            if(hasDeltaH) {
                black=blackRow[col]+meta.deltaH[x+left-activeLeft];
                if(hasDeltaV) black+=deltaV;
                range=white-black;
            } else {
                black=rowBlack[col]; range=rowRange[col];
            }
            require(white>black && std::isfinite(black),"Invalid DNG black/white range");
            float value=std::max(0.,(sample-black)/range);
            if(phaseOnly) {
                const auto& row=gains[x&1];
                if(row.first) value*=row.at(gainColumns[rowPhase+(x&1)][x/2]);
            } else {
                for(size_t i=0;i<r.gainmap_count;++i) value*=gain(r.gainmaps[i],x+left,y,image->width,image->height);
            }
            require(std::isfinite(value),"Nonfinite calibrated DNG sample");
            dst[x]=f32ToF16(std::min(value,65504.f));
        }
    }
    return result;
}

void writeMergedDng(const std::string& path, const DngInput& merged, const PostPipelineSettings& p,
                    MergedDngProfile& profile, double noiseS, double noiseO) {
    const int w=merged.size.x, h=merged.size.y, phase=p.bayer.cfaPattern;
    require(w>0 && h>0 && merged.pixels.size()==uint64_t(w)*h && phase>=0 && phase<4,
            "Invalid merged Bayer plane");
    auto raw=profile.color;
    if (!raw.color_matrix_present) {
        // CRAW stores the effective scene-calibrated raw-camera -> linear sRGB transform.
        // DNG ColorMatrix is the reverse (XYZ -> camera), not the display RGB matrix.
        Matrix sensor{}, display{};
        std::copy(p.tone.sensorToIntermediate.begin(),p.tone.sensorToIntermediate.end(),sensor.begin());
        std::copy(p.tone.intermediateToSRGB.begin(),p.tone.intermediateToSRGB.end(),display.begin());
        const Matrix xyzToSrgb{3.2404542,-1.5371385,-.4985314,-.9692660,1.8760108,.0415560,.0556434,-.2040259,1.0572252};
        auto xyzToCamera=multiply(inverse(multiply(display,sensor)),xyzToSrgb);
        std::copy(xyzToCamera.begin(),xyzToCamera.end(),raw.color_matrix1);
        std::copy(p.linear.whitePoint.begin(),p.linear.whitePoint.end(),raw.as_shot_neutral);
        raw.color_matrix_present=raw.has_as_shot_neutral=1;
        raw.calibration_illuminant1=TINYDNG_LIGHTSOURCE_D65;
    }
    raw.has_dng_version=raw.has_active_area=raw.black_level_present=raw.white_level_present=1;
    raw.dng_version[0]=1; raw.dng_version[1]=3;
    raw.active_area[2]=h; raw.active_area[3]=w; raw.white_level[0]=65535;
    if (noiseS>0 && noiseO>=0 && std::isfinite(noiseS) && std::isfinite(noiseO)) {
        raw.noise_profile_count=6;
        for (int i=0;i<6;i+=2) { raw.noise_profile[i]=noiseS; raw.noise_profile[i+1]=noiseO; }
    }
    tinydng_gainmap maps[4]{}; std::vector<float> planes[4];
    if (!profile.gain.empty()) {
        const auto sz=p.bayer.mapSize;
        require(profile.gain.size()==size_t(sz.x)*sz.y*4,"Invalid merged DNG shading grid");
        buildDngGainMaps(maps,planes,phase,profile.gain.data(),0,0,w,h,sz.x,sz.y);
        raw.gainmaps=maps; raw.gainmap_count=4;
    }
    tinydng_camera_metadata camera{};
    camera.make=profile.make.empty()?nullptr:profile.make.c_str();
    camera.model=profile.model.empty()?nullptr:profile.model.c_str();
    camera.unique_model=camera.model?camera.model:"PhotonCamera burst";
    camera.software="PhotonCamera";
    camera.description=profile.description.empty() ? "PhotonCamera merged burst" : profile.description.c_str();
    camera.orientation=profile.orientation; camera.iso=std::clamp(profile.iso,0,65535);
    camera.exposure_seconds=profile.exposure;
    camera.datetime=profile.datetime.empty()?nullptr:profile.datetime.c_str();
    camera.f_number=profile.aperture; camera.focal_length_mm=profile.focalLength;
    auto present=[](const double (&m)[9]) { return std::any_of(m,m+9,[](double x){return x!=0;}); };
    if (raw.calibration_illuminant2 && present(raw.color_matrix2)) camera.color_matrix2=raw.color_matrix2;
    if (present(raw.forward_matrix1)) camera.forward_matrix1=raw.forward_matrix1;
    if (present(raw.forward_matrix2)) camera.forward_matrix2=raw.forward_matrix2;
    if (present(raw.camera_calibration2)) camera.camera_calibration2=raw.camera_calibration2;
    constexpr uint8_t rggb[]{0,1,1,2}; tinydng_cfa cfa{};
    cfa.present=1; cfa.pattern_dim[0]=cfa.pattern_dim[1]=2; cfa.pattern_size=4;
    for(int i=0;i<4;++i) cfa.pattern[i]=rggb[i^phase];
    std::vector<uint16_t> pixels(merged.pixels.size()); const float black[4]{};
    photon::encodeRawPlane(merged.pixels.data(),pixels.data(),w,h,65535,black);
    tinydng_write_image image{}; image.width=w; image.height=h; image.samples_per_pixel=1;
    image.bits_per_sample=16; image.cfa=&cfa; image.raw=&raw; image.camera=&camera;
    image.xmp_packet=reinterpret_cast<const uint8_t*>(profile.xmp.data());
    image.xmp_size=static_cast<uint32_t>(profile.xmp.size());
    image.data=reinterpret_cast<const uint8_t*>(pixels.data()); image.data_size=pixels.size()*2;
    tinydng_write_options options{}; options.as_dng=1; options.compression=TINYDNG_COMPRESSION_NEW_JPEG;
    Document d; tinydng_error error{}; d.context=tinydng_context_create(nullptr,&error);
    require(d.context,"Cannot allocate merged DNG writer");
    checked(tinydng_write_file(d.context,path.c_str(),&image,&options,&error),error);
}
} // namespace photon::post
