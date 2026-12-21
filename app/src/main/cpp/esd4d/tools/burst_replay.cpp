//
// Created by eszdman on 19.11.2026.
//

#include "Burst.hpp"
#include "packedRaw.hpp"
#include "Tunables.hpp"
#include "shaders/PreparePipelines.hpp"
#ifdef ESD4D_HAS_FLOWNET
#include "Alignment.hpp"
#endif
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <stdexcept>

// Plain text manifest + raw binary planes; independent of camera SDKs.
int main(int argc, char** argv) try {
    if (argc == 3 && std::string(argv[1]) == "--prepare-pipelines") {
        auto count = photon::preparePipelines(argv[2]);
        std::cout << "Prepared " << count << " pipelines\n";
        return 0;
    }
    if (argc < 3) {
        std::cerr << "Usage: esd4d_burst manifest.txt merged.f16 [--tunables file] [--fixed-noise] [--timings] [--merge-strength stops] [--pipeline-cache dir] [--hot-pixel-dir dir] [--exposure-ns ns]\n"
                     "       esd4d_burst --prepare-pipelines dir\n";
        return 2;
    }
    std::ifstream manifest(argv[1]);
    photon::esd4d::BurstOptions options{};
    auto& s = options.sensor;
    std::string motion, flowParams, flowWeights;
    auto directory = std::filesystem::path(argv[1]).parent_path();
    if (!(manifest >> s.width >> s.height >> s.cfa >> s.white >> s.black[0] >> s.black[1] >> s.black[2] >>
          s.black[3] >> options.sensorNoise.s >> options.sensorNoise.o >> motion))
        throw std::runtime_error("Invalid burst manifest header");
    photon::esd4d::geometryFor(s);
    using photon::esd4d::AlignerSelect;
    if (motion == "0" || motion == "off")
        options.tunables.alignerSelect = AlignerSelect::off;
    else if (motion == "1" || motion == "halide" || motion == "pyramid")
        options.tunables.alignerSelect = AlignerSelect::halide;
    else if (motion == "refineNet" || motion == "lk")
        options.tunables.refineNet = true;
#if ESD4D_FLOWNET
    else if (motion == "flownet") {
        options.tunables.alignerSelect = AlignerSelect::flownet;
        if (!(manifest >> std::quoted(flowParams) >> std::quoted(flowWeights)))
            throw std::runtime_error("FlowNet needs parameter and weight file paths");
    }
#endif
    else
        throw std::runtime_error("Unknown or unavailable matcher: " + motion);
    photon::CaptureTimings wall, gpu, worker;
    bool fixedNoise = false;
    std::int64_t exposureNs = 0;
    photon::esd4d::HotPixelStats hotPixels;
    for (int i = 3; i < argc; ++i) {
        std::string flag = argv[i];
        if (flag == "--fixed-noise") fixedNoise = true;
        else if (flag == "--timings") {
            options.timings = &wall;
            options.mergeGpuTimings = &gpu;
            options.alignmentWorkerTimings = &worker;
        } else if (flag == "--tunables" && i + 1 < argc) {
            std::ifstream settings(argv[++i]);
            if (!settings) throw std::runtime_error("Cannot open tunables file: " + std::string(argv[i]));
            photon::tuning::inject(options.tunables, settings);
        } else if (flag == "--pipeline-cache" && i + 1 < argc) options.pipelineCacheDirectory = argv[++i];
        else if (flag == "--hot-pixel-dir" && i + 1 < argc) options.hotPixelDirectory = argv[++i];
        else if (flag == "--exposure-ns" && i + 1 < argc) exposureNs = std::stoll(argv[++i]);
        else if (flag == "--merge-strength" && i + 1 < argc) options.tunables.mergeStrength = std::stof(argv[++i]);
        else throw std::runtime_error("Invalid option: " + flag);
    }
    if (fixedNoise) options.tunables.enableAdaptiveNoise = false;
#if ESD4D_FLOWNET
    if (options.tunables.alignerSelect == AlignerSelect::flownet && !options.tunables.gyroOnly) {
        if (flowParams.empty() || flowWeights.empty())
            throw std::runtime_error("Selecting FlowNet requires model paths in the manifest");
        options.motion = photon::esd4d::makeFlowNetMotion(s, (directory / flowParams).string(),
                                                          (directory / flowWeights).string());
    }
#endif
    std::vector<photon::esd4d::BurstFrame> frames;
    std::string path;
    while (manifest >> std::quoted(path)) {
        photon::esd4d::BurstFrame frame;
        std::string format;
        if (!(manifest >> format >> frame.layerMultiplier >> frame.iso))
            throw std::runtime_error("Invalid frame entry: " + path);
        if (format == "mipi10" || format == "raw10") frame.packedBits = 10;
        else if (format == "mipi12") frame.packedBits = 12;
        else if (format == "mipi14") frame.packedBits = 14;
        else if (format == "f16") frame.format = photon::esd4d::SampleFormat::NormalizedF16;
        else if (format != "u16") throw std::runtime_error("Unknown frame format: " + format);
        std::ifstream in(directory / path, std::ios::binary | std::ios::ate);
        const auto samples = std::size_t(s.width) * s.height;
        auto read = [&](auto& plane, size_t count) {
            const auto bytes = std::streamsize(count * sizeof(plane[0]));
            if (in.tellg() != bytes) throw std::runtime_error("Invalid plane size: " + path);
            plane.resize(count);
            in.seekg(0);
            if (!in.read(reinterpret_cast<char*>(plane.data()), bytes))
                throw std::runtime_error("Read failed: " + path);
        };
        if (frame.packedBits) {
            read(frame.packedRaw, (samples * frame.packedBits + 7) / 8);
            if (format == "raw10") {
                // Legacy manifests used LSB-first groups. Convert in place
                // to keep the same deferred decoding and pool behaviour.
                for (size_t i = 0; i < frame.packedRaw.size(); i += 5) {
                    uint16_t group[4];
                    photon::unpackScalar(frame.packedRaw.data() + i, group, 4, 10);
                    photon::packRaw10(group, frame.packedRaw.data() + i, 4);
                }
            }
        } else {
            read(frame.pixels, samples);
        }
        frame.exposureNs = exposureNs;
        frames.push_back(std::move(frame));
    }
    if (options.tunables.enableHotPixelCorrection) options.hotPixelStats = &hotPixels;
    wall.start();
    auto result = photon::esd4d::processBurst(options, std::move(frames));
    if (options.hotPixelStats) {
        std::cout << "HotPixels: candidates=" << hotPixels.candidates << " checked=" << hotPixels.verifiedCandidates
                  << " overfull=" << hotPixels.rejectedOverfull
                  << " sites=" << result.hotPixelSites.size() << " corrected:";
        for (int n : hotPixels.correctedPerFrame) std::cout << ' ' << n;
        std::cout << '\n';
    }
    if (options.timings) {
        std::cout << "MergeWallMs:" << wall.summary() << "\nMergeGpuMs:" << gpu.summary()
                  << "\nWorkerOverlapMs:" << worker.summary() << '\n';
    }
    std::ofstream out;
    out.exceptions(std::ios::badbit | std::ios::failbit);
    out.open(argv[2], std::ios::binary);
    out.write(reinterpret_cast<const char*>(result.normalizedBayer.data()),
              result.normalizedBayer.size() * 2);
    out.close();
    std::cout << "Noise S=" << result.appliedNoise.s << " O=" << result.appliedNoise.o << "\n";
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}
