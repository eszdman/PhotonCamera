#pragma once

#include "PostNodeSettings.hpp"
#include "framework/tuning/Preferences.hpp"
#include <array>
#include <cstdint>
#include <functional>
#include <memory>
#include "PostLut.hpp"
#include <vector>
#include "llf/PreviewLlf.hpp"
#include "llf/FrameBudget.hpp"

namespace photon::microPipeline {
// A CPU stream has no Vulkan context, textures or merged-shot ownership.
// Use the actual generated node types, including defaults and enum choices.
struct Settings {
    post::settings::PostPipeline graph;
    post::settings::AutoExposureCurve exposure;
    post::settings::Initial initial;
    post::settings::ModernInitial modern;
    post::settings::LocalLaplacian2 localContrast;
};

struct Frame {
    std::array<float, 9> matrix; // Row-major sensor -> linear sRGB, including WB.
    std::array<float, 3> gains;  // For pre-transform metering.
    float saturation, contrast, shadows;
    float variance = 0;
    int64_t intervalNs = 0; // Camera submission interval, independent of skipped renders.
};

// One instance per stream. Synchronous; the owner serializes reconfiguration
// and rendering. Neither input nor output is retained between calls.
class MicroPipeline {
public:
    explicit MicroPipeline(ThreadPlacement placement = {});
    ~MicroPipeline();
    // Like PostPipelineSettings: replace the entire snapshot or throw without
    // changing the last good settings.
    void loadTunables(const tuning::Preferences& preferences, const std::function<PostLut()>& loadLut = {});
    const Settings& settings() const { return config; }
    const auto& response() const { return exposure; }
    int lastWorkerCount() const { return llf ? llf->lastWorkerCount() : 1; }
    bool applyPostLut(uint8_t* cube) const { return postLut.apply(cube, PostLut::colors); }

    // 320x240 linear RGBA16F (A = mean lens gain) to opaque RGBA8.
    int develop(const uint16_t* linear, const Frame& tone, uint8_t* rgba);

private:
    void prepareMeter(int bins);
    void configureLlf();
    ThreadPlacement placement;
    std::unique_ptr<histogram::PreviewLlf> llf;
    FrameBudget budget;
    Settings config;
    PostLut postLut;
    std::vector<uint32_t> hist;
    std::vector<float> mapped;
    std::array<float, 1025> exposure{}; // 1024 curve samples, then adaptive white.
};
} // namespace photon::microPipeline
