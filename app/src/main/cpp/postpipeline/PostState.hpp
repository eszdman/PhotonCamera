//
// Created by eszdman on 22.11.2026.
//

#pragma once
#include "PostPass.hpp"
#include <future>
#include <vector>

namespace photon { class GpuTimings; }
namespace photon::post {
using Scalar = Plane<Format::r16f>;
using Sdr = Plane<Format::rgba8>;
using Sdr10 = Plane<Format::rgba10>;

// The longest AMaZE stencil chain reaches at most 30 pixels into the tile
// border. The gradient pass mirrors whole-image CFA coordinates within this skirt.
inline constexpr int amazeSkirt = 32;
Size amazeWindow(Size image, const LinearSettings& settings);

struct PostState {
    kp::Manager& gpu;
    // Current recording sequence. Chunked submission swaps this between
    // segments (see submitChunk); submitted sequences stay alive in
    // outstandingChunks until awaitChunks.
    std::shared_ptr<kp::Sequence> sequence;
    Size image;
    const LinearSettings& settings;
    Scalar cfa;
    Rgba rgb;
    Rgba destination;
    Plane<Format::packedR16f> mergedBayer{};
    Rgba alternate{};
    Sdr display8{};
    Sdr10 display10{};
    FramePasses passes{gpu, *sequence};

    std::future<RgbaImage> singleKernelMap;
    Rgba inferredTexture{};
    Size freshKernelOrigin{};
    const RgbaImage* mergeKernelMap = nullptr;
    const DenoiseSupport* denoiseSupport = nullptr;
    Rgba kernelTexture{};
    float kernelSigma = 0;
    int kernelExtentY = image.y;
    Size kernelOrigin{}; // Raw pixel offset into the packed, CFA-aligned guide.
    GpuTimings* gpuTimings = nullptr;
    Rgba resolveKernelMap();
    Rgba resolveFreshKernelMap();
    Size captureSize = image;
    Scalar sceneLuma{}, exposureCurve{};
    Rgba gainMap{};
    float sharpenScale = 1.f;
    float adaptiveWhitePoint = 1, rawClipLevel = 1;

    // LocalLaplacian's frozen finest reconstruction. When the display tail is
    // banded, the node leaves the full-frame output unwritten and exposes the
    // pointwise inputs here so each tail band can render only its region.
    struct LaplacianFinest {
        Rgba fine{};
        Scalar coarse{};
        Scalar previous{};
        SampledR16f lut{};
        Size coarseSize{};
        bool ready = false;
    } laplacian;
    bool fuseLaplacian = false;

    // Reusable recording sequences for chunked async submission. The pool is
    // created lazily; reuse awaits the previous submission first.
    std::vector<std::shared_ptr<kp::Sequence>> chunkPool;
    std::vector<std::shared_ptr<kp::Sequence>> outstandingChunks;
    size_t chunkCursor = 0;
    ~PostState();

    // Submit the current recording sequence without waiting, then swap to a
    // spare pooled sequence so the CPU can keep recording while the GPU runs.
    void submitChunk();
    // Wait for every submitted chunk. Called by download() before host reads
    // and by the destructor so buffers never die under in-flight GPU work.
    void awaitChunks();

    // CPU-facing half data is tightly packed. Optimal-tiled images use a single transfer at the boundary.
    std::shared_ptr<kp::Memory> uploadHalf(const void* data, Size size, unsigned channels) const;
    Rgba uploadRgba(const RgbaImage& data) const {
        return {uploadHalf(data.pixels.data(), data.size, 4), data.size};
    }
    Scalar uploadCalibrated(const std::vector<float>& values, Size size) const;
    void upload(const Resources& buffers) const;
    SampledR16f uploadLinearR16f(const std::vector<uint16_t>& texels, Size size) const;
    void download(const Resources& buffers, bool resumeStage = true);

    // Consecutive R, G, B bins sampled on a scale-3 lattice.
    std::vector<uint32_t> rgbHistogram(int bins, std::array<float, 3> exposure, float offset = 0);
    const DenoiseSupport* validDenoiseSupport() const;
    void sparseNlm(const DenoiseSupport& support, const std::array<float, 3>& gains,
                   Plane<Format::words> counts, int iterations);

    Rgba nextRgb() {
        if (rgb.memory != destination.memory) return destination;
        if (!alternate.memory) alternate = rgba(image);
        return alternate;
    }

    Scalar scalar(Size size) const {
        if (passes.storage == HalfStorage::image) return {gpu.halfImage(size.x, size.y, 1), size};
        return {floatScratch(size).memory, size};
    }
    Plane<Format::r32f> floatScratch(Size size) const {
        return {gpu.tensorT<float>(std::size_t(size.x) * size.y, kp::Memory::MemoryTypes::eStorage), size};
    }
    Plane<Format::rg16f> rg(Size size) const {
        if (passes.storage == HalfStorage::image) return {gpu.halfImage(size.x, size.y, 2), size};
        return {gpu.tensorT<uint32_t>(std::size_t(size.x) * size.y, kp::Memory::MemoryTypes::eStorage), size};
    }
    Rgba rgba(Size size) const {
        if (passes.storage == HalfStorage::image) return {gpu.halfImage(size.x, size.y, 4), size};
        return {gpu.tensorT<uint32_t>(std::size_t(size.x) * size.y * 2, kp::Memory::MemoryTypes::eStorage), size};
    }
};
} // namespace photon::post
