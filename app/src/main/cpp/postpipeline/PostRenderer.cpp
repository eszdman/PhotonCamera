//
// Created by eszdman on 22.11.2026.
//

#include "framework/kompute/GpuTimings.hpp"
#include "PostGraph.hpp"
#include "Burst.hpp"
#include <algorithm>
#include <cmath>

namespace photon::post {
Size amazeWindow(Size image, const LinearSettings& settings) {
    if (settings.demosaicing != Demosaicing::amaze) return {};
    // Balance even-width tiles so a short last tile doesn't execute an entire
    // full-sized scratch window. Every tile origin keeps the same Bayer phase.
    auto extent = [&](int length) {
        int tiles = 1 + (length - 1) / settings.tileSize;
        return 2 * (1 + (length / 2 - 1) / tiles) + 2 * amazeSkirt;
    };
    return {extent(image.x), extent(image.y)};
}

namespace {

Size validateInput(Size image, size_t count, const LinearSettings& settings) {
    if (image.x <= 0 || image.y <= 0 || image.x % 2 || image.y % 2 || count != uint64_t(image.x) * image.y)
        throw std::invalid_argument("Expected an even image with one CFA sample per pixel");
    if (settings.demosaicing == Demosaicing::amaze && (settings.tileSize <= 0 || settings.tileSize % 2))
        throw std::invalid_argument("AMaZE tile size must be positive and even");
    if (!std::isfinite(settings.noiseS) || !std::isfinite(settings.noiseO) || settings.noiseS < 0 ||
        settings.noiseO < 0)
        throw std::invalid_argument("Invalid post noise model");
    if (settings.esd3d.enabledFor(settings)) settings.esd3d.validate();
    return amazeWindow(image, settings);
}

bool fitsDispatch(const vk::PhysicalDeviceLimits& limits, Size size, unsigned localX = 8, unsigned localY = 8) {
    return size.x > 0 && size.y > 0 &&
           (unsigned(size.x) + localX - 1) / localX <= limits.maxComputeWorkGroupCount[0] &&
           (unsigned(size.y) + localY - 1) / localY <= limits.maxComputeWorkGroupCount[1];
}

void validateRgba(const vk::PhysicalDeviceLimits& limits, Size size) {
    if (!fitsPostImage(limits, size) || !fitsDispatch(limits, size))
        throw std::length_error("RGBA16F post image exceeds Vulkan image or dispatch limits");
}

void validateLinear(const vk::PhysicalDeviceLimits& limits, Size image, Size window, const BayerSettings* raw) {
    validateRgba(limits, image);
    // AMaZE's heaviest passes use three storage images or four sampled images.
    if (window.x > 0 && (!fitsPostImage(limits, window) || !fitsDispatch(limits, window, 16, 8) ||
            std::min(limits.maxPerStageDescriptorStorageImages, limits.maxDescriptorSetStorageImages) < 3 ||
            std::min(limits.maxPerStageDescriptorSampledImages, limits.maxDescriptorSetSampledImages) < 4))
        throw std::length_error("AMaZE window exceeds Vulkan device limits");
    if (raw && (!fitsPostImage(limits, raw->mapSize) ||
                raw->gainMap.size() != uint64_t(raw->mapSize.x) * raw->mapSize.y * 2))
        throw std::invalid_argument("Invalid RGBA16F gain map");
}

void validateSdrOutput(const vk::PhysicalDeviceLimits& limits, Size size) {
    if (!fitsPostImage(limits, size))
        throw std::length_error("RGBA8 output exceeds Vulkan image dimensions");
    if (!fitsDispatch(limits, size))
        throw std::length_error("RGBA8 output exceeds Vulkan dispatch limits");
}

template <typename Sample>
std::vector<uint32_t> run(gpu::ComputeContext& context, Size image, const std::vector<Sample>& cfa,
                          const LinearSettings& settings, const BayerSettings* raw) {
    auto& gpu = context.device();
    if (settings.demosaicing == Demosaicing::mergedRgb)
        throw std::invalid_argument("This checkpoint requires a Bayer input");
    const auto window = validateInput(image, cfa.size(), settings);
    validateLinear(gpu.getDeviceProperties().limits, image, window, raw);
    auto sequence = gpu.sequence();
    PostState state{gpu, *sequence, image, settings, {}, {}, {}};
    const auto output = state.rgba(image);
    state.rgb = state.destination = output;
    if constexpr (std::is_same_v<Sample, uint16_t>) {
        state.mergedBayer = {state.uploadHalf(cfa.data(), image, 1), image};
    } else {
        state.cfa = state.uploadCalibrated(cfa, image);
    }
    if (settings.esd3d.enabledFor(settings) != settings.blackLevels.enable) state.rgb = state.nextRgb();
    const LinearStages linear{settings, raw, raw ? raw->offset : Size{}};
    auto nodes = buildDefaultPipeline(&linear, nullptr, nullptr);
    nodes.runAll(state);
    return state.readbackRgba(output);
}
} // namespace

void PostPipelineSettings::takeKernelMap(esd4d::BurstResult& burst) {
    kernelMap.pixels = std::move(burst.kernelMap);
    kernelMap.size = kernelMap.pixels.empty() ? Size{} : Size{burst.geometry.kernelWidth, burst.geometry.kernelHeight};
    kernelSigma = kernelMap.pixels.empty() ? 0.f : burst.kernelSigma;
    denoiseSupport = std::move(burst.denoiseSupport);
}

SdrImage renderPostPipeline(gpu::ComputeContext& context, Size image, const std::vector<uint16_t>& merged,
                            const PostPipelineSettings& p, SdrImage* ultraHdrGainMap, float gainMapScale) {
    SdrImage output{};
    renderPostPipelineTo(context, image, merged.data(), merged.size(), p, ultraHdrGainMap, gainMapScale,
                         [&](Size size, const uint32_t* pixels) {
                             output.size = size;
                             output.pixels.assign(pixels, pixels + size_t(size.x) * size.y);
                         });
    return output;
}

void renderPostPipelineTo(gpu::ComputeContext& context, Size image, const uint16_t* merged, size_t sampleCount,
                          const PostPipelineSettings& p, SdrImage* ultraHdrGainMap, float gainMapScale,
                          const std::function<void(Size, const uint32_t*)>& writeOutput) {
    auto result = renderPostReadback(context, image, merged, sampleCount, p, ultraHdrGainMap, gainMapScale);
    writeOutput(result.size, result.pixels.get());
}

SdrReadback renderPostReadback(gpu::ComputeContext& context, Size image, const uint16_t* merged,
                               size_t sampleCount, const PostPipelineSettings& p, SdrImage* ultraHdrGainMap,
                               float gainMapScale) {
    auto& gpu = context.device();
    const auto linearSettings = p.linearSettings();
    const bool rgbInput = linearSettings.demosaicing == Demosaicing::mergedRgb;
    const size_t channels = rgbInput ? 3 : 1;
    if (!merged || sampleCount % channels) throw std::invalid_argument("Incomplete post pixel");
    const auto window = validateInput(image, sampleCount / channels, linearSettings);
    Size capture = image;
    Size offset = p.bayer.offset;
    if (p.wideAspect) {
        if (image.x > image.y) {
            capture = {image.x & ~3, std::max(4, (image.x * 9 / 16) & ~3)};
            offset.y += 2 * ((image.y - image.x * 9 / 16) / 4);
        } else {
            capture = {std::max(4, (image.y * 9 / 16) & ~3), image.y & ~3};
            offset.x += 2 * ((image.x - image.y * 9 / 16) / 4);
        }
    }
    Size work = capture;
    if (p.fullRawSize.x > 0 && p.fullRawSize.y > 0)
        work = {std::max(4, p.fullRawSize.x & ~3), std::max(4, p.fullRawSize.y & ~3)};
    bool cropped = p.fullRawSize.x > 0 && p.fullRawSize.y > 0 && (work.x != image.x || work.y != image.y);
    if (p.display.rotationDegrees < 0 || p.display.rotationDegrees > 270 || p.display.rotationDegrees % 90)
        throw std::invalid_argument("Invalid post rotation");
    Size oriented = work;
    if (p.display.rotationDegrees % 180) std::swap(oriented.x, oriented.y);
    const auto limits = gpu.getDeviceProperties().limits;
    validateLinear(limits, image, window, &p.bayer);
    if (cropped) validateRgba(limits, work);
    validateSdrOutput(limits, oriented);

    const CaptureStages captureStages{p, work, cropped, ultraHdrGainMap, gainMapScale};
    auto freshKernelMap = preparePostKernelMap(context, image, merged, linearSettings, captureStages);

    // Time only the post graph: its allocations, dispatches and output readback.
    if (p.timings) p.timings->start();
    auto seq = gpu.sequence();
    GpuTimings stamps(gpu, *seq, p.gpuTimings);
    PostState s{gpu, *seq, image, linearSettings, {}, {}, {}};
    s.gpuTimings = &stamps;
    s.freshKernelMap = std::move(freshKernelMap);
    stamps.begin("input");
    const Sdr sink = p.tenBitOutput ? Sdr{} : s.sdr(oriented);
    const Sdr10 sink10 = p.tenBitOutput ? s.sdr10(oriented) : Sdr10{};
    s.captureSize = capture;
    s.mergeKernelMap = &p.kernelMap;
    s.denoiseSupport = p.denoiseSupport.get();
    // Burst support shares the packed CFA origin even when post must infer its own unshifted map.
    const bool fromMerge = !p.kernelMap.pixels.empty() || s.validDenoiseSupport();
    const int shiftX = fromMerge && p.bayer.cfaPattern == 1;
    const int shiftY = fromMerge && p.bayer.cfaPattern == 2;
    s.kernelExtentY = image.y + 2 * shiftY;
    s.freshKernelOrigin = {-offset.x, -offset.y};
    s.kernelOrigin = {shiftX - offset.x, shiftY - offset.y};
    s.kernelSigma = p.kernelSigma;
    s.rgb = s.destination = s.rgba(image);
    if (rgbInput) {
        std::vector<uint32_t> input(sampleCount / 3 * 2);
        for (size_t i = 0; i < sampleCount / 3; ++i) {
            input[2 * i] = merged[3 * i] | (uint32_t(merged[3 * i + 1]) << 16);
            input[2 * i + 1] = merged[3 * i + 2] | 0x3c000000u;
        }
        s.rgb = {s.uploadHalf(input.data(), image, 4), image};
    } else {
        s.mergedBayer = {s.uploadHalf(merged, image, 1), image};
    }
    s.sharpenScale = cropped ? p.graph.upscaleSharpenScale : 1.f;
    const LinearStages linear{linearSettings, &p.bayer, offset};
    const DisplayStages display{p.display, p.graph, sink, sink10, p.tenBitOutput};
    auto nodes = buildDefaultPipeline(&linear, &captureStages, &display);
    if (p.timings) p.timings->mark("allocateInputAndGraph");
    nodes.forEachNode([&](const char* name, auto& node) {
        stamps.begin(name);
        node.run(s);
        if (p.timings) p.timings->mark(name);
    });
    std::shared_ptr<kp::TensorT<uint32_t>> host;
    if (p.tenBitOutput) {
        stamps.begin("outputReadback");
        host = s.readbackSdr10(sink10, false);
    } else {
        host = s.outputReadback;
        if (!host) {
            stamps.begin("outputReadback");
            host = s.readbackSdr(sink, false);
        }
    }
    if (p.timings) p.timings->mark("finalSubmitAndReadback");
    stamps.collect();
    return {oriented, std::shared_ptr<const uint32_t>(host, host->data()), p.tenBitOutput};
}
std::vector<uint32_t> renderLinear(gpu::ComputeContext& context, Size image, const std::vector<float>& cfa,
                                   const LinearSettings& settings) {
    return run(context, image, cfa, settings, nullptr);
}
std::vector<uint32_t> renderMergedLinear(gpu::ComputeContext& context, Size image,
                                         const std::vector<uint16_t>& merged, const BayerSettings& raw,
                                         const LinearSettings& settings) {
    return run(context, image, merged, settings, &raw);
}

SdrImage finishDisplay(gpu::ComputeContext& ctx, const RgbaImage& input, const DisplaySettings& display,
                       float noiseS, float noiseO, const settings::PostPipeline& graph) {
    const auto pixels = uint64_t(input.size.x) * input.size.y;
    auto& gpu = ctx.device();
    if (input.size.x < 1 || input.size.y < 1 || pixels != input.pixels.size() / 2 || input.pixels.size() % 2 ||
        display.rotationDegrees < 0 || display.rotationDegrees > 270 || display.rotationDegrees % 90)
        throw std::invalid_argument("Invalid display image or rotation");
    Size size = input.size;
    if (display.rotationDegrees % 180) std::swap(size.x, size.y);
    const auto limits = gpu.getDeviceProperties().limits;
    validateRgba(limits, input.size);
    validateSdrOutput(limits, size);
    LinearSettings settings;
    settings.noiseS = noiseS;
    settings.noiseO = noiseO;
    auto seq = gpu.sequence();
    PostState s{gpu, *seq, input.size, settings, {}, {}, {}};
    s.rgb = s.uploadRgba(input);
    s.sharpenScale = graph.upscaleSharpenScale;
    s.destination = s.rgba(input.size);
    const auto out = s.sdr(size);
    const DisplayStages stages{display, graph, out, {}, false};
    auto nodes = buildDefaultPipeline(nullptr, nullptr, &stages);
    nodes.runAll(s);
    return {size, s.readbackSdr(out)->vector()};
}
} // namespace photon::post
