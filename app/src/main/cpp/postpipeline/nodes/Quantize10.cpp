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
    const auto size = size_t(s.display10.size.x) * s.display10.size.y;
    auto output = std::static_pointer_cast<kp::TensorT<uint32_t>>(gpu::pooledDeviceWords(s.gpu, size));
    auto program = s.passes.useProgram<quantize10>();
    program.bindInputs(quantize10::InputBuffer(s.display10)).writeTo(Sdr{output, s.display10.size});
    s.display8 = {output, s.display10.size};
}

PHOTON_NODE(Quantize10, ());
} // namespace photon::post
