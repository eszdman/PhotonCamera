//
// Created by eszdman on 21.11.2026.
//

#include "PostPipeline.hpp"
#include "halfConvert.h"
#include <chrono>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <sstream>

using namespace photon::post;
namespace {
RgbaImage syntheticWatermark() {
    RgbaImage image{{64, 32}, {}};
    image.pixels.resize(size_t(image.size.x) * image.size.y * 2);
    for (int y = 0; y < image.size.y; ++y) {
        for (int x = 0; x < image.size.x; ++x) {
            const bool ink = x >= 4 && x < 44 && y >= 4 && y < 20;
            const float alpha = ink ? 1.f : 0.f;
            const float r = ink ? .9f : 0.f, g = ink ? .2f : 0.f, b = ink ? .1f : 0.f;
            image.pixels[2 * (size_t(y) * image.size.x + x)] =
                    f32ToF16(r) | (uint32_t(f32ToF16(g)) << 16);
            image.pixels[2 * (size_t(y) * image.size.x + x) + 1] =
                    f32ToF16(b) | (uint32_t(f32ToF16(alpha)) << 16);
        }
    }
    return image;
}

template <class T> std::vector<T> readImage(const char* path, size_t count) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    if (!in || in.tellg() != std::streamoff(count * sizeof(T)))
        throw std::invalid_argument("Input byte count does not match image");
    std::vector<T> pixels(count);
    in.seekg(0);
    if (!in.read(reinterpret_cast<char*>(pixels.data()), count * sizeof(T)))
        throw std::runtime_error("Failed to read image");
    return pixels;
}
} // namespace
int main(int argc, char** argv) try {
    if (argc < 7)
        throw std::invalid_argument(
            "post_replay sdr|gainmap WIDTH HEIGHT TILE merged.f16 out.rgba8 [noiseS noiseO] [--tone "
            "curve|new|off] [--rotation degrees] [--matrix csv] [--tail auto|tiled|full] "
            "[--sharp unsharp|deconvolution|off] [--watermark on|off] [--mirror on|off] "
            "[--tenbit on|off] [--pipeline-cache dir]\n"
            "post_replay amaze|mono|quad|legacy WIDTH HEIGHT TILE calibrated.f32 out.rgba16f [noiseS noiseO] [--pipeline-cache dir]");
    const std::string mode = argv[1];
    Size size{std::stoi(argv[2]), std::stoi(argv[3])};
    if (size.x <= 0 || size.y <= 0)
        throw std::invalid_argument("Invalid image dimensions");
    const auto count = std::size_t(size.x) * size.y;
    PostPipelineSettings settings;
    auto& linear = settings.linear;
    linear.tileSize = std::stoi(argv[4]);
    linear.denoise = mode == "sdr" || mode == "gainmap";
    linear.noiseS = .0001f;
    linear.noiseO = .000001f;
    int arg = 7;
    if (argc >= 9 && std::string(argv[arg]).rfind("--", 0) != 0) {
        linear.denoise = true;
        linear.noiseS = std::stof(argv[arg++]);
        linear.noiseO = std::stof(argv[arg++]);
    }
    std::filesystem::path pipelineCache;
    PostPipelineSettings::Preferences preferences;
    while (arg < argc) {
        std::string option = argv[arg++];
        if (arg == argc)
            throw std::invalid_argument("Missing value for " + option);
        std::string value = argv[arg++];
        if (option == "--tone")
            preferences["pref_tunable_postpipeline_tonepipeline"] = value;
        else if (option == "--pipeline-cache")
            pipelineCache = value;
        else if (option == "--rotation")
            settings.display.rotationDegrees = std::stoi(value);
        else if (option == "--tenbit") {
            if (value == "on") settings.tenBitOutput = true;
            else if (value == "off") settings.tenBitOutput = false;
            else throw std::invalid_argument("Expected --tenbit on|off");
        } else if (option == "--watermark") {
            if (value == "on") settings.display.watermark = syntheticWatermark();
            else if (value == "off") settings.display.watermark = {};
            else throw std::invalid_argument("Expected --watermark on|off");
        } else if (option == "--mirror") {
            if (value == "on") settings.display.mirror = true;
            else if (value == "off") settings.display.mirror = false;
            else throw std::invalid_argument("Expected --mirror on|off");
        } else if (option == "--tail") {
            if (value == "auto") settings.tailMode = 0;
            else if (value == "tiled") settings.tailMode = 1;
            else if (value == "full") settings.tailMode = 2;
            else throw std::invalid_argument("Expected --tail auto|tiled|full");
        } else if (option == "--sharp") {
            if (value == "unsharp") settings.graph.sharpeningType = settings::PostPipeline::SharpeningType::unsharp;
            else if (value == "deconvolution") settings.graph.sharpeningType = settings::PostPipeline::SharpeningType::deconvolution;
            else if (value == "off") settings.graph.sharpeningType = settings::PostPipeline::SharpeningType::off;
            else throw std::invalid_argument("Expected --sharp unsharp|deconvolution|off");
        }
        else if (option == "--matrix") {
            std::istringstream input(value);
            for (auto& element : settings.tone.intermediateToSRGB) {
                std::string field;
                if (!std::getline(input, field, ','))
                    throw std::invalid_argument("Expected nine matrix coefficients");
                element = std::stof(field);
            }
            if (input.peek() != EOF)
                throw std::invalid_argument("Extra matrix coefficients");
        } else
            throw std::invalid_argument("Unknown option: " + option);
    }
    settings.loadTunables(preferences);
    std::vector<uint32_t> pixels;
    if (mode == "sdr" || mode == "gainmap") {
        // Deterministic camera parameters shared with PostPipelineReplayTest.
        settings.bayer.cfaPattern = 3;
        linear.whitePoint = {.51f, 1.f, .72f};
        SdrImage gain;
        auto input = readImage<uint16_t>(argv[5], count);
        using Clock = std::chrono::steady_clock;
        const auto start = Clock::now();
        photon::gpu::ComputeContext context(pipelineCache);
        const auto ready = Clock::now();
        auto base = renderPostPipeline(context, size, input, settings,
                                       mode == "gainmap" ? &gain : nullptr);
        const auto done = Clock::now();
        using Milliseconds = std::chrono::duration<double, std::milli>;
        std::cout << "post_context_ms=" << Milliseconds(ready - start).count()
                  << " post_render_ms=" << Milliseconds(done - ready).count()
                  << " post_total_ms=" << Milliseconds(done - start).count() << '\n';
        pixels = mode == "gainmap" ? std::move(gain.pixels) : std::move(base.pixels);
    } else {
        auto checkpoint = settings.linearSettings();
        checkpoint.blackLevels.enable = false;
        if (mode == "mono")
            checkpoint.demosaicing = Demosaicing::monochrome;
        else if (mode == "quad")
            checkpoint.demosaicing = Demosaicing::quad;
        else if (mode == "legacy")
            checkpoint.demosaicing = Demosaicing::legacy;
        else if (mode != "amaze")
            throw std::invalid_argument("Unknown mode: " + mode);
        photon::gpu::ComputeContext context(pipelineCache);
        pixels = renderLinear(context, size, readImage<float>(argv[5], count), checkpoint);
    }
    std::ofstream out(argv[6], std::ios::binary);
    out.write(reinterpret_cast<const char*>(pixels.data()), pixels.size() * sizeof(uint32_t));
    out.close();
    if (!out)
        throw std::runtime_error("Failed to write image");
    return 0;
} catch (const std::exception& e) {
    std::cerr << e.what() << '\n';
    return 1;
}
