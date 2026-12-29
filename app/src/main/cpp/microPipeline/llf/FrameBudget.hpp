#pragma once

#include <cstdint>

namespace photon::microPipeline {
// Choose the next frame's concurrency, never its resolution. A single scheduling
// hiccup should not wake another core. Extra cores cost power, so shed them
// again after sustained headroom. Actual dispatch also checks the live cpuset.
class FrameBudget {
    int target = 2;
    int pressure = 0;
    int spare = 0;

    void change(int next) {
        target = next;
        pressure = spare = 0;
    }

public:
    static bool valid(int64_t intervalNs) { return intervalNs > 0 && intervalNs <= 500000000; }
    int requested(int64_t intervalNs) const { return valid(intervalNs) ? target : 2; }

    void observe(int64_t intervalNs, int64_t elapsedNs, int used) {
        if (!valid(intervalNs) || elapsedNs <= 0 || used < 2) {
            change(2);
            return;
        }
        if (used < target) change(used);
        if (elapsedNs >= intervalNs * 80 / 100) {
            spare = 0;
            if (target < 4 && ++pressure >= 3) change(target + 1);
        } else {
            if (pressure) --pressure;
            if (elapsedNs <= intervalNs * 55 / 100) {
                if (target > 2 && ++spare >= 24) change(target - 1);
            } else {
                spare = 0;
            }
        }
    }
};
} // namespace photon::microPipeline
