#include "raw_preview.hpp"
#include "photon_histogram.hpp"
#include "preview_stats.hpp"
#include "microPipeline/MicroPipeline.hpp"
#include "postpipeline/ExposureCurve.hpp"
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <limits>
#include <vector>

namespace {
using namespace photon::preview;
std::array<uint16_t, width * height * 4> rgba;

void check(bool ok, int line) {
    if (!ok) {
        std::cerr << "RAW preview check failed at line " << line << '\n';
        std::exit(1);
    }
}
#define CHECK(expr) check((expr), __LINE__)

void checkRgba8Stats() {
    static_assert(histogramWords == 768 && tileCount == 40 * 30);
    std::vector<uint8_t> bytes(1 + width * height * 4);
    auto* pixels = bytes.data() + 1; // No alignment or trailing padding required.
    std::array<uint32_t, 768> counts{};
    std::array<std::array<unsigned, 3>, 1200> sums{};
    for (int y = 0; y < height; ++y) for (int x = 0; x < width; ++x) {
        auto* pixel = pixels + 4 * (y * width + x);
        pixel[0] = uint8_t(x * 3 + y);
        pixel[1] = uint8_t(y * 5 + x * y);
        pixel[2] = uint8_t(x ^ y);
        pixel[3] = uint8_t(255 - x);
        const int index = (y / 8) * 40 + x / 8;
        if (index == 0) {
            // Sums just below, at and above a half-step. Split across rows.
            pixel[0] = x + 8 * y < 31;
            pixel[1] = 50 + (x + 8 * y < 32);
            pixel[2] = 201 + (x + 8 * y < 33);
        }
        if (index == 1199) pixel[0] = pixel[1] = pixel[2] = 255;
        for (int c = 0; c < 3; ++c) {
            ++counts[c * 256 + pixel[c]];
            sums[index][c] += pixel[c];
        }
    }
    constexpr uint32_t guard = 0xdeadbeef;
    std::array<uint32_t, 1969> out;
    out.fill(guard);
    for (int words : {767, 769, 1967, 1969}) CHECK(!rgba8Stats(pixels, out.data(), words));
    for (auto word : out) CHECK(word == guard);
    CHECK(rgba8Stats(pixels, out.data(), 768));
    CHECK(std::equal(counts.begin(), counts.end(), out.begin()));
    for (size_t i = 768; i < out.size(); ++i) CHECK(out[i] == guard);
    out.fill(guard);
    CHECK(rgba8Stats(pixels, out.data(), 1968));
    CHECK(std::equal(counts.begin(), counts.end(), out.begin()));
    CHECK(out[768] == 0x00ca3300 && out[1967] == 0x00ffffff && out[1968] == guard);
    for (size_t i = 0; i < sums.size(); ++i) {
        uint32_t expected = 0;
        for (int c = 0; c < 3; ++c)
            expected |= uint32_t(std::lround(sums[i][c] / 64.0)) << (8 * c);
        CHECK(out[768 + i] == expected);
    }
}

void checkGrid(int bits) {
    constexpr int w = 1284, h = 968;
    const int pixel = bits ? 0 : 3;
    const int active = bits ? w * bits / 8 : (w - 1) * pixel + 2;
    const int stride = active + 13;
    const int white = 1 << (bits ? bits - 1 : 15);
    // Misaligned start, padding between rows and no padding at the end.
    std::vector<uint8_t> bytes(1 + (h - 1) * stride + active, 0xff);
    Input in{bytes.data() + 1, bytes.size() - 1, w, h, stride, pixel, bits, 0,
             3, 5, w, h, {}, white};
    auto sample = [white](int x, int y) { return uint16_t((x * 173 + y * 67 + x * y) & (white - 1)); };
    for (int y = 0; y < h; ++y) {
        auto* row = bytes.data() + 1 + y * stride;
        uint16_t samples[w];
        for (int x = 0; x < w; ++x) {
            samples[x] = sample(x, y);
            if (!bits) std::memcpy(row + x * pixel, &samples[x], 2);
        }
        if (bits) CHECK(photon::packCameraRaw(samples, row, w, bits));
    }
    // Reference by sensor-site color, independent of the sampler's lane order.
    constexpr int colors[4][4] = {{0,1,1,2}, {1,0,2,1}, {1,2,0,1}, {2,1,1,0}};
    for (int cfa = 0; cfa < 4; ++cfa) {
        in.cfa = cfa;
        CHECK(prepare(in, rgba.data()));
        for (int y = 0; y < height; ++y) for (int x = 0; x < width; ++x) {
            int cx = in.left + int(std::round((x + .5) * (w - in.left) / width));
            int cy = in.top + int(std::round((y + .5) * (h - in.top) / height));
            float rgb[3]{};
            for (int j = cy - 1; j <= cy; ++j) for (int i = cx - 1; i <= cx; ++i) {
                const int site = 2 * (j % 2) + i % 2;
                rgb[colors[cfa][site]] += float(sample(i, j)) / white;
            }
            rgb[1] *= .5f;
            for (int c = 0; c < 3; ++c)
                CHECK(rgba[4 * (width * y + x) + c] == f32ToF16(rgb[c]));
        }
    }
    in.left = w - 2;
    in.top = h - 2;
    CHECK(prepare(in, rgba.data())); // Touch the very last pixel/group.
    --in.bytes;
    CHECK(!prepare(in, rgba.data()));
    ++in.bytes;
    in.rowBytes = active - 1;
    CHECK(!prepare(in, rgba.data()));
}

void checkLevels() {
    const uint16_t data[] = {0, 640, 736, 1100};
    Input in{reinterpret_cast<const uint8_t*>(data), sizeof(data), 2, 2, 4, 2, 0, 0,
             0, 0, 2, 2, {32.5f, 512.f, 640.f, 48.f}, 1024};
    CHECK(prepare(in, rgba.data()));
    for (size_t i = 0; i < rgba.size(); i += 4) {
        CHECK(rgba[i] == 0 && rgba[i + 1] == 0x3400 && rgba[i + 2] == 0x3c00);
    }
    // Preserve fractional black. Clip both greens independently before averaging.
    in.cfa = 1;
    in.black = {100, 256.5f, 448, 512};
    CHECK(prepare(in, rgba.data()));
    CHECK(rgba[0] == f32ToF16(383.5f / 767.5f) && rgba[1] == 0x3800 && rgba[2] == 0x3800);
}

void checkBounds() {
    uint8_t data[16]{};
    const Input valid{data, sizeof(data), 4, 2, 8, 2, 0, 0, 0, 0, 4, 2, {}, 1023};
    CHECK(!prepare(valid, nullptr));
    rgba.fill(0xaaaa);
    auto reject = [&](Input in) { CHECK(!prepare(in, rgba.data())); };
    Input in = valid; in.data = nullptr; reject(in);
    in = valid; in.cfa = -1; reject(in);
    in = valid; in.cfa = 4; reject(in);
    in = valid; in.white = 0; reject(in);
    in = valid; in.white = 65536; reject(in);
    in = valid; in.black[2] = -1; reject(in);
    in = valid; in.black[3] = 1023; reject(in);
    in = valid; in.black[0] = std::numeric_limits<float>::quiet_NaN(); reject(in);
    in = valid; in.left = -1; reject(in);
    in = valid; in.right = 5; reject(in);
    in = valid; in.top = 1; reject(in);
    in = valid; in.bottom = 3; reject(in);
    in = valid; in.right = std::numeric_limits<int>::min(); reject(in);
    in = valid; in.height = std::numeric_limits<int>::max(); reject(in);
    in = valid; in.pixelBytes = std::numeric_limits<int>::max(); reject(in);
    in = valid; in.pixelBytes = 1; reject(in);
    in = valid; in.rowBytes = -1; reject(in);
    in = valid; in.bits = 10; reject(in);
    in.pixelBytes = 0; in.bits = 11; reject(in);
    in.bits = 10; in.white = 1024; reject(in);
    in.white = 1023; in.width = 6; reject(in);
    for (auto word : rgba) CHECK(word == 0xaaaa);
}
void checkLensShading() {
    // Synthetic flat target with different per-channel vignetting and a black
    // border. Inverse of a piecewise bilinear 3x3 profile at each sensor site.
    constexpr int w = 1280, h = 960;
    float nodes[36];
    auto gain = [](float u, float v, int channel) {
        return 1.f + (.25f + .125f * channel) * (u + v + .5f * u * v);
    };
    for (int y = 0; y < 3; ++y) for (int x = 0; x < 3; ++x) for (int c = 0; c < 4; ++c)
        nodes[(y*3+x)*4+c] = gain(std::abs(x-1), std::abs(y-1), c);
    ShadingMap map{nodes, 3, 3, 8, 6, w-9, h-7};
    std::vector<float> grid(rgba.size());
    std::vector<uint16_t> raw(w*h);
    Input in{reinterpret_cast<const uint8_t*>(raw.data()), raw.size()*2, w,h,w*2,2,0,0,
             0,0,w,h, {64,64,64,64}, 32832, grid.data()};
    for (int cfa = 0; cfa < 4; ++cfa) {
        in.cfa = cfa;
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            int site = (x & 1) + 2 * (y & 1);
            int channel = site == cfa ? 0 : site == (cfa ^ 3) ? 3 : 1 + (y & 1);
            float u = std::min(1.f, std::abs(2.f * x - (w-1)) / (w-17));
            float v = std::min(1.f, std::abs(2.f * y - (h-1)) / (h-13));
            raw[y*w+x] = 64 + std::lround(8192.f / gain(u, v, channel));
        }
        for (bool zoom : {false, true}) {
            in.left = zoom ? 113 : 0; in.top = zoom ? 71 : 0;
            in.right = zoom ? 753 : w; in.bottom = zoom ? 551 : h;
            CHECK(prepareShading(map, cfa, in.left, in.top, in.right, in.bottom, grid.data()));
            CHECK(prepare(in, rgba.data()));
            for (size_t i = 0; i < rgba.size(); ++i) if (i % 4 != 3)
                CHECK(rgba[i] == f32ToF16(.25f));
        }
    }
    float constant[] = {2, 3, 4, 5};
    map = {constant, 1, 1, 0, 0, 1, 1};
    CHECK(prepareShading(map, 2, 0, 0, 2, 2, grid.data()));
    CHECK(grid[0] == 2 && grid[1] == 4 && grid[2] == 5 && grid[3] == 3);
    constant[0] = std::numeric_limits<float>::quiet_NaN();
    CHECK(!prepareShading(map, 0, 0, 0, 2, 2, grid.data()));
    map.gains = nullptr;
    CHECK(!prepareShading(map, 0, 0, 0, 2, 2, grid.data()));
}

void checkDevelopment() {
    using namespace photon::histogram;
    photon::microPipeline::Frame tone{{2,0,0, 0,1,0, 0,0,4}, {2,1,4}, 1,0,0};
    photon::microPipeline::MicroPipeline pipeline;
    // Isolate WB, tone and exposure equations from display-stage local contrast.
    pipeline.loadTunables({{"pref_tunable_locallaplacian2_enabled", "false"}});
    const auto& exposure = pipeline.response();
    std::array<uint32_t, 768> counts{};
    std::vector<uint8_t> pixels(rgba.size() + 4, 17);
    auto render = [&]() {
        CHECK(preview16f(rgba.data(), width, height, width * 8, counts.data()) == 0);
        auto original = counts;
        CHECK(pipeline.develop(rgba.data(), tone, pixels.data()) == 0);
        CHECK(counts == original && pixels[rgba.size()] == 17);
    };
    // Unbalanced ramp becomes neutral after one (not two) WB operations.
    for (size_t i = 0; i < rgba.size(); i += 4) {
        float v = float(i / 4 % width) / (width - 1);
        for (int c = 0; c < 3; ++c) rgba[i+c] = f32ToF16(v / tone.gains[c]);
        rgba[i+3] = 0;
    }
    const auto original = rgba;
    render();
    CHECK(original == rgba && pixels[0] == 0 && pixels[rgba.size()-2] > 150);
    for (size_t i = 0; i < rgba.size(); i += 4) {
        CHECK(pixels[i] == pixels[i+1] && pixels[i] == pixels[i+2] && pixels[i+3] == 255);
        if ((i / 4) % width) CHECK(pixels[i] >= pixels[i-4]);
    }
    const auto bright = exposure;
    const auto brightPixels = pixels;
    rgba.fill(0);
    rgba[0] = f32ToF16(.05f);
    render();
    CHECK(pixels[0] > 0 && pixels[1] == 0 && pixels[2] == 0 && pixels[4] == 0);
    const auto dark = exposure;
    CHECK(dark[80] > bright[80]);
    tone.saturation = 0;
    render();
    CHECK(pixels[0] == pixels[1] && pixels[1] == pixels[2]);
    CHECK(dark == exposure);
    rgba = original;
    tone.saturation = 1;
    render();
    CHECK(exposure == bright && pixels == brightPixels);
    tone.matrix[0] = std::numeric_limits<float>::quiet_NaN();
    CHECK(pipeline.develop(rgba.data(), tone, pixels.data()) != 0);
}
// A bright light over dark walls: compare with the actual post histogram and
// shader's SDR equations, using representable powers of two for WB and lens gain.
void checkGlobalTone() {
    using namespace photon::histogram;
    namespace post = photon::post;
    photon::microPipeline::Frame tone{{2,0,0, 0,1,0, 0,0,4}, {2,1,4}, 1,0,0};
    photon::microPipeline::MicroPipeline pipeline;
    const auto& response = pipeline.response();
    std::vector<uint8_t> out(rgba.size());
    std::vector<uint16_t> balanced(rgba.size());
    auto value = [](int x) { return x < 260 ? (x % 32) / 512.f : x < 316 ? .25f : 1.f; };
    for (int i = 0; i < width * height; ++i) {
        float v = value(i % width), gain = (i / width) % 2 ? 2.f : 1.f;
        for (int c = 0; c < 3; ++c) {
            rgba[4*i+c] = f32ToF16(v * gain / tone.gains[c]);
            balanced[4*i+c] = f32ToF16(v);
        }
        rgba[4*i+3] = f32ToF16(gain);
    }
    for (int mode : {0, 1, 2}) {
        photon::tuning::Preferences prefs{{"pref_tunable_postpipeline_tonepipeline",
                                            mode == 0 ? "curve" : mode == 1 ? "new" : "off"}};
        prefs["pref_tunable_locallaplacian2_enabled"] = "false"; // Global tone only.
        post::settings::AutoExposureCurve ae;
        if (mode == 1) {
            prefs["pref_tunable_autoexposurecurve_histsize"] = "512";
            prefs["pref_tunable_autoexposurecurve_target"] = "105";
            prefs["pref_tunable_autoexposurecurve_highlightcompression"] = "false";
            ae.histSize = 512;
            ae.target = 105;
            ae.highlightCompression = false;
            tone.variance = .0004f;
        }
        pipeline.loadTunables(prefs);
        // First frame after reload must use only the new response.
        CHECK(pipeline.develop(rgba.data(), tone, out.data()) == 0);
        auto extent = post::exposure::channelExtent({.5f,1,.25f});
        std::vector<uint32_t> hist(3 * ae.histSize);
        CHECK(rgba16f(balanced.data(), width, height, width * 8, ae.histSize,
                      {1/extent[0],1/extent[1],1/extent[2]}, 0, hist.data()) == 0);
        std::vector<float> mapped(hist.size());
        float white = 1;
        std::array<float, 1024> curve{};
        post::exposure::build(ae, hist, extent, std::max(1e-20, double(tone.variance)), white,
                              mapped, [&](int i, float v) { curve[i] = v; });
        if (mode != 2) {
            CHECK(response[1024] == white);
            for (int i = 0; i < 1024; ++i) CHECK(std::abs(response[i] - curve[i]) < 1e-6f);
        }
        for (int i = 0; i < width * height; ++i) {
            float v = value(i % width), g = (i / width) % 2 ? 2.f : 1.f;
            if (mode != 2) {
                v /= white;
                float pos = std::clamp(v * 1024 - .5f, 0.f, 1023.f);
                int index = std::min(int(pos), 1022);
                float response = post::exposure::mix(curve[index], curve[index+1], pos-index);
                v = std::clamp(v / (v + .001f) * response, 0.f, 1.f);
                v = post::exposure::encode(post::exposure::reinhard(v * g, g));
                if (mode == 0) {
                    v = -v*v*v + 1.5f*v*v + .5f*v;
                    v = post::exposure::mix(-1.333f*v*v*v + 2.125f*v*v, v, std::min(.8f*v+.55f, 1.f));
                }
            }
            for (int c = 0; c < 3; ++c) CHECK(std::abs(out[4*i+c] - std::lround(255*v)) <= 1);
            CHECK(out[4*i+3] == 255);
        }
    }
}
// Neutral light crosses the sensor white point in both directions. Green
// saturates first; neither the CCM nor metering may see extra R/B headroom.
void checkWhiteClip() {
    using namespace photon::histogram;
    using namespace photon::microPipeline;
    Frame tone{{3,-.375f,-.5f, -.5f,1.5f,-1, -.25f,-.375f,6}, {2,1,4}, 1,0,0};
    MicroPipeline actual, reference;
    std::vector<uint16_t> limited(rgba.size());
    std::vector<uint8_t> out(rgba.size()), expected(rgba.size());
    for (auto mode : {"curve", "new", "off"}) {
        photon::tuning::Preferences prefs{{"pref_tunable_postpipeline_tonepipeline", mode},
                                         {"pref_tunable_locallaplacian2_enabled", "false"}};
        actual.loadTunables(prefs);
        reference.loadTunables(prefs);
        for (float light : {.5f, 1.f, 1.25f, 2.f, 4.f, 1.5f, .875f}) {
            for (int i = 0; i < width * height; ++i) {
                int x = i % width;
                float lens = i / width < height/2 ? 1.f : 2.f;
                // Dark surround, neutral lamp, real magenta, then red-only clipping.
                float v = x < 256 ? light / 32 : light;
                for (int c = 0; c < 3; ++c) {
                    float level = x < 304 ? v : x < 312 ? (c == 1 ? .125f : .75f) : (c == 0 ? light : .25f);
                    float value = std::min(1.f, level / tone.gains[c]);
                    rgba[4*i+c] = f32ToF16(value * lens);
                    limited[4*i+c] = f32ToF16(std::min(value, 1.f / tone.gains[c]) * lens);
                }
                rgba[4*i+3] = limited[4*i+3] = f32ToF16(lens);
            }
            CHECK(actual.develop(rgba.data(), tone, out.data()) == 0);
            CHECK(reference.develop(limited.data(), tone, expected.data()) == 0);
            for (int i : {280, 280 + width * height/2}) {
                CHECK(out[4*i] == out[4*i+1] && out[4*i] == out[4*i+2]);
            }
            CHECK(out[4*308] > out[4*308+1] && out[4*308+2] > out[4*308+1]);
            CHECK(out == expected);
            CHECK(actual.response() == reference.response());
        }
    }
}

void checkTunables() {
    using Mode = photon::post::settings::PostPipeline::TonePipeline;
    photon::microPipeline::MicroPipeline first, second;
    first.loadTunables({{"pref_tunable_postpipeline_tonepipeline", "new"},
                        {"pref_tunable_initial_tonemix", "0.625"},
                        {"pref_tunable_initial_postlut", "a filename.png"},
                        {"pref_tunable_moderninitial_highlightrange", "2.5"},
                        {"pref_tunable_autoexposurecurve_enablewp", "0"},
                        {"pref_tunable_autoexposurecurve_histsize", "512"},
                        {"pref_tunable_unknown_unused", "bad"}});
    const auto& current = first.settings();
    CHECK(current.graph.tonePipeline == Mode::modern && !current.exposure.enableWP);
    CHECK(current.initial.toneMix == .625f && current.initial.postlut == "a filename.png");
    CHECK(current.modern.highlightRange == 2.5f && current.exposure.histSize == 512);
    CHECK(second.settings().graph.tonePipeline == Mode::curve && second.settings().exposure.enableWP);
    for (const char* bad : {"invalid", "512oops", "99999"}) {
        bool rejected = false;
        try {
            first.loadTunables({{"pref_tunable_postpipeline_tonepipeline", "off"},
                                {"pref_tunable_autoexposurecurve_histsize", bad}});
        } catch (const std::invalid_argument&) { rejected = true; }
        CHECK(rejected && current.graph.tonePipeline == Mode::modern && current.exposure.histSize == 512);
    }
    first.loadTunables({{"pref_tunable_postpipeline_tonepipeline", "retired"}});
    CHECK(current.graph.tonePipeline == Mode::curve && current.initial.postlut.empty());
    CHECK(current.exposure.histSize == second.settings().exposure.histSize && current.exposure.enableWP);
}
} // namespace

int main() {
    checkRgba8Stats();
    checkTunables();
    for (int bits : {0, 10, 12, 14}) checkGrid(bits);
    checkLevels();
    checkBounds();
    checkLensShading();
    checkDevelopment();
    checkGlobalTone();
    checkWhiteClip();
}
