#pragma once

#include <algorithm>
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
#include <HalideRuntime.h>
#include <stdexcept>
#endif

namespace photon::esd4d {
// Share the matcher's pool between matches. Jobs must be independent and
// non-throwing; halide_do_par_for joins them before returning to the caller.
template<class Run>
void forRawChunks(int count, int grain, Run run) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if (count > grain) {
        struct Job { int count, grain; Run& run; } job{count, grain, run};
        auto task = [](void*, int i, uint8_t* data) {
            auto& j = *reinterpret_cast<Job*>(data);
            const int begin = i * j.grain;
            j.run(begin, std::min(begin + j.grain, j.count));
            return 0;
        };
        if (halide_do_par_for(nullptr, task, 0, 1 + (count - 1) / grain, reinterpret_cast<uint8_t*>(&job)))
            throw std::runtime_error("Parallel RAW processing failed");
        return;
    }
#endif
    run(0, count);
}
} // namespace photon::esd4d
