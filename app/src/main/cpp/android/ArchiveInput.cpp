#include "ArchiveInput.hpp"
#include "MergedDng.hpp"
#include "StillReader.hpp"
#include "esd4d/Alignment.hpp"
#include "esd4d/Tunables.hpp"
#include "framework/CaptureTimings.hpp"
#include "noise/NoiseNetwork.hpp"
#include "halfConvert.h"
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
#include "halide/refineNet/refine_net.h"
#endif
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace {
using namespace photon::post;
using namespace photon::esd4d;
struct Collector {
    PostPipelineSettings& post;
    std::string outputPath;
    MergedDngProfile profile{};
    BurstOptions options{};
    std::vector<BurstFrame> frames;
    photon::crawstill::VideoInput video;
    std::vector<int> takeDefects, frameDefects;
    photon::CaptureTimings crawInput;
    uint64_t crawDecodeTotalNs = 0, crawDecodeMaxNs = 0;
    size_t crawFrames = 0;

    void recordCrawTiming(const photon::crawstill::FrameTiming& t) {
        using Ns = photon::CaptureTimings::Duration;
        crawInput.add("readFrameBytes", Ns(t.readNs));
        crawInput.add("verifyFrameChunks", Ns(t.checksumNs));
        crawInput.add("decodeFrames", Ns(t.decodeNs));
        crawDecodeTotalNs += t.decodeNs;
        crawDecodeMaxNs = std::max(crawDecodeMaxNs, t.decodeNs);
        ++crawFrames;
    }

    std::string crawStages() const {
        if (crawFrames == 0) return {};
        using Ns = photon::CaptureTimings::Duration;
        photon::CaptureTimings frames;
        frames.add("average", Ns(crawDecodeTotalNs / crawFrames));
        frames.add("max", Ns(crawDecodeMaxNs));
        return "\n CrawInputWallMs=" + crawInput.summary() + "\n CrawDecodeFrameMs=" + frames.summary();
    }

    void append(std::vector<uint16_t> pixels, SampleFormat format, int iso, float layer) {
        if(iso<=0 || !(layer>0) || !std::isfinite(layer)) throw std::runtime_error("Invalid burst exposure");
        BurstFrame f; f.pixels=std::move(pixels); f.format=format; f.iso=iso; f.layerMultiplier=layer;
        frames.push_back(std::move(f));
    }
};
Collector& collector(jlong h) { if(!h) throw std::runtime_error("Missing burst collector"); return *reinterpret_cast<Collector*>(h); }
void check(JNIEnv* env) { if(env->ExceptionCheck()) throw std::runtime_error("Burst callback failed"); }
void report(JNIEnv* env,const std::exception& e) { if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),e.what()); }
std::string path(JNIEnv* env,jbyteArray a) {
    std::string value(env->GetArrayLength(a),'\0'); env->GetByteArrayRegion(a,0,value.size(),reinterpret_cast<jbyte*>(value.data())); check(env);
    if(value.empty() || value.find('\0')!=std::string::npos) throw std::runtime_error("Invalid archive path");
    return value;
}
jbyteArray utf8(JNIEnv* env,const std::string& value) {
    auto a=env->NewByteArray(value.size()); check(env);
    env->SetByteArrayRegion(a,0,value.size(),reinterpret_cast<const jbyte*>(value.data())); check(env); return a;
}
template <size_t N> void unpack(JNIEnv* env,jfloatArray source,std::array<float,N>& dest) {
    if(!source || env->GetArrayLength(source)!=N) throw std::runtime_error("Invalid CRAW calibration length");
    env->GetFloatArrayRegion(source,0,N,dest.data()); check(env);
}
}

extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_postpipeline_CrawHotPixels_setMap(
        JNIEnv* env, jclass, jlong h, jintArray xy, jboolean shared) {
    try {
        auto& c = collector(h);
        if (!c.options.tunables.enableHotPixelCorrection) return;
        auto& sites = shared ? c.takeDefects : c.frameDefects;
        sites.resize(env->GetArrayLength(xy));
        env->GetIntArrayRegion(xy, 0, sites.size(), sites.data()); check(env);
    } catch (const std::exception& e) { report(env, e); }
}

extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_postpipeline_BurstReprocessor_addDng(
        JNIEnv* env,jclass,jlong h,jbyteArray filename) {
    try {
        auto& c=collector(h); auto& sensor=c.options.sensor;
        if(!c.frames.empty() && uint64_t(sensor.width)*sensor.height*(c.frames.size()+1)>384000000)
            throw std::runtime_error("Burst exceeds decoded pixel budget");
        auto post=c.post;
        auto d=loadDng(path(env,filename),post,1,true,
                c.frames.empty() && !c.outputPath.empty() ? &c.profile : nullptr);
        if(c.frames.empty()) {
            sensor={d.size.x,d.size.y,post.bayer.cfaPattern,{},1}; // already normalized and shading corrected
            c.post=std::move(post);
        } else if(d.size.x!=sensor.width || d.size.y!=sensor.height || post.bayer.cfaPattern!=sensor.cfa) {
            throw std::runtime_error("Inconsistent burst DNG dimensions or Bayer layout");
        }
        c.append(std::move(d.pixels),SampleFormat::NormalizedF16,d.iso,d.layerMultiplier);
    } catch(const std::exception& e) { report(env,e); }
}

// Capture identity/lens metadata only; do not infer missing values from the replay device.
extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_postpipeline_BurstReprocessor_captureMetadata(
        JNIEnv* env,jclass,jlong h,jstring make,jstring model,jstring datetime,jdouble aperture,jdouble focalLength) {
    try {
        auto& p=collector(h).profile;
        auto copy=[&](jstring source,std::string& dest) {
            if (!source) return;
            const char* text=env->GetStringUTFChars(source,nullptr); check(env);
            if (text) {
                try { dest=text; } catch (...) { env->ReleaseStringUTFChars(source,text); throw; }
                env->ReleaseStringUTFChars(source,text);
            }
        };
        copy(make,p.make); copy(model,p.model); copy(datetime,p.datetime);
        if (std::isfinite(aperture) && aperture>0) p.aperture=aperture;
        if (std::isfinite(focalLength) && focalLength>0) p.focalLength=focalLength;
    } catch(const std::exception& e) { report(env,e); }
}

extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_postpipeline_BurstReprocessor_calibrate(
        JNIEnv* env,jclass,jlong h,jint w,jint height,jint cfa,jint white,jfloatArray black,jint rotation,
        jfloatArray neutral,jfloatArray camera,jfloatArray display,jfloatArray noise,jint mw,jint mh,jfloatArray gains,jint shadingId) {
    try {
        auto& c=collector(h); auto& p=c.post;
        if(w<16 || height<16 || cfa<0 || cfa>3 || white<=0 || white>65535 || rotation<0 || rotation>270 || rotation%90)
            throw std::runtime_error("Invalid CRAW sensor or orientation");
        auto& sensor=c.options.sensor; sensor={w,height,cfa,{},float(white)}; unpack(env,black,sensor.black);
        unpack(env,neutral,p.linear.whitePoint); unpack(env,camera,p.tone.sensorToIntermediate);
        if (display) {
            unpack(env,display,p.tone.intermediateToSRGB);
        } else {
            // No usable Camera2 CCM: interpret the recorded sensor matrix like DNG.
            tinydng_raw_info raw{};
            raw.color_matrix_present=raw.has_as_shot_neutral=1;
            std::copy_n(p.linear.whitePoint.begin(),3,raw.as_shot_neutral);
            std::copy_n(p.tone.sensorToIntermediate.begin(),9,raw.color_matrix1);
            applyDngColor(raw,p);
        }
        p.display.rotationDegrees=rotation; p.tone.sensorPixels={w,height}; p.bayer.cfaPattern=cfa;
        std::array<float,6> model; unpack(env,noise,model);
        p.linear.noiseS=(model[0]+model[2]+model[4])/3; p.linear.noiseO=(model[1]+model[3]+model[5])/3;
        std::vector<float> map;
        if (shadingId) {
            if (!c.video.bitDepth || uint32_t(shadingId)!=c.video.shadingId || c.video.gains.empty())
                throw std::runtime_error("Missing CRAW video shading map");
            mw=c.video.columns; mh=c.video.rows; map=c.video.gains;
        } else {
            size_t count=size_t(mw)*mh*4;
            if(!count || count>262144 || count!=size_t(env->GetArrayLength(gains))) throw std::runtime_error("Invalid CRAW gain map");
            map.resize(count); env->GetFloatArrayRegion(gains,0,count,map.data()); check(env);
        }
        const auto count=map.size();
        p.bayer.mapSize={mw,mh}; p.bayer.gainMap.resize(count/2);
        for(size_t i=0;i<count;i+=2) {
            if(!(map[i]>0 && map[i]<=65504 && map[i+1]>0 && map[i+1]<=65504)) throw std::runtime_error("Invalid CRAW gain");
            p.bayer.gainMap[i/2]=f32ToF16(map[i]) | uint32_t(f32ToF16(map[i+1]))<<16;
        }
        if (!c.outputPath.empty()) {
            constexpr unsigned orientation[]{1,6,3,8};
            c.profile.orientation=orientation[rotation/90];
            c.profile.gain.clear();
            if (std::any_of(map.begin(),map.end(),[](float v){return v!=1;})) c.profile.gain=std::move(map);
        }
    } catch(const std::exception& e) { report(env,e); }
}
extern "C" JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_postpipeline_BurstReprocessor_readCraw(
        JNIEnv* env,jobject self,jlong h,jbyteArray filename,jlong availableBytes) {
    try {
        auto& c=collector(h); auto cls=env->GetObjectClass(self);
        auto meta=env->GetMethodID(cls,"readMeta","(J[B)I"); check(env);
        auto frameInfo=env->GetMethodID(cls,"readFrameMeta","(J[B)[D"); check(env);
        std::vector<size_t> mergeOrder;
        bool selectByExposure=false;
        size_t anchor=0;
        double defaultAperture=0, defaultFocalLength=0;
        photon::crawstill::read(path(env,filename),[&](const std::string& json){
            auto a=utf8(env,json); const auto mode=env->CallIntMethod(self,meta,h,a); env->DeleteLocalRef(a); check(env);
            // RawLens stills (-1) need the video exposure selection but not video chunks.
            selectByExposure=mode!=0;
            if (mode>0) c.video.bitDepth=mode;
            defaultAperture=c.profile.aperture;
            defaultFocalLength=c.profile.focalLength;
        },[&](const std::string& json,photon::crawstill::Frame&& f){
            auto a=utf8(env,json); auto info=static_cast<jdoubleArray>(env->CallObjectMethod(self,frameInfo,h,a)); check(env); env->DeleteLocalRef(a);
            if (selectByExposure && !info) return; // no matching Camera2 result
            auto& s=c.options.sensor;
            if(f.width!=s.width || f.height!=s.height || f.cfa!=s.cfa) throw std::runtime_error("CRAW geometry does not match calibration");
            double v[6]; env->GetDoubleArrayRegion(info,0,6,v); check(env); env->DeleteLocalRef(info);
            // Legacy archives already store frames in merge order.
            const size_t target = v[5] == -1 ? c.frames.size() : size_t(int(v[5]));
            if (!selectByExposure) mergeOrder.push_back(target);
            else if (target==0) anchor=c.frames.size();
            if (target == 0) {
                c.profile.exposure=v[2];
                // A later video anchor must not inherit lens settings from the previous one.
                c.profile.aperture=std::isfinite(v[3]) && v[3]>0 ? v[3] : defaultAperture;
                c.profile.focalLength=std::isfinite(v[4]) && v[4]>0 ? v[4] : defaultFocalLength;
            }
            photon::crawstill::repairHotPixels(f, c.takeDefects, c.frameDefects);
            c.frameDefects.clear();
            c.append(std::move(f.pixels),SampleFormat::SensorU16,int(v[0]),float(v[1]));
            // Match shutter times for temporal voting, but never train the local sensor from an archive.
            const double exposureNs = v[2] * 1e9;
            if (exposureNs > 0 && exposureNs < double(INT64_MAX)) c.frames.back().exposureNs = std::llround(exposureNs);
        },[&](const photon::crawstill::FrameTiming& timing){
            c.recordCrawTiming(timing);
        }, availableBytes, &c.video);
        if (selectByExposure) {
            if (c.frames.empty()) throw std::runtime_error("CRAW has no matched capture metadata");
            // Anchor on the lowest ISO × shutter product, preserving the relative order
            // of the other frames. Convert absolute exposures to relative layers.
            std::rotate(c.frames.begin(),c.frames.begin()+anchor,c.frames.begin()+anchor+1);
            const float base=c.frames.front().layerMultiplier;
            for (auto& frame:c.frames) frame.layerMultiplier/=base;
            return;
        }
        // Swap frame owners, never copy decoded pixels. Each cycle must terminate
        // at a distinct index; duplicates and out-of-range targets are invalid.
        for (size_t i=0; i<mergeOrder.size(); ++i) {
            while (mergeOrder[i] != i) {
                const size_t j=mergeOrder[i];
                if (j>=mergeOrder.size() || mergeOrder[j]==j)
                    throw std::runtime_error("Invalid CRAW merge order");
                std::swap(c.frames[i], c.frames[j]);
                std::swap(mergeOrder[i], mergeOrder[j]);
            }
        }
    } catch(const std::exception& e) { report(env,e); }
}

namespace photon::post {
DngInput mergeArchive(JNIEnv* env,jobject archive,jobject assets,const std::string& cache,PostPipelineSettings& p,float noiseMultiplier) {
    using Clock = photon::CaptureTimings::Clock;
    const auto archiveStart = Clock::now();
    Collector c{p}; auto& opt=c.options;
    auto cls=env->GetObjectClass(archive);
    auto field=env->GetFieldID(cls,"mergedPath","[B"); check(env);
    auto output=static_cast<jbyteArray>(env->GetObjectField(archive,field)); check(env);
    if (output) c.outputPath=path(env,output);
    // Decode needs the same hot-pixel switch as the merge pipeline.
    auto tuning=env->GetFieldID(cls,"tuning","[D"); check(env);
    auto arr=static_cast<jdoubleArray>(env->GetObjectField(archive,tuning));
    std::array<double,Esd4dSchema::packedSize> values;
    if(!arr || env->GetArrayLength(arr)!=values.size()) throw std::runtime_error("Invalid merge settings");
    env->GetDoubleArrayRegion(arr,0,values.size(),values.data()); check(env); tuning::inject(opt.tunables,values);
    auto method=env->GetMethodID(cls,"collect","(J)V"); check(env);
    env->CallVoidMethod(archive,method,reinterpret_cast<jlong>(&c)); check(env);
    if(c.frames.empty()) throw std::runtime_error("Empty burst archive");
    // Live capture already has the input frames when it starts the merge.
    // Keep archive I/O and frame decompression outside that same boundary.
    const auto mergeStart = Clock::now();
    const auto archiveNs = std::chrono::duration_cast<std::chrono::nanoseconds>(mergeStart - archiveStart).count();
    photon::CaptureTimings wall, gpu, alignment;
    opt.timings = &wall;
    opt.mergeGpuTimings = &gpu;
    opt.alignmentWorkerTimings = &alignment;
    opt.sensorNoise={p.linear.noiseS,p.linear.noiseO};
    opt.pipelineCacheDirectory=cache;
    auto strength=env->GetFieldID(cls,"strength","F"); check(env); opt.mergeStrength=env->GetFloatField(archive,strength);
    // Still archives do not carry gyro homographies; estimate alignment from the images.
    opt.tunables.gyroOnly=false; opt.tunables.gyroPrealignment=false;
    auto manager=AAssetManager_fromJava(env,assets);
#if ESD4D_FLOWNET
    if(opt.tunables.alignerSelect==AlignerSelect::flownet) opt.motion=makeFlowNetMotion(opt.sensor,manager);
#endif
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if(opt.tunables.refineNet && usesHalideAlignment(opt,c.frames.size()) && !refine_net_load(manager))
        throw std::runtime_error("Cannot load refineNet model for burst replay");
#endif
    if(opt.tunables.enableAdaptiveNoise) noise::networkConfig(manager);
    DngInput out; out.size={opt.sensor.width,opt.sensor.height};
    const auto frameCount=c.frames.size();
    c.profile.iso=c.frames.front().iso;
    // Replay has no device calibration or commit callback. Only the take's own
    // normalized table can supply a prior, evaluated at the final anchor ISO.
    if (c.crawFrames && opt.tunables.enableAdaptiveNoise) {
        opt.calibration.allowLowCoverage = true;
        auto lookup = env->GetMethodID(cls, "archivedNoise", "(I)[F"); check(env);
        auto pair = static_cast<jfloatArray>(env->CallObjectMethod(archive, lookup, jint(c.profile.iso))); check(env);
        if (pair) {
            std::array<float, 2> model;
            unpack(env, pair, model);
            env->DeleteLocalRef(pair);
            opt.calibration.prior = NoiseModel{model[0], model[1]};
        }
    }
    wall.mark("prepareMerge");
    auto result=processBurst(opt,std::move(c.frames));
    if (c.crawFrames) {
        const char* source = opt.calibration.prior ? "iso_table" : result.measuredNoise ? "guide" :
                opt.sensorNoise.s > 0 ? "profile" : opt.tunables.enableAdaptiveNoise ? "dark_default" : "none";
        __android_log_print(ANDROID_LOG_DEBUG, "CrawReplay",
                "ISO=%d adaptive=%d source=%s guideConfidence=%.3f S=%g O=%g frames=%zu",
                int(c.profile.iso), int(opt.tunables.enableAdaptiveNoise), source, result.noiseConfidence,
                result.appliedNoise.s, result.appliedNoise.o, frameCount);
    }
    out.pixels=std::move(result.normalizedBayer);
    p.takeKernelMap(result);
    wall.mark("finishMerge");
    const auto mergeNs = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - mergeStart).count();
    auto metadataMethod = env->GetMethodID(cls, "mergedMetadata",
            "(IJJDLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)[[B"); check(env);
    auto wallText = env->NewStringUTF(wall.summary().c_str()); check(env);
    auto gpuText = env->NewStringUTF(gpu.summary().c_str()); check(env);
    auto alignmentText = env->NewStringUTF(alignment.summary().c_str()); check(env);
    auto crawInputText = env->NewStringUTF(c.crawStages().c_str()); check(env);
    auto meta = static_cast<jobjectArray>(env->CallObjectMethod(archive, metadataMethod,
            jint(frameCount), jlong(mergeNs), jlong(archiveNs), jdouble(c.profile.focalLength),
            wallText, gpuText, alignmentText, crawInputText)); check(env);
    if (!c.outputPath.empty()) {
        auto readBytes = [&](int index) {
            auto array = static_cast<jbyteArray>(env->GetObjectArrayElement(meta, index)); check(env);
            std::string bytes(env->GetArrayLength(array), '\0'); check(env);
            env->GetByteArrayRegion(array, 0, bytes.size(), reinterpret_cast<jbyte*>(bytes.data())); check(env);
            env->DeleteLocalRef(array);
            return bytes;
        };
        c.profile.description = readBytes(0);
        c.profile.xmp = readBytes(1);
        writeMergedDng(c.outputPath,out,p,c.profile,result.appliedNoise.s/frameCount,
                       result.appliedNoise.o/frameCount);
    }
    // Match NoiseModeler.computeStackingNoiseModel: post sees the variance of the merged image.
    p.linear.noiseS=result.appliedNoise.s*noiseMultiplier/frameCount;
    p.linear.noiseO=result.appliedNoise.o*noiseMultiplier/frameCount;
    return out;
}
}
