//
// Created by eszdman on 22.11.2026.
//

#include "MergeQueue.hpp"
#include "esd4d/Bayer.hpp"
#include "esd4d/Burst.hpp"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <stdexcept>
#include <thread>

namespace photon::esd4d {
namespace {
using Objects = std::vector<std::shared_ptr<kp::Memory>>;
void publishWrites(kp::Sequence& sequence, const Objects& buffers, vk::AccessFlagBits nextAccess) {
    sequence.record<kp::OpMemoryBarrier>(
        buffers, vk::AccessFlagBits::eShaderWrite, nextAccess,
        vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eComputeShader);
}
} // namespace

MergeQueue::MergeQueue(gpu::ComputeContext& context, Geometry g, const PackedQuads& base,
                       const PackedQuads& kernels, CombineMode mode, bool mappedInput, bool trackDenoiseSupport, bool readAligned)
    : gpu(context.device()), geometry(g),
      mappedBayerInput(mappedInput && gpu.getDeviceProperties().deviceType == vk::PhysicalDeviceType::eIntegratedGpu) {
    const bool coverage = mode == CombineMode::coverage;
    checkMergeLimits(context, g, coverage);
    const auto width = std::uint64_t(g.rawHalfWidth) + g.shiftX;
    const auto height = std::uint64_t(g.rawHalfHeight) + g.shiftY;
    if (base.size() != width * height * 2 ||
        kernels.size() != std::uint64_t(g.kernelWidth) * g.kernelHeight * 2)
        throw std::invalid_argument("Packed quad buffer size mismatch");
    const auto quads = width * height;
    // Coverage appends four FP16 weights to the aligned plane and tracks four
    // FP32 site totals alongside the original per-quad robust support.
    // Uploads are staged async: host tensors are filled now, copies are
    // recorded and submitted, and beginFrame awaits them before first use.
    // Accumulators must stay CPU-readable (normalizedBayer unpacks on CPU),
    // so pool them as eDevice tensors, matching the original memory type.
    accumulator[0] = std::static_pointer_cast<kp::TensorT<std::uint32_t>>(
        gpu::pooledDeviceWords(gpu, base.size()));
    accumulator[1] = std::static_pointer_cast<kp::TensorT<std::uint32_t>>(
        gpu::pooledDeviceWords(gpu, base.size()));
    aligned = readAligned
        ? gpu.tensorT<std::uint32_t>(base.size() * (coverage ? 2 : 1), kp::Memory::MemoryTypes::eDevice)
        : std::static_pointer_cast<kp::TensorT<std::uint32_t>>(
              gpu::pooledTensorWords(gpu, base.size() * (coverage ? 2 : 1)));
    const auto supportMemory = !trackDenoiseSupport ? kp::Memory::MemoryTypes::eStorage :
        gpu.getDeviceProperties().deviceType == vk::PhysicalDeviceType::eIntegratedGpu
            ? kp::Memory::MemoryTypes::eHost : kp::Memory::MemoryTypes::eDevice;
    support = supportMemory == kp::Memory::MemoryTypes::eHost
        ? std::static_pointer_cast<kp::TensorT<float>>(
              gpu::pooledHostFloats(gpu, quads * (coverage ? 5 : trackDenoiseSupport ? 2 : 1)))
        : supportMemory == kp::Memory::MemoryTypes::eStorage
            ? std::static_pointer_cast<kp::TensorT<float>>(
                  gpu::pooledTensorFloats(gpu, quads * (coverage ? 5 : trackDenoiseSupport ? 2 : 1)))
            : gpu.tensorT<float>(quads * (coverage ? 5 : trackDenoiseSupport ? 2 : 1), supportMemory);
    kernelMap = std::static_pointer_cast<kp::TensorT<std::uint32_t>>(
        gpu::pooledTensorWords(gpu, kernels.size()));
    {
        auto baseStaging = gpu.tensorT(base, kp::Memory::MemoryTypes::eHost);
        auto kernelStaging = gpu.tensorT(kernels, kp::Memory::MemoryTypes::eHost);
        initialUpload_ = gpu.sequence();
        initialUpload_->record<kp::OpCopy>(Objects{baseStaging, accumulator[0]});
        initialUpload_->record<kp::OpCopy>(Objects{kernelStaging, kernelMap});
        initialUpload_->record<kp::OpMemoryBarrier>(
            Objects{accumulator[0], kernelMap}, vk::AccessFlagBits::eTransferWrite,
            vk::AccessFlagBits::eShaderRead, vk::PipelineStageFlagBits::eTransfer,
            vk::PipelineStageFlagBits::eComputeShader);
        initialUpload_->record<kp::OpMemoryBarrier>(
            Objects{accumulator[0], kernelMap}, vk::AccessFlagBits::eTransferWrite,
            vk::AccessFlagBits::eShaderWrite, vk::PipelineStageFlagBits::eTransfer,
            vk::PipelineStageFlagBits::eComputeShader);
        initialUpload_->evalAsync();
    }
}

void MergeQueue::Slot::wait() {
    if (!pending) return;
    pending->evalAwait();
    if (timestamps) timestamps->collect();
    timestamps.reset();
    pending.reset();
}

void MergeQueue::wait() {
    for (auto& slot : slots) slot.wait();
}

MergeQueue::~MergeQueue() {
    for (auto& slot : slots) {
        try { slot.wait(); } catch (...) { /* Device lost during teardown. */ }
    }
}

std::uint32_t* MergeQueue::inputData(CaptureTimings* timings) {
    auto& slot = slots[frames % slots.size()];
    slot.wait();
    if (timings) timings->mark("reuseSlotWait");
    if (!slot.upload)
        slot.upload = std::static_pointer_cast<kp::TensorT<std::uint32_t>>(
            gpu::pooledHostWords(gpu, accumulator.front()->size()));
    return slot.upload->data();
}

void MergeQueue::stagePacked(const PackedQuads& frame) {
    if (frame.size() != accumulator.front()->size()) throw std::invalid_argument("Invalid packed frame size");
    std::copy(frame.begin(), frame.end(), inputData());
}

void MergeQueue::packBayer(const Sensor& sensor, const std::vector<std::uint16_t>& pixels,
                          SampleFormat format, float referenceExposure, CaptureTimings* timings) {
    const auto g = geometryFor(sensor);
    if (g.rawHalfWidth != geometry.rawHalfWidth || g.rawHalfHeight != geometry.rawHalfHeight ||
        g.shiftX != geometry.shiftX || g.shiftY != geometry.shiftY)
        throw std::invalid_argument("Sensor geometry does not match the merge");
    auto* input = inputData(timings);
    if (timings) timings->mark(mappedBayerInput ? "acquireMappedBayerInput" : "acquireUploadStaging");
    packBayerInto(sensor, pixels, format, referenceExposure, input, accumulator.front()->size());
    if (timings) timings->mark("packBayer");
}

void MergeQueue::packAlternate(size_t position, const Sensor& sensor, const BurstFrame& frame,
                               float referenceExposure) {
    auto& slot = slots[position % slots.size()];
    std::lock_guard lock(slot.mutex);
    const auto waitStart = CaptureTimings::Clock::now();
    slot.wait();
    acquireNanos_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
        CaptureTimings::Clock::now() - waitStart).count();
    if (!slot.upload)
        slot.upload = std::static_pointer_cast<kp::TensorT<std::uint32_t>>(
            gpu::pooledHostWords(gpu, accumulator.front()->size()));
    const auto packStart = CaptureTimings::Clock::now();
    packBayerInto(sensor, frame.pixels, frame.format, referenceExposure,
                  slot.upload->data(), accumulator.front()->size());
    packNanos_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
        CaptureTimings::Clock::now() - packStart).count();
}

void MergeQueue::uploadMotion(kp::Sequence& sequence, Slot& slot, const Warp& warp) {
    const auto area = std::int64_t(warp.fieldWidth) * warp.fieldHeight;
    if (warp.fieldWidth < 1 || warp.fieldHeight < 1 || warp.tile < 1 ||
        area > gpu.getDeviceProperties().limits.maxStorageBufferRange / 16 ||
        std::uint64_t(area) * 4 != warp.field.size() || !std::isfinite(warp.residualStrength) ||
        warp.residualStrength < 0 || warp.residualStrength > 1)
        throw std::invalid_argument("Invalid motion field or reconstruction strength");

    if (!slot.motion || slot.motion->size() != warp.field.size())
        slot.motion = gpu.tensorT<float>(warp.field.size());
    std::copy(warp.field.begin(), warp.field.end(), slot.motion->data());
    sequence.record<kp::OpSyncDevice>(Objects{slot.motion});
}

QuadBuffer MergeQueue::recordInputUpload(
        kp::Sequence& sequence, Slot& slot, unsigned current, const Warp* warp) {
    if (warp) uploadMotion(sequence, slot, *warp);

    constexpr auto storageAccess = static_cast<vk::AccessFlagBits>(VK_ACCESS_SHADER_READ_BIT |
                                                                   VK_ACCESS_SHADER_WRITE_BIT);
    // The slot fence protects CPU writes to mapped input and queue submission makes
    // those coherent host writes visible to the shader.
    auto input = slot.upload;
    if (!mappedBayerInput) {
        if (warp && !sourceFrame)
            sourceFrame = gpu.tensorT<std::uint32_t>(accumulator.front()->size(), kp::Memory::MemoryTypes::eStorage);
        input = warp ? sourceFrame : aligned;
        if (frames)
            sequence.record<kp::OpMemoryBarrier>(Objects{input}, storageAccess,
                                                 vk::AccessFlagBits::eTransferWrite,
                                                 vk::PipelineStageFlagBits::eComputeShader,
                                                 vk::PipelineStageFlagBits::eTransfer);
        sequence.record<kp::OpCopy>(Objects{slot.upload, input});
    }

    if (frames)
        publishWrites(sequence, {accumulator[current], support, aligned}, storageAccess);
    return input;
}

void MergeQueue::Recording::makeReadable(const QuadBuffer& written) {
    publishWrites(*sequence, {written}, vk::AccessFlagBits::eShaderRead);
}

MergeQueue::Recording MergeQueue::beginFrame(const Warp* warp, float noiseS, float noiseO, float exposure,
                                             CaptureTimings* gpuTimings) {
    if (!std::isfinite(noiseS) || noiseS < 0 || !std::isfinite(noiseO) || noiseO < 0 ||
        !std::isfinite(exposure) || exposure <= 0)
        throw std::invalid_argument("Invalid frame or noise/exposure parameters");

    if (initialUpload_) {
        initialUpload_->evalAwait();
        initialUpload_.reset();
    }
    const unsigned current = frames % slots.size();
    auto& slot = slots[current];
    auto sequence = gpu.sequence();
    std::unique_ptr<GpuTimings> stamps;
    if (gpuTimings) {
        stamps = std::make_unique<GpuTimings>(gpu, *sequence, gpuTimings);
        stamps->begin("upload");
    }
    auto input = recordInputUpload(*sequence, slot, current, warp);
    auto& count = exposure >= 0.95f ? longCount : shortCount;
    return {gpu, geometry, std::move(sequence), std::move(stamps), slot.warpPass, slot.combinePass,
            input, accumulator[current], accumulator[1 - current], aligned, kernelMap, slot.motion, support,
            frames + 1, count};
}

void MergeQueue::submit(Recording& frame) {
    auto& slot = slots[frames % slots.size()];
    if (frame.timestamps) frame.timestamps->endBatch();
    slot.pending = frame.sequence->evalAsync();
    slot.timestamps = std::move(frame.timestamps);
    ++frame.exposureCount;
    ++frames;
}

kp::TensorT<std::uint32_t>& MergeQueue::readAccumulator(CaptureTimings* timings) {
    wait();
    if (timings) timings->mark("finalQueueWait");
    auto& latest = accumulator[frames % accumulator.size()];
    if (frames) gpu.sequence()->eval<kp::OpSyncLocal>(Objects{latest});
    return *latest;
}

std::vector<float> MergeQueue::effectiveCounts() {
    wait();
    const size_t count = size_t(geometry.rawHalfWidth + geometry.shiftX) * (geometry.rawHalfHeight + geometry.shiftY);
    if (!frames || support->size() != 2 * count) throw std::logic_error("Missing robust support planes");
    auto sequence = gpu.sequence();
    if (support->memoryType() == kp::Memory::MemoryTypes::eHost) {
        sequence->record<kp::OpMemoryBarrier>(Objects{support}, vk::AccessFlagBits::eShaderWrite,
            vk::AccessFlagBits::eHostRead, vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eHost)->eval();
    } else {
        sequence->record<kp::OpMemoryBarrier>(Objects{support}, vk::AccessFlagBits::eShaderWrite,
            vk::AccessFlagBits::eTransferRead, vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eTransfer);
        sequence->eval<kp::OpSyncLocal>(Objects{support});
    }
    const auto* mass = support->data();
    std::vector<float> effective(count);
    // Per-element derive is independent per row; split rows across threads.
    const size_t width = size_t(geometry.rawHalfWidth + geometry.shiftX);
    const size_t rows = count / width;
    auto compute = [&](size_t begin, size_t end) {
        for (size_t i = begin * width; i < end * width; ++i)
            effective[i] = mass[i] * mass[i] / mass[count + i];
    };
    if (rows < 64) {
        compute(0, rows);
    } else {
        std::vector<std::thread> pool;
        for (int t = 1; t < 4; ++t) {
            const size_t begin = rows * t / 4, end = rows * (t + 1) / 4;
            pool.emplace_back([begin, end, &compute]() { compute(begin, end); });
        }
        compute(0, rows / 4);
        for (auto& thread : pool) thread.join();
    }
    return effective;
}

std::vector<std::uint16_t> MergeQueue::normalizedBayer(CaptureTimings* timings) {
    auto& latest = readAccumulator(timings);
    if (timings) timings->mark("readback");
    return unpackBayer(geometry, latest.data(), latest.size());
}
} // namespace photon::esd4d
