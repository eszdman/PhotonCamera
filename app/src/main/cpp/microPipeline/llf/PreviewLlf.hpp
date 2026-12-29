#pragma once

#include <cstdint>
#include <memory>
#include "../ThreadPlacement.hpp"

namespace photon::histogram {
// Serialized stream, using the same private Halide runtime as renderPreview.
class PreviewLlf {
public:
    using Placement = microPipeline::ThreadPlacement;
    explicit PreviewLlf(const Placement& placement);
    ~PreviewLlf();
    void configure(float midtone, float detail, float shadows, float highlights);
    // Render the unfiltered image here, then finish into the caller's RGBA8 buffer.
    uint8_t* input();
    enum class Result { Bypassed, Lut, Serial, Parallel };
    Result finish(uint8_t* output, int requested = 2, bool launch = false);
    int lastWorkerCount() const; // Includes caller. LUT or bypass returns one.

private:
    struct State;
    std::unique_ptr<State> state;
};

// Called once, before any kernel runs in libphoton_histogram.
void initRuntime();
void installPreviewLlfHooks();
} // namespace photon::histogram
