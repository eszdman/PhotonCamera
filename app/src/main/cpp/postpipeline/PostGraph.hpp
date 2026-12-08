//
// Created by eszdman on 22.11.2026.
//

#pragma once
#include "PostState.hpp"
#include "framework/kompute/KomputePipeline.hpp"

namespace photon::post {
struct LinearStages {
    const LinearSettings& settings;
    const BayerSettings* bayer;
    Size offset;
};
struct CaptureStages {
    const PostPipelineSettings& settings;
    gpu::ComputeContext& context;
    const uint16_t* merged;
    Size work;
    bool cropped;
    SdrImage* hdrGainMap;
    float gainMapScale;
};
struct DisplayStages {
    const DisplaySettings& settings;
    const settings::PostPipeline& graph;
    Sdr sink;
    Sdr10 sink10;
    bool tenBit;
    bool tiledTail = false;
};

// A full render uses all three sections. Checkpoint renders select just linear or display.
using PostGraph = gpu::KomputePipeline<PostState>;
using PostNode = gpu::KomputeNode<PostState>;

namespace node {
#include "PostNodeCatalog.inc"
}

PostGraph buildDefaultPipeline(const LinearStages* linear, const CaptureStages* capture,
                               const DisplayStages* display);
} // namespace photon::post
