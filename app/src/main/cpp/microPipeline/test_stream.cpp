#include "MicroPipeline.hpp"
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <new>

namespace {
// Include both LLF threads. Count even the first render after a
// settings change, not just the easy case of a warmed-up vector capacity.
std::atomic<size_t> allocations{0};
void* allocate(size_t bytes) {
    ++allocations;
    if (auto* p = std::malloc(bytes ? bytes : 1)) return p;
    throw std::bad_alloc();
}
}

void* operator new(size_t bytes) { return allocate(bytes); }
void* operator new[](size_t bytes) { return allocate(bytes); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, size_t) noexcept { std::free(p); }
void operator delete[](void* p, size_t) noexcept { std::free(p); }

int main() {
    using namespace photon::microPipeline;
    alignas(64) static uint16_t grid[320 * 240 * 4];
    alignas(64) static uint8_t out[320 * 240 * 4];
    for (size_t i = 0; i < 320 * 240 * 4; i += 4) {
        grid[i] = grid[i+1] = grid[i+2] = 0x3400; // half 0.25
        grid[i+3] = 0x3c00;
    }
    Frame frame{{1,0,0, 0,1,0, 0,0,1}, {1,1,1}, 1,0,0};
    // Force sustained pressure, including both helper promotions, within every batch.
    frame.intervalNs = 1000;
    MicroPipeline stream(ThreadPlacement{true});
    int frames = 0;
    auto render = [&] {
        const auto before = allocations.load();
        for (int i = 0; i < 16; ++i) {
            frame.variance = i * .00001f;
            if (stream.develop(grid, frame, out) || out[3] != 255 || !out[0]) return false;
            if (!stream.settings().initial.postlut.empty() && !stream.applyPostLut(out)) return false;
            ++frames;
        }
        if (allocations == before) return true;
        std::fprintf(stderr, "%zu allocations rendering %d bins\n", allocations - before,
                     stream.settings().exposure.histSize);
        return false;
    };
    if (!render()) return 1;
    for (const auto* mode : {"new", "off", "curve"}) {
        for (const auto* bins : {"16384", "16", "512", "256"}) {
            stream.loadTunables({{"pref_tunable_postpipeline_tonepipeline",mode},
                                 {"pref_tunable_autoexposurecurve_histsize",bins}});
            if (!render()) return 1;
        }
    }
    stream.loadTunables({{"pref_tunable_locallaplacian2_midtone", ".25"}});
    if (!render()) return 1;
    stream.loadTunables({{"pref_tunable_locallaplacian2_enabled", "false"}});
    if (!render()) return 1;
    stream.loadTunables({{"pref_tunable_initial_postlut", "test.png"}}, [] {
        std::shared_ptr<uint8_t> data(new uint8_t[8*8*4], std::default_delete<uint8_t[]>());
        std::fill_n(data.get(), 8*8*4, 255);
        return PostLut(std::move(data), 8, 8);
    });
    if (!render()) return 1;
    std::printf("%d frames, zero C++ heap allocations during develop\n", frames);
}
