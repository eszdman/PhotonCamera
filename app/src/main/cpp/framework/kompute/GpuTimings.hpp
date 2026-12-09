#pragma once

#include "framework/CaptureTimings.hpp"
#include <kompute/Kompute.hpp>
#include <array>

namespace photon {
// Latch adjacent stage boundaries in the existing command buffer. Close each span
// before a real submit so CPU time between submissions never enters a GPU duration.
class GpuTimings {
    static constexpr unsigned capacity = 128;
    class Stamp final : public kp::OpBase {
      public:
        Stamp(VkQueryPool pool, unsigned index, bool firstInBatch)
            : pool_(pool), index_(index), firstInBatch_(firstInBatch) {}
        void record(const vk::CommandBuffer& cmd) override {
            if (index_ == 0) vkCmdResetQueryPool(cmd, pool_, 0, capacity);
            vkCmdWriteTimestamp(cmd, firstInBatch_ ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
                                                   : VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool_, index_);
        }
        void preEval(const vk::CommandBuffer&) override {}
        void postEval(const vk::CommandBuffer&) override {}
      private:
        VkQueryPool pool_;
        unsigned index_;
        bool firstInBatch_;
    };

  public:
    GpuTimings(kp::Manager& gpu, kp::Sequence& seq, CaptureTimings* output)
        : sequence_(&seq), output_(output) {
        if (!output) return;
        bits_ = gpu.timestampValidBits(0);
        if (!bits_) return;
        device_ = gpu.timestampDevice();
        period_ = gpu.getDeviceProperties().limits.timestampPeriod;
        const VkQueryPoolCreateInfo desc{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO, nullptr, 0,
                                         VK_QUERY_TYPE_TIMESTAMP, capacity, 0};
        if (vkCreateQueryPool(device_, &desc, nullptr, &pool_) != VK_SUCCESS) pool_ = VK_NULL_HANDLE;
    }
    ~GpuTimings() {
        if (pool_) vkDestroyQueryPool(device_, pool_, nullptr);
    }
    GpuTimings(const GpuTimings&) = delete;
    GpuTimings& operator=(const GpuTimings&) = delete;

    void begin(const char* stage) {
        if (!pool_ || used_ >= capacity) return;
        sequence_->record(std::make_shared<Stamp>(pool_, used_, !open_));
        labels_[used_++] = open_ ? stage_ : nullptr;
        stage_ = stage;
        open_ = true;
    }
    void endBatch() {
        if (open_) {
            begin(nullptr);
            open_ = false;
        }
    }
    // Called after the final existing fence. Results are optional on unsupported devices.
    void collect() {
        if (!used_) return;
        std::array<uint64_t, capacity> ticks{};
        if (vkGetQueryPoolResults(device_, pool_, 0, used_, used_ * sizeof(uint64_t), ticks.data(),
                                  sizeof(uint64_t), VK_QUERY_RESULT_64_BIT) != VK_SUCCESS) return;
        const uint64_t mask = UINT64_MAX >> (64 - bits_);
        for (unsigned i = 1; i < used_; ++i) {
            if (labels_[i]) {
                auto ns = static_cast<int64_t>(((ticks[i] - ticks[i - 1]) & mask) * double(period_));
                output_->add(labels_[i], CaptureTimings::Duration(ns));
            }
        }
    }
    const char* stage() const { return stage_; }

    // Chunked submission records into a fresh sequence per chunk; stamps for
    // the next chunk must land in that chunk's command buffer.
    void setSequence(kp::Sequence& seq) { sequence_ = &seq; }

  private:
    kp::Sequence* sequence_;
    CaptureTimings* output_;
    VkDevice device_{};
    VkQueryPool pool_{};
    uint32_t bits_ = 0, used_ = 0;
    float period_ = 0;
    bool open_ = false;
    const char* stage_ = nullptr;
    std::array<const char*, capacity> labels_{};
};
} // namespace photon
