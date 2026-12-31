//
// Created by eszdman on 20.11.2026.
//

#include "halfConvert.h"
#include "packedRaw.hpp"
#include "Alignment.hpp"
#include "BurstPipeline.hpp"
#include "HotPixelMap.hpp"
#include "Tunables.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include "KernelMap.hpp"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <fstream>
#include <iostream>
#include <random>
#include <sstream>
#include <string_view>
#include <stdexcept>

using namespace photon::esd4d;

namespace {
void require(bool pass, const char* message) {
    if (!pass)
        throw std::runtime_error(message);
}

void testTunables() {
    require(Esd4dTunables{}.mergeType == MergeType::phased, "Unexpected default merge type");
    require(Esd4dTunables{}.frameBuffers == 3 && !Esd4dTunables{}.prefetchCraw,
            "Unexpected streaming defaults");
    std::istringstream phased("mergeType=phased\n");
    require(loadTunables(phased).mergeType == MergeType::phased, "Phased is missing from merge settings");
    std::istringstream oldRapid("mergeType=tangent\n"), oldPhased("mergeType=hybrid\n");
    require(loadTunables(oldRapid).mergeType == MergeType::rapid &&
            loadTunables(oldPhased).mergeType == MergeType::phased, "Legacy merge settings changed modes");
    std::istringstream file("mergeType=rapid\n"
                            "cfaResidualRobustness=false\n"
                            "motionNoiseCleanup=false\n"
                            "halideMergeSampling=nearest\n"
                            "noiseMpy=1.25\n"
                            "MAX_REASONABLE_HOTPIXELS=1600\n");
    auto settings = loadTunables(file);
    std::vector<double> packed{Esd4dSchema::tag};
    Esd4dSchema::visit(settings, [&](const char* name, auto value, double, double, std::initializer_list<std::string_view>) {
        require(std::string_view(name) != "frameBuffers" && std::string_view(name) != "prefetchCraw",
                "Internal streaming settings exposed as tunables");
        packed.push_back(static_cast<double>(value));
    });
    auto decoded = unpackTunables(packed.data(), packed.size());
    require(decoded.mergeType == MergeType::rapid && !decoded.cfaResidualRobustness && !decoded.motionNoiseCleanup &&
            decoded.halideMergeSampling == HalideMergeSampling::nearest &&
            decoded.noiseMpy == 1.25f && decoded.MAX_REASONABLE_HOTPIXELS == 1600 && decoded.enableAdaptiveNoise,
            "Tunable values changed in transit");

    auto rejects = [](auto action) {
        try { action(); } catch (const std::invalid_argument&) { return true; }
        return false;
    };
    require(rejects([&] { unpackTunables(packed.data(), packed.size() - 1); }), "Accepted short snapshot");
    packed.front()++;
    require(rejects([&] { unpackTunables(packed.data(), packed.size()); }), "Accepted stale schema");
    for (auto text : {"unknown=1", "MAX_REASONABLE_HOTPIXELS=1.5", "cfaResidualRobustness=2",
                      "noiseMpy=nan", "halideMergeSampling=unknown", "noiseMpy=2\nnoiseMpy=1"}) {
        std::istringstream invalid(text);
        require(rejects([&] { loadTunables(invalid); }), "Accepted invalid tunable");
    }
}

// Independent bit-by-bit oracle: Android groups start with one high byte
// per sample, including short final groups. Other depths are plain LSB-first.
std::vector<std::uint8_t> referencePacked(const std::vector<std::uint16_t>& pixels, unsigned bits) {
    std::vector<std::uint8_t> bytes((pixels.size() * bits + 7) / 8);
    const size_t group = bits == 12 ? 2 : (bits == 10 || bits == 14 ? 4 : 1);
    const unsigned lowBits = group == 1 ? bits : bits - 8;
    size_t bit = 0;
    for (size_t start = 0; start < pixels.size(); start += group) {
        const size_t end = std::min(start + group, pixels.size());
        if (group > 1) {
            for (size_t i = start; i < end; ++i) {
                bytes[bit / 8] = pixels[i] >> lowBits;
                bit += 8;
            }
        }
        for (size_t i = start; i < end; ++i) {
            require(pixels[i] < (1u << bits), "Test sample exceeds packed depth");
            for (unsigned b = 0; b < lowBits; ++b, ++bit)
                bytes[bit / 8] |= ((pixels[i] >> b) & 1u) << (bit % 8);
        }
    }
    return bytes;
}

void testBayer() {
    for (int cfa = 0; cfa < 4; ++cfa) {
        Sensor sensor{46, 38, cfa, {64.25f, 62.5f, 60.f, 58.75f}, 4095};
        BurstFrame ref;
        ref.pixels.resize(sensor.width * sensor.height);
        for (std::size_t i = 0; i < ref.pixels.size(); ++i)
            ref.pixels[i] = (i * 173) % 4100;
        auto expected = ref.pixels;
        for (int y = 0; y < sensor.height; ++y)
            for (int x = 0; x < sensor.width; ++x) {
                auto& v = expected[y * sensor.width + x];
                float black = sensor.black[(y % 2) * 2 + x % 2];
                v = f32ToF16(std::clamp((v - black) / (sensor.white - black), 0.f, 1.f));
            }
        BurstOptions opts;
        opts.sensor = sensor;
        opts.tunables.mergeType = MergeType::current; // This test checks KernelNet output.
        opts.tunables.alignerSelect = AlignerSelect::off;
        opts.tunables.enableAdaptiveNoise = false;
        auto output = processBurst(opts, {ref});
        require(output.normalizedBayer == expected,
                "Sensor normalization, CFA padding or unpack mismatch");
        require(output.kernelMap.size() ==
                    std::size_t(output.geometry.kernelWidth) * output.geometry.kernelHeight * 2,
                "Kernel map extent mismatch");
        for (unsigned i = 0; i < output.kernelMap.size(); i += 2) {
            float sx = halfValue(output.kernelMap[i]), sy = halfValue(output.kernelMap[i] >> 16);
            float rho = halfValue(output.kernelMap[i + 1]);
            require(sx >= 0 && sx <= 2 && sy >= 0 && sy <= 2 && std::abs(rho) <= 1 &&
                        (output.kernelMap[i + 1] >> 16) == 0x3c00,
                    "Invalid KernelNet output");
        }
    }
    auto checkGroup = [](unsigned bits, std::vector<std::uint8_t> bytes, std::vector<std::uint16_t> pixels) {
        Sensor small{2, 2, 0, {}, float((1u << bits) - 1)};
        require(referencePacked(pixels, bits) == bytes &&
                unpackSensorBits(small, bytes.data(), bytes.size(), bits) == pixels,
                "Android packed RAW fixture mismatch");
    };
    checkGroup(10, {0xff, 0x00, 0x00, 0xff, 0x93}, {1023, 0, 1, 1022});
    checkGroup(12, {0xab, 0x12, 0x3c, 0x45, 0xde, 0xf6}, {0xabc, 0x123, 0x456, 0xdef});
    checkGroup(14, {0xab, 0xcd, 0xef, 0x80, 0x81, 0xb9, 0xfe}, {0x2ac1, 0x3366, 0x3beb, 0x203f});
    // Exercise every RAW10 code in every vector lane, then all possible shared
    // low bytes. Offset the first group by one byte and end exactly at the last.
    {
        Sensor sensor{32, 1280, 0, {64, 61, 67, 60}, 1023};
        std::vector<std::uint16_t> samples(sensor.width * sensor.height);
        for (int y = 0; y < sensor.height; ++y) {
            for (int x = 0; x < sensor.width; ++x) {
                const int code = (y + x * 137) & 1023;
                samples[y * sensor.width + x] = y < 1024 ? code :
                    (code & ~3) | ((y >> (2 * (x & 3))) & 3);
            }
        }
        auto packed = referencePacked(samples, 10);
        packed.insert(packed.begin(), 0xff);
        const auto* src = packed.data() + 1;
        require(unpackSensorBits(sensor, src, packed.size() - 1, 10) == samples, "RAW10 lane mismatch");
        normalizeBayer(sensor, samples, SampleFormat::SensorU16);
        require(unpackNormalizedRaw(sensor, src, packed.size() - 1, 10) == samples,
                "Fused RAW10 normalization changed a code");
    }
    // Include SIMD tails, groups spanning rows and rows starting mid-byte.
    std::mt19937 rng(310);
    for (int width : {2, 16, 20, 28, 32, 34, 36, 60, 64, 68, 132, 1022, 1024, 1028, 4096}) {
        for (unsigned bits = 1; bits <= 16; ++bits) {
            const unsigned maxCode = (1u << bits) - 1u;
            Sensor sensor{width, 6, 3, {60.25f, 63.5f, 72.f, 75.75f}, float(maxCode - maxCode / 8)};
            if (bits < 7) sensor.black = {};
            std::vector<std::uint16_t> reference(std::size_t(width) * sensor.height);
            for (auto& pixel : reference) pixel = rng() & maxCode;
            reference.front() = 0;
            reference.back() = maxCode;
            const auto packed = referencePacked(reference, bits);
            require(unpackSensorBits(sensor, packed.data(), packed.size(), bits) == reference,
                    "Packed plane decode mismatch");
            for (size_t i = 0; i < reference.size(); ++i)
                require(photon::packedSensorSample(packed.data(), i, bits) == reference[i], "Sparse RAW decode mismatch");
            normalizeBayer(sensor, reference, SampleFormat::SensorU16);
            auto plane = unpackNormalizedRaw(sensor, packed.data(), packed.size(), bits);
            require(plane == reference, "Packed decode changed normalized Bayer values");
            const auto* storage = plane.data();
            std::fill(plane.begin(), plane.end(), 0xffff);
            plane = unpackNormalizedRaw(sensor, packed.data(), packed.size(), bits, std::move(plane));
            require(plane.data() == storage && plane == reference, "RAW reuse reallocated or left stale pixels");
        }
    }
    // 127-row tasks: alternate CFA phase, a short last task and a SIMD tail.
    for (unsigned bits : {10u, 12u, 14u}) {
        const unsigned maxCode = (1u << bits) - 1;
        Sensor sensor{1028, 1026, 0, {64, 60, 61, 67}, float(maxCode)};
        std::vector<std::uint16_t> samples(sensor.width * sensor.height);
        for (unsigned i = 0; i < samples.size(); ++i) samples[i] = (i / 2 + (i & 1) * 13) & maxCode;
        const auto packed = referencePacked(samples, bits);
        std::vector<std::uint16_t> plane;
        for (int mode = 0; mode < 3; ++mode) {
            if (mode == 1) sensor.black[2] += .5f;
            if (mode == 2) { sensor.black[2] = 61; sensor.white -= 20; }
            auto expected = samples;
            normalizeBayer(sensor, expected, SampleFormat::SensorU16);
            plane = unpackNormalizedRaw(sensor, packed.data(), packed.size(), bits, std::move(plane));
            require(plane == expected, "Parallel packed normalization changed CFA phase or clipping");
        }
    }
}

BurstFrame packFrame(BurstFrame frame, unsigned bits) {
    frame.packedBits = bits;
    frame.packedRaw = referencePacked(frame.pixels, bits);
    frame.pixels.clear();
    return frame;
}

void testPackedBurst() {
    BurstOptions opt;
    opt.sensor = {192, 64, 2, {63, 61.5f, 65.25f, 62}, 1023};
    opt.tunables.enableAdaptiveNoise = false;
    opt.tunables.alignerSelect = AlignerSelect::halide;
    std::vector<BurstFrame> packed, decoded;
    std::mt19937 rng(492);
    for (unsigned bits : {12u, 10u, 14u, 16u}) {
        BurstFrame frame;
        frame.pixels.resize(std::size_t(opt.sensor.width) * opt.sensor.height);
        for (auto& pixel : frame.pixels) pixel = rng() % 1024;
        if (bits == 14) frame.layerMultiplier = 4.f;
        packed.push_back(packFrame(frame, bits));
        decoded.push_back(std::move(frame));
    }
    // Mix camera-backed spans, owned planes and an unpacked sensor frame.
    photon::gpu::ComputeContext context;
    BurstGraph graph;
    graph.add(node::NormalizeFrames);
    for (unsigned bits : {0u, 14u, 17u}) {
        auto frames = packed;
        frames[2].packedBits = bits;
        if (bits == 14) frames[2].packedRaw.pop_back();
        BurstState state{context, opt, frames, true};
        try {
            graph.runAll(state);
            throw std::runtime_error("Accepted invalid packed alternate");
        } catch (const std::invalid_argument&) {}
    }
    for (bool halide : {false, true}) {
        auto frames = packed;
        for (int i : {0, 1}) {
            frames[i].packedRaw.clear();
            frames[i].packedSpan = packed[i].packedData();
            frames[i].packedSpanBytes = packed[i].packedSize();
        }
        frames.push_back(decoded.front());
        BurstState state{context, opt, frames, halide};
        graph.runAll(state);
        for (std::size_t i = 0; i < frames.size(); ++i) {
            if (i > 0 && i < packed.size()) {
                require(state.streamAlternates && frames[i].hasPacked() && frames[i].pixels.empty(),
                        "Decoded packed alternate early");
                continue;
            }
            auto expected = decoded[i % decoded.size()].pixels;
            normalizeBayer(opt.sensor, expected, SampleFormat::SensorU16);
            require(!frames[i].hasPacked() && frames[i].format == SampleFormat::NormalizedF16 &&
                    frames[i].pixels == expected, "Mixed burst normalization changed Bayer samples");
        }
    }
    // More alternates than slots, including borrowed input and an unpacked
    // frame that must not consume or donate a streamed slot.
    packed.reserve(9);
    for (int i = 0; i < 5; ++i) {
        BurstFrame frame;
        frame.packedBits = packed[i % 2].packedBits;
        frame.packedSpan = packed[i % 2].packedData();
        frame.packedSpanBytes = packed[i % 2].packedSize();
        packed.push_back(std::move(frame));
        auto copy = decoded[i % 2];
        decoded.push_back(std::move(copy));
    }
    packed[5] = decoded[5];
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    for (bool abort : {false, true}) {
        auto frames = packed;
        BurstState state{context, opt, frames, true};
        graph.runAll(state);
        const auto* reference = frames.front().pixels.data();
        startAlignment(state);
        auto& alignment = *state.alignment;
        // Hold every slot. On abort, joining must wake a producer that is
        // waiting for the fourth slot, even if the merge never returned one.
        auto first = alignment.awaitNextFrame();
        auto second = alignment.awaitNextFrame();
        auto third = alignment.awaitNextFrame();
        require(first && second && third && first->frame.pixels.data() == reference,
                "Packed alignment did not recycle the reference pyramid input");
        if (abort) continue;
        alignment.releasePixels(*first);
        auto fourth = alignment.awaitNextFrame();
        require(fourth && fourth->frame.pixels.data() == reference, "Packed burst allocated a fourth plane");
        alignment.releasePixels(*second);
        alignment.releasePixels(*third);
        alignment.releasePixels(*fourth);
        while (auto matched = alignment.awaitNextFrame()) alignment.releasePixels(*matched);
    }
#endif
    for (auto aligner : {AlignerSelect::halide, AlignerSelect::off}) {
        opt.tunables.alignerSelect = aligner;
        for (bool repair : {false, true}) {
            opt.tunables.enableHotPixelCorrection = repair;
            auto expected = processBurst(opt, decoded);
            auto actual = processBurst(opt, packed);
            require(actual.normalizedBayer == expected.normalizedBayer && actual.kernelMap == expected.kernelMap,
                    "Packed RAW burst changed the merge or reference kernels");
        }
    }
}

// Capture and the public packed-frame replay API must wire the same inputs to both shaders.
void testMergeReplay() {
    BurstOptions options;
    options.sensor = {64, 48, 1, {}, 1023};
    options.sensorNoise = {.002, .0001};
    options.tunables.enableAdaptiveNoise = false;
    Warp motion;
    motion.sampling = HalideMergeSampling::bilinear;
    motion.field = {1.f / 32.f, 0, .25f, 0};
    motion.sensorNoiseS = float(options.sensorNoise.s);
    motion.sensorNoiseO = float(options.sensorNoise.o);
    options.motion = [&](std::size_t, const BurstFrame&, const BurstFrame&) { return motion; };

    std::vector<BurstFrame> frames(4);
    for (std::size_t n = 0; n < frames.size(); ++n) {
        auto& frame = frames[n];
        frame.format = SampleFormat::NormalizedF16;
        frame.layerMultiplier = n == 2 ? 2.f : 1.f;
        for (int i = 0; i < options.sensor.width * options.sensor.height; ++i)
            frame.pixels.push_back(f32ToF16((32.f + (i + 3 * n) % 64) / (256.f * frame.layerMultiplier)));
    }
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    const auto base = packBayer(options.sensor, frames[0].pixels, frames[0].format, 1);
    for (bool coverage : {false, true}) {
        options.tunables.mergeType = coverage ? MergeType::cfaCoverage : MergeType::current;
        PackedQuads previous = base;
        unsigned inspections = 0;
        bool observedWarp = false;
        options.inspectMerge = [&](size_t, float, float, float, const uint32_t* before,
                                   const uint32_t* aligned, const uint32_t* after) {
            require(std::equal(previous.begin(), previous.end(), before), "Inspection read the wrong previous image");
            observedWarp |= !std::equal(previous.begin(), previous.end(), aligned);
            previous.assign(after, after + base.size());
            ++inspections;
        };
        auto capture = processBurst(options, frames, context);
        require(inspections == frames.size() - 1 && observedWarp &&
                unpackBayer(capture.geometry, previous) == capture.normalizedBayer,
                "Inspection lost an aligned or output image");
        require(capture.appliedNoise.s == options.sensorNoise.s && capture.appliedNoise.o == options.sensorNoise.o &&
                    !capture.measuredNoise && capture.noiseConfidence == 0,
                "Disabled estimator did not retain the supplied model");
        RobustMerge replay(context, capture.geometry, base, capture.kernelMap, true, false, coverage);
        for (auto index : {2, 1, 3}) { // The shortest exposure merges first.
            const auto& frame = frames[index];
            auto packed = packBayer(options.sensor, frame.pixels, frame.format, 1);
            replay.submitFrame(packed, motion, motion.sensorNoiseS, motion.sensorNoiseO, 1 / frame.layerMultiplier);
        }
        require(capture.normalizedBayer == replay.normalizedBayer(), "Capture and packed-frame replay differ");
    }
    // Identical exposures and samples receive unit robust weights, so the two
    // FP32 support images must give (1+1+1+1)^2 / (1+1+1+1) = 4 samples.
    options.inspectMerge = {};
    options.tunables.mergeType = MergeType::current;
    options.tunables.exportDenoiseSupport = true;
    options.tunables.motionNoiseCleanup = false;
    motion = Warp{};
    for (auto& frame : frames) {
        frame.layerMultiplier = 1;
        std::fill(frame.pixels.begin(), frame.pixels.end(), f32ToF16(.25f));
    }
    const auto uniform = processBurst(options, frames, context);
    const auto& support = uniform.denoiseSupport;
    require(support && support->frames == int(frames.size()) &&
            support->effective.size() == base.size() / 2 &&
            std::all_of(support->effective.begin(), support->effective.end(),
                        [&](float n) { return std::abs(n - float(frames.size())) < 1e-4f; }),
            "Equal-weight burst changed denoiser effective sample counts");
    // The cleanup flag alone must not suppress counts for other merge types.
    options.tunables.motionNoiseCleanup = true;
    const auto unchanged = processBurst(options, frames, context);
    require(unchanged.denoiseSupport && unchanged.denoiseSupport->effective == support->effective,
            "Inactive motion cleanup suppressed robust support");
}

void testRapidReconstruction() {
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    // Both dimensions end in partial workgroups, even with CFA padding.
    constexpr int width = 98, height = 82;
    BurstOptions opt;
    opt.sensor = {width, height, 0, {}, 1023};
    opt.sensorNoise = {0, .01}; // Small test differences stay inside the rejection dead band.
    opt.tunables.mergeType = MergeType::rapid;
    opt.tunables.alignerSelect = AlignerSelect::off;
    opt.tunables.enableAdaptiveNoise = opt.tunables.enableHotPixelCorrection = false;
    opt.tunables.motionNoiseCleanup = false; // Inspect the merge before RAW normalization.
    opt.tunables.exportDenoiseSupport = true;
    Warp motion;
    opt.motion = [&](size_t, const BurstFrame&, const BurstFrame&) { return motion; };
    BurstFrame base;
    base.format = SampleFormat::NormalizedF16;
    base.pixels.assign(width * height, f32ToF16(.25f));
    auto pattern = base;
    for (int i = 0; i < width * height; ++i)
        pattern.pixels[i] = f32ToF16((i % width < 48 ? .15f : .55f) + .003f * (i % 7));

    for (int cfa = 0; cfa < 4; ++cfa) {
        opt.sensor.cfa = cfa;
        const auto g = geometryFor(opt.sensor);
        const int cols = g.rawHalfWidth + g.shiftX, rows = g.rawHalfHeight + g.shiftY;
        motion = Warp{};
        const auto same = processBurst(opt, {pattern, pattern, pattern, pattern}, context);
        require(same.kernelMap.empty() && same.normalizedBayer == pattern.pixels,
                "Rapid ran KernelNet or spatially filtered static RAW");
        const auto& support = same.denoiseSupport;
        require(support && support->frames == 4 && support->width == cols && support->height == rows &&
                support->effective.size() == size_t(cols * rows) &&
                std::all_of(support->effective.begin(), support->effective.end(),
                            [](float n) { return std::abs(n - 4.f) < 1e-4f; }),
                "Rapid lost equal-frame support or counted padded CFA lanes");

        const int red = (40 - g.shiftY) * width + 48 - g.shiftX;
        auto alt = base;
        alt.pixels[red] = f32ToF16(.265625f);
        alt.pixels[red + 2] = f32ToF16(.296875f);
        // Half a RAW pixel is 1/4 of the red lattice spacing. The far tap
        // is tapered by smoothstep(0, .35, .25); neither tap is normalized
        // until its mass has been added to the reference's unit weight.
        const auto weight = [](float d) { return std::exp(-d * d / (2 * .52f * .52f)); };
        const float t = .25f / .35f;
        const float nearWeight = weight(.25f), farWeight = weight(.75f) * t * t * (3 - 2 * t);
        const float expected = .25f + (.015625f * nearWeight + .046875f * farWeight) / (1 + nearWeight + farWeight);
        unsigned inspections = 0;
        opt.inspectMerge = [&](size_t index, float, float, float, const uint32_t* before,
                               const uint32_t* aligned, const uint32_t* after) {
            const size_t words = size_t(cols) * rows * 2;
            require(index == 1 && unpackBayer(g, before, words) == base.pixels,
                    "Rapid inspection lost the reference");
            require(unpackBayer(g, aligned, words)[red] == f32ToF16(.75f * .265625f + .25f * .296875f),
                    "Rapid inspection did not expose the bilinear rejection proxy");
            require(std::abs(halfValue(unpackBayer(g, after, words)[red]) - expected) < .0003f,
                    "Rapid inspection did not expose the reconstructed output");
            ++inspections;
        };
        for (auto model : {MotionModel::tiles, MotionModel::flowNet, MotionModel::gyro}) {
            motion = Warp{};
            motion.motionModel = model;
            if (model == MotionModel::gyro) motion.homography[6] = .5f;
            else motion.field[model == MotionModel::tiles ? 2 : 0] = .25f;
            const auto out = processBurst(opt, {base, alt}, context);
            require(std::abs(halfValue(out.normalizedBayer[red]) - expected) < .0003f,
                    "Fractional rapid reconstruction lost RAW sample mass");
            require(out.normalizedBayer[red + 1] == base.pixels[red + 1] &&
                    out.normalizedBayer[red + width + 1] == base.pixels[red + width + 1],
                    "Rapid reconstruction mixed CFA colors");
        }
        require(inspections == 3, "Missing rapid inspection");
        opt.inspectMerge = {};

        // One diagonal RAW step swaps the two greens, with unit weight.
        motion = Warp{};
        motion.field[2] = motion.field[3] = .5f;
        alt = base;
        alt.pixels[red + width + 2] = f32ToF16(.28125f);
        require(processBurst(opt, {base, alt}, context).normalizedBayer[red + 1] == f32ToF16(.265625f),
                "Rapid reconstruction lost green quincunx phase");

        // Shift by one packed pixel. In a horizontally shifted CFA the
        // penultimate quad now has two sites with support 2 and two with 1.
        motion = Warp{};
        motion.field[0] = 1.f / g.rawHalfWidth;
        std::fill(alt.pixels.begin(), alt.pixels.end(), f32ToF16(.28125f));
        const auto edge = processBurst(opt, {base, alt}, context);
        const int last = 20 * cols + cols - 1;
        require(edge.denoiseSupport && edge.denoiseSupport->effective[last] == 1.f &&
                std::abs(edge.denoiseSupport->effective[last - 1] - (g.shiftX ? 4.f / 3.f : 2.f)) < 1e-4f,
                "Rapid did not reduce valid per-site support harmonically");
        for (int x = width - 4; x < width; ++x)
            require(edge.normalizedBayer[40 * width + x] == f32ToF16(x < width - 2 ? .265625f : .25f),
                    "Rapid used off-sensor samples or dropped valid edge samples");
    }
}

void testPhased() {
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    constexpr int width = 98, height = 82;
    BurstOptions opt;
    opt.sensor = {width, height, 0, {}, 1023};
    opt.sensorNoise = {0, .0001};
    opt.tunables.mergeType = MergeType::phased;
    opt.tunables.alignerSelect = AlignerSelect::off;
    opt.tunables.enableAdaptiveNoise = opt.tunables.enableHotPixelCorrection = false;
    opt.tunables.motionNoiseCleanup = false; // Inspect the merge before RAW normalization.
    opt.tunables.exportDenoiseSupport = true;
    BurstFrame base;
    base.format = SampleFormat::NormalizedF16;
    base.pixels.assign(width * height, f32ToF16(.25f));
    for (int cfa = 0; cfa < 4; ++cfa) {
        opt.sensor.cfa = cfa;
        const auto same = processBurst(opt, {base, base, base}, context);
        // Cosine tile weights can sum just below one before the FP16 warp store.
        require(same.kernelMap.empty() && same.normalizedBayer.size() == base.pixels.size() &&
                std::all_of(same.normalizedBayer.begin(), same.normalizedBayer.end(),
                            [](uint16_t x) { return std::abs(halfValue(x) - .25f) <= .0001220703125f; }) &&
                same.denoiseSupport &&
                std::all_of(same.denoiseSupport->effective.begin(), same.denoiseSupport->effective.end(),
                            [](float n) { return std::abs(n - 3.f) < 1e-4f; }),
                "Phased lost identity or counted padding");
    }
    const auto single = processBurst(opt, {base}, context);
    require(single.normalizedBayer == base.pixels && !single.denoiseSupport, "Phased changed a single frame");

    // Alternating bright/dark quads on the left, uniform field on the right.
    // Independent sensor noise makes the two estimates distinguishable.
    std::mt19937 rng(27);
    std::normal_distribution<float> noise(0, .01f);
    std::vector<BurstFrame> frames(10, base);
    for (auto& frame : frames)
        for (int i = 0; i < width * height; ++i) {
            const int x = i % width;
            frame.pixels[i] = f32ToF16((x < 48 && (x & 2) ? .55f : .25f) + noise(rng));
        }
    const auto g = geometryFor(opt.sensor);
    std::vector<uint16_t> stable;
    opt.inspectMerge = [&](size_t, float, float, float, const uint32_t*, const uint32_t*, const uint32_t* after) {
        stable = unpackBayer(g, after, width * height / 2);
    };
    const auto phased = processBurst(opt, frames, context);
    require(!stable.empty() && phased.denoiseSupport, "Missing Phased inspection or support");
    opt.inspectMerge = {};
    opt.tunables.exportDenoiseSupport = false;
    const auto hidden = processBurst(opt, frames, context);
    require(!hidden.denoiseSupport && hidden.normalizedBayer == phased.normalizedBayer,
            "Phased depends on external denoiser support export");
    opt.tunables.mergeType = MergeType::rapid;
    const auto direct = processBurst(opt, frames, context);
    int detail = 0, flat = 0;
    for (int y = 16; y < height - 16; ++y)
        for (int x = 16; x < width - 16; ++x) {
            int i = y * width + x;
            if (stable[i] == direct.normalizedBayer[i]) continue;
            if (x < 32 && phased.normalizedBayer[i] == direct.normalizedBayer[i]) ++detail;
            if (x > 64 && phased.normalizedBayer[i] == stable[i]) ++flat;
        }
    require(detail > 100 && flat > 100, "Phased did not select detail and stable regions independently");
    opt.tunables.mergeType = MergeType::phased;
    opt.tunables.exportDenoiseSupport = true;
    frames.back().layerMultiplier = 2;
    require(!processBurst(opt, frames, context).denoiseSupport, "Phased exported mixed-exposure counts");
}

void testUnavailableWarpSamples() {
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    constexpr int width = 98, height = 82;
    BurstOptions opt;
    opt.sensor = {width, height, 0, {}, 1023};
    opt.sensorNoise = {0, .01}; // Keep the small level changes inside the rejection dead band.
    auto& t = opt.tunables;
    t.alignerSelect = AlignerSelect::off;
    t.enableAdaptiveNoise = t.enableHotPixelCorrection = false;
    t.cfaResidualRobustness = t.exportDenoiseSupport = true;
    t.motionNoiseCleanup = false; // Inspect effective counts before normalization.
    Warp shift;
    opt.motion = [&](size_t index, const BurstFrame&, const BurstFrame&) { return index == 2 ? Warp{} : shift; };
    BurstFrame base;
    base.format = SampleFormat::NormalizedF16;
    base.pixels.assign(width * height, f32ToF16(.25f));
    auto alt = base, valid = base;
    std::fill(alt.pixels.begin(), alt.pixels.end(), f32ToF16(.25390625f));
    std::fill(valid.pixels.begin(), valid.pixels.end(), f32ToF16(.24609375f));

    for (auto mode : {MergeType::phased, MergeType::current, MergeType::rapid}) {
        t.mergeType = mode;
        // Opposite diagonals cover all four borders. Each CFA puts one cut
        // through the middle of a quad and pads the opposite sensor edge.
        for (int cfa : {1, 2}) {
            opt.sensor.cfa = cfa;
            const auto g = geometryFor(opt.sensor);
            const int dx = cfa == 1 ? 8 : -8, dy = cfa == 1 ? -6 : 6;
            shift = Warp{};
            shift.field = {float(dx) / width, float(dy) / height, 0, 0};
            const auto first = processBurst(opt, {base, alt}, context);
            // Identity must contribute even on padded quads. The next missing
            // observation must preserve the updated mean and both weight sums.
            const auto later = processBurst(opt, {base, alt, valid, alt}, context);
            const int cols = g.rawHalfWidth + g.shiftX, rows = g.rawHalfHeight + g.shiftY;
            for (const auto* result : {&first, &later}) {
                const auto& s = result->denoiseSupport;
                require(s && s->width == cols && s->height == rows && s->effective.size() == size_t(cols * rows),
                        "Warped merge lost padded support geometry");
            }
            for (int y = 0; y < rows; ++y) for (int x = 0; x < cols; ++x) {
                const int x0 = 2*x - g.shiftX, y0 = 2*y - g.shiftY;
                const int left = std::max(0, x0), right = std::min(width-1, x0+1);
                const int top = std::max(0, y0), bottom = std::min(height-1, y0+1);
                auto inside = [&](int u, int v) {
                    return u+dx >= 0 && u+dx < width && v+dy >= 0 && v+dy < height;
                };
                // Guard and robust share a quad decision. Rapid averages the
                // inverse counts of real lanes, retaining in-bounds samples.
                const bool full = inside(left, top) && inside(right, bottom);
                int sites = 0, available = 0;
                for (int v = top; v <= bottom; ++v)
                    for (int u = left; u <= right; ++u) {
                        const int i = v*width+u;
                        const bool hit = full || (mode == MergeType::rapid && inside(u, v));
                        ++sites;
                        available += hit;
                        require(hit ? std::abs(halfValue(first.normalizedBayer[i]) - .251953125f) < .0004f
                                    : first.normalizedBayer[i] == base.pixels[i],
                                "Warp clamped an unavailable site or discarded a valid sample");
                        const float expected = hit ? .2509765625f : .248046875f;
                        require(std::abs(halfValue(later.normalizedBayer[i]) - expected) < .0006f,
                                "Missing warp reset the accumulator or blocked a subsequent valid sample");
                    }
                const float count = sites / (sites - .5f * available);
                const int q = y*cols+x;
                require(std::abs(first.denoiseSupport->effective[q] - count) < 1e-4f &&
                        std::abs(later.denoiseSupport->effective[q] - 2*count) < 1e-4f,
                        "Unavailable warp changed local support or lost a valid observation");
            }
        }

        // A center half a RAW pixel past the sensor is unavailable even
        // though its interpolation footprint still overlaps the last column.
        opt.sensor.cfa = 0;
        shift = Warp{};
        shift.sampling = HalideMergeSampling::bilinear;
        shift.field[2] = .25f;
        const auto edge = processBurst(opt, {base, alt}, context);
        const int i = 40*width + width-1;
        require(edge.denoiseSupport && edge.normalizedBayer[i] == base.pixels[i],
                "Fractional warp extrapolated an off-sensor center");
        const float count = edge.denoiseSupport->effective[20*(width/2) + width/2-1];
        if (mode == MergeType::rapid)
            require(count > 1.1f && count <= 4.f/3.f + 1e-4f && edge.normalizedBayer[i-1] > base.pixels[i-1],
                    "Rapid lost the valid half of a fractional border quad");
        else
            require(std::abs(count - 1.f) < 1e-4f && edge.normalizedBayer[i-1] == base.pixels[i-1],
                    "Shared rejection admitted a partially unavailable fractional quad");
    }

    // A fractional FlowNet vector must be tested before integer truncation;
    // gyro must be tested after composing the sensor-space homography.
    t.mergeType = MergeType::phased;
    for (auto model : {MotionModel::flowNet, MotionModel::gyro}) {
        shift = Warp{};
        shift.motionModel = model;
        if (model == MotionModel::gyro) shift.homography[6] = -.5f;
        else shift.field[0] = -.25f;
        const auto left = processBurst(opt, {base, alt}, context);
        require(left.denoiseSupport && left.normalizedBayer[0] == base.pixels[0] &&
                std::abs(left.denoiseSupport->effective[0] - 1.f) < 1e-4f &&
                left.normalizedBayer[8] > base.pixels[8], "Flow or gyro clamped an unavailable projection");
    }
    // In the overlap, only the identity tile has data. Its surviving window
    // must be renormalized; the clipped tile must not supply a border value.
    shift = Warp{};
    shift.fieldWidth = 2;
    shift.field = {-32.f / width, 0, 0, 0, 0, 0, 0, 0};
    auto striped = alt;
    striped.pixels[0] = f32ToF16(.28125f);
    const auto overlap = processBurst(opt, {base, striped}, context);
    require(overlap.normalizedBayer[4] == base.pixels[4] &&
            std::abs(halfValue(overlap.normalizedBayer[24]) - .251953125f) < .0004f,
            "Missing tile darkened the overlapping valid observation");

    // A flat, plausible alternate could pass the statistical gate if clamped.
    // Missing sites must instead stay at one frame until cleanup scales their grain.
    opt.sensorNoise.o = .0001;
    shift = Warp{};
    shift.field[0] = 48.f / width;
    opt.motion = [&](size_t, const BurstFrame&, const BurstFrame&) { return shift; };
    std::vector<BurstFrame> frames(8, base);
    std::mt19937 rng(501);
    std::normal_distribution<float> noise(0, .01f);
    for (auto& sample : frames.front().pixels) sample = f32ToF16(.25f + noise(rng));
    const auto raw = processBurst(opt, frames, context);
    t.motionNoiseCleanup = true;
    const auto clean = processBurst(opt, frames, context);
    require(raw.denoiseSupport && !clean.denoiseSupport, "Unexpected cleanup support export");
    double before = 0, after = 0;
    for (int y = 0; y < height; ++y) for (int x = 68; x < width; ++x) {
        const int i = y*width+x;
        require(raw.normalizedBayer[i] == frames.front().pixels[i] &&
                std::abs(raw.denoiseSupport->effective[(y/2)*(width/2)+x/2] - 1.f) < 1e-4f,
                "Repeated unavailable samples contributed to the reference");
        before += std::pow(halfValue(raw.normalizedBayer[i]) - .25f, 2);
        after += std::pow(halfValue(clean.normalizedBayer[i]) - .25f, 2);
    }
    require(after > .06*before && after < .25*before, "Cleanup failed to scale grain outside warp coverage");

    // The same reference is still uncovered on the right. Only the stack on
    // the left is resampled, so match its lower grain without erasing ours.
    auto fractional = shift;
    fractional.field[2] = .25f;
    auto grain = [&](const auto& image) {
        double power = 0;
        for (int y = 0; y < height; ++y) for (int x = 70; x < width; ++x) {
            const int i = y*width + x;
            const double d = halfValue(image[i]) - halfValue(image[i-2]);
            power += d*d;
        }
        return power;
    };
    auto uncoveredGrain = [&](size_t resampled) {
        opt.motion = [&, resampled](size_t index, const BurstFrame&, const BurstFrame&) {
            return index <= resampled ? fractional : shift;
        };
        return grain(processBurst(opt, frames, context).normalizedBayer);
    };
    const double direct = grain(clean.normalizedBayer);
    const double mixed = uncoveredGrain(3);
    const double interpolated = uncoveredGrain(frames.size()-1);
    require(interpolated > .25*direct && interpolated < mixed && mixed < direct,
            "Uncovered grain did not follow the fraction of resampled frames");
    opt.motion = [&](size_t, const BurstFrame&, const BurstFrame&) { return shift; };

    // Match the same noisy reference exactly up to a vertical coverage cut.
    // The last fully supported quad must keep its own count.
    constexpr int cut = width-48;
    for (size_t k=1; k<frames.size(); ++k)
        for (int y=0; y<height; ++y)
            std::copy_n(frames.front().pixels.begin()+y*width, cut, frames[k].pixels.begin()+y*width+48);
    t.motionNoiseCleanup = false;
    const auto matched = processBurst(opt, frames, context);
    t.motionNoiseCleanup = true;
    const auto corrected = processBurst(opt, frames, context);
    for (int y=0; y<height; ++y) {
        const int i = y*width+cut;
        const int q = (y/2)*(width/2)+cut/2;
        require(matched.denoiseSupport && matched.denoiseSupport->effective[q-1] > 7.99f &&
                matched.denoiseSupport->effective[q] < 1.01f, "Expected a sharp coverage cut");
        require(matched.normalizedBayer[i-2] == corrected.normalizedBayer[i-2] &&
                matched.normalizedBayer[i-1] == corrected.normalizedBayer[i-1],
                "Neighboring rejection changed a fully supported quad");
    }
}

void testMotionNoiseCleanup() {
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    constexpr int width = 98, height = 82, n = 8;
    BurstOptions opt;
    opt.sensor = {width, height, 0, {}, 1023};
    opt.sensorNoise = {0, .0001};
    auto& t = opt.tunables;
    t.alignerSelect = AlignerSelect::off;
    t.enableAdaptiveNoise = t.enableHotPixelCorrection = false;
    require(t.motionNoiseCleanup, "Spatial noise normalization must default to on");
    std::mt19937 rng(419);
    std::normal_distribution<float> noise(0, .01f);
    // Different DC levels on each phase catch cross-CFA taps. Keep the left
    // half identical in every frame and occlude the right after the reference.
    auto level = [](int x, int y) { return .1f + .1f * ((x & 1) + 2 * (y & 1)); };
    std::vector<BurstFrame> frames(n);
    for (int k = 0; k < n; ++k) {
        auto& f = frames[k];
        f.format = SampleFormat::NormalizedF16;
        for (int y = 0; y < height; ++y)
            for (int x = 0; x < width; ++x) {
                float signal = k && x >= 48 ? .85f : level(x, y);
                f.pixels.push_back(k && x < 48 ? frames.front().pixels[y * width + x] : f32ToF16(signal + noise(rng)));
            }
    }
    for (auto mode : {MergeType::phased, MergeType::rapid}) {
        t.mergeType = mode;
        for (int cfa = 0; cfa < 4; ++cfa) {
            opt.sensor.cfa = cfa;
            t.extendedPrecision = cfa >= 2;
            t.exportDenoiseSupport = true;
            t.motionNoiseCleanup = false;
            const auto before = processBurst(opt, frames, context);
            t.motionNoiseCleanup = true;
            const auto after = processBurst(opt, frames, context);
            double original = 0, cleaned = 0, passed = 0, horizontal = 0, vertical = 0;
            for (int y = 0; y < height; ++y) {
                for (int x = 0; x < width; ++x) {
                    const int i = y * width + x;
                    if (x < 28)
                        require(before.normalizedBayer[i] == after.normalizedBayer[i], "Filtered full support");
                    if (x < 68) continue;
                    const float error = halfValue(after.normalizedBayer[i]) - level(x, y);
                    require(std::abs(error) < .06f, "Motion cleanup leaked padding or a different color");
                    const float rawGrain = halfValue(before.normalizedBayer[i]) - level(x, y);
                    original += rawGrain * rawGrain;
                    cleaned += error * error;
                    passed += error * rawGrain;
                    if (x >= 70) horizontal += error * (halfValue(after.normalizedBayer[i - 2]) - level(x, y));
                    if (y >= 2) vertical += error * (halfValue(after.normalizedBayer[i - 2 * width]) - level(x, y));
                }
            }
            require(cleaned < .25 * original && cleaned > .06 * original, "Rejected noise missed stack variance");
            // The old spatial blend passed the variance test but introduced
            // strong same-phase correlations. The original grain must survive.
            require(std::max(std::abs(horizontal), std::abs(vertical)) < .13 * cleaned,
                    "Motion cleanup left spatially correlated grain");
            require(passed > .85 * std::sqrt(original * cleaned), "Lost original RAW grain");
            require(before.denoiseSupport && !after.denoiseSupport,
                    "Only uncorrected merges should export effective counts");
            const auto& counts = before.denoiseSupport->effective;
            // Phased converts variance to sigma and back, so full support can
            // round to the float immediately above the integer frame count.
            require(std::all_of(counts.begin(), counts.end(), [](float v) {
                        return v >= 1.f - 1e-4f && v <= n + 1e-4f;
                    }) &&
                    std::any_of(counts.begin(), counts.end(), [](float v) { return v < 2.f; }) &&
                    std::any_of(counts.begin(), counts.end(), [](float v) { return v > 5.f; }),
                    "Uncorrected merge lost local frame counts");
            t.exportDenoiseSupport = false;
            const auto hidden = processBurst(opt, frames, context);
            require(!hidden.denoiseSupport && hidden.normalizedBayer == after.normalizedBayer,
                    "Motion cleanup depends on support export");
        }
        require(processBurst(opt, {frames.front()}, context).normalizedBayer == frames.front().pixels,
                "Motion cleanup changed a single frame");
        // Cover small AE drift, a wider handheld burst and a full stop of bracketing.
        t.exportDenoiseSupport = true;
        for (float multiplier : {1.0317757f, 1.2f, 2.f}) {
            frames.back().layerMultiplier = multiplier;
            t.motionNoiseCleanup = false;
            const auto untreated = processBurst(opt, frames, context);
            t.motionNoiseCleanup = true;
            const auto cleaned = processBurst(opt, frames, context);
            require(!untreated.denoiseSupport && !cleaned.denoiseSupport,
                    "Mixed burst exported equal-exposure counts");
            require(cleaned.normalizedBayer != untreated.normalizedBayer,
                    "Mixed exposures bypassed motion cleanup");
        }
        frames.back().layerMultiplier = 1;
    }
}

void testMotionCleanupRamp() {
    // A coherent ramp must not turn rejected-frame grain into tangent lines.
    // Follow it with a step, smooth two-directional bends and a faint weave.
    constexpr int width = 512, height = 128, count = 9;
    constexpr float sigma = .002f;
    BurstOptions opt;
    opt.sensor = {width, height, 0, {}, 1023};
    opt.sensorNoise = {0, sigma*sigma};
    auto& t = opt.tunables;
    t.alignerSelect = AlignerSelect::off;
    t.enableAdaptiveNoise = t.enableHotPixelCorrection = false;
    t.motionNoiseCleanup = true;
    auto level = [](int x, int y) {
        constexpr float tau = 6.28318530718f;
        if (x >= 384) return .3f + .75f*sigma*(std::sin(tau*(x+y)/8) + std::cos(tau*(x-y)/8));
        if (x >= 256) return .3f + 5.f*sigma*(std::cos(tau*x/32) + std::cos(tau*y/32));
        return .3f + sigma * (x < 192 ? .5f*(y-64) : (y < 64 ? -4.f : 4.f));
    };
    std::mt19937 rng(424);
    std::normal_distribution<float> noise(0, sigma);
    std::vector<BurstFrame> frames(count);
    for (int k=0; k<count; ++k) {
        auto& f = frames[k];
        f.format = SampleFormat::NormalizedF16;
        for (int y=0; y<height; ++y)
            for (int x=0; x<width; ++x)
                f.pixels.push_back(f32ToF16((k ? .9f : level(x,y)) + noise(rng)));
    }
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    for (auto mode : {MergeType::phased, MergeType::rapid}) {
        t.mergeType = mode;
        const auto result = processBurst(opt, frames, context);
        auto sample = [&](int x, int y) { return halfValue(result.normalizedBayer[y*width+x]); };
        auto error = [&](int x, int y) { return sample(x,y) - level(x,y); };
        double power = 0, along = 0, across = 0, step = 0;
        for (int y=16; y<112; ++y) for (int x=16; x<176; ++x) {
            const double v = error(x,y);
            power += v*v;
            along += v*error(x-2,y);
            across += v*error(x,y-2);
        }
        const double target = 96*160*sigma*sigma/count;
        require(power > .8*target && power < 1.25*target, "Wrong grain variance on a smooth ramp");
        require(std::abs(along-across) < .10*power, "Directional streaks on a smooth ramp");
        for (int x=208; x<240; ++x) step += sample(x,64)-sample(x,62);
        require(step > .90*32*8*sigma, "Ramp detection softened a sharp step");

        // Reject speckles without rewarding blur: measure high-frequency error
        // on the bends, and signed contrast against the clean weave separately.
        double speckles = 0, contrast = 0, reference = 0;
        for (int y=16; y<112; ++y) for (int x=272; x<368; ++x) {
            const double high = 6*error(x,y) - 4*(error(x,y-2)+error(x,y+2))
                              + error(x,y-4) + error(x,y+4);
            speckles += high*high;
            const double pattern = level(x+128,y) - .3f;
            contrast += pattern*(sample(x+128,y) - .3f);
            reference += pattern*pattern;
        }
        // Squared norm of the same-phase fourth difference is 70.
        const double expected = 96*96*70*sigma*sigma/count;
        require(speckles > .75*expected && speckles < 1.7*expected,
                "Curved gradients have the wrong grain power");
        require(contrast > .76*reference, "Smooth gradient detection erased a faint weave");
    }
}

void testRapidRejection() {
    auto context = std::make_shared<photon::gpu::ComputeContext>();
    BurstOptions opt;
    opt.sensor = {96, 80, 3, {}, 1023};
    opt.sensorNoise = {0, .0001};
    opt.tunables.mergeType = MergeType::rapid;
    opt.tunables.alignerSelect = AlignerSelect::off;
    opt.tunables.enableAdaptiveNoise = opt.tunables.enableHotPixelCorrection = false;
    opt.tunables.motionNoiseCleanup = false; // Inspect the merge before RAW normalization.
    opt.tunables.exportDenoiseSupport = true;
    BurstFrame base;
    base.format = SampleFormat::NormalizedF16;
    for (int i = 0; i < 96 * 80; ++i)
        base.pixels.push_back(f32ToF16((i % 96 < 48 ? .15f : .55f) + .003f * (i % 7)));
    std::mt19937 rng(218);
    std::normal_distribution<float> noise(0, .01f);
    std::vector<BurstFrame> frames(8, base);
    for (auto& frame : frames)
        for (auto& sample : frame.pixels) sample = f32ToF16(halfValue(sample) + noise(rng));
    // Move the vertical edge by eight sites without motion compensation.
    for (size_t i = 1; i < frames.size(); ++i)
        for (int y = 0; y < 80; ++y)
            for (int x = 40; x < 48; ++x) frames[i].pixels[y * 96 + x] = f32ToF16(.55f + noise(rng));
    const auto merged = processBurst(opt, frames, context);
    double before = 0, after = 0;
    for (int y = 8; y < 72; ++y)
        for (int x = 8; x < 48; ++x) {
            const int i = y * 96 + x;
            const float ref = halfValue(frames[0].pixels[i]), out = halfValue(merged.normalizedBayer[i]);
            if (x < 32) {
                before += std::pow(ref - halfValue(base.pixels[i]), 2);
                after += std::pow(out - halfValue(base.pixels[i]), 2);
            }
            if (x >= 40) require(std::abs(out - ref) < .002f, "Rapid admitted displaced edge");
        }
    require(after < .35 * before, "Rapid rejected static sensor noise");

    // A frozen guide must keep rejecting the bias after both ping-pong
    // accumulators have been overwritten. Allow for FP16 accumulation error.
    opt.sensor.cfa = 0;
    std::fill(base.pixels.begin(), base.pixels.end(), f32ToF16(.25f));
    auto shifted = base;
    std::fill(shifted.pixels.begin(), shifted.pixels.end(), f32ToF16(.265625f));
    const auto biased = processBurst(opt, {base, shifted, shifted, shifted, shifted, shifted, shifted}, context);
    const int red = 40 * 96 + 48, blue = red + 97;
    require(std::abs(halfValue(biased.normalizedBayer[red]) - .259807f) < .001f,
            "Rapid cache followed the running accumulator");
    auto isolated = base;
    isolated.pixels[red] = f32ToF16(.75f);
    isolated.pixels[blue] = f32ToF16(.26f);
    const auto split = processBurst(opt, {base, isolated}, context);
    require(halfValue(split.normalizedBayer[red]) < .251f && halfValue(split.normalizedBayer[blue]) < .251f,
            "Rapid did not share the worst-channel motion decision");
    opt.sensorNoise.o = .01;
    opt.tunables.exportDenoiseSupport = false;
    const auto permissive = processBurst(opt, {base, shifted, shifted, shifted, shifted, shifted, shifted}, context);
    require(!permissive.denoiseSupport && halfValue(permissive.normalizedBayer[red]) > .262f,
            "Rapid ignored sensor variance or disabled support export");
    opt.tunables.exportDenoiseSupport = true;
    shifted.layerMultiplier = 2;
    std::fill(shifted.pixels.begin(), shifted.pixels.end(), f32ToF16(.96f));
    const auto hdr = processBurst(opt, {base, shifted}, context);
    require(!hdr.denoiseSupport && hdr.normalizedBayer == base.pixels,
            "Rapid accepted a clipped short exposure or exported mixed-exposure support");
}

void testHalfPacking() {
    Sensor sensor{256, 256, 0, {}, 1};
    std::vector<std::uint16_t> pixels(65536), expected(pixels.size());
    for (unsigned i = 0; i < pixels.size(); ++i) {
        pixels[i] = std::uint16_t(i);
        const int exponent = (i >> 10) & 31;
        const int fraction = i & 1023;
        float reference = std::ldexp(float(fraction + (exponent ? 1024 : 0)),
                                     exponent ? exponent - 25 : -24);
        if (i & 0x8000) reference = -reference;
        if (exponent == 31) reference = fraction ? NAN : std::copysign(INFINITY, reference);
        const float actual = halfValue(pixels[i]);
        require(std::memcmp(&actual, &reference, sizeof(float)) == 0, "Half decode changed bits");
        expected[i] = f32ToF16(std::clamp(reference, 0.f, 1.f));
    }
    for (int cfa = 0; cfa < 4; ++cfa) {
        sensor.cfa = cfa;
        auto g = geometryFor(sensor);
        auto packed = packBayer(sensor, pixels, SampleFormat::NormalizedF16, 1);
        int width = g.rawHalfWidth + g.shiftX;
        for (int y = 0; y < g.rawHalfHeight + g.shiftY; ++y)
            for (int x = 0; x < width; ++x)
                for (int c = 0; c < 4; ++c) {
                    int sx = std::clamp(2 * x - g.shiftX + c % 2, 0, sensor.width - 1);
                    int sy = std::clamp(2 * y - g.shiftY + c / 2, 0, sensor.height - 1);
                    auto word = packed[2 * (y * width + x) + c / 2];
                    require(std::uint16_t(word >> (16 * (c % 2))) == expected[sy * sensor.width + sx],
                            "Packed half or replicated border differs");
                }
        require(unpackBayer(g, packed) == expected, "Unpacked half differs");
    }
}

void testStagingAndLuma() {
    std::mt19937 rng(191);
    for (int cfa = 0; cfa < 4; ++cfa) {
        Sensor sensor{134, 82, cfa, {64.5f, 61, 60, 63}, 1023};
        auto g = geometryFor(sensor);
        int w = g.rawHalfWidth + g.shiftX, h = g.rawHalfHeight + g.shiftY;
        std::vector<std::uint16_t> pixels(sensor.width * sensor.height);
        for (auto& v : pixels) v = rng() % 1024;
        for (auto format : {SampleFormat::SensorU16, SampleFormat::NormalizedF16}) {
            if (format == SampleFormat::NormalizedF16)
                for (auto& v : pixels) v = rng() % 0x3c01;
            for (float exp : {1.f, .625f, 2.f}) {
                auto packed = packBayer(sensor, pixels, format, exp);
                PackedQuads mapped(packed.size(), 0xdeadbeef);
                packBayerInto(sensor, pixels, format, exp, mapped.data(), mapped.size());
                require(mapped == packed, "Reused staging buffer retained stale bits");
                if (format == SampleFormat::NormalizedF16 && exp == 1) {
                    require(unpackBayer(g, packed) == pixels, "Partial-line Bayer round trip changed samples");
                    for (int offset = 1; offset <= 16; ++offset) {
                        PackedQuads guarded(packed.size() + 17, 0xdeadbeef);
                        auto* dst = guarded.data() + offset;
                        packBayerInto(sensor, pixels, format, exp, dst, packed.size());
                        require(dst[-1] == 0xdeadbeef && dst[packed.size()] == 0xdeadbeef &&
                                std::equal(packed.begin(), packed.end(), dst), "Misaligned Bayer staging failed");
                    }
                }
                // Include subnormals, zero, negative zero and nonfinite fallback inputs.
                packed[0] = 1;
                packed[1] = 0;
                packed[11] = 0x80007e00;
                auto luma = kernelLuma(g, packed);
                int pitch = (w + 3) / 4 * 4;
                for (int y = 0; y < h; ++y)
                    for (int x = 0; x < pitch; ++x) {
                        const auto* q = &packed[2 * (y * w + std::min(x, w - 1))];
                        float sum = 0;
                        for (int c = 0; c < 4; ++c)
                            sum += halfValue(std::uint16_t(q[c/2] >> (16 * (c%2))));
                        float expected = halfValue(f32ToF16(std::sqrt(sum * .25f)));
                        require(std::memcmp(&expected, &luma[y * pitch + x], sizeof(float)) == 0,
                                "KernelNet brightness changed bits");
                    }
            }
        }
    }
}

void testPackedRaw() {
    std::mt19937 rng(43);
    for (unsigned bits = 1; bits <= 16; ++bits)
        for (int count = 1; count <= 131; ++count) {
            std::vector<std::uint16_t> expected(count), decoded(count);
            for (auto& pixel : expected) pixel = rng() & ((1u << bits) - 1);
            const auto bytes = referencePacked(expected, bits);
            if (bits == 10 || bits == 12 || bits == 14) {
                // Check short groups and padding bits, with guards against a full-group tail store.
                std::vector<uint8_t> packed(bytes.size() + 2, 0xff);
                auto* dst = packed.data() + 1;
                require(photon::packCameraRaw(expected.data(), dst, count, bits) &&
                        std::equal(bytes.begin(), bytes.end(), dst) && packed.front() == 0xff && packed.back() == 0xff,
                        "Encoding disagrees with Android packed RAW");
                for (int index : {count / 2, count - 1}) {
                    decoded = expected;
                    decoded[index] = 1u << bits;
                    require(!photon::packCameraRaw(decoded.data(), dst, count, bits), "Truncated an over-range code");
                }
            }
            std::fill(decoded.begin(), decoded.end(), 0xffff);
            photon::unpackSensorSamples(bytes.data(), decoded.data(), count, bits);
            require(decoded == expected, "RAW unpack changed samples");
        }
}

void testKernelNet() {
    // Independent v3 NCNN reference for the single-pass path, including its odd-height edge.
    constexpr int w = 1104, h = 23;
    std::vector<float> luma(w * h);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            luma[y * w + x] = float((x * 17 + y * 13) % 113) / 112;
    const auto geometry = geometryFor({2 * w, 2 * h, 0, {}, 1023});
    require(warmKernelMap(geometry), "First KernelNet warmup was skipped");
    require(!warmKernelMap(geometry), "KernelNet warmup ran twice");
    photon::gpu::ComputeContext ctx;
    auto map = inferKernelMap(ctx, luma, w, h, .0125f);
    struct Expected {
        int x, y;
        float values[3];
    };
    const Expected samples[] = {
        {0, 0, {.427181f, .454011f, -.503811f}},    {8, 8, {.751987f, .721588f, -.669252f}},
        {527, 11, {.242881f, .440372f, -.309268f}}, {528, 0, {.192618f, .270136f, -.009624f}},
        {529, 1, {.541859f, .418707f, -.714223f}},  {551, 11, {.373972f, .223234f, .595052f}}};
    // ARM FP16 convolution on the same map.
    const float fp16[][3] = {{.426758f, .453125f, -.502930f}, {.753906f, .718750f, -.668945f},
                             {.242920f, .440674f, -.307617f}, {.191895f, .269287f, -.007812f},
                             {.542480f, .418213f, -.714844f}, {.372803f, .223022f, .593750f}};
    for (size_t i = 0; i < sizeof(samples) / sizeof(samples[0]); ++i)
        for (int c = 0; c < 3; ++c) {
            const auto& sample = samples[i];
            auto word = map[2 * (sample.y * (w / 2) + sample.x) + c / 2];
            float v = halfValue(std::uint16_t(word >> (16 * (c % 2))));
            float error = std::abs(v - sample.values[c]);
            error = std::min(error, std::abs(v - fp16[i][c]));
            require(error < .001f, "KernelNet differs from ncnn reference");
        }
}

// A file-order source with no resident Bayer planes in the ESD4D descriptors.
struct TestLoader final : FrameLoader {
    explicit TestLoader(const std::vector<BurstFrame>& data) : data(data) {}
    const std::vector<BurstFrame>& data;
    std::vector<size_t> reads;
    std::vector<const uint16_t*> buffers;
    size_t failAt = SIZE_MAX;
    std::future<void> finishSecond;
    void load(size_t id, std::vector<uint16_t>& plane) override {
        if (id == failAt) throw std::runtime_error("test decode failed");
        if (reads.size() == 2 && finishSecond.valid()) finishSecond.get();
        const auto& source = data.at(id).pixels;
        plane.resize(source.size());
        std::copy(source.begin(), source.end(), plane.begin());
        reads.push_back(id);
        if (std::find(buffers.begin(), buffers.end(), plane.data()) == buffers.end()) buffers.push_back(plane.data());
    }
    std::vector<BurstFrame> descriptors() const {
        std::vector<BurstFrame> metadata;
        for (const auto& f : data) {
            BurstFrame d;
            d.sourceIndex = metadata.size();
            d.layerMultiplier = f.layerMultiplier;
            d.format = f.format;
            d.iso = f.iso;
            d.exposureNs = f.exposureNs;
            metadata.push_back(std::move(d));
        }
        return metadata;
    }
};

void checkSparseReplay(BurstOptions opt, const std::vector<BurstFrame>& frames, const BurstResult& resident) {
    TestLoader loader(frames);
    opt.loader = &loader;
    auto replay = processBurst(opt, loader.descriptors());
    require(replay.hotPixelSites == resident.hotPixelSites && replay.normalizedBayer == resident.normalizedBayer,
            "Sparse replay changed temporal votes or pixel correction");
    // The first two sampled alternates are next in merge order and must be retained.
    for (size_t i : {0u, 1u, 2u})
        require(std::count(loader.reads.begin(), loader.reads.end(), i) == 1, "Repeated a cached sample decode");
}

void testFrameLoader() {
    BurstOptions opt;
    opt.sensor = {192, 64, 0, {}, 1024};
    opt.sensorNoise = {.0004, .000002};
    opt.tunables.enableAdaptiveNoise = false;
    std::vector<BurstFrame> input(9);
    for (size_t i = 0; i < input.size(); ++i) {
        input[i].pixels.resize(192 * 64);
        for (size_t p = 0; p < input[i].pixels.size(); ++p)
            input[i].pixels[p] = 200 + (p * 43 + i) % 130;
    }
    input[5].layerMultiplier = 2;
    const auto context = std::make_shared<photon::gpu::ComputeContext>();
    {
        // Release the first plane before the third checkout, while slot two is
        // still decoding. A slot-bound pool would allocate a third plane here.
        TestLoader source(input);
        auto settings = opt;
        settings.loader = &source;
        auto frames = source.descriptors();
        frames.resize(4);
        BurstState state{*context, settings, frames, false};
        BurstGraph graph;
        graph.add(node::NormalizeFrames);
        graph.runAll(state);
        std::promise<void> staged;
        source.finishSecond = staged.get_future();
        startAlignment(state);
        auto& worker = *state.alignment;
        auto first = worker.awaitNextFrame();
        worker.releasePixels(*first);
        staged.set_value();
        while (auto next = worker.awaitNextFrame()) worker.releasePixels(*next);
        state.alignment.reset();
        require(source.reads.size() == 4 && source.buffers.size() <= 2, "Ignored a returned plane in a different slot");
    }
    for (const auto mode : {MergeType::current, MergeType::cfaCoverage, MergeType::rapid, MergeType::phased}) {
        opt.tunables.mergeType = mode;
        opt.tunables.alignerSelect = mode == MergeType::current ? AlignerSelect::off : AlignerSelect::halide;
        opt.tunables.extendedPrecision = false;
        auto expected = processBurst(opt, input, context);
        for (bool prefetch : {false, true}) {
            TestLoader loader(input);
            auto stream = opt;
            stream.loader = &loader;
            stream.tunables.prefetchCraw = prefetch;
            stream.tunables.frameBuffers = prefetch ? 2 : 4;
            size_t done = 0;
            stream.progress = [&](size_t completed, size_t total) {
                require(completed == ++done && total == input.size(), "Unexpected merge progress");
            };
            const auto actual = processBurst(stream, loader.descriptors(), context);
            require(actual.normalizedBayer == expected.normalizedBayer && done == input.size(),
                    "Streaming changed the normalized merge");
            require(loader.reads == std::vector<size_t>{0, 5, 1, 2, 3, 4, 6, 7, 8}, "Reordered HDR loads");
            require(loader.buffers.size() <= size_t(stream.tunables.frameBuffers) &&
                    std::find(loader.buffers.begin(), loader.buffers.end(), actual.normalizedBayer.data()) !=
                        loader.buffers.end(), "Readback did not reuse the bounded pool");
        }
        // Allow one half step for drivers truncating FP32 mix(0.25,0.25,1/3)
        // at the conversion boundary. The reference itself must round-trip exactly.
        // Check the first frame, followed by ping-pong and debug readback conversions.
        BurstFrame flat;
        flat.pixels.assign(192 * 64, 256);
        auto precise = opt;
        precise.tunables.alignerSelect = AlignerSelect::off;
        precise.tunables.extendedPrecision = true;
        size_t probes = 0;
        precise.inspectMerge = [&](size_t, float, float, float, const uint32_t* a, const uint32_t*, const uint32_t* b) {
            ++probes;
            auto flatQuad = [](uint32_t xy) {
                return std::abs(int(xy >> 16) - 0x3400) <= 1 && std::abs(int(xy & 65535) - 0x3400) <= 1;
            };
            if ((probes == 1 && a[100] != 0x34003400) || !flatQuad(a[100]) || !flatQuad(b[100])) {
                std::ostringstream error;
                error << "Extended inspection mismatch in mode " << int(mode) << " frame " << probes
                      << ": " << std::hex << a[100] << " -> " << b[100];
                throw std::runtime_error(error.str());
            }
        };
        for (int count : {1, 4}) {
            auto out = processBurst(precise, std::vector<BurstFrame>(count, flat), context);
            require(out.normalizedBayer.size() == flat.pixels.size() &&
                    std::all_of(out.normalizedBayer.begin(), out.normalizedBayer.end(), [=](uint16_t v) {
                        return std::abs(int(v) - 0x3400) <= (count == 1 ? 0 : 1);
                    }),
                    "Extended accumulation changed a flat image");
        }
        require(probes == 3, "Extended inspection skipped an alternate");
    }
    // At this point each accepted change is smaller than half a binary16 ULP.
    // The second half of the burst must still affect the final FP32 mean.
    {
        auto longBurst = opt;
        longBurst.sensor = {48, 38, 0, {}, 1024};
        longBurst.sensorNoise = {0, 16};
        longBurst.tunables.mergeType = MergeType::current;
        longBurst.tunables.alignerSelect = AlignerSelect::off;
        longBurst.tunables.extendedPrecision = true;
        std::vector<BurstFrame> levels(2);
        levels[0].pixels.assign(48 * 38, 256);
        levels[1].pixels.assign(48 * 38, 264);
        TestLoader source(levels);
        longBurst.loader = &source;
        std::vector<BurstFrame> metadata(256);
        for (size_t i = 128; i < metadata.size(); ++i) metadata[i].sourceIndex = 1;
        auto merged = processBurst(longBurst, std::move(metadata), context);
        require(std::abs(halfValue(merged.normalizedBayer[500]) - 260.f / 1024) < .0003f &&
                source.buffers.size() <= 3 && source.reads.size() == 256,
                "Late sub-ULP contributions were lost on a long merge");
    }
    opt.tunables.prefetchCraw = true;
    for (bool cancel : {false, true}) {
        TestLoader loader(input);
        opt.loader = &loader;
        if (cancel) opt.progress = [](size_t, size_t) { throw std::runtime_error("test cancellation"); };
        else loader.failAt = 3;
        try {
            processBurst(opt, loader.descriptors(), context);
            throw std::runtime_error("Silently accepted incomplete burst");
        } catch (const std::runtime_error& e) {
            require(std::string_view(e.what()) == (cancel ? "test cancellation" : "test decode failed"),
                    "Lost worker or cancellation exception");
        }
    }
    // Many more checkouts than the old 128 limit. Include a non-Halide motion
    // provider, which must retain its own reference rather than recycling it.
    TestLoader loader(input);
    opt.loader = &loader;
    opt.progress = {};
    opt.motion = [&](size_t, const BurstFrame& ref, const BurstFrame& alt) {
        require(ref.pixels[0] == f32ToF16(200.f / 1024) && ref.pixels != alt.pixels,
                "External matcher lost its reference or alternate");
        return Warp{};
    };
    auto metadata = loader.descriptors();
    metadata.resize(1025, metadata[1]);
    BurstState state{*context, opt, metadata, false};
    BurstGraph graph;
    graph.add(node::NormalizeFrames);
    graph.runAll(state);
    startAlignment(state);
    state.alignment->releaseReferenceForMerge();
    while (auto f = state.alignment->awaitNextFrame()) state.alignment->releasePixels(*f);
    state.alignment.reset();
    require(loader.reads.size() == 1025 && loader.buffers.size() <= 4, "Unbounded long-burst pool");
}

void testHotPixels() {
    BurstOptions opt;
    opt.sensor = {48, 38, 1, {}, 4096};
    opt.tunables.alignerSelect = AlignerSelect::off;
    opt.sensorNoise = {.0001, .000001};
    opt.tunables.enableHotPixelCorrection = true;
    std::vector<BurstFrame> frames(5);
    for (auto& f : frames) {
        f.pixels.assign(48 * 38, 1024);
        f.pixels[500] = 3900;
    }
    frames[0].pixels[700] = 3900;
    auto output = processBurst(opt, frames);
    require(output.hotPixelSites == std::vector<std::size_t>{500},
            "Transient or persistent hot-pixel classification failed");
    require(output.normalizedBayer[500] == 0x3400, "Persistent site was not repaired");
    checkSparseReplay(opt, frames, output);
    opt.tunables.enableHotPixelCorrection = false;
    auto uncorrected = processBurst(opt, frames);
    require(uncorrected.hotPixelSites.empty() && uncorrected.normalizedBayer[500] > output.normalizedBayer[500],
            "Disabling the hot-pixel node still repaired the persistent site");

    // Even when there is room to check only one candidate, prioritize a
    // stronger peak over a weak, earlier site. Never discard the whole scan.
    opt.tunables.enableHotPixelCorrection = true;
    opt.tunables.enableAdaptiveNoise = false;
    opt.tunables.MAX_HOT_PIXELS = 1;
    HotPixelStats stats;
    opt.hotPixelStats = &stats;
    frames[0].pixels[700] = 1024;
    frames[0].pixels[300] = 1100;
    auto overflow = processBurst(opt, frames);
    require(stats.candidates == 2 && stats.verifiedCandidates == 1 && !stats.rejectedOverfull &&
            overflow.hotPixelSites == output.hotPixelSites && overflow.normalizedBayer[500] == 0x3400,
            "Candidate budget discarded the strong defect or skipped the whole scan");

    // Two equally strong defects still produce one deterministic correction
    // under a one-site CPU budget, regardless of GPU workgroup order.
    for (auto& frame : frames) frame.pixels[1000] = 3900;
    auto limited = processBurst(opt, frames);
    require(stats.candidates == 3 && stats.verifiedCandidates == 1 &&
            limited.hotPixelSites == std::vector<size_t>{500}, "Strong tier budget was not deterministic");

    // Exactly full: the compact list must include its last entry. With one
    // fewer slot, the bitmap must recover both strong sites in sensor order.
    opt.tunables.MAX_HOT_PIXELS = 3;
    auto full = processBurst(opt, frames);
    require(stats.candidates == 3 && stats.verifiedCandidates == 3 &&
            full.hotPixelSites == std::vector<size_t>{500, 1000}, "Full compact list lost or reordered a defect");
    opt.tunables.MAX_HOT_PIXELS = 2;
    auto dense = processBurst(opt, frames);
    require(stats.candidates == 3 && stats.verifiedCandidates == 2 && dense.hotPixelSites == full.hotPixelSites &&
            dense.normalizedBayer == full.normalizedBayer, "Bitmap fallback changed the corrected image");
}

void testShadowHotPixels() {
    BurstOptions opt;
    constexpr int w = 192, h = 64;
    opt.sensor = {w, h, 1, {64, 64, 64, 64}, 1023};
    opt.sensorNoise = {.00148, .0000077};
    opt.tunables.enableAdaptiveNoise = false;
    opt.tunables.alignerSelect = AlignerSelect::off;
    opt.tunables.enableHotPixelCorrection = true;
    HotPixelStats stats;
    opt.hotPixelStats = &stats;
    constexpr size_t persistent = 12 * w + 25, blink = 36 * w + 19;
    std::vector<BurstFrame> frames(15);
    for (int i = 0; i < 15; ++i) {
        auto& pixels = frames[i].pixels;
        pixels.assign(w * h, 64);
        pixels[persistent] = 93;
        // Paired intermittent defects: neither appears in the reference.
        if (i % 2) pixels[blink] = pixels[blink + 2] = 116;
        if (i == 0 || i == 7) pixels[blink + 16] = 1023; // Two flashes are not evidence.
        for (int y = -1; y <= 1; ++y)
            for (int x = -1; x <= 1; ++x) pixels[blink + 36 + y * w + x] = 85;
        pixels[blink + 36] = 103;
    }
    const auto result = processBurst(opt, frames);
    require(stats.candidates >= 5 && result.hotPixelSites == std::vector<size_t>{persistent, blink, blink + 2},
            "Shadow scan missed a blinking pair or accepted flashes or a light source");
    require(result.normalizedBayer[persistent] == 0, "Shadow repair did not restore black");
    checkSparseReplay(opt, frames, result);
    // Halide leaves alternates packed for both GPU proposals and sparse CPU
    // verification. Include an LSB-first depth alongside the camera layouts.
    opt.tunables.alignerSelect = AlignerSelect::halide;
    for (unsigned bits : {10u, 12u, 13u, 14u}) {
        const unsigned scale = 1u << (bits - 10);
        opt.sensor.black.fill(64.f * scale);
        opt.sensor.white = 1023.f * scale;
        auto scaled = frames;
        for (auto& frame : scaled)
            for (auto& pixel : frame.pixels) pixel *= scale;
        // The middle probe is the only GPU evidence for the blinking pair.
        // Without the low bits both codes become 72 * scale, below threshold.
        auto& probe = scaled[scaled.size() / 2].pixels;
        probe[blink] = 75 * scale - 1;
        probe[blink + 2] = 76 * scale - 1;
        const auto expected = processBurst(opt, scaled);
        const auto candidates = stats.candidates;
        for (auto& frame : scaled) frame = packFrame(std::move(frame), bits);
        const auto actual = processBurst(opt, std::move(scaled));
        require(stats.candidates == candidates && actual.hotPixelSites == result.hotPixelSites &&
                actual.hotPixelSites == expected.hotPixelSites && actual.normalizedBayer == expected.normalizedBayer,
                "Packed shadow probe changed defect detection or repair");
    }
}

void testAdaptiveHotPixels() {
    BurstOptions opt;
    opt.sensor = {192, 64, 2, {63, 61, 65, 62}, 1023};
    opt.sensorNoise = {.001, .00001};
    opt.tunables.enableAdaptiveNoise = false;
    opt.tunables.mergeType = MergeType::phased;
    opt.tunables.alignerSelect = AlignerSelect::halide;
    opt.tunables.enableHotPixelCorrection = true;
    HotPixelStats stats;
    opt.hotPixelStats = &stats;
    namespace fs = std::filesystem;
    const auto root = fs::temp_directory_path() / ("photon-hot-" + std::to_string(std::random_device{}()));
    require(fs::create_directory(root), "Could not create isolated map directory");
    opt.hotPixelDirectory = root / "2-192x64";
    require(countSavedHotPixels(root) == 0, "Empty hot-pixel store counted sites");
    {
        // More than eight repair chunks, including two neighboring defects
        // straddling the first chunk boundary and a partial final chunk.
        auto large = opt;
        large.sensor = {288, 272, 0, {}, 1024};
        large.tunables.enableHotPixelDetection = false;
        large.hotPixelDirectory = root / "2-288x272";
        BurstFrame frame;
        frame.exposureNs = 1000000;
        frame.pixels.assign(288 * 272, 256);
        HotPixelMap defects;
        for (unsigned i = 0; i < 4201; ++i) {
            const unsigned x = 4 + (i % 70) * 4 - (i == 512 ? 2 : 0), y = 4 + (i / 70) * 4;
            defects.push_back({frame.exposureNs, x, y, 1, frame.iso});
            frame.pixels[y * 288 + x] = 1023;
        }
        saveHotPixels(large, frame, defects);
        auto stacked = frame.pixels;
        repairMappedStack(large, frame.exposureNs, stacked.data());
        require(stacked == std::vector<uint16_t>(stacked.size(), 256),
                "Unlimited correction read an adjacent defect");
        auto result = processBurst(large, {packFrame(frame, 10)});
        require(stats.correctedPerFrame == std::vector<int>{4201} &&
                result.normalizedBayer == std::vector<uint16_t>(frame.pixels.size(), 0x3400),
                "Parallel hot-pixel correction skipped a chunk or read a defect");
        resetHotPixelMaps(root);
    }
    constexpr size_t site = 20 * 192 + 27;
    BurstFrame raw;
    raw.exposureNs = 70000000;
    raw.iso = 3200;
    raw.pixels.assign(192 * 64, 80);
    raw.pixels[site] = 160;
    // A persistent scene point illuminates its neighboring colors too.
    const size_t point = site + 80;
    for (int y = -1; y <= 1; ++y)
        for (int x = -1; x <= 1; ++x) raw.pixels[point + 192 * y + x] = 130;
    raw.pixels[point] = 160;
    photon::CaptureTimings worker;
    opt.alignmentWorkerTimings = &worker;
    // No prior map or shutter metadata: repair isolated peaks in the merged
    // plane only. Keep the point source, low noise and untouched U16 samples.
    for (int cfa = 0; cfa < 4; ++cfa) {
        auto options = opt;
        options.sensor.cfa = cfa;
        auto expected = raw.pixels;
        for (auto& sample : expected) sample = sample * 64 + 3;
        expected[site] = expected[site - 2];
        expected[site + 40] += 450;
        auto stacked = expected;
        for (size_t offset : {0, 9, 192 + 16, 192 + 25}) stacked[site + offset] = 65535;
        repairMappedStack(options, 0, stacked.data());
        require(stacked == expected, "Unlimited missed an isolated peak or changed scene detail");
        repairMappedStack(options, raw.exposureNs, stacked.data());
        require(stacked == expected && loadHotPixels(options, {}).empty(),
                "Unlimited learned from a single merged plane or changed clean data");
    }
    auto live = processBurst(opt, std::vector<BurstFrame>(5, packFrame(raw, 10)));
    require(worker.summary().find("hotPixelWait=") == std::string::npos, "Started provisional alignment without a map");
    require(live.hotPixelSites == std::vector<size_t>{site} && stats.correctedPerFrame == std::vector<int>(5, 1),
            "Streamed correction missed the hot pixel or learned a scene point");
    auto map = loadHotPixels(opt, raw);
    require(map.size() == 1 && map[0].x == 27 && map[0].y == 20 && map[0].iso == 3200 &&
            map[0].exposureNs == raw.exposureNs && map[0].confidence >= .6f, "Bad persisted hot-pixel entry");
    const auto file = std::filesystem::directory_iterator(opt.hotPixelDirectory)->path();
    std::filesystem::last_write_time(file, std::filesystem::last_write_time(file) - std::chrono::hours(1));
    const auto stamp = std::filesystem::last_write_time(file);
    {
        // Unlimited uses the individual shutter, not total integration time.
        // Give other CFA colors distinct levels and retain all 16 bits of precision.
        auto expected = raw.pixels;
        for (size_t i = 0; i < expected.size(); ++i)
            expected[i] = (i % 2 == 1 && (i / 192) % 2 == 0) ? 45679 : 12345;
        expected[point] = 65535; // Unmapped bright site.
        auto input = expected;
        input[site] = 65535;
        auto stacked = input;
        auto options = opt;
        options.tunables.enableHotPixelCorrection = false;
        repairMappedStack(options, raw.exposureNs, stacked.data());
        require(stacked == input, "Disabled Unlimited correction changed the stack");
        options.tunables.enableHotPixelCorrection = true;
        options.tunables.enableHotPixelDetection = false;
        repairMappedStack(options, raw.exposureNs / 2 - 1, stacked.data());
        require(stacked == input, "Unlimited applied a map below its shutter threshold");
        repairMappedStack(options, raw.exposureNs / 2, stacked.data());
        require(stacked == expected && std::filesystem::last_write_time(file) == stamp,
                "Unlimited failed to apply the learned map read-only at its shutter threshold");
    }
    processBurst(opt, std::vector<BurstFrame>(5, raw));
    require(std::filesystem::last_write_time(file) == stamp, "Identical evidence rewrote a fully confident map");
    opt.tunables.enableHotPixelDetection = false;
    worker = {};
    auto saved = processBurst(opt, std::vector<BurstFrame>(5, raw));
    require(worker.summary().find("hotPixelWait=") == std::string::npos, "Map-only mode waited for detection");
    require(!stats.candidates && saved.normalizedBayer == live.normalizedBayer,
            "Map-only merge rescanned or disagreed with streamed correction");
    auto early = raw;
    early.exposureNs /= 2;
    early.pixels[site] = 82; // below the proposal floor
    auto shortFrame = early;
    --shortFrame.exposureNs;
    auto clean = early;
    clean.pixels[site] = 80;
    auto predictive = processBurst(opt, {early});
    opt.tunables.enableHotPixelCorrection = false;
    require(predictive.hotPixelSites == live.hotPixelSites &&
            predictive.normalizedBayer == processBurst(opt, {clean}).normalizedBayer,
            "Single-frame prediction failed at one stop below learned exposure");
    opt.tunables.enableHotPixelCorrection = true;
    processBurst(opt, {shortFrame, early, raw});
    require(stats.correctedPerFrame == std::vector<int>({0, 1, 1}), "Map ignored per-frame exposure");
    early.cropOrigin[0] = 2;
    require(processBurst(opt, {early}).hotPixelSites.empty(), "History leaked to a different crop");
    opt.tunables.enableHotPixelDetection = true;
    opt.tunables.updateHotPixelMap = false;
    auto extra = raw;
    extra.pixels[site + 20] = 160;
    const auto packedExtra = packFrame(extra, 12);
    auto handoff = processBurst(opt, {packedExtra, packedExtra, extra, packedExtra, extra});
    require((worker.summary().find("hotPixelWait=") != std::string::npos) == usesHalideAlignment(opt, 5),
            "Warm-map detection did not overlap Halide alignment");
    require(handoff.hotPixelSites == std::vector<size_t>{site, site + 20} &&
            stats.correctedPerFrame == std::vector<int>(5, 2) && handoff.normalizedBayer == live.normalizedBayer &&
            loadHotPixels(opt, raw).size() == 1, "New defect missed a frame or changed frozen history");
    opt.alignmentWorkerTimings = nullptr;
    opt.tunables.updateHotPixelMap = true;
    opt.tunables.MAX_REASONABLE_HOTPIXELS = 1;
    require(processBurst(opt, {extra, extra, extra}).hotPixelSites.size() == 2 && !stats.rejectedOverfull &&
            loadHotPixels(opt, raw).size() == 1, "Saved map limit vetoed live correction or overflowed storage");
    raw.pixels[site] = 62;
    processBurst(opt, {raw, raw, raw});
    auto faded = loadHotPixels(opt, raw);
    require(faded.size() == 1 && faded[0].confidence < map[0].confidence, "Confidence did not decay on dark evidence");
    raw.pixels[site] = 160;
    raw.exposureNs /= 2;
    processBurst(opt, {raw, raw, raw});
    auto reinforced = loadHotPixels(opt, raw);
    require(reinforced.size() == 1 && reinforced[0].exposureNs == raw.exposureNs &&
            reinforced[0].confidence > faded[0].confidence, "Reconfirmation did not learn a shorter shutter");
    // A provisional site can fall below the confidence floor during detection.
    // Release the worker even when there are no final repairs to publish.
    reinforced.front().confidence = .6f;
    saveHotPixels(opt, raw, reinforced);
    auto dark = raw;
    dark.pixels[site] = 62;
    const auto packedDark = packFrame(dark, 14);
    auto expired = processBurst(opt, {packedDark, packedDark, packedDark});
    require(expired.hotPixelSites.empty() && stats.correctedPerFrame == std::vector<int>(3, 0),
            "Empty live plan retained a provisional correction");
    std::ofstream(file, std::ios::binary | std::ios::app).put('!');
    require(processBurst(opt, {raw}).hotPixelSites.empty(), "Damaged map was used");
    require(countSavedHotPixels(root) == 0, "Count included a truncated or oversized map");

    // Distinct camera, stream, crop and binning profiles count separately.
    opt.hotPixelDirectory = root / "3-192x64";
    saveHotPixels(opt, raw, map);
    auto second = map.front();
    second.x += 20;
    saveHotPixels(opt, early, {map.front(), second});
    const auto renamed = opt.hotPixelDirectory / "v1-192x64-2-4-0.bin";
    fs::copy_file(opt.hotPixelDirectory / file.filename(), renamed); // wrong checksum for this crop
    const auto tmp = renamed.string() + ".tmp";
    std::ofstream(tmp).put('!');
    const auto unrelated = opt.hotPixelDirectory / "other.bin";
    std::ofstream(unrelated).put('!');
    opt.hotPixelDirectory = root / "2-384x128";
    raw.binned = true;
    saveHotPixels(opt, raw, map);
    early.binned = true;
    saveHotPixels(opt, early, {map.front(), map.front()}); // good checksum, duplicate site
    require(countSavedHotPixels(root) == 4, "Profile count missed valid sites or counted corrupt maps");
    resetHotPixelMaps(root);
    require(countSavedHotPixels(root) == 0 && !fs::exists(file) && !fs::exists(renamed) && !fs::exists(tmp) &&
            fs::is_empty(opt.hotPixelDirectory) && fs::exists(unrelated), "Reset missed maps or deleted unrelated data");
    fs::remove_all(root);
    resetHotPixelMaps(root);
    require(countSavedHotPixels(root) == 0 && !fs::exists(root), "Missing map store should stay empty");
}

std::pair<BurstFrame, BurstFrame> translatedPair(Sensor sensor) {
    BurstFrame a, b;
    a.format = b.format = SampleFormat::NormalizedF16;
    int w = sensor.width, h = sensor.height;
    a.pixels.resize(w * h);
    b.pixels.resize(w * h);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            float f = .4f + .13f * std::sin(x * .12f + y * .07f) + .1f * std::cos(y * .242f - x * .03f) +
                      .08f * std::sin(x * .051f + y * .162f) + .06f * std::sin(x * .3f - y * .14f);
            a.pixels[y * w + x] = f32ToF16(f);
        }
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            b.pixels[y * w + x] = a.pixels[std::clamp(y + 2, 0, h - 1) * w + std::clamp(x - 4, 0, w - 1)];
    return {a, b};
}

void testAlignment() {
    BurstOptions options;
    options.sensor = {256, 224, 0, {}, 4095};
    options.sensorNoise = {.0001, .000001};
    auto [ref, alt] = translatedPair(options.sensor);
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    auto verify = [&](const Warp& warp, float tolerance) {
        std::vector<float> errors;
        for (int y = 1; y < warp.fieldHeight - 1; ++y)
            for (int x = 1; x < warp.fieldWidth - 1; ++x) {
                auto p = &warp.field[4 * (y * warp.fieldWidth + x)];
                float dx = std::round(p[0] * 128) + p[2], dy = std::round(p[1] * 112) + p[3];
                errors.push_back(std::hypot(dx - 2, dy + 1));
            }
        auto mid = errors.begin() + errors.size() / 2;
        std::nth_element(errors.begin(), mid, errors.end());
        if (*mid > tolerance)
            throw std::runtime_error("Incorrect translation, median vector error " +
                                     std::to_string(*mid));
    };
    for (bool refine : {false, true}) {
        PreciseAlignment matcher(256, 224, ref.pixels, true, refine, true);
        verify(matcher.estimate(alt.pixels, 1, .0001f, .000001f, false), .65f);
    }
    options.tunables.alignerSelect = AlignerSelect::halide;
    options.tunables.enableAdaptiveNoise = false;
    auto shorter = alt;
    shorter.layerMultiplier = 1.5f;
    auto parallel = processBurst(options, {ref, alt, shorter});
    PreciseAlignment sequential(256, 224, ref.pixels, options.tunables.halideAccurateSubpixel, options.tunables.refineNet, true);
    std::vector<std::size_t> visited;
    options.motion = [&, &expectedPixels = ref.pixels](std::size_t index, const BurstFrame& reference,
                                                       const BurstFrame& frame) {
        require(reference.pixels == expectedPixels, "External matcher lost the reference frame");
        visited.push_back(index);
        return sequential.estimate(frame.pixels, 1 / frame.layerMultiplier,
                                   float(options.sensorNoise.s), float(options.sensorNoise.o), false);
    };
    auto serial = processBurst(options, {ref, alt, shorter});
    require(visited == std::vector<std::size_t>{2, 1} && serial.normalizedBayer == parallel.normalizedBayer &&
            serial.kernelMap == parallel.kernelMap, "Overlapped matching changed HDR order or output");
    options.motion = {};
    shorter.homography = std::array<float,9>{};
    try {
        processBurst(options, {ref, alt, shorter});
        throw std::runtime_error("Failed gyro match did not reach the caller");
    } catch (const std::invalid_argument&) {}
#endif
    std::array<float, 9> matrix{1, 0, 0, 0, 1, 0, 4, -2, 1};
    auto prewarp = prewarpBayer(options.sensor, alt.pixels, matrix);
    for (int y = 4; y < 220; ++y)
        for (int x = 4; x < 252; ++x)
            require(prewarp[y * 256 + x] == ref.pixels[y * 256 + x], "Gyro prewarp changed Bayer parity");
}

void testNoiseCalibration() {
    BurstOptions opts;
    opts.sensor = {640, 384, 0, {}, 4095};
    opts.sensorNoise = {.00015, .000004};
    std::vector<BurstFrame> frames(3);
    std::mt19937 rng(54);
    std::normal_distribution<float> normal;
    for (auto& frame : frames) {
        frame.iso = 800;
        frame.format = SampleFormat::NormalizedF16;
        for (int y = 0; y < opts.sensor.height; ++y)
            for (int x = 0; x < opts.sensor.width; ++x) {
                float mean = .015f + .30f * x / opts.sensor.width;
                float noisy =
                    mean + normal(rng) * std::sqrt(mean * opts.sensorNoise.s + opts.sensorNoise.o);
                frame.pixels.push_back(f32ToF16(std::clamp(noisy, 0.f, 1.f)));
            }
    }
    photon::gpu::ComputeContext context;
    BurstState state{context, opts, frames, false};
    state.result.geometry = geometryFor(opts.sensor);
    const auto& geometry = state.result.geometry;
    auto& guide = state.reference.guide;
    guide = kernelLuma(geometry, packBayer(opts.sensor, frames[0].pixels, frames[0].format, 1));
    BurstGraph graph;
    graph.add(node::EstimateNoise);
    const auto& result = state.result;
    bool committed = false;
    opts.calibration.commit = [&](NoiseModel model, float confidence) {
        require(confidence >= .8f, "Low confidence measurement reached memory");
        committed = true;
        return std::optional<NoiseModel>{model};
    };
    graph.runAll(state);
    require(result.measuredNoise && result.noiseConfidence > 0 && committed == (result.noiseConfidence >= .8f),
            "Image estimate did not follow confidence policy");
    const double predicted = result.appliedNoise.s * .15 + result.appliedNoise.o;
    const double expected = opts.sensorNoise.s * .15 + opts.sensorNoise.o;
    require(std::abs(std::sqrt(predicted / expected) - 1) < .25, "Incorrect guide noise sigma");
    // A dim scene can span multiple shadow levels with no midtone tiles.
    const int width = geometry.rawHalfWidth + geometry.shiftX;
    const int height = geometry.rawHalfHeight + geometry.shiftY;
    for (int y = 0; y < height; ++y)
        for (int x = 0; x < width; ++x) {
            const float mean = x < width / 2 ? .003f : .018f;
            const float deviation = std::sqrt((.0025f * mean + .000018f) / 4.f);
            guide[y * kernelLumaWidth(geometry) + x] = std::sqrt(std::max(0.f, mean + normal(rng) * deviation));
        }
    committed = false;
    graph.runAll(state);
    require(result.measuredNoise && result.noiseConfidence > 0 && committed == (result.noiseConfidence >= .8f),
            "Smooth shadow levels did not produce a scored image estimate");
    const auto covered = *result.measuredNoise;
    opts.calibration.allowLowCoverage = true;
    graph.runAll(state);
    require(result.measuredNoise && result.measuredNoise->s == covered.s && result.measuredNoise->o == covered.o,
            "Replay changed an already covered guide estimate");

    // A narrow-range prediction is usable on a live ISO miss or replay,
    // but must never be committed to the live noise map.
    for (auto& v : guide)
        v = std::sqrt(std::max(0.f, .0003f + normal(rng) * .0002f));
    committed = false;
    opts.calibration.allowLowCoverage = false;
    graph.runAll(state);
    require(!result.measuredNoise && result.appliedNoise.s == opts.sensorNoise.s && !committed,
            "Strict estimation bypassed the coverage check");
    opts.calibration.prior = NoiseModel{.00023, .000008};
    graph.runAll(state);
    require(!committed && !result.measuredNoise && result.appliedNoise.s == .00023 && result.appliedNoise.o == .000008,
            "Low coverage displaced a stored ISO estimate");
    opts.calibration.prior.reset();
    opts.calibration.allowLowCoverage = true;
    graph.runAll(state);
    require(!committed && result.noiseConfidence == 0 && result.measuredNoise &&
            result.appliedNoise.s == result.measuredNoise->s && result.appliedNoise.o == result.measuredNoise->o &&
            result.appliedNoise.s > 0 && result.appliedNoise.o > 0 && result.appliedNoise.s != opts.sensorNoise.s,
            "Missing ISO estimate did not use a render-only prediction");
    opts.calibration.prior = NoiseModel{.00023, .000008};
    opts.tunables.enableNoiseStore = false;
    graph.runAll(state);
    require(!committed && result.measuredNoise && result.appliedNoise.s == .00023 && result.appliedNoise.o == .000008,
            "Device storage preference disabled an embedded prior");
    opts.tunables.enableNoiseStore = true;
    std::fill(guide.begin(), guide.end(), 0.f);
    committed = false;
    graph.runAll(state);
    require(!committed && !result.measuredNoise && result.noiseConfidence == 0 && result.appliedNoise.s == .00023,
            "Black frame altered or discarded the stored model");
    opts.calibration.prior.reset();
    graph.runAll(state);
    require(!committed && !result.measuredNoise && result.appliedNoise.s == opts.sensorNoise.s &&
            result.appliedNoise.o == opts.sensorNoise.o, "Empty memory lost the black-frame fallback");
}

void testWarp() {
    Sensor s{82, 70, 1, {}, 4095};
    auto g = geometryFor(s);
    auto [ref, alt] = translatedPair(s);
    auto source = packBayer(s, alt.pixels, alt.format, 1);
    auto base = packBayer(s, ref.pixels, ref.format, 1);
    PackedQuads kernels(std::size_t(g.kernelWidth) * g.kernelHeight * 2);
    for (std::size_t i = 0; i < kernels.size(); i += 2)
        kernels[i] = 0x3c003c00;
    auto checkTranslation = [&](const Warp& warp) {
        for (bool robust : {false, true}) {
            RobustMerge merge(g, base, kernels, robust);
            merge.addFrame(source, warp, 0, 1, 1);
            auto out = unpackBayer(g, merge.result());
            for (int y = 12; y < s.height - 12; ++y)
                for (int x = 12; x < s.width - 12; ++x) {
                    auto i = y * s.width + x;
                    if (std::abs(halfValue(out[i]) - halfValue(ref.pixels[i])) >= .002f)
                        throw std::runtime_error("Translated warp " + std::to_string(int(warp.motionModel)) +
                                                 " sampler=" + std::to_string(int(warp.sampling)) +
                                                 " robust=" + std::to_string(robust) + " at " +
                                                 std::to_string(x) + "," + std::to_string(y) +
                                                 " produced " + std::to_string(halfValue(out[i])) +
                                                 " expected " + std::to_string(halfValue(ref.pixels[i])));
                }
        }
    };

    Warp tiles;
    tiles.field = {2.f / g.rawHalfWidth, -1.f / g.rawHalfHeight, 0, 0};
    for (auto sampler : {HalideMergeSampling::texel, HalideMergeSampling::nearest, HalideMergeSampling::bilinear,
                         HalideMergeSampling::cubic, HalideMergeSampling::lanczos2}) {
        tiles.sampling = sampler;
        checkTranslation(tiles);
    }

    Warp gyro;
    gyro.motionModel = MotionModel::gyro;
    gyro.homography = {1, 0, 0, 0, 1, 0, 4, -2, 1};
    checkTranslation(gyro);

    Warp flow;
    flow.motionModel = MotionModel::flowNet;
    flow.field = {2, -1, 0, 0};
    checkTranslation(flow);
}
} // namespace
int main() try {
    testKernelNet(); // Exercise first-use warmup before any test submits a burst.
    testTunables();
    testBayer();
    testPackedBurst();
    testFrameLoader();
    testMergeReplay();
    testRapidReconstruction();
    testRapidRejection();
    testPhased();
    testUnavailableWarpSamples();
    testMotionNoiseCleanup();
    testMotionCleanupRamp();
    testHalfPacking();
    testStagingAndLuma();
    testPackedRaw();
    testHotPixels();
    testShadowHotPixels();
    testAdaptiveHotPixels();
    testAlignment();
    testNoiseCalibration();
    testWarp();
    std::cout << "Bayer, KernelNet, defect correction, motion and warp checks passed\n";
} catch (const std::exception& e) {
    std::cerr << e.what() << '\n';
    return 1;
}
