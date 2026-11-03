//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "quantize10.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class Quantize10 final : public PostNode {
  public:
    void run(PostState&) override;
};
} // namespace

void Quantize10::run(PostState& s) {
    if (!s.display10.memory || s.display10.size.x <= 0 || s.display10.size.y <= 0)
        throw std::invalid_argument("Missing 10-bit display sink");
    auto output = s.sdr(s.display10.size);
    auto program = s.passes.useProgram<quantize10>();
    program.bindInputs(quantize10::InputBuffer(s.display10)).writeTo(output);
    s.display8 = output;
    s.displayOutput = output;
}

PHOTON_NODE(Quantize10, ());
} // namespace photon::post
