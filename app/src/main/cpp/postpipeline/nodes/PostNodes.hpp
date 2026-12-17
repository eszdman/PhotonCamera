//
// Created by eszdman on 22.11.2026.
//

#pragma once
#include "postpipeline/PostGraph.hpp"

namespace photon::post {
class DisplayNode : public PostNode {
  public:
    explicit DisplayNode(const DisplaySettings& settings) : display(settings) {}

  protected:
    const DisplaySettings& display;
};

class ToneNode : public PostNode {
  public:
    explicit ToneNode(const ToneSettings& settings) : tone(settings) {}
    using Matrix = std::array<std::array<float, 4>, 3>;
    static Matrix shaderMatrix(const std::array<float, 9>& values);

  protected:
    const ToneSettings& tone;
    Plane<Format::rgba32f> uploadHsv(PostState&) const;

    template <class Params> void colorTransform(Params& p, const PostState& s) const {
        auto size = tone.sensorPixels.x > 0 ? tone.sensorPixels : s.image;
        p.activeSize = {2, 2, size.x - 2, size.y - 2};
        p.NEUTRALPOINT = s.settings.whitePoint;
        p.sensorToIntermediate = shaderMatrix(tone.sensorToIntermediate);
        p.intermediateToSRGB = shaderMatrix(tone.intermediateToSRGB);
        p.OUTPUT_P3 = tone.displayP3 ? 1 : 0;
    }
};

} // namespace photon::post
