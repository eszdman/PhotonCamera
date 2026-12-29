#pragma once

#include <algorithm>
#if defined(__ANDROID__) || defined(__linux__)
#include <sched.h>
#endif

namespace photon::microPipeline {
#if defined(__ANDROID__) || defined(__linux__)
// One instance per thread. The physical efficiency tier is immutable; the
// kernel can change the effective mask at any time, even after a successful set.
class EfficiencyMask {
    cpu_set_t tier{};
    cpu_set_t lastDenied{};
    unsigned retry = 0;
    bool boundOnce = false;

    int verified(const cpu_set_t& actual) const noexcept {
        cpu_set_t subset{};
        CPU_AND(&subset, &actual, &tier);
        return CPU_EQUAL(&subset, &actual) ? int(CPU_COUNT(&actual)) : 0;
    }
public:
    EfficiencyMask() = default;
    explicit EfficiencyMask(const cpu_set_t& physical) : tier(physical) {}
    bool starting() const noexcept { return !boundOnce && CPU_COUNT(&tier) != 0; }
    int limit() const noexcept {
        return std::clamp(int(CPU_COUNT(&tier)), starting() ? 2 : 1, 4);
    }

    // Borrow at most two CPUs from the current Android mask only during
    // launch. Never widen the mask or revive borrowing after migration.
    int capacityFor(const cpu_set_t& current, bool launch) const noexcept {
        const int count = verified(current);
        if (count) return std::min(count, launch ? 2 : 4);
        if (launch && starting() && CPU_COUNT(&current) >= 2) return 2;
        return 1;
    }
    int capacity(bool launch) const noexcept {
        cpu_set_t current{};
        if (!CPU_COUNT(&tier) || sched_getaffinity(0, sizeof(current), &current)) return 1;
        return capacityFor(current, launch);
    }

    // Return zero if the efficiency pin is unverified. The separate launch
    // policy still requires a readable multi-CPU mask on each participant.
    template<class Read, class Write>
    int ensure(Read read, Write write, bool initial = false) noexcept {
        if (!CPU_COUNT(&tier)) return 0;
        cpu_set_t current{};
        if (!read(current)) return 0;
        const int ready = verified(current);
        if (ready) boundOnce = true;
        if (ready && !initial) {
            retry = 0;
            return ready;
        }
        // Do not carry a launch denial into the first unrestricted frame,
        // particularly for helpers asleep throughout the launch boost.
        if (retry && !initial && CPU_EQUAL(&lastDenied, &current)) {
            --retry;
            return 0;
        }
        cpu_set_t target{};
        CPU_AND(&target, &current, &tier);
        // The inherited launch affinity is not the kernel's cpuset limit.
        // It may exclude every little CPU. Request just the physical tier;
        // sched_setaffinity still enforces the actual cpuset and online CPUs.
        if (!CPU_COUNT(&target)) target = tier;
        lastDenied = current;
        retry = 7; // Back off only while the same restriction persists.
        if (!write(target)) return 0;
        cpu_set_t actual{};
        if (!read(actual) || !verified(actual)) {
            write(current); // Best effort: never trust an unconfirmed change.
            return 0;
        }
        boundOnce = true;
        retry = 0;
        return verified(actual);
    }
    int ensureCurrent(bool initial = false) noexcept {
        return ensure([](cpu_set_t& m) { return !sched_getaffinity(0, sizeof(m), &m); },
                      [](const cpu_set_t& m) { return !sched_setaffinity(0, sizeof(m), &m); },
                      initial);
    }
};
#endif

#ifdef __ANDROID__
using ThreadPlacement = EfficiencyMask;
#else
// Native tests request concurrency explicitly, without pinning their host.
struct ThreadPlacement {
    bool enabled = false;
    int limit() const { return enabled ? 4 : 1; }
    bool starting() const { return false; }
    int capacity(bool launch) const { return launch ? std::min(limit(), 2) : limit(); }
    int ensureCurrent(bool = false) const { return enabled ? 4 : 0; }
};
#endif
} // namespace photon::microPipeline
