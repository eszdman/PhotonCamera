#include "MicroPipeline.hpp"
#include "llf/PreviewLlf.hpp"
#include "photon_histogram.hpp"
#include <algorithm>
#include <array>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <stdexcept>
#include <thread>

namespace {
using photon::histogram::PreviewLlf;
using photon::microPipeline::MicroPipeline;
using photon::tuning::Preferences;
constexpr size_t pixels = 320 * 240;
using Image = std::array<uint8_t, pixels * 4>;
alignas(64) Image base, serial, parallel, expected, narrow;
alignas(64) std::array<uint16_t, pixels * 4> raw;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "LLF failed line %d: %s\n", __LINE__, #x); std::abort(); } } while (0)

void render(MicroPipeline& pipeline, Image& output) {
    photon::microPipeline::Frame frame{{1,0,0, 0,1,0, 0,0,1}, {1,1,1}, 1,0,0};
    CHECK(!pipeline.develop(raw.data(), frame, output.data()));
    for (size_t i=3; i<output.size(); i+=4) CHECK(output[i] == 255);
}

void checkBudget() {
    photon::microPipeline::FrameBudget budget;
    constexpr int64_t period = 16666667;
    auto push = [&](int frames, int64_t elapsed) {
        while (frames--) budget.observe(period, elapsed, budget.requested(period));
        return budget.requested(period);
    };
    CHECK(push(1, 29000000) == 2); // A single outlier doesn't promote.
    CHECK(push(40, 11000000) == 2);
    CHECK(push(2, 14000000) == 2);
    CHECK(push(1, 14000000) == 3);
    CHECK(push(2, 18000000) == 3);
    CHECK(push(1, 18000000) == 4);
    CHECK(push(40, 19000000) == 4);
    CHECK(push(23, 8000000) == 4);
    CHECK(push(1, 8000000) == 3);
    CHECK(push(24, 8000000) == 2);
    CHECK(push(30, 8000000) == 2);
    CHECK(push(6, 20000000) == 4);
    CHECK(budget.requested(0) == 2 && budget.requested(500000001) == 2);
    budget.observe(period, 18000000, 2); // The OS restricted the worker.
    CHECK(budget.requested(period) == 2);
    budget.observe(period, 19000000, 1);
    CHECK(push(2, 18000000) == 2);
    CHECK(push(1, 18000000) == 3);
    budget.observe(0, 19000000, 3);
    CHECK(budget.requested(period) == 2);
}

void checkDisplay() {
    // The middle seam crosses both saturated and dark areas. The base output
    // must remain reproducible after arbitrary switches of the display node.
    for (size_t i=0; i<pixels; ++i) {
        for (int c=0; c<3; ++c) raw[4*i+c] = 0x2000 + ((i*419 + c*803) % 0x1c00);
        raw[4*i+3] = 0x3c00;
    }
    const auto original = raw;
    MicroPipeline a, b(PreviewLlf::Placement{true});
    Preferences off{{"pref_tunable_locallaplacian2_enabled", "false"}};
    a.loadTunables(off);
    render(a, base);
    a.loadTunables({});
    render(a, serial);
    render(b, parallel);
    CHECK(base != serial && serial == parallel);
    CHECK(a.response() == b.response());

    PreviewLlf one(PreviewLlf::Placement{false}), two(PreviewLlf::Placement{true});
    std::memcpy(one.input(),base.data(),base.size());
    std::memcpy(two.input(),base.data(),base.size());
    one.configure(.5f,.2f,0,0);
    two.configure(.5f,.2f,0,0);
    CHECK(one.finish(expected.data()) == PreviewLlf::Result::Serial && expected == serial);
    CHECK(two.finish(expected.data()) == PreviewLlf::Result::Parallel && expected == serial);

    // Launch cannot promote to three or four workers. Migration must wake
    // the reserve helpers without processing a stripe twice.
    for (int i=0; i<60; ++i) {
        CHECK(two.finish(expected.data(), 4, true) == PreviewLlf::Result::Parallel);
        CHECK(two.lastWorkerCount() == 2 && expected == serial);
    }
    CHECK(two.finish(expected.data(), 2) == PreviewLlf::Result::Parallel);
    CHECK(two.lastWorkerCount() == 2 && expected == serial);
    CHECK(two.finish(expected.data(), 4) == PreviewLlf::Result::Parallel);
    CHECK(two.lastWorkerCount() == 4 && expected == serial);
    CHECK(one.finish(expected.data(), 2, true) == PreviewLlf::Result::Serial && expected == serial);

    for (int i=0; i<8; ++i) {
        for (int requested : {4, 3, 1, 2, 3, 4, 2, 8, 0}) {
            int used = std::clamp(requested, 1, 4);
            CHECK(two.finish(expected.data(), requested) ==
                  (used == 1 ? PreviewLlf::Result::Serial : PreviewLlf::Result::Parallel));
            CHECK(two.lastWorkerCount() == used && expected == serial);
        }
    }
    CHECK(one.finish(expected.data(), 4) == PreviewLlf::Result::Serial);
    CHECK(one.lastWorkerCount() == 1 && expected == serial);
    Preferences profile{{"pref_tunable_locallaplacian2_midtone", ".25"},
                        {"pref_tunable_locallaplacian2_shadows", ".3"},
                        {"pref_tunable_locallaplacian2_highlights", "1.6"},
                        {"pref_tunable_locallaplacian2_detail", "1"}};
    b.loadTunables(profile);
    render(b, narrow);
    two.configure(.25f,1,.3f,1.6f);
    CHECK(two.finish(expected.data(), 4) == PreviewLlf::Result::Lut);
    CHECK(two.lastWorkerCount() == 1);
    CHECK(expected == narrow && narrow != base && narrow != serial);
    try {
        b.loadTunables({{"pref_tunable_locallaplacian2_detail", "broken"}});
        CHECK(false);
    } catch (const std::invalid_argument&) {}
    render(b, parallel);
    CHECK(parallel == narrow);
    for (auto mode : {"1", "2", "3"}) {
        b.loadTunables({{"pref_tunable_locallaplacian2_algorithm", mode}});
        render(b, parallel);
        CHECK(parallel == base);
    }
    b.loadTunables({});
    render(b, parallel);
    CHECK(parallel == serial && raw == original);

    // Concurrent contexts must never borrow another stream's arena or use
    // the preview helper for normal histogram jobs in the same Halide DSO.
    std::thread second([&] {
        for (int i=0; i<12; ++i) {
            render(b, parallel);
            CHECK(parallel == serial);
        }
    });
    for (int i=0; i<12; ++i) {
        CHECK(one.finish(expected.data()) == PreviewLlf::Result::Serial && expected == serial);
        std::array<uint32_t, 768> counts{};
        CHECK(!photon::histogram::rgba8Dense(base.data(),320,240,1280,256,counts.data()));
        size_t sum=0;
        for (auto value:counts) sum+=value;
        CHECK(sum == pixels*3);
    }
    second.join();
}
} // namespace

int main() { checkBudget(); checkDisplay(); }
