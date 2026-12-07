//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include "Burst.hpp"
#include <string>

#ifdef __ANDROID__
struct AAssetManager;
#endif

namespace photon::esd4d {

// The precise Halide backend caches one Q3 pyramid for a burst. Available
// when ESD4D_HALIDE_ALIGNMENT is enabled.
class PreciseAlignment {
  public:
    PreciseAlignment(int width, int height, const std::vector<std::uint16_t>& normalizedReference,
                     bool accurate, bool refine, bool noiseAware);
    PreciseAlignment(const BurstOptions&, const std::vector<std::uint16_t>& normalizedReference, NoiseModel);
    ~PreciseAlignment();
    Warp estimate(const BurstFrame&, const BurstOptions&, NoiseModel) const;
    Warp estimate(const std::vector<std::uint16_t>& normalizedFrame, float exposure, float noiseS,
                  float noiseO, bool coarseGlobal) const;

  private:
    struct State;
    std::unique_ptr<State> state_;
};

// Load the optional ncnn model once and reuse it across equal-geometry bursts.
MotionProvider makeFlowNetMotion(Sensor, const std::string& parameters, const std::string& weights,
                                 int threads = 4);
#ifdef __ANDROID__
MotionProvider makeFlowNetMotion(Sensor, AAssetManager*);
#endif
} // namespace photon::esd4d
