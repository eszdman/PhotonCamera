#include "../../android/RawProbe.hpp"
#include <stdexcept>
#include <vector>

namespace {
void require(bool ok) {
    if (!ok) throw std::runtime_error("RAW telemetry check failed");
}

void check(int bits) {
    using namespace photon::rawprobe;
    constexpr int w = 16, h = 8;
    const int row = w * bits / 8, stride = row + 13;
    // Nonzero crop origin, nonzero padding, no padding after the last active row.
    std::vector<uint8_t> plane(5 + (h - 1) * stride + row, 0xff), packed(h * row);
    auto* src = plane.data() + 5;
    for (int y = 0; y < h; ++y) {
        uint16_t line[w];
        for (int x = 0; x < w; ++x) line[x] = (1 << bits) - 1 - (y * w + x);
        require(photon::packCameraRaw(line, src + y * stride, w, bits));
        std::copy_n(src + y * stride, row, packed.data() + y * row);
    }
    Snapshots s;
    sample(src, w, h, stride, bits, s.data());
    sample(packed.data(), w, h, row, bits, s.data() + sites);
    const int starts[] = {2 * w + 4, 3 * w + 12, 6 * w + 4, 7 * w + 12};
    for (int i = 0; i < sites; ++i)
        require(s[i] == (1 << bits) - 1 - starts[i / 4] - i % 4);
    Burst burst;
    burst.add(s, packed.data(), w, h, bits);
    require(!burst.zeroSource && !burst.copyMismatch && !burst.changedBeforeMerge);
    s[0] ^= 1;
    burst.add(s, packed.data(), w, h, bits);
    require(burst.copyMismatch == 1 && !burst.changedBeforeMerge);
    s[0] ^= 1;
    packed[2 * row + bits / 2] ^= 1;
    burst.add(s, packed.data(), w, h, bits);
    require(burst.copyMismatch == 1 && burst.changedBeforeMerge == 1);
    std::fill(packed.begin(), packed.end(), 0);
    burst.add({}, packed.data(), w, h, bits);
    require(burst.frames == 4 && burst.zeroSource == 1 && burst.anchor[0] == s[0]);
    std::vector<uint16_t> output(w * h);
    output[starts[0]] = 0x3800;
    output[starts[2]] = 0x7e00;
    require(burst.summary(output.data(), w, h, bits).find("mergedPositive=1/16 nonFinite=1") != std::string::npos);
}
} // namespace

int main() {
    for (int bits : {10, 12, 14}) check(bits);
}
