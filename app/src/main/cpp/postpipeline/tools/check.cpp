//
// Created by eszdman on 21.11.2026.
//

#include "PostGraph.hpp"
#include "ExposureCurve.hpp"
#include "framework/CaptureTimings.hpp"
#include "photon_histogram.hpp"
#include "postpipeline/nodes/Histogram.hpp"
#include "Burst.hpp"
#include "halfConvert.h"
#include "remap_packed.hpp"
#include "down_luma.hpp"
#include "convdiff.hpp"
#include "kernel_pyramid_predict.hpp"
#include "shaders/PreparePipelines.hpp"
#include <algorithm>
#include <cmath>
#include <iostream>
#include <random>
#include <stdexcept>
#include <string_view>

using namespace photon::post;
using Graph = settings::PostPipeline;
using photon::esd4d::halfValue;
namespace {
void require(bool ok, const char* reason) {
    if (!ok) throw std::runtime_error(reason);
}

void checkStorageLimits() {
    // Adreno 740 limits from the failing full-resolution replay.
    vk::PhysicalDeviceLimits limits{};
    limits.maxStorageBufferRange = 128u << 20;
    limits.maxImageDimension2D = 16384;
    constexpr Size full{8192, 6144};
    require(fitsPostImage(limits, full), "Full post image incorrectly limited by storage buffer range");
    require(fitsPostImage(limits, {16384, 1}), "Maximum image extent rejected");
    require(!fitsPostImage(limits, {1, 16385}), "Image exceeding the dimension limit accepted");
    require(!fitsPostImage(limits, {0, 1}), "Empty image extent accepted");
}

void checkHostReadback(photon::gpu::ComputeContext& context) {
    using Memory = kp::Memory::MemoryTypes;
    using Access = vk::AccessFlagBits;
    using Stage = vk::PipelineStageFlagBits;
    auto& gpu = context.device();
    // Odd length exercises non-coherent allocations with a partial final atom.
    const std::vector<uint32_t> expected(257, 0x1234abcdu);
    auto src = gpu.tensorT<uint32_t>(expected, Memory::eDevice);
    auto dst = gpu.tensorT<uint32_t>(expected.size(), Memory::eHostRead);
    gpu.sequence()->record<kp::OpSyncDevice>(Resources{src})->eval();
    // OpCopy must not replace the GPU result with the now-stale staging data.
    src->data()[0] = 0;
    auto seq = gpu.sequence();
    seq->record<kp::OpMemoryBarrier>(Resources{src}, Access::eTransferWrite, Access::eTransferRead,
                                    Stage::eTransfer, Stage::eTransfer);
    seq->record<kp::OpCopy>(Resources{src, dst});
    seq->record<kp::OpMemoryBarrier>(Resources{dst}, Access::eTransferWrite, Access::eHostRead,
                                    Stage::eTransfer, Stage::eHost)->eval();
    require(dst->vector() == expected, "Readback did not preserve the GPU result");
}

void checkRemapSampler(photon::gpu::ComputeContext& context) {
    constexpr Size lutSize{4, 24};
    const std::vector<float> input{0.f, .125f, .25f, .375f, .5f, .875f, 1.f};
    const Size size{int(input.size()), 1};
    std::vector<float> texels;
    for (int y = 0; y < lutSize.y; ++y)
        for (int x = 0; x < lutSize.x; ++x)
            texels.push_back(y / 16.f + x / 8.f);
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    LinearSettings settings;
    PostState state{gpu, *seq, size, settings, {}, {}, {}};
    auto image = state.uploadSampledR32f(texels, lutSize);
    require(image.image->dataType() == kp::Memory::DataTypes::eFloat && image.image->getNumChannels() == 1,
            "LLF remap LUT must retain FP32 precision");
    const auto src = state.uploadPacked(input.data(), size);
    const auto dst = state.rgba({size.x * (lutSize.y / 4), 1});
    using Pass = shaders::remap_packed;
    Pass::Parameters params;
    params.columnSize = size;
    params.lutTexel = 1.f / lutSize.x;
    state.passes.dispatch(params, Pass::InputBuffer(src), Pass::RemapLut(image), Pass::Output(dst));
    auto host = gpu.tensorT<uint16_t>(4 * dst.size.x, kp::Memory::MemoryTypes::eHost);
    seq->record<kp::OpMemoryBarrier>(Resources{dst.memory}, vk::AccessFlagBits::eShaderWrite,
        vk::AccessFlagBits::eTransferRead, vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eTransfer);
    seq->record<kp::OpCopy>(Resources{dst.memory, host});
    seq->record<kp::OpMemoryBarrier>(Resources{host}, vk::AccessFlagBits::eTransferWrite,
        vk::AccessFlagBits::eHostRead, vk::PipelineStageFlagBits::eTransfer, vk::PipelineStageFlagBits::eHost)->eval();
    for (int row = 0; row < lutSize.y; ++row)
        for (int x = 0; x < size.x; ++x) {
            float tap = input[x] * (lutSize.x - 1);
            float expected = row / 16.f + tap / 8.f;
            // A row center (row + 0.5) / 24 may round in normalized coordinates.
            const float value = halfValue(host->data()[4 * ((row / 4) * size.x + x) + row % 4]);
            if (!(std::abs(value - expected) < 1e-6f))
                throw std::runtime_error("Remap LUT row " + std::to_string(row) + ", column " +
                                         std::to_string(x) + ": expected " + std::to_string(expected) +
                                         ", got " + std::to_string(value));
        }
}

void checkContextSampling(photon::gpu::ComputeContext& context) {
    // All prediction taps around (3,3) are 1/4; the center impulse is 1/2.
    // The context sample is 3/8 of the way across each axis of the 2x2 grid.
    constexpr Size size{8, 8};
    constexpr int center = 3 * size.x + 3;
    RgbaImage source{size, std::vector<uint32_t>(size.x * size.y * 2, 0x34003400u)};
    source.pixels[2 * center] = source.pixels[2 * center + 1] = 0x38003800u;
    const float evidence = .375f * (.5f + .25f);
    const float odds = std::pow(evidence / .31f, 4.f), support = odds / (1.f + odds);
    const float wide = 2.f * (1.f - support) / (1.f + 8.f * support);
    constexpr float keep = 1.f / (1.f + 2.f * 2.f * 2.f); // scaled residual = 2
    const float expected = .25f + .25f * (keep + support * support * (1.f / (1.f + wide * wide) - keep));
    auto& gpu = context.device();
    for (bool preferLinear : {false, true}) {
        auto seq = gpu.sequence();
        LinearSettings settings;
        PostState state{gpu, *seq, size, settings, {}, {}, {}};
        auto src = state.uploadRgba(source), map = state.uploadRgba({{1, 1}, {0x3c003c00u, 0u}});
        auto grid = state.fullFloat({2, 2}, preferLinear);
        auto data = gpu.tensorT<float>(std::vector<float>{0.f, .5f, .25f, .75f}, kp::Memory::MemoryTypes::eHost);
        seq->record<kp::OpCopy>(Resources{data, grid.memory});
        const bool hardware = grid.memory->usesLinearFiltering();
        require(hardware == (preferLinear && postImageReport(gpu).find("r32fLinear=1") != std::string::npos),
                "R32F sampler did not match device capabilities");
        auto dst = state.rgba(size);
        using Pass = shaders::kernel_pyramid_predict;
        auto pass = state.passes.useProgram<Pass>();
        pass.setVar(Pass::NoiseModel, {0.f, 1.f / 256.f});
        pass.setVar(Pass::MapOrigin, {0.f, 0.f});
        pass.setVar(Pass::MapExtent, {8.f, 8.f});
        pass.setVar(Pass::ContextLinear, int32_t(hardware));
        pass.bindInputs(Pass::Source(src), Pass::KernelsMap(map), Pass::Context(grid)).writeTo(dst);
        auto pixels = state.readbackRgba(dst);
        const float actual = halfValue(uint16_t(pixels[2 * center]));
        if (!(std::abs(actual - expected) < .0005f))
            throw std::runtime_error(std::string("R32F context interpolation (") + (hardware ? "hardware" : "gather") +
                                     "): expected " + std::to_string(expected) + ", got " + std::to_string(actual));
    }
}

void checkPackedBayer2Float(photon::gpu::ComputeContext& context) {
    // Known source shifts and colour origins for the scalar Bayer2Float convention.
    // With pattern 2, the first padding lane would read the last valid input if not masked.
    constexpr struct {
        int width, pattern;
        Size offset;
        bool quad;
        Size sourceShift, colorOrigin;
    } cases[] = {
        {36, 0, {0, 0}, false, {0, 0}, {0, 0}},
        {38, 1, {0, 1}, false, {1, -1}, {0, 1}},
        {38, 2, {1, 0}, false, {-1, 1}, {1, 0}},
        {38, 3, {1, 1}, true, {2, 2}, {0, 0}},
    };
    for (const auto& test : cases) {
        const Size size{test.width, 10}, packed{(size.x + 3) / 4, size.y};
        std::vector<uint16_t> raw(size.x * size.y);
        // Unique, exactly representable samples; channel gains stay below clipping.
        for (size_t i = 0; i < raw.size(); ++i) raw[i] = f32ToF16((i + 1) / 2048.f);
        BayerSettings sensor; // Neutral 1x1 gain map.
        sensor.cfaPattern = test.pattern;
        sensor.hlInpaintOpposed = false;
        LinearSettings settings;
        settings.demosaicing = test.quad ? Demosaicing::quad : Demosaicing::tca3fast;
        settings.whitePoint = {.25f, .5f, 1.f};
        auto& gpu = context.device();
        auto seq = gpu.sequence();
        PostState s{gpu, *seq, size, settings, {}, {}, {}};
        s.mergedBayer = s.uploadPacked(raw.data(), size);
        PostGraph graph;
        graph.add(node::Bayer2Float, sensor, test.offset);
        graph.runAll(s);
        const auto& image = s.cfa.memory;
        require(image && s.cfa.size.x == size.x && s.cfa.size.y == size.y, "Lost logical Bayer extent");
        require(image->getX() == unsigned(packed.x) && image->getY() == unsigned(packed.y) &&
                image->getNumChannels() == 4 && image->dataType() == kp::Memory::DataTypes::eUnsignedShort,
                "Bayer2Float must store four horizontal samples per RGBA16F texel");
        const auto words = s.readbackRgba({image, packed});
        const int step = test.quad ? 2 : 1;
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < packed.x * 4; ++x) {
            const auto word = words[2 * (y * packed.x + x / 4) + (x % 4) / 2];
            const auto lane = uint16_t(word >> (16 * (x & 1)));
            const int sx = x + test.sourceShift.x, sy = y + test.sourceShift.y;
            uint16_t expected = 0;
            if (x < size.x && sx >= 0 && sx < size.x && sy >= 0 && sy < size.y) {
                const int color = (((x - test.colorOrigin.x) / step) & 1) + (((y - test.colorOrigin.y) / step) & 1);
                expected = f32ToF16(halfValue(raw[sy * size.x + sx]) / settings.whitePoint[color]);
            }
            if (lane != expected)
                throw std::runtime_error("Bayer2Float pattern " + std::to_string(test.pattern) + " mismatch at " +
                                         std::to_string(x) + "," + std::to_string(y));
        }
    }
}

void checkRecoveredExposure() {
    settings::AutoExposureCurve t;
    const int n = t.histSize;
    const std::array<float, 3> extent{2.f, 2.f, 2.f};
    std::vector<uint32_t> hist(3 * n);
    std::vector<float> scratch(3 * n);
    for (int c = 0; c < 3; ++c) {
        hist[c * n + n / 4] = 96000; // Bright frame, AE gain below one.
        hist[c * n + 3 * n / 4] = 4000; // Textured snow at 1.5.
    }
    auto build = [&](bool recovered, float& white) {
        std::array<float, 1024> lut{};
        white = 1.f;
        exposure::build(t, hist, extent, 1e-6, white, scratch,
                        [&](int i, float v) { lut[i] = v; }, recovered);
        return lut;
    };
    float oldWhite, white;
    auto baseline = build(false, oldWhite);
    auto lut = build(true, white);
    require(white > 1.5f && white <= 2.f && std::is_sorted(lut.begin(), lut.end()),
            "Recovered highlight LUT does not span the bright scene");
    auto sample = [&](float x) { return lut[int(x / white * 1023)]; };
    require(sample(1.45f) - sample(1.05f) > .1f && sample(1.45f) < 1.f,
            "Recovered green collapsed to display white");
    require(std::abs(sample(.25f) - baseline[int(.25f / oldWhite * 1023)]) < .003f,
            "Highlight extension changed midtone exposure");
    t.highlightCompression = false;
    auto disabled = build(false, oldWhite);
    require(build(true, white) == disabled && white == oldWhite, "Highlight compression toggle ignored");
    t.highlightCompression = true;
    hist[n + 3 * n / 4] = 1;
    baseline = build(false, oldWhite);
    require(build(true, white) == baseline && white == oldWhite, "One bright green sample changed exposure");
}

void checkConstrainedBayer2Float(photon::gpu::ComputeContext& context) {
    constexpr Size size{70, 38}, packed = packedExtent(size); // Partial packed texel and 8x8 context tile.
    constexpr struct {
        int pattern;
        Size offset;
        bool highlight, enabled;
        float plateau = 1.f;
    } cases[] = {
        {0, {0, 0}, true, true}, {1, {0, 1}, true, true}, {2, {1, 0}, true, true}, {3, {0, 0}, true, true},
        {0, {0, 0}, true, false}, {0, {0, 0}, false, true},
        // BGGR burst: highlights plateaued one FP16 step below 1 after merging.
        {3, {0, 0}, true, true, .99951171875f},
    };
    for (const auto& test : cases) {
        const Size phase{test.pattern % 2, test.pattern / 2};
        constexpr float background[] = {.375f, .5f, .25f, .375f};
        const float highlight[] = {.75f, test.plateau, test.plateau, test.plateau};
        std::vector<uint16_t> raw(size.x * size.y);
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
            const int u = x - phase.x, v = y - phase.y;
            const bool lit = test.highlight && u >= 20 && u < 44 && v >= 10 && v < 26;
            raw[y * size.x + x] = f32ToF16((lit ? highlight : background)[(u & 1) + 2 * (v & 1)]);
        }
        // Even near the rail, retain measured green when neither site clipped.
        raw[(4 + phase.y) * size.x + 5 + phase.x] = f32ToF16(.96875f);
        // Unspent red outside the old 3x3 mask grid: without the patch Opposed clamped this to 1.
        raw[(36 + phase.y) * size.x + 68 + phase.x] = f32ToF16(.75f);
        BayerSettings sensor;
        sensor.cfaPattern = test.pattern;
        if (!test.enabled) sensor.hlInpaintOpposed = false; // Exercise defaults otherwise.
        LinearSettings settings;
        settings.whitePoint = {.5f, 1.f, .75f};
        auto& gpu = context.device();
        auto seq = gpu.sequence();
        PostState s{gpu, *seq, size, settings, {}, {}, {}};
        s.mergedBayer = s.uploadPacked(raw.data(), size);
        PostGraph graph;
        graph.add(node::Bayer2Float, sensor, test.offset);
        graph.runAll(s);
        const auto words = s.readbackRgba({s.cfa.memory, packed});
        auto sample = [&](int x, int y) {
            return halfValue(uint16_t(words[2 * packed.x * y + x / 2] >> (16 * (x & 1))));
        };
        auto expect = [&](int u, int v, float expected) {
            const float value = sample(u + test.offset.x, v + test.offset.y);
            if (!(std::abs(value - expected) < .003f))
                throw std::runtime_error("Constrained Bayer2Float pattern " + std::to_string(test.pattern) + " at " +
                    std::to_string(u) + "," + std::to_string(v) + ": expected " + std::to_string(expected) +
                    ", got " + std::to_string(value));
        };
        expect(5, 4, .96875f);
        expect(68, 36, test.enabled ? 1.5f : 1.f);
        expect(19, 10, .5f);
        expect(18, 11, .25f);
        if (test.highlight) {
            // hue_adaptive.predict, patch [5:13,10:22] with replicated partial tiles.
            // Probe both the interior and the corner where edge confidence differs.
            expect(32, 16, test.enabled ? 1.5f : 1.f);
            expect(33, 16, test.enabled ? 1.495662f : 1.f);
            expect(32, 17, test.enabled ? 1.495662f : 1.f);
            expect(33, 17, test.enabled ? 1.531990f : 1.f);
            expect(21, 10, test.enabled ? 1.461913f : 1.f);
            expect(21, 11, test.enabled ? 1.505783f : 1.f);
        }
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < packed.x * 4; ++x) {
            const int sx = x - test.offset.x + phase.x, sy = y - test.offset.y + phase.y;
            if (x >= size.x || sx < 0 || sx >= size.x || sy < 0 || sy >= size.y)
                require(sample(x, y) == 0.f, "Constrained Bayer2Float nonzero border or padding");
        }
    }

    // Independent linear RGGB references from the adaptive model. Include a
    // blue-only witness (Samsung), green-only witnesses, a lone saturated red
    // with weak partners, and a warm wall where both greens reach the rail.
    constexpr struct {
        std::array<float, 3> white;
        std::array<float, 4> input, expected;
    } adaptiveCases[] = {
        {{.70703125f, 1.f, .3125f}, {1.f, 1.f, 1.f, .75f}, {2.365417f, 2.366402f, 2.366402f, 2.4f}},
        {{1.f, .38f, .79f}, {1.f, .61f, .61f, 1.f}, {1.563653f, 1.605263f, 1.605263f, 1.657892f}},
        {{1.f, .38f, .79f}, {1.f, .19f, .19f, .175f}, {1.035f, .5f, .5f, .221519f}},
        {{.70703125f, 1.f, .3125f}, {.875f, 1.f, 1.f, .375f}, {1.237569f, 1.218785f, 1.218785f, 1.2f}},
    };
    for (const auto& test : adaptiveCases) {
        LinearSettings linear;
        linear.whitePoint = {test.white[0], test.white[1], test.white[2]};
        std::vector<uint16_t> sites(size.x * size.y);
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x)
            sites[y * size.x + x] = f32ToF16(test.input[(x & 1) + 2 * (y & 1)]);
        auto& gpu = context.device();
        auto seq = gpu.sequence();
        PostState state{gpu, *seq, size, linear, {}, {}, {}};
        state.mergedBayer = state.uploadPacked(sites.data(), size);
        BayerSettings bayer;
        PostGraph graph;
        graph.add(node::Bayer2Float, bayer, Size{});
        graph.runAll(state);
        const auto pixels = state.readbackRgba({state.cfa.memory, packed});
        for (int c = 0; c < 4; ++c) {
            const auto word = pixels[2 * packed.x * (16 + c / 2) + 16];
            const float value = halfValue(uint16_t(word >> (16 * (c & 1))));
            if (!(std::abs(value - test.expected[c]) < .003f))
                throw std::runtime_error("Adaptive Constrained plateau channel " + std::to_string(c) +
                    ": expected " + std::to_string(test.expected[c]) + ", got " + std::to_string(value));
        }
    }

    // At an overexposed lamp rim B rises sharply across the green pair.
    // The green between a dark and a bright B should follow the local slope,
    // not the other green on the bright side. Transposing swaps the two.
    for (bool transpose : {false, true}) {
        constexpr float edge[][4] = {{.53f, .68f, .68f, .17f}, {.91f, 1.f, 1.f, .625f},
                                     {1.f, 1.f, 1.f, .925f}, {1.f, 1.f, 1.f, 1.f}};
        std::vector<uint16_t> sites(size.x * size.y);
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
            const int distance = transpose ? y / 2 - 8 : x / 2 - 16;
            sites[y * size.x + x] = f32ToF16(edge[std::clamp(distance + 1, 0, 3)][(x & 1) + 2 * (y & 1)]);
        }
        LinearSettings linear;
        linear.whitePoint = {.70703125f, 1.f, .3125f};
        BayerSettings bayer;
        auto& gpu = context.device();
        auto seq = gpu.sequence();
        PostState state{gpu, *seq, size, linear, {}, {}, {}};
        state.mergedBayer = state.uploadPacked(sites.data(), size);
        PostGraph graph;
        graph.add(node::Bayer2Float, bayer, Size{});
        graph.runAll(state);
        const auto pixels = state.readbackRgba({state.cfa.memory, packed});
        const float gr = halfValue(uint16_t(pixels[2 * packed.x * 16 + 16] >> 16));
        const float gb = halfValue(uint16_t(pixels[2 * packed.x * 17 + 16]));
        require(std::abs((transpose ? gr : gb) - 1.26f) < .01f && (transpose ? gb : gr) > 1.65f,
                "Adaptive Constrained lost the green phase gradient at a blue-last rim");
    }

    // Coloured LED plateaus: a weak unspent partner rules out an abrupt
    // rise toward neutral when the two green sites reach the sensor rail.
    for (const auto& light : {std::array<float, 4>{.28f, 1.f, 1.f, .93f},
                              std::array<float, 4>{1.f, 1.f, 1.f, .18f}}) {
        LinearSettings linear;
        linear.whitePoint = {.425f, 1.f, .60f};
        BayerSettings bayer;
        bayer.cfaPattern = 3;
        std::vector<uint16_t> sites(size.x * size.y);
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x)
            sites[y * size.x + x] = f32ToF16(light[3 - (x & 1) - 2 * (y & 1)]);
        auto& device = context.device();
        auto sequence = device.sequence();
        PostState state{device, *sequence, size, linear, {}, {}, {}};
        state.mergedBayer = state.uploadPacked(sites.data(), size);
        PostGraph test;
        test.add(node::Bayer2Float, bayer, Size{});
        test.runAll(state);
        const auto pixels = state.readbackRgba({state.cfa.memory, packed});
        const uint32_t top = pixels[2 * packed.x * 16 + 16];
        const uint32_t bottom = pixels[2 * packed.x * 17 + 16];
        for (auto green : {halfValue(uint16_t(top >> 16)), halfValue(uint16_t(bottom))})
            require(green >= 1.f && green < 1.04f, "Constrained false green plateau under coloured light");
        require(std::abs(halfValue(uint16_t(top)) - light[0] / .425f) < .003f &&
                std::abs(halfValue(uint16_t(bottom >> 16)) - light[3] / .60f) < .003f,
                "Constrained changed measured LED colour");
    }

    // Bright horizontal ramp: Gr is one photosite to the right of Gb.
    // Both greens clipped, but the red and blue planes still measure the slope.
    {
        LinearSettings linear;
        linear.whitePoint = {.5f, 1.f, .5f};
        BayerSettings bayer;
        std::vector<uint16_t> ramp(size.x * size.y);
        for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
            const float value = std::clamp(1.25f + (x - 32) * .125f, 1.f, 1.625f);
            ramp[y * size.x + x] = f32ToF16((x ^ y) & 1 ? 1.f : .5f * value);
        }
        auto& device = context.device();
        auto sequence = device.sequence();
        PostState state{device, *sequence, size, linear, {}, {}, {}};
        state.mergedBayer = state.uploadPacked(ramp.data(), size);
        PostGraph test;
        test.add(node::Bayer2Float, bayer, Size{});
        test.runAll(state);
        const auto pixels = state.readbackRgba({state.cfa.memory, packed});
        const float gr = halfValue(uint16_t(pixels[2 * packed.x * 16 + 16] >> 16));
        const float gb = halfValue(uint16_t(pixels[2 * packed.x * 17 + 16]));
        require(std::abs(gr - 1.375f) < .003f && std::abs(gb - 1.25f) < .003f,
                "Constrained lost phase detail on clipped green ramp");
    }

    // All sites spent at a custom sensor rail: a neutral endpoint before lens shading.
    // Different green gains must be averaged, then the RGB mean normalized exactly once.
    BayerSettings sensor;
    sensor.hlClip = .5f;
    sensor.gainMap = {0x41004200, 0x3c003e00}; // (3, 2.5, 1.5, 1) -> (1.5, 1, .5)
    LinearSettings settings;
    settings.whitePoint = {.5f, 1.f, .75f};
    std::vector<uint16_t> raw(size.x * size.y, f32ToF16(sensor.hlClip));
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    PostState s{gpu, *seq, size, settings, {}, {}, {}};
    s.mergedBayer = s.uploadPacked(raw.data(), size);
    PostGraph graph;
    graph.add(node::Bayer2Float, sensor, Size{});
    graph.runAll(s);
    const auto words = s.readbackRgba({s.cfa.memory, packed});
    require(words[0] == 0x3c003e00 && words[2 * packed.x] == 0x38003c00,
            "Constrained Bayer2Float sensor rail or lens shading mismatch");
}

void checkKernelBayerRepair(photon::gpu::ComputeContext& context) {
    constexpr Size size{70, 18}; // Cross a 64-site workgroup and end on a partial texel.
    std::vector<uint16_t> expected(size.x * size.y);
    for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x)
        expected[y*size.x+x] = f32ToF16(.125f * (1 + (x & 1) + 2*(y & 1)));
    auto raw = expected;
    raw.front() = f32ToF16(1.f);
    raw[8*size.x+63] = f32ToF16(0.f);
    raw.back() = f32ToF16(1.f);
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    LinearSettings settings;
    settings.noiseO = 0.000001f;
    PostState s{gpu, *seq, size, settings, {}, {}, {}};
    s.mergedBayer = s.uploadPacked(raw.data(), size);
    const auto original = s.mergedBayer.memory;
    PostGraph repair;
    repair.add(node::KernelBayerRepair);
    repair.runAll(s);
    require(s.mergedBayer.memory == original, "Bayer repair changed the no-map ESD3D2 fallback");
    RgbaImage map{{1, 1}, {0x3c003c00u, 0x3c000000u}};
    s.mergeKernelMap = &map;
    repair.runAll(s);
    constexpr Size packed = packedExtent(size);
    require(s.mergedBayer.memory != original && s.mergedBayer.memory->getX() == unsigned(packed.x) &&
            s.mergedBayer.memory->getNumChannels() == 4, "Bayer repair did not produce packed output");
    const auto words = s.readbackRgba({s.mergedBayer.memory, packed});
    for (int y = 0; y < size.y; ++y) for (int x = 0; x < packed.x * 4; ++x) {
        const uint16_t sample = uint16_t(words[2 * packed.x * y + x / 2] >> (16 * (x & 1)));
        if (x >= size.x) require(sample == 0, "Nonzero Bayer repair padding");
        else require(sample == expected[y * size.x + x], "CFA repair missed an impulse or changed another phase");
    }
}

void checkRecoveredHighlightEdge(photon::gpu::ComputeContext& context) {
    // A bright lamp on a darker wall. Recovered white is above 1 but below
    // the sensor's WB ceiling (3.2), so the ordinary clip mask misses this edge.
    constexpr Size size{64, 32};
    std::vector<uint16_t> input(4 * size.x * size.y);
    for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
        const float v = x < 31 ? .125f : x == 31 ? .21f : x == 32 ? .70f : 1.5f;
        const int i = 4 * (y * size.x + x);
        input[i] = input[i + 1] = input[i + 2] = f32ToF16(v);
        input[i + 3] = f32ToF16(1.f);
    }
    auto& gpu = context.device();
    for (float radius : {.75f, 1.5f}) for (float ratio : {0.f, .2f}) {
        auto seq = gpu.sequence();
        LinearSettings linear;
        linear.noiseS = linear.noiseO = 0.f;
        PostState s{gpu, *seq, size, linear, {}, {}, {}};
        s.rawClipLevel = 3.2f;
        s.rgb = {s.uploadHalf(input.data(), size, 4), size};
        s.destination = s.rgba(size);
        settings::DeconvolutionSharpening tuning;
        tuning.radius = radius;
        tuning.contrastRatio = ratio;
        PostGraph graph;
        graph.add(node::DeconvolutionSharpening, tuning, 1.f);
        graph.runAll(s);
        const auto result = s.readbackRgba(s.rgb);
        const float edge = halfValue(uint16_t(result[2 * (16 * size.x + 31)]));
        require(std::abs(edge - .21f) < .001f, "Sharpening introduced a dark halo beside a recovered highlight");
    }
}

void checkHistogram(photon::gpu::ComputeContext& context, Size size) {
    std::vector<uint32_t> pixels;
    for (int y = 0; y < size.y; ++y) {
        for (int x = 0; x < size.x; ++x) {
            pixels.push_back(uint32_t(f32ToF16((x % 17) / 16.f)) |
                             (uint32_t(f32ToF16((y % 9) / 8.f)) << 16));
            pixels.push_back(0x3c003800u);
        }
    }
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    LinearSettings settings;
    PostState state{gpu, *seq, size, settings, {}, {}, {}};
    auto gather = [&](HistogramSource source) {
        PostGraph graph;
        graph.add(node::GatherHistogram, source);
        graph.runAll(state);
    };
    state.rgb = {state.uploadHalf(pixels.data(), size, 4), size};
    for (int bins : {16, 255, 256, 257, 1024, 16384}) {
        std::vector<uint32_t> expected(3 * bins);
        for (int y = 0; y < size.y; y += 3) {
            for (int x = 0; x < size.x; x += 3) {
                ++expected[(x % 17) * (bins - 1) / 16];
                ++expected[bins + (y % 9) * (bins - 1) / 8];
                ++expected[2 * bins + (bins - 1) / 2];
            }
        }
        gather(HistogramSource::rgb);
        require(rgbHistogram(state, bins, {1, 1, 1}) == expected, "FP16 texture histogram parity");
    }
    SdrImage bitmap{size, {}};
    std::vector<uint32_t> expected(3 * 256);
    for (int y = 0; y < size.y; ++y) {
        for (int x = 0; x < size.x; ++x) {
            unsigned r = (x + 3 * y) % 256, g = (x * y) % 256, b = (255 - y);
            bitmap.pixels.push_back(r | (g << 8) | (b << 16) | 0xff000000u);
            if (x % 3 == 0 && y % 3 == 0) {
                ++expected[r];
                ++expected[256 + g];
                ++expected[512 + b];
            }
        }
    }
    std::vector<uint32_t> counts(3 * 256);
    require(photon::histogram::rgba8(bitmap.pixels.data(), size.x, size.y, 4 * size.x, 256, counts.data()) == 0 &&
            counts == expected, "RGBA8 gallery histogram bin counts");
    // Pooled SDR channels use every pixel; scene luma is sampled on the 3×3 lattice.
    std::array<uint32_t, 512> pooled{};
    std::vector<uint16_t> luma;
    for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
        const auto word = bitmap.pixels[y * size.x + x];
        for (int shift : {0, 8, 16}) ++pooled[(word >> shift) & 255];
        const int value = (x + 2 * y) % 9;
        luma.push_back(f32ToF16(value / 8.f));
        if (x % 3 == 0 && y % 3 == 0) ++pooled[256 + value * 255 / 8];
    }
    state.displayOutput = state.uploadSdr(bitmap);
    gather(HistogramSource::sdr);
    require(sdrHistogram(state, 256) == expected, "RGBA8 data/texture parity");
    state.sceneLuma = state.uploadPacked(luma.data(), size);
    gather(HistogramSource::gainMap);
    require(gainmapHistogram(state) == pooled, "Gain-map histogram parity");
    require(state.outputReadback->vector() == bitmap.pixels, "Gain-map base readback changed SDR pixels");
}
void checkTunables() {
    PostPipelineSettings shot;
    const auto* gainMap = shot.bayer.gainMap.data();
    shot.loadTunables({{"pref_tunable_esd3d2_version", "steered_prod"},
                       {"pref_tunable_esd3d2_luma", "0.35"},
                       {"pref_tunable_esd3d2_maxsize", "13"},
                       {"pref_tunable_bayer2float_hlinpaintopposed", "0"},
                       {"pref_tunable_initial_postlut", "test.cube"},
                       {"pref_tunable_moderninitial_highlightrange", "2.5"},
                       {"pref_tunable_postpipeline_denoiser", "kernel_v3"},
                       {"pref_tunable_kerneldenoisev3_colorscale", "3"},
                       {"pref_tunable_kerneldenoisev3_wienerstrength", "0.25"},
                       {"pref_tunable_kerneldenoisev3_freshmap", "1"},
                       {"pref_tunable_kerneldenoisev3_lowfrequencystrength", "2.5"},
                       {"pref_tunable_postpipeline_tonepipeline", "new"}});
    require(shot.linear.esd3d.version == ESD3D2::Version::steered_prod && shot.linear.esd3d.luma == .35f &&
            shot.linear.esd3d.maxSize == 13, "ESD3D2 field overrides");
    require(shot.graph.denoiser == settings::PostPipeline::Denoiser::kernelV3 && shot.kernelDenoise.colorScale == 3,
            "kernelDenoise v3 selector and color scale");
    require(shot.kernelDenoise.freshMap && shot.kernelDenoise.wienerStrength == .25f, "kernelDenoise v3 overrides");
    require(shot.kernelDenoise.lowFrequencyStrength == 2.5f, "broad RGB strength override");
    require(!shot.bayer.hlInpaintOpposed && shot.graph.tonePipeline == Graph::TonePipeline::modern, "base and graph fields");
    require(shot.tone.initial.postlut == "test.cube" && shot.tone.modern.highlightRange == 2.5f,
            "tone node preferences");
    try {
        shot.loadTunables({{"pref_tunable_esd3d2_luma", "0.1oops"}});
        throw std::runtime_error("accepted malformed tunable");
    } catch (const std::invalid_argument&) {}
    require(shot.linear.esd3d.luma == .35f && shot.graph.tonePipeline == Graph::TonePipeline::modern, "partial tuning update");
    shot.loadTunables({{"pref_tunable_postpipeline_denoiser", "esd3d2"}});
    require(shot.graph.denoiser == Graph::Denoiser::esd3d2, "ESD3D2 selector");
    shot.loadTunables({{"pref_tunable_postpipeline_denoiser", "retired"}});
    require(shot.graph.denoiser == Graph::Denoiser::tangentDetail, "retired denoiser preference");
    shot.loadTunables({{"pref_tunable_postpipeline_denoiser", "tangent_detail"},
                       {"pref_tunable_esd3d2_luma", "0.5"}});
    require(shot.graph.denoiser == Graph::Denoiser::tangentDetail && shot.linearSettings().esd3d.luma == .5f,
            "Tangent Detail selector and shared Luma preference");
    shot.loadTunables({{"pref_tunable_postpipeline_tonepipeline", "sky"}});
    require(shot.graph.tonePipeline == Graph::TonePipeline::curve, "retired tone preference");
    require(shot.linear.esd3d.luma == ESD3D2{}.luma && shot.bayer.hlInpaintOpposed &&
            shot.linearSettings().demosaicing == Demosaicing::tca3fast, "reload annotation defaults");
    require(shot.graph.denoiser == Graph{}.denoiser && shot.kernelDenoise.colorScale == 0,
            "denoiser defaults");
    constexpr auto method = "pref_tunable_postpipeline_demosaicingmethod";
    shot.loadTunables({{method, "0"}});
    require(shot.linearSettings().demosaicing == Demosaicing::legacy, "legacy demosaicing preference");
    shot.loadTunables({{method, "1"}});
    require(shot.linearSettings().demosaicing == Demosaicing::amaze, "AMaZE preference");
    shot.loadTunables({{method, "retired"}});
    require(shot.linearSettings().demosaicing == Demosaicing::tca3fast, "unknown demosaicing preference");
    shot.loadTunables({{method, "tca3fast"}});
    require(shot.linearSettings().demosaicing == Demosaicing::tca3fast, "TCA3Fast selector");
    shot.loadTunables({{method, "tca4pyr"}});
    require(shot.linearSettings().demosaicing == Demosaicing::tca4pyr, "TCA4Pyr selector");
    shot.mergedRgb = true;
    require(shot.linearSettings().demosaicing == Demosaicing::mergedRgb, "merged RGB input");
    shot.sensorMode = -2;
    require(shot.linearSettings().demosaicing == Demosaicing::quad, "quad sensor override");
    shot.sensorMode = 4;
    require(shot.linearSettings().demosaicing == Demosaicing::monochrome, "monochrome sensor override");
    require(shot.bayer.gainMap.data() == gainMap, "tunable load replaced the shot gain map");
}
void checkFinite(const std::vector<uint32_t>& output) {
    for (size_t i = 0; i < output.size(); i += 2) {
        require(std::isfinite(halfValue(output[i])) && std::isfinite(halfValue(output[i] >> 16)) &&
                    std::isfinite(halfValue(output[i + 1])),
                "nonfinite RGB");
        require((output[i + 1] >> 16) == 0x3c00, "invalid alpha");
    }
}

void checkPostLifetimes(photon::gpu::ComputeContext& context) {
    constexpr Size size{64, 48};
    constexpr Size oriented{size.y, size.x};
    PostPipelineSettings shot;
    shot.linear.denoise = true;
    shot.linear.noiseS = .0001f;
    shot.bayer.hlInpaintOpposed = false; // No earlier readback to release the upload.
    shot.graph.tonePipeline = Graph::TonePipeline::off;
    shot.graph.sharpeningType = Graph::SharpeningType::off;
    shot.display.localContrast.enabled = false;
    shot.display.rotationDegrees = 90;
    shot.tenBitOutput = true;
    const auto settings = shot.linearSettings();
    const std::vector<uint16_t> raw(size.x * size.y, f32ToF16(.25f));
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    PostState s{gpu, *seq, size, settings, {}, {}, {}};
    s.rgb = s.destination = s.rgba(size);
    s.mergedBayer = s.uploadPacked(raw.data(), size);
    std::weak_ptr<kp::Image> input = s.mergedBayer.memory, calibrated;
    const LinearStages linear{settings, &shot.bayer, {}};
    const CaptureStages capture{shot, size, false, nullptr, 6.f};
    const DisplayStages display{shot.display, shot.graph, oriented, true};
    auto graph = buildDefaultPipeline(&linear, &capture, &display);
    bool checked = false;
    graph.forEachNode([&](std::string_view name, auto& node) {
        require(!s.display8.memory && !s.display10.memory && !s.displayOutput.memory, "Early display sink");
        if (name == "TangentDetail") {
            require(input.expired() && calibrated.expired(), "Bayer resources survived into denoising");
            checked = true;
        }
        node.run(s);
        if (name == "Bayer2Float") {
            calibrated = s.cfa.memory;
            require(!calibrated.expired(), "Missing calibrated CFA");
        }
    });
    require(checked && s.display10.memory && !s.display8.memory, "Missing deferred 10-bit output");
    auto base = s.readbackSdr10(s.display10, false)->vector();
    SdrImage gain;
    auto hdr = renderPostPipeline(context, size, raw, shot, &gain);
    require(hdr.size.x == oriented.x && hdr.size.y == oriented.y && hdr.pixels == base &&
            gain.pixels.size() == raw.size(), "HDR quantization replaced the 10-bit output");
}

void checkPackedGradients(photon::gpu::ComputeContext& context) {
    // A subsampled color guide can end on an even x without an odd partner.
    constexpr Size size{19, 7};
    constexpr Size packed = packedPairExtent(size);
    RgbaImage input{size, {}};
    auto value = [](int x, int y) { return float((x * x + 7 * y) % 32) / 32.f; };
    for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
        uint32_t v = f32ToF16(value(x, y));
        input.pixels.push_back(v | (v << 16));
        input.pixels.push_back(v | 0x3c000000u);
    }
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    LinearSettings settings;
    PostState state{gpu, *seq, size, settings, {}, {}, {}};
    auto src = state.uploadRgba(input);
    auto dst = state.packedPair(size);
    using Pass = shaders::convdiff;
    state.passes.useProgram<Pass>().bindInputs(Pass::InputBuffer(src)).writeTo(dst);
    require(dst.memory->getX() == unsigned(packed.x) && dst.memory->getNumChannels() == 4,
            "ESD3D2 gradient is not packed by two");
    const auto words = state.readbackRgba({dst.memory, packed});
    for (int y = 0; y < size.y; ++y) {
        for (int x = 0; x < size.x; ++x) {
            // The negative taps mirror at zero and the positive taps clamp at the last pixel.
            float gx = (value(std::abs(x-1), y) - value(std::min(x+1, size.x-1), y)) * .5f;
            float gy = (value(x, std::abs(y-1)) - value(x, std::min(y+1, size.y-1))) * .5f;
            auto pair = words[2 * packed.x * y + x];
            require(std::abs(halfValue(uint16_t(pair)) - gx) < .0003f &&
                    std::abs(halfValue(pair >> 16) - gy) < .0003f, "Packed ESD3D2 gradient lane mismatch");
        }
        require(words[2 * packed.x * y + size.x] == 0, "Nonzero gradient padding");
    }
}

void checkPackedLuma(photon::gpu::ComputeContext& context) {
    // An odd last column must be replicated by the stencil, not replaced by zero padding.
    constexpr Size size{19, 7}, reduced{10, 4};
    std::vector<uint16_t> pixels(size.x * size.y);
    for (int i = 0; i < int(pixels.size()); ++i) pixels[i] = f32ToF16(float(1 + i % 7) / 8.f);
    auto& gpu = context.device();
    auto seq = gpu.sequence();
    LinearSettings settings;
    PostState state{gpu, *seq, size, settings, {}, {}, {}};
    auto input = state.uploadPacked(pixels.data(), size);
    auto dst = state.packedScalar(reduced);
    using Pass = shaders::down_luma;
    auto program = state.passes.useProgram<Pass>();
    program.setVar(Pass::inputSize, size);
    program.bindInputs(Pass::InputBuffer(input)).writeTo(dst);
    const auto words = state.readbackRgba({dst.memory, packedExtent(reduced)});
    constexpr int weights[] = {1, 4, 6, 4, 1};
    constexpr int stride = 4 * packedExtent(reduced).x;
    for (int y = 0; y < reduced.y; ++y) for (int x = 0; x < stride; ++x) {
        float sum = 0;
        if (x < reduced.x) {
            for (int j = -2; j <= 2; ++j) for (int i = -2; i <= 2; ++i) {
                int sx = std::clamp(2*x + i, 0, size.x - 1), sy = std::clamp(2*y + j, 0, size.y - 1);
                sum += halfValue(pixels[sy * size.x + sx]) * weights[i+2] * weights[j+2];
            }
        }
        auto lane = uint16_t(words[(y * stride + x) / 2] >> (16 * (x & 1)));
        require(halfValue(lane) == sum / 256.f, "Packed LLF reduction changed a tap or padding lane");
    }
}

void checkDefocusGrain(photon::gpu::ComputeContext& context) {
    // The flat half and the middle of each soft transition have the same
    // brightness. Difference independent renders so the slope isn't noise.
    constexpr Size size{768, 512};
    PostPipelineSettings p;
    p.tone.sensorPixels = size;
    p.bayer.cfaPattern = 3;
    p.linear.whitePoint = {.55f, 1.f, .47f};
    p.linear.noiseS = .0004f/9;
    p.linear.noiseO = .000004f/9;
    p.linear.denoise = true;
    p.display.sharpness = .2f;
    std::mt19937 rng(976);
    std::normal_distribution<float> normal;
    auto render = [&]() {
        std::vector<uint16_t> raw(size.x*size.y);
        for (int y=0; y<size.y; ++y) for (int x=0; x<size.x; ++x) {
            const float d = 64.f - std::abs(x%256 - 128);
            const float level = .043f * (y<256 ? 1.f : 1.f+.78f*std::tanh(d/32));
            const int phase = 3 ^ (2*(y%2) + x%2);
            const float value = level*p.linear.whitePoint[(phase+1)/2];
            const float sigma = std::sqrt(value*p.linear.noiseS+p.linear.noiseO);
            raw[y*size.x+x] = f32ToF16(value+sigma*normal(rng));
        }
        return renderPostPipeline(context, size, raw, p).pixels;
    };
    auto luma = [](uint32_t pixel) {
        return .299*(pixel&255) + .587*((pixel>>8)&255) + .114*((pixel>>16)&255);
    };
    const auto a = render(), b = render();
    // Check both overall noise and fine vertical differences. Matching one
    // alone can still leave either a smooth strip or a ridge of fine speckles.
    double power[2] = {}, fine[2] = {};
    for (int patch=0; patch<2; ++patch) {
        for (int y=24; y<232; ++y) for (int x=0; x<size.x; ++x) {
            if (std::abs(x%128-64) >= 20) continue;
            const int i = (y+patch*256)*size.x+x;
            const double delta = luma(a[i])-luma(b[i]);
            const double high = delta - (luma(a[i+size.x])-luma(b[i+size.x]));
            power[patch] += delta*delta;
            fine[patch] += high*high;
        }
    }
    require(power[1] > .80*power[0] && power[1] < 1.22*power[0], "Uneven defocus grain");
    require(fine[1] > .75*fine[0] && fine[1] < 1.32*fine[0], "Uneven fine grain on defocus ramp");
}

void checkLocalLaplacian(photon::gpu::ComputeContext& context) {
    using Algorithm = settings::LocalLaplacian2::Algorithm;
    PostPipelineSettings shot;
    auto& t = shot.display.localContrast;
    const auto classicDefaults = [&] {
        return t.enabled && t.algorithm == Algorithm::original && t.detail == .20f;
    };
    require(classicDefaults(), "LLF Classic defaults");
    constexpr auto modeKey = "pref_tunable_locallaplacian2_algorithm";
    shot.loadTunables({{modeKey, "1"}, {"pref_tunable_locallaplacian2_detail", "0.15"}});
    require(t.algorithm == Algorithm::vv && t.detail == .15f &&
            t.exactRadiusFull == 2 && t.exactRadiusLower == 4, "LLF experimental settings");
    shot.loadTunables({});
    require(classicDefaults(), "LLF reset to Classic");

    // Odd frame with two fine levels below full resolution. Include pure black
    // and saturated red next to a bright field to exercise both color paths.
    constexpr Size size{259, 31};
    RgbaImage input{size, {}};
    for (int y = 0; y < size.y; ++y) for (int x = 0; x < size.x; ++x) {
        float v = x < 128 ? .125f : .875f;
        if (x >= 220) v = 0.f;
        uint32_t g = f32ToF16(v);
        uint32_t r = x >= 240 ? f32ToF16(1.f) : g;
        input.pixels.push_back(r | (g << 16));
        input.pixels.push_back(g | 0x3c000000u);
    }
    auto render = [&] {
        auto& gpu = context.device();
        auto seq = gpu.sequence();
        const auto linear = shot.linearSettings();
        PostState state{gpu, *seq, size, linear, {}, {}, {}};
        state.rgb = state.uploadRgba(input);
        state.destination = state.rgba(size);
        PostGraph graph;
        graph.add(node::LocalLaplacian2, shot.display);
        graph.runAll(state);
        auto pixels = state.readbackRgba(state.rgb);
        checkFinite(pixels);
        return pixels;
    };
    auto red = [](const std::vector<uint32_t>& pixels, int x) { return halfValue(pixels[2 * (15 * size.x + x)]); };
    const auto defaults = render();
    constexpr Algorithm modes[] = {Algorithm::original, Algorithm::vv, Algorithm::exact, Algorithm::color};
    int value = 0;
    for (auto mode : modes) {
        shot.loadTunables({{modeKey, std::to_string(value++)}});
        require(t.algorithm == mode, "LLF saved mode mapping");
        auto pixels = render();
        if (mode == Algorithm::original) require(pixels == defaults, "LLF default output differs from Classic");
        bool color = mode == Algorithm::color || mode == Algorithm::vv;
        require(color ? red(pixels, 220) > .001f : red(pixels, 220) == 0.f, "LLF black lift");
        if (color) for (auto word : pixels)
            require(halfValue(word) >= 0 && halfValue(word) <= 1 && halfValue(word >> 16) >= 0 &&
                    halfValue(word >> 16) <= 1, "LLF color outside gamut");
    }

    // Changing only the final radius cancels the coarse reconstruction.
    // Across this step, |dev| = .75² / (4 sigma); the crossing mass depends on parity.
    t.algorithm = Algorithm::vv;
    t.detail = 0;
    t.exactRadiusFull = 1;
    auto narrow = render();
    t.exactRadiusFull = 4;
    auto wide = render();
    constexpr float dev = .75f * .75f / 2.f;
    require(std::abs(red(wide, 127) - red(narrow, 127) - dev * (12.f/32 - 7.f/22)) < .001f,
            "LLF odd kernel");
    require(std::abs(red(narrow, 128) - red(wide, 128) - dev * (45.f/128 - 28.f/94)) < .001f,
            "LLF even kernel");
}
} // namespace
int main(int argc, char** argv) try {
    checkStorageLimits();
    if (argc > 1) {
        require(photon::preparePipelines(argv[1]) > 0, "Fresh pipeline cache did not prepare any shaders");
        require(photon::preparePipelines(argv[1]) == 0, "Warm pipeline cache recompiled shaders");
    }
    checkTunables();
    photon::gpu::ComputeContext context;
    const auto report = postImageReport(context.device());
    for (auto field : {"VulkanPost gpu=", "samplers=", "storageImages=", "shaderStorageImageExtendedFormats=",
                       " R16F=", " RG16F=", " RGBA16F=", " R32UI=", " R32F=", " RGBA32F="})
        require(report.find(field) != std::string::npos, "Missing Vulkan post diagnostic");
    std::cout << report << '\n';
    checkHostReadback(context);
    checkRemapSampler(context);
    checkContextSampling(context);
    checkPackedLuma(context);
    checkPackedGradients(context);
    checkLocalLaplacian(context);
    checkDefocusGrain(context);
    checkHistogram(context, {101, 103}); // Partial workgroups, even sample width.
    checkHistogram(context, {103, 101}); // Odd sample width: ignore the last half-word of each row.
    checkHistogram(context, {1, 1});
    checkPackedBayer2Float(context);
    checkConstrainedBayer2Float(context);
    checkRecoveredHighlightEdge(context);
    checkRecoveredExposure();
    checkKernelBayerRepair(context);
    checkPostLifetimes(context);
    DisplaySettings display;
    display.localContrast.enabled = false;
    RgbaImage redGreen{{2, 1}, {0x00003c00u, 0x3c000000u, 0x3c000000u, 0x3c000000u}};
    const auto tail = finishDisplay(context, redGreen, display);
    require(tail.pixels == std::vector<uint32_t>{0xff0000ffu, 0xff00ff00u}, "display-only checkpoint");
    const Size image{134, 94};
    std::vector<uint16_t> raw(image.x * image.y);
    for (int y = 0; y < image.y; ++y)
        for (int x = 0; x < image.x; ++x) raw[y * image.x + x] = f32ToF16(.1f + ((x * 17 + y * 43) % 193) / 256.f);
    std::vector<float> cfa(raw.size());
    std::transform(raw.begin(), raw.end(), cfa.begin(), halfValue);
    LinearSettings s;
    require(s.demosaicing == Demosaicing::tca3fast, "default linear demosaicing");
    s.demosaicing = Demosaicing::amaze;
    s.blackLevels.enable = false;
    BayerSettings sensor;
    auto reference = renderLinear(context, image, cfa, s);
    s.tileSize = 64;
    // A zero CFA border produces binary16 gradient weights below the smallest
    // normal half. A driver flushing them to zero used to blacken nearby colors.
    auto edge = cfa;
    for (int y = 0; y < image.y; ++y) {
        for (int x = 0; x < image.x; ++x)
            edge[y * image.x + x] = (x == image.x - 1 || y == image.y - 1) ? 0.f : .375f;
    }
    auto edgeRgb = renderLinear(context, image, edge, s);
    size_t site = size_t(25 * image.x + image.x - 2) * 2;
    require(halfValue(edgeRgb[site]) > .1f && halfValue(edgeRgb[site + 1]) > .1f, "AMaZE FP16 edge weights");
    require(renderMergedLinear(context, image, raw, sensor, s) == reference,
            "calibration or tile seam changed AMaZE");
    s.tileSize = 64;
    s.demosaicing = Demosaicing::tca3fast;
    auto tca = renderLinear(context, image, cfa, s);
    checkFinite(tca);
    require(tca != reference, "TCA3Fast did not change chroma");
    require(renderMergedLinear(context, image, raw, sensor, s) == tca, "TCA3Fast packed Bayer calibration parity");
    s.tileSize = 1024;
    require(tca == renderLinear(context, image, cfa, s), "TCA tile seam");
    for (int y = 0; y < image.y; ++y) for (int x = 0; x < image.x; ++x) {
        int i = y * image.x + x, channel = (x & 1) + (y & 1);
        require(uint16_t(tca[2 * i + channel / 2] >> (16 * (channel & 1))) == raw[i],
                "TCA changed a measured CFA sample");
    }
    s.demosaicing = Demosaicing::tca4pyr;
    auto pyr = renderLinear(context, image, cfa, s);
    checkFinite(pyr);
    require(pyr != tca, "TCA4Pyr did not change chroma");
    s.tileSize = 64;
    require(renderMergedLinear(context, image, raw, sensor, s) == pyr, "TCA4Pyr packed Bayer or tile seam");
    for (int y = 0; y < image.y; ++y) for (int x = 0; x < image.x; ++x) {
        int i = y * image.x + x, channel = (x & 1) + (y & 1);
        require(uint16_t(pyr[2 * i + channel / 2] >> (16 * (channel & 1))) == raw[i],
                "TCA4Pyr changed a measured CFA sample");
    }
    s.tileSize = 1024;
    // A red or blue diagonal over constant G must not stamp a checkerboard
    // into G. Cross the tile boundary and test both even and odd centers.
    s.tileSize = 64;
    s.demosaicing = Demosaicing::tca3fast;
    for (int color : {0, 2}) for (int phase : {0, 1}) {
        auto line = cfa;
        for (int y = 0; y < image.y; ++y) for (int x = 0; x < image.x; ++x) {
            float coverage = std::clamp(3.5f - std::abs(x - y + phase), 0.f, 1.f);
            line[y * image.x + x] = .0625f + ((x & 1) + (y & 1) == color ? .09375f * coverage : 0.f);
        }
        auto rgb = renderLinear(context, image, line, s);
        for (int y = 16; y < image.y - 16; ++y) for (int x = y - 8; x <= y + 8; ++x) {
            float green = halfValue(uint16_t(rgb[2 * (y * image.x + x)] >> 16));
            require(std::abs(green - .0625f) < .001f, "TCA3Fast false green on a chromatic diagonal");
        }
    }
    // A smooth color wave over flat green must have the same contrast on
    // sampled rows and interpolated rows. A G-only check misses 2x2 color.
    for (int color : {0, 2}) for (bool vertical : {false, true}) {
        auto wave = [&](int x, int y) {
            float u = float(vertical ? y : x) + .3f;
            float value = .33f + .07f * std::cos(.392699082f * u); // 16 pixels
            return value * value - .0004f;
        };
        auto input = cfa;
        for (int y = 0; y < image.y; ++y) for (int x = 0; x < image.x; ++x)
            input[y * image.x + x] = (x & 1) + (y & 1) == color ? wave(x, y) : .0625f;
        auto rgb = renderLinear(context, image, input, s);
        for (int y = 16; y < image.y - 16; ++y) for (int x = 16; x < image.x - 16; ++x) {
            float value = halfValue(uint16_t(rgb[2 * (y * image.x + x) + color / 2]));
            require(std::abs(value - wave(x, y)) < .0032f, "TCA3Fast phase-dependent color ripple");
        }
    }
    s.demosaicing = Demosaicing::monochrome;
    auto mono = renderLinear(context, image, cfa, s);
    for (size_t i = 0; i < raw.size(); ++i)
        require(mono[2 * i] == (raw[i] | (uint32_t(raw[i]) << 16)) && mono[2 * i + 1] == (raw[i] | 0x3c000000u),
                "mono channel mismatch");
    s.demosaicing = Demosaicing::legacy;
    for (int scale = 1; scale <= 4; ++scale) {
        s.denoise = true;
        s.noiseO = std::pow(scale * s.esd3d.noiseTarget, 2);
        s.esd3d.version = scale % 2 == 0 ? ESD3D2::Version::steered_prod : ESD3D2::Version::steered;
        auto filtered = renderLinear(context, image, cfa, s);
        checkFinite(filtered);
        auto withoutMoire = s;
        withoutMoire.esd3d.moire = 0.f;
        require(filtered != renderLinear(context, image, cfa, withoutMoire), "ESD3D2 MOIRE had no effect");
    }
    s.esd3d.useColorDenoising = false;
    checkFinite(renderLinear(context, image, cfa, s));
    s.demosaicing = Demosaicing::quad;
    checkFinite(renderMergedLinear(context, image, raw, sensor, s));
    // Exercise the highlight switch through white balance and AMaZE.
    s.demosaicing = Demosaicing::amaze;
    s.denoise = false;
    s.whitePoint = {.35f, 1.f, .8f};
    sensor.cfaPattern = 3;
    auto repaired = renderMergedLinear(context, image, raw, sensor, s);
    checkFinite(repaired);
    sensor.hlInpaintOpposed = false;
    require(repaired != renderMergedLinear(context, image, raw, sensor, s),
            "Bayer highlight switch had no effect");
    PostPipelineSettings options;
    require(options.linearSettings().demosaicing == Demosaicing::tca3fast, "default Bayer demosaicing");
    options.linear.noiseS = .0001f;
    options.linear.noiseO = .000001f;
    options.linear.denoise = true;
    options.linear.whitePoint = {.51f, 1.f, .72f};
    options.bayer.cfaPattern = 3;
    options.display.rotationDegrees = 90;
    for (auto tone : {Graph::TonePipeline::curve, Graph::TonePipeline::modern, Graph::TonePipeline::off}) {
        options.graph.tonePipeline = tone;
        options.sharpening.radius = tone == Graph::TonePipeline::modern ? 1.5f : .75f;
        SdrImage gain;
        photon::CaptureTimings wall, gpu;
        options.timings = &wall;
        options.gpuTimings = &gpu;
        auto result = renderPostPipeline(context, image, raw, options, &gain);
        options.timings = options.gpuTimings = nullptr;
        require(wall.summary().find(" GatherHistogram=") != std::string::npos, "Missing gather wall timing");
        if (context.device().timestampValidBits(0))
            require(gpu.summary().find(" GatherHistogram=") != std::string::npos, "Missing gather GPU timing");
        if (tone == Graph::TonePipeline::curve)
            require(result.pixels == renderPostPipeline(context, image, raw, options).pixels,
                    "Reusing the HDR base changed the SDR output");
        require(gain.pixels.size() == raw.size(), "HDR gain size");
        for (auto px : gain.pixels)
            require((px >> 24) == 255 && (px & 255) == ((px >> 8) & 255) && (px & 255) == ((px >> 16) & 255),
                    "HDR gain channels");
        require(result.size.x == image.y && result.size.y == image.x, "rotated output size");
        require(result.pixels.size() == raw.size(), "RGBA8 byte count");
        for (int y = 0; y < result.size.y; ++y)
            require(result.pixels[size_t(y)*result.size.x] == 0xff000000, "rotated output must have a black left border");
        for (auto pixel : result.pixels) require(pixel >> 24 == 255, "SDR alpha");
        require(std::any_of(result.pixels.begin(), result.pixels.end(),
                            [](uint32_t p) { return (p & 255) > 0 && (p & 255) < 255; }),
                "SDR output has no midtones");
    }
    options.fullRawSize = {image.x * 2, image.y * 2};
    options.graph.sharpeningType = Graph::SharpeningType::unsharp;
    options.display.captureSharpening = true;
    options.display.watermark = {{1, 1}, {0x3c003c00u, 0x00003c00u}};
    options.display.aberration = {.5f, .5f, .04f, .01f, 0, 0, -.03f, -.01f};
    auto crop = renderPostPipeline(context, image, raw, options);
    for (auto pixel : crop.pixels) require(pixel >> 24 == 255, "cropped SDR alpha");
    require(crop.size.x == (image.y * 2 & ~3) && crop.size.y == (image.x * 2 & ~3), "cropped output size");
    options.graph.denoiser = settings::PostPipeline::Denoiser::kernelV3;
    require(renderPostPipeline(context, image, raw, options).pixels != crop.pixels,
            "cropped Bayer render with shared inferred kernels");
    options.fullRawSize = {};
    options.wideAspect = true;
    options.display.rotationDegrees = 0;
    options.loadTunables({});
    options.mergedRgb = true;
    options.tone.hsvSize = {1, 1};
    options.tone.hsvMap = {0, 1, 1};
    options.tone.postLut = {{1, 1}, {0xff887733u}};
    std::vector<uint16_t> rgb(raw.size() * 3);
    for (size_t i = 0; i < rgb.size(); ++i) rgb[i] = raw[i / 3];
    auto profiled = renderPostPipeline(context, image, rgb, options);
    require(profiled.size.x == (image.x & ~3) && profiled.size.y == ((image.x * 9 / 16) & ~3), "wide output size");
    // Use a chromatic input, partial downsample blocks and a single-frame map
    // whose generation noise exceeds post-merge noise by sqrt(20).
    options.graph.tonePipeline = Graph::TonePipeline::off;
    options.display.localContrast.enabled = false;
    options.graph.sharpeningType = Graph::SharpeningType::off;
    options.graph.denoiser = Graph::Denoiser::esd3d2;
    options.linear.noiseO = .0004f;
    for (size_t i = 0; i < rgb.size(); ++i)
        rgb[i] = f32ToF16(.4f + float((i * 17 + i / 71) % 37) / 1024.f);
    const auto esd = renderPostPipeline(context, image, rgb, options).pixels;
    options.graph.denoiser = settings::PostPipeline::Denoiser::kernelV3;
    require(renderPostPipeline(context, image, rgb, options).pixels == esd, "missing RGB kernel fallback");
    auto bypass = options;
    bypass.linear.denoise = false;
    const auto unfiltered = renderPostPipeline(context, image, rgb, bypass).pixels;
    auto tangent = options;
    tangent.graph.denoiser = Graph::Denoiser::tangentDetail;
    const auto texture = renderPostPipeline(context, image, rgb, tangent).pixels;
    require(texture != unfiltered && texture != esd, "Tangent Detail without kernel map");
    tangent.linear.denoise = false;
    require(renderPostPipeline(context, image, rgb, tangent).pixels == unfiltered, "Tangent denoise switch");
    tangent.linear.denoise = true;
    tangent.linear.noiseS = tangent.linear.noiseO = 0;
    require(renderPostPipeline(context, image, rgb, tangent).pixels == unfiltered, "Tangent zero noise");
    tangent.linear = options.linear;
    photon::esd4d::BurstResult burst{};
    burst.geometry = photon::esd4d::geometryFor({image.x, image.y, options.bayer.cfaPattern});
    burst.kernelSigma = std::sqrt(20.f * (.5f * options.linear.noiseS + options.linear.noiseO));
    burst.kernelMap.resize(size_t(burst.geometry.kernelWidth) * burst.geometry.kernelHeight * 2);
    for (size_t i = 0; i < burst.kernelMap.size(); i += 2) {
        burst.kernelMap[i] = 0x3c004000u;     // s1=2, s2=1
        burst.kernelMap[i + 1] = 0x3c003800u; // rho=0.5
    }
    options.takeKernelMap(burst);
    options.kernelDenoise.colorScale = 1;
    const auto fine = renderPostPipeline(context, image, rgb, options).pixels;
    require(fine != esd, "cached kernel denoiser selector had no effect");
    auto support = std::make_shared<photon::DenoiseSupport>();
    support->width = burst.geometry.rawHalfWidth + burst.geometry.shiftX;
    support->height = burst.geometry.rawHalfHeight + burst.geometry.shiftY;
    support->frames = 8;
    support->singleFrameNoise = {8.f * options.linear.noiseS, 8.f * options.linear.noiseO};
    options.denoiseSupport = support;
    require(renderPostPipeline(context, image, rgb, options).pixels == fine, "v3 used incomplete support");
    photon::esd4d::BurstResult mapless{};
    mapless.geometry = burst.geometry;
    mapless.denoiseSupport = support;
    tangent.takeKernelMap(mapless);
    require(tangent.denoiseSupport == support && tangent.kernelMap.pixels.empty() &&
            !tangent.kernelMap.size.x && !tangent.kernelMap.size.y && tangent.kernelSigma == 0,
            "Mapless merge lost support or advertised a kernel map");
    require(renderPostPipeline(context, image, rgb, tangent).pixels == texture, "Tangent used incomplete support");
    support->effective.assign(size_t(support->width) * support->height, 8.f);
    require(renderPostPipeline(context, image, rgb, tangent).pixels == texture, "Tangent applied burst noise twice");
    auto blend = tangent;
    blend.linear.esd3d.luma = 0.f;
    const auto chromaOnly = renderPostPipeline(context, image, rgb, blend).pixels;
    require(chromaOnly != texture && chromaOnly != unfiltered, "Tangent luma bypass must still filter chroma");
    blend.linear.esd3d.luma = 1.f;
    const auto fullLuma = renderPostPipeline(context, image, rgb, blend).pixels;
    require(fullLuma != texture && fullLuma != chromaOnly, "Tangent ignored fractional Luma");
    blend.linear.esd3d.luma = 2.f;
    require(renderPostPipeline(context, image, rgb, blend).pixels != fullLuma, "Tangent clipped Luma to 1");
    // A uniform eight-frame burst must respond like its merged model at -6.
    auto weak = tangent;
    weak.linear.noiseMultiplier = std::exp2(-6.f);
    weak.linear.noiseS *= weak.linear.noiseMultiplier;
    weak.linear.noiseO *= weak.linear.noiseMultiplier;
    const auto measured = support->singleFrameNoise;
    const auto weakBurst = renderPostPipeline(context, image, rgb, weak).pixels;
    require(weakBurst != texture, "Tangent ignored the burst NR slider");
    require(support->singleFrameNoise == measured, "NR slider changed the stored estimator result");
    weak.denoiseSupport.reset();
    require(renderPostPipeline(context, image, rgb, weak).pixels == weakBurst, "Tangent burst strength mismatch");
    require(renderPostPipeline(context, image, rgb, options).pixels == fine, "full support changed v3 output");
    // Straddle tile boundaries; most of the frame should still take the fast path.
    for (int y = 14; y < 24; ++y)
        for (int x = 14; x < 24; ++x) support->effective[y * support->width + x] = 1.f;
    require(renderPostPipeline(context, image, rgb, tangent).pixels != texture, "Tangent ignored burst support");
    require(renderPostPipeline(context, image, rgb, options).pixels != fine, "low-support NLM had no effect");
    options.kernelDenoise.revised = false;
    const auto previous = renderPostPipeline(context, image, rgb, options).pixels;
    options.denoiseSupport.reset();
    require(renderPostPipeline(context, image, rgb, options).pixels == previous, "previous v3 consumed support");
    options.kernelDenoise.revised = true;
    options.kernelDenoise.wienerStrength = 0.f;
    require(renderPostPipeline(context, image, rgb, options).pixels != fine, "fine-band restoration had no effect");
    options.kernelDenoise.wienerStrength = 1.f;
    options.kernelDenoise.colorScale = 3;
    const auto multi = renderPostPipeline(context, image, rgb, options).pixels;
    require(multi != fine, "reduced-resolution color pass had no effect");
    options.kernelDenoise.lowFrequencyStrength = 0.f;
    require(renderPostPipeline(context, image, rgb, options).pixels != multi, "broad RGB level had no effect");
    options.kernelDenoise.lowFrequencyStrength = 1.f;
    options.kernelDenoise.freshMap = true;
    require(renderPostPipeline(context, image, rgb, options).pixels == multi, "RGB capture lost its merge map");
    // With Bayer input a fresh map uses the merged guide and post noise even
    // when the capture supplies a different reference-frame map.
    auto bayer = options;
    bayer.fullRawSize = {};
    bayer.mergedRgb = false;
    const auto fresh = renderPostPipeline(context, image, raw, bayer).pixels;
    bayer.kernelDenoise.freshMap = false;
    require(renderPostPipeline(context, image, raw, bayer).pixels != fresh, "fresh map option had no effect");
    bayer.kernelMap = {};
    require(renderPostPipeline(context, image, raw, bayer).pixels == fresh, "fresh Bayer map depends on reference map");
    options.kernelSigma /= std::sqrt(20.f);
    require(renderPostPipeline(context, image, rgb, options).pixels == multi, "generation sigma changed normalized kernel steering");
    options.linear.noiseS = options.linear.noiseO = 0;
    const auto zero = renderPostPipeline(context, image, rgb, options).pixels;
    options.linear.denoise = false;
    require(renderPostPipeline(context, image, rgb, options).pixels == zero, "zero-noise kernel pass changed RGB");
    std::cout << "PostPipeline checks passed\n";
    return 0;
} catch (const std::exception& e) {
    std::cerr << e.what() << '\n';
    return 1;
}
