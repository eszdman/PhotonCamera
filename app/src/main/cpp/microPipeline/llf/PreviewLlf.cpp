#include "PreviewLlf.hpp"
#include "../../postpipeline/ClassicRemap.hpp"
#include "HalideRuntime.h"
#include "micro_llf_lut.h"
#include "micro_llf_tilt.h"
#include "micro_llf_three.h"
#include "micro_llf_four.h"
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>
#ifdef __ANDROID__
#include <pthread.h>
#include <sched.h>
#endif

namespace photon::histogram {
namespace {
using namespace post::classic;
constexpr int width = 320, height = 240;

// Six AOT requests total 566400 bytes on ARM. Give each allocation aligned
// red zones and reset the whole arena only after all stripes have returned.
struct Arena {
    uint8_t bytes[576 * 1024];
    std::atomic<size_t> used{0};
    void* reserve(size_t n) {
        if (n > sizeof(bytes)) return nullptr;
        const size_t span = (n + 255) & ~size_t(63);
        const size_t offset = used.fetch_add(span, std::memory_order_relaxed);
        if (span > sizeof(bytes) || offset > sizeof(bytes) - span) return nullptr;
        return reinterpret_cast<void*>((uintptr_t(bytes + offset) + 127) & ~uintptr_t(63));
    }
};

// The caller reconstructs stripe 0. Helpers own no queued frames or pyramid
// storage: the caller waits for all participating stripes before returning.
class Stripes {
    struct Helper {
        std::condition_variable wake;
        std::thread thread;
        bool pending = false;
        bool ran = false;
        int status = 0;
    } helpers[3];
    const PreviewLlf::Placement placement;
    int available = 1;
    std::mutex lock;
    std::condition_variable finished;
    bool stopping = false;
    int outstanding = 0;
    int count = 0;
    bool launch = false;
    bool refreshPool = false;
    halide_task_t job = nullptr;
    void* context = nullptr;
    uint8_t* closure = nullptr;

    void loop(int stripe) {
#ifdef __ANDROID__
        pthread_setname_np(pthread_self(), "microLLF");
#endif
        // Explicitly set our own affinity, even if the inherited mask looks
        // correct: the system may later reset inherited masks on resume.
        auto local = placement;
        local.ensureCurrent(true);
        Helper& h = helpers[stripe - 1];
        std::unique_lock guard(lock);
        for (;;) {
            h.wake.wait(guard, [&] { return stopping || h.pending; });
            if (stopping) return;
            guard.unlock();
            // A cpuset can change between selecting a kernel and waking a
            // helper. Leave that stripe to the caller if affinity is no longer safe.
            int eligible = local.ensureCurrent();
            if (!eligible && launch) eligible = local.capacity(true);
            h.ran = stripe < count && eligible >= count;
            if (h.ran) h.status = job(context, stripe, closure);
            guard.lock();
            h.pending = false;
            if (--outstanding == 0) finished.notify_one();
        }
    }
public:
    explicit Stripes(const PreviewLlf::Placement& mask) : placement(mask) {
        // Reserve the pool from physical topology, not a transient launch
        // restriction. No thread creation or sysfs discovery during rendering.
        const int limit = placement.limit();
        for (; available < limit; ++available) {
            try {
                helpers[available - 1].thread = std::thread(&Stripes::loop, this, available);
            } catch (const std::exception&) {
                break; // Keep any helpers that were successfully started.
            }
        }
    }
    ~Stripes() {
        {
            std::lock_guard guard(lock);
            stopping = true;
        }
        for (auto& h : helpers) if (h.thread.joinable()) h.wake.notify_one();
        for (auto& h : helpers) if (h.thread.joinable()) h.thread.join();
    }
    int used = 1;
    int select(int requested, bool starting) {
        launch = starting;
        return std::min({available, placement.capacity(launch), std::max(1, requested)});
    }
    int execute(void* ctx, halide_task_t task, int bands, uint8_t* data) {
        // The two-stripe schedule is also the serial fallback. If the mask
        // shrank after selection, the caller can finish any schedule alone.
        if (selected < bands || placement.capacity(launch) < bands) {
            refreshPool = true;
            for (int i = 0; i < bands; ++i) {
                int status = task(ctx, i, data);
                if (status) return status;
            }
            return 0;
        }
        // Wake dormant helpers once on migration, not on every launch frame.
        // They bind without claiming stripes or inflating the worker count.
        const int wakeCount = (refreshPool && !launch ? available : bands) - 1;
        refreshPool = launch;
        {
            std::lock_guard guard(lock);
            context = ctx;
            closure = data;
            job = task;
            count = bands;
            outstanding = wakeCount;
            for (int i = 0; i < outstanding; ++i) helpers[i].pending = true;
        }
        for (int i = 0; i < wakeCount; ++i) helpers[i].wake.notify_one();
        int status = task(ctx, 0, data);
        {
            std::unique_lock guard(lock);
            finished.wait(guard, [&] { return outstanding == 0; });
        }
        for (int i = 1; i < bands; ++i) {
            const auto& h = helpers[i - 1];
            if (h.ran) ++used;
            if (!status) status = h.ran ? h.status : task(ctx, i, data);
        }
        return status;
    }
    int selected = 1;
};

struct Context {
    Arena arena;
    Stripes stripes;
    explicit Context(const PreviewLlf::Placement& placement) : stripes(placement) {}
};

struct Plane {
    halide_dimension_t dims[2];
    halide_buffer_t buffer{};
    template<class T> Plane(T* pixels, int w, int h) : dims{{0,w,1,0}, {0,h,w,0}} {
        buffer.host = reinterpret_cast<uint8_t*>(pixels);
        buffer.type = halide_type_of<T>();
        buffer.dimensions = 2;
        buffer.dim = dims;
    }
};
} // namespace

void installPreviewLlfHooks() {
    // Only the LLF kernels in this private DSO use Halide's user_context ABI.
    // Keep normal histogram allocation and parallelism unchanged, even when
    // histograms or other preview streams run concurrently. Never swap per frame.
    halide_set_custom_malloc([](void* ctx, size_t bytes) {
        return ctx ? static_cast<Context*>(ctx)->arena.reserve(bytes) : halide_default_malloc(ctx, bytes);
    });
    halide_set_custom_free([](void* ctx, void* ptr) {
        if (!ctx) halide_default_free(ctx, ptr);
    });
    halide_set_custom_do_par_for([](void* ctx, halide_task_t task, int first, int count, uint8_t* data) {
        if (!ctx) return halide_default_do_par_for(ctx, task, first, count, data);
        if (first != 0 || count < 2 || count > 4) return -1;
        return static_cast<Context*>(ctx)->stripes.execute(ctx, task, count, data);
    });
}

struct PreviewLlf::State {
    Context context;
    uint32_t rgba[width * height];
    float table[samples * (anchors + 1)];
    bool analytic = false;
    explicit State(const Placement& placement) : context(placement) {}
};

PreviewLlf::PreviewLlf(const Placement& placement) : state(std::make_unique<State>(placement)) {
    initRuntime();
}
PreviewLlf::~PreviewLlf() = default;

void PreviewLlf::configure(float midtone, float detail, float shadows, float highlights) {
    const float sigma = std::clamp(midtone, .001f, 1.f);
    post::classic::fill(state->table, sigma, detail, shadows, highlights);
    float* params = state->table + samples * anchors;
    params[0] = detail;
    params[1] = (shadows + highlights - 2.f) / (8 * sigma);
    params[2] = (shadows - highlights) / (8 * sigma);
    params[3] = 1.f / (4 * sigma * sigma);
    state->analytic = sigma >= .5f;
}

uint8_t* PreviewLlf::input() { return reinterpret_cast<uint8_t*>(state->rgba); }

int PreviewLlf::lastWorkerCount() const { return state->context.stripes.used; }

PreviewLlf::Result PreviewLlf::finish(uint8_t* output, int requested, bool launch) {
    auto& ctx = state->context;
    Plane src(state->rgba, width, height), dst(reinterpret_cast<uint32_t*>(output), width, height);
    Plane lut(state->table, samples, anchors + 1);
    ctx.stripes.used = 1;
    if (state->analytic) {
        ctx.arena.used = 0;
        ctx.stripes.selected = ctx.stripes.select(requested, launch);
        auto kernel = ctx.stripes.selected == 4 ? micro_llf_four :
                      ctx.stripes.selected == 3 ? micro_llf_three : micro_llf_tilt;
        if (!kernel(&ctx, &src.buffer, &lut.buffer, &dst.buffer))
            return ctx.stripes.used > 1 ? Result::Parallel : Result::Serial;
        ctx.stripes.used = 1;
    }
    ctx.arena.used = 0;
    if (!micro_llf_lut(&ctx, &src.buffer, &lut.buffer, &dst.buffer)) return Result::Lut;
    // Never publish partial stripes or permanently disable the preview on LLF failure.
    std::memcpy(output, state->rgba, sizeof(state->rgba));
    return Result::Bypassed;
}
} // namespace photon::histogram
