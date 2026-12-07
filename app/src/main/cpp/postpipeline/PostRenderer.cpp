//
// Created by eszdman on 22.11.2026.
//

#include "framework/kompute/GpuTimings.hpp"
#include "PostGraph.hpp"
#include "Burst.hpp"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <android/log.h>
#include "TileDriver.hpp"
#include "extract_band.hpp"
#include "capturesharpening.hpp"
#include "lsharpening3.hpp"
#include "composite_band.hpp"
#include "composite_band_10.hpp"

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

void validate(kp::Manager& gpu, Size image, size_t count, const LinearSettings& settings,
              const BayerSettings* raw, bool tiled = false) {
    if (image.x <= 0 || image.y <= 0 || image.x % 2 || image.y % 2 || count != size_t(image.x) * image.y)
        throw std::invalid_argument("Expected an even image with one CFA sample per pixel");
    const auto limits = gpu.getDeviceProperties().limits;
    // Half-precision planes are normally storage images, so the full-frame
    // 8-byte-per-pixel fallback budget does not apply. Only the 4-byte RGBA8
    // sink is a mandatory full-frame storage buffer on that path.
    const bool halfImages = gpu.supportsHalfImages()
            && image.x <= int64_t(limits.maxImageDimension2D)
            && image.y <= int64_t(limits.maxImageDimension2D);
    const uint64_t bytesPerSample = halfImages ? 4 : 8;
    __android_log_print(ANDROID_LOG_INFO, "PostPipeline",
                        "post budget %dx%d count=%zu halfImages=%d maxStorage=%u maxImage=%u",
                        image.x, image.y, count, halfImages ? 1 : 0,
                        limits.maxStorageBufferRange, limits.maxImageDimension2D);
    if ((!tiled && count > limits.maxStorageBufferRange / bytesPerSample) ||
        (unsigned(image.x) + 7) / 8 > limits.maxComputeWorkGroupCount[0] ||
        (unsigned(image.y) + 7) / 8 > limits.maxComputeWorkGroupCount[1])
        throw std::length_error("Full RGB image exceeds Vulkan device limits");
    if (settings.demosaicing == Demosaicing::amaze) {
        const int tile = settings.tileSize;
        if (tile <= 0 || tile % 2) throw std::invalid_argument("AMaZE tile size must be positive and even");
        const auto window = amazeWindow(image, settings);
        auto w = uint64_t(window.x), h = uint64_t(window.y);
        if ((!tiled && w * h > limits.maxStorageBufferRange / bytesPerSample) ||
            (w + 7) / 8 > limits.maxComputeWorkGroupCount[0] ||
            (h + 7) / 8 > limits.maxComputeWorkGroupCount[1] ||
            std::min(limits.maxPerStageDescriptorStorageBuffers, limits.maxDescriptorSetStorageBuffers) < 6)
            throw std::length_error("AMaZE window exceeds Vulkan device limits");
    }
    if (!std::isfinite(settings.noiseS) || !std::isfinite(settings.noiseO) || settings.noiseS < 0 ||
        settings.noiseO < 0)
        throw std::invalid_argument("Invalid post noise model");
    if (settings.esd3d.enabledFor(settings)) settings.esd3d.validate();
    if (raw && (raw->mapSize.x < 1 || raw->mapSize.y < 1 ||
                raw->gainMap.size() != uint64_t(raw->mapSize.x) * raw->mapSize.y * 2 ||
                raw->gainMap.size() > limits.maxStorageBufferRange / 4))
        throw std::invalid_argument("Invalid RGBA16F gain map");
}


/**
 * Render the display tail in display-oriented bands. The expensive full-frame
 * head (including LocalLaplacian) stays as-is; only the tail scratch and sink
 * writes become band-sized. The input is first rotated into display
 * orientation so the subsequent isotropic sharpening kernels can run on
 * ordinary rows for every rotation.
 */
void renderTiledTail(PostState& s, const DisplaySettings& d, const settings::PostPipeline& graph,
                     Size outSize, bool tenBit, std::vector<uint32_t>& host) {
    using namespace shaders;
    if (!s.rgb.memory || s.rgb.size.x <= 0 || s.rgb.size.y <= 0)
        throw std::invalid_argument("Missing tiled tail input");
    Size inSize = s.rgb.size;
    const bool capture = graph.sharpeningType == settings::PostPipeline::SharpeningType::unsharp
            && d.captureSharpening;
    const bool sharpen = graph.sharpeningType == settings::PostPipeline::SharpeningType::unsharp;
    Rgba watermark{};
    if (!d.watermark.pixels.empty())
        watermark = s.uploadRgba(d.watermark);
    for (const auto& band : computeBands(outSize.y, tailTileRows)) {
        const int b0 = band.first, b1 = band.second;
        const auto win = expandWindow(b0, b1, outSize.y, tailHalo);
        const int bandRows = win.second - win.first;
        const int topHalo = b0 - win.first;
        const Size bandSize{outSize.x, bandRows};

        auto extracted = s.rgba(bandSize);
        auto extract = s.passes.useProgram<extract_band>();
        extract.setVar(extract_band::u_outOrigin, Size{0, win.first});
        extract.setVar(extract_band::u_fullSize, outSize);
        extract.setVar(extract_band::u_inFull, inSize);
        extract.setVar(extract_band::rotation, d.rotationDegrees);
        extract.setVar(extract_band::mirror, int(d.mirror));
        extract.bindInputs(extract_band::InputBuffer(s.rgb)).writeTo(extracted);

        Rgba current = extracted;
        if (capture) {
            auto out = s.rgba(bandSize);
            auto program = s.passes.useProgram<capturesharpening>();
            program.setVar(capturesharpening::INSIZE, outSize);
            program.setVar(capturesharpening::SHARPSTR,
                           d.captureIntensity * (.2f + std::min(d.sharpness, 0.f)) / .2f * s.sharpenScale);
            program.setVar(capturesharpening::SHARPSIZEKER, d.captureRadius);
            program.setVar(capturesharpening::u_inOrigin, Size{0, win.first});
            program.bindInputs(capturesharpening::InputBuffer(current)).writeTo(out);
            current = out;
        }
        if (sharpen) {
            auto out = s.rgba(bandSize);
            auto program = s.passes.useProgram<lsharpening3>();
            program.setVar(lsharpening3::INSIZE, outSize);
            program.setVar(lsharpening3::strength, std::max(0.f, d.sharpness) * s.sharpenScale);
            program.setVar(lsharpening3::SHARPMAX, d.sharpen.sharpMax);
            program.setVar(lsharpening3::SHARPMIN, d.sharpen.sharpMin);
            program.setVar(lsharpening3::INTENSE, d.sharpen.denoiseActivity);
            program.setVar(lsharpening3::NOISES, s.settings.noiseS);
            program.setVar(lsharpening3::NOISEO, s.settings.noiseO);
            program.setVar(lsharpening3::u_inOrigin, Size{0, win.first});
            program.bindInputs(lsharpening3::InputBuffer(current)).writeTo(out);
            current = out;
        }

        auto bandMemory = s.gpu.tensorT<uint32_t>(
                size_t(outSize.x) * (b1 - b0), kp::Memory::MemoryTypes::eHost);
        if (tenBit) {
            auto program = s.passes.useProgram<composite_band_10>(Size{outSize.x, b1 - b0});
            program.setVar(composite_band_10::u_outOrigin, Size{0, 0});
            program.setVar(composite_band_10::u_fullSize, outSize);
            program.setVar(composite_band_10::u_halo, topHalo);
            program.setVar(composite_band_10::useWatermark, watermark.memory ? 1 : 0);
            program.bindInputs(composite_band_10::InputBuffer(current),
                               composite_band_10::Watermark(watermark.memory ? watermark : current))
                    .writeTo(composite_band_10::Output(Sdr10{bandMemory, {outSize.x, b1 - b0}}));
        } else {
            auto program = s.passes.useProgram<composite_band>(Size{outSize.x, b1 - b0});
            program.setVar(composite_band::u_outOrigin, Size{0, 0});
            program.setVar(composite_band::u_fullSize, outSize);
            program.setVar(composite_band::u_halo, topHalo);
            program.setVar(composite_band::useWatermark, watermark.memory ? 1 : 0);
            program.bindInputs(composite_band::InputBuffer(current),
                               composite_band::Watermark(watermark.memory ? watermark : current))
                    .writeTo(composite_band::Output(Sdr{bandMemory, {outSize.x, b1 - b0}}));
        }
        s.download({bandMemory}, false);
        std::memcpy(host.data() + size_t(b0) * outSize.x, bandMemory->data(),
                    size_t(outSize.x) * (b1 - b0) * sizeof(uint32_t));
    }
}

// A coherent host-visible buffer avoids a separate staging allocation on integrated GPUs.
kp::Memory::MemoryTypes transferMemory(kp::Manager& gpu) {
    return gpu.getDeviceProperties().deviceType == vk::PhysicalDeviceType::eIntegratedGpu
               ? kp::Memory::MemoryTypes::eHost : kp::Memory::MemoryTypes::eDevice;
}

template <typename Sample>
std::vector<uint32_t> run(gpu::ComputeContext& context, Size image, const std::vector<Sample>& cfa,
                          const LinearSettings& settings, const BayerSettings* raw) {
    auto& gpu = context.device();
    if (settings.demosaicing == Demosaicing::mergedRgb)
        throw std::invalid_argument("This checkpoint requires a Bayer input");
    validate(gpu, image, cfa.size(), settings, raw);
    auto sequence = gpu.sequence();
    PostState state{gpu, *sequence, image, settings, {}, {}, {}};
    state.passes.storage = postStorage(gpu, {image, amazeWindow(image, settings), raw ? raw->mapSize : Size{}});
    auto output = state.passes.storage == HalfStorage::image ? state.rgba(image)
                                     : Rgba{gpu.tensorT<uint32_t>(2 * cfa.size()), image};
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
    if (state.passes.storage == HalfStorage::image) {
        auto staging = gpu.tensorT<uint16_t>(4 * cfa.size(), kp::Memory::MemoryTypes::eHost);
        state.sequence.record<kp::OpMemoryBarrier>(Resources{output.memory}, vk::AccessFlagBits::eShaderWrite,
            vk::AccessFlagBits::eTransferRead, vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eTransfer);
        state.sequence.record<kp::OpCopy>(Resources{output.memory, staging});
        state.sequence.record<kp::OpMemoryBarrier>(Resources{staging}, vk::AccessFlagBits::eTransferWrite,
            vk::AccessFlagBits::eHostRead, vk::PipelineStageFlagBits::eTransfer, vk::PipelineStageFlagBits::eHost)->eval();
        std::vector<uint32_t> pixels(2 * cfa.size());
        std::memcpy(pixels.data(), staging->data(), pixels.size() * sizeof(uint32_t));
        return pixels;
    }
    state.download({output.memory});
    return std::static_pointer_cast<kp::TensorT<uint32_t>>(output.memory)->vector();
}
} // namespace

void PostPipelineSettings::takeKernelMap(esd4d::BurstResult& burst) {
    kernelMap = {{burst.geometry.kernelWidth, burst.geometry.kernelHeight}, std::move(burst.kernelMap)};
    kernelSigma = burst.kernelSigma;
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
    if (p.timings) p.timings->mark("copyBitmap");
}

SdrReadback renderPostReadback(gpu::ComputeContext& context, Size image, const uint16_t* merged,
                               size_t sampleCount, const PostPipelineSettings& p, SdrImage* ultraHdrGainMap,
                               float gainMapScale) {
    auto& gpu = context.device();
    const auto linearSettings = p.linearSettings();
    const bool rgbInput = linearSettings.demosaicing == Demosaicing::mergedRgb;
    const size_t channels = rgbInput ? 3 : 1;
    if (!merged || sampleCount % channels) throw std::invalid_argument("Incomplete post pixel");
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
    Size oriented = work;
    if (p.display.rotationDegrees % 180) std::swap(oriented.x, oriented.y);
    const bool halfImages = gpu.supportsHalfImages()
            && work.x <= int64_t(gpu.getDeviceProperties().limits.maxImageDimension2D)
            && work.y <= int64_t(gpu.getDeviceProperties().limits.maxImageDimension2D);
    const uint64_t outputBytesPerSample = halfImages ? 4 : 8;
    const bool tiledTail = uint64_t(work.x) * work.y > 32'000'000
            && ultraHdrGainMap == nullptr
            && p.display.watermark.pixels.empty()
            && std::all_of(std::begin(p.display.aberration), std::end(p.display.aberration),
                           [](float v) { return v == 0.f; });
    if (p.display.rotationDegrees < 0 || p.display.rotationDegrees > 270 || p.display.rotationDegrees % 90 ||
        (!tiledTail && uint64_t(work.x) * work.y > gpu.getDeviceProperties().limits.maxStorageBufferRange / outputBytesPerSample))
        throw std::invalid_argument("Invalid post output dimensions or rotation");
    validate(gpu, image, sampleCount / channels, linearSettings, &p.bayer, tiledTail);

    if (p.timings) p.timings->mark("validate");
    const auto ioMemory = transferMemory(gpu);
    std::shared_ptr<kp::Memory> outputMemory;
    std::shared_ptr<std::vector<uint32_t>> hostOutput;
    Sdr sink{};
    Sdr10 sink10{};
    if (tiledTail) {
        hostOutput = std::make_shared<std::vector<uint32_t>>(size_t(work.x) * work.y);
    } else if (p.tenBitOutput) {
        sink10 = {gpu.tensorT<uint32_t>(size_t(work.x) * work.y, ioMemory), oriented};
        outputMemory = sink10.memory;
    } else {
        sink = {gpu.tensorT<uint32_t>(size_t(work.x) * work.y, ioMemory), oriented};
        outputMemory = sink.memory;
    }
    auto seq = gpu.sequence();
    GpuTimings stamps(gpu, *seq, p.gpuTimings);
    PostState s{gpu, *seq, image, linearSettings, {}, {}, {}};
    s.gpuTimings = &stamps;
    stamps.begin("input");
    s.passes.storage = postStorage(gpu, {image, work, amazeWindow(image, linearSettings), p.bayer.mapSize,
                                        p.kernelMap.size, p.display.watermark.size});
    s.captureSize = capture;
    s.mergeKernelMap = &p.kernelMap;
    s.denoiseSupport = p.denoiseSupport.get();
    const bool fromMerge = !p.kernelMap.pixels.empty();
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
    const CaptureStages captureStages{p, context, merged, work, cropped, ultraHdrGainMap, gainMapScale};
    const DisplayStages display{p.display, p.graph, sink, sink10, p.tenBitOutput, tiledTail};
    auto nodes = buildDefaultPipeline(&linear, &captureStages, &display);
    if (p.timings) p.timings->mark("allocateInputAndGraph");
    nodes.forEachNode([&](const char* name, auto& node) {
        stamps.begin(name);
        node.run(s);
        if (p.timings) p.timings->mark(name);
    });
    if (tiledTail) {
        stamps.begin("tiledTail");
        renderTiledTail(s, p.display, p.graph, oriented, p.tenBitOutput, *hostOutput);
        if (p.timings) p.timings->mark("tiledTail");
    }
    stamps.begin("outputReadback");
    if (tiledTail) {
        stamps.endBatch();
        stamps.collect();
        return {oriented, std::shared_ptr<const uint32_t>(hostOutput, hostOutput->data()),
                p.tenBitOutput, hostOutput};
    }
    if (ioMemory == kp::Memory::MemoryTypes::eHost) {
        seq->record<kp::OpMemoryBarrier>(Resources{outputMemory}, vk::AccessFlagBits::eShaderWrite,
                                         vk::AccessFlagBits::eHostRead, vk::PipelineStageFlagBits::eComputeShader,
                                         vk::PipelineStageFlagBits::eHost);
        stamps.endBatch();
        seq->eval();
    } else {
        s.download({outputMemory}, false);
    }
    if (p.timings) p.timings->mark("finalSubmitAndReadback");
    stamps.collect();
    return {oriented, std::shared_ptr<const uint32_t>(outputMemory, outputMemory->data<uint32_t>()),
            p.tenBitOutput, {}};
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
        pixels > gpu.getDeviceProperties().limits.maxStorageBufferRange / 8 || display.rotationDegrees < 0 ||
        display.rotationDegrees > 270 || display.rotationDegrees % 90)
        throw std::invalid_argument("Invalid display image or rotation");
    LinearSettings settings;
    settings.noiseS = noiseS;
    settings.noiseO = noiseO;
    auto out = gpu.tensorT<uint32_t>(pixels);
    auto seq = gpu.sequence();
    Size size = input.size;
    if (display.rotationDegrees % 180) std::swap(size.x, size.y);
    PostState s{gpu, *seq, input.size, settings, {}, {}, {}};
    s.passes.storage = postStorage(gpu, {input.size, display.watermark.size});
    s.rgb = s.uploadRgba(input);
    s.sharpenScale = graph.upscaleSharpenScale;
    s.destination = s.rgba(input.size);
    const DisplayStages stages{display, graph, {out, size}, {}, false, false};
    auto nodes = buildDefaultPipeline(nullptr, nullptr, &stages);
    nodes.runAll(s);
    s.download({out});
    return {size, out->vector()};
}
} // namespace photon::post
