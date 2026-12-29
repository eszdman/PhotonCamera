#include "WorkerAffinity.hpp"
#include "ThreadPlacement.hpp"
#include <climits>
#include <cstdio>
#include <initializer_list>

namespace {
using namespace photon::microPipeline;
using Mask = std::bitset<128>;

bool checkLists() {
    Mask sparse;
    for (int id : {0, 1, 2, 5, 64, 65, 126, 127}) sparse[id] = true;
    if (parseCpuList<128>("0-2,5,64-65,126-127\n") != sparse ||
        !parseCpuList<8>("0-7").all() || parseCpuList<8>("3,5-6").to_ulong() != 0x68 ||
        !parseCpuList<1>("0\n").all() || parseCpuList<1>("0-1").any()) {
        std::fputs("Failed to parse physical CPU list\n", stderr);
        return false;
    }
    for (const char* text : {"", "\n", " 0", "0 ", "0\r\n", "0\n\n", "0\n1", "+1", "-1", "1-",
                             "0--2", "0-1-2", "0,3-1", "0,1,", ",1", "1,,2", "0, 1", "0,1x", "0-2:2",
                             "0,0", "3,2", "0-3,3-5", "0-4,2", "0,128", "0-128", "0-18446744073709551615",
                             "0,18446744073709551616", "0,0000000000000000000000000000001"}) {
        if (parseCpuList<128>(text).any()) {
            std::fprintf(stderr, "Accepted invalid CPU list: %s\n", text);
            return false;
        }
    }
    return parseCpuList<128>(std::string_view("0-2\0,6", 6)).none();
}

bool checkSm8550(bool missingCapacity) {
    const auto present = parseCpuList<8>("0-7\n");
    const std::bitset<8> startup(0xf8); // Camera launch excludes all three little cores.
    std::bitset<8> ranked;
    const auto little = efficiencyCores(present, [&](std::size_t id, CpuMetric metric) {
        if (metric == (missingCapacity ? CpuMetric::MaxFrequency : CpuMetric::Capacity)) ranked[id] = true;
        if (metric == CpuMetric::MaxFrequency) return id < 3 ? 2016000 : id < 7 ? 2803200 : 3187200;
        if (missingCapacity && id == 1) return 0;
        return id < 3 ? 280 : id < 7 ? 855 : 1024;
    });
    if (ranked.all() && little.to_ulong() == 0x07 && (little & startup).none()) return true;
    std::fputs("SM8550 physical CPU ranking failed\n", stderr);
    return false;
}

#ifdef __linux__
cpu_set_t cpus(unsigned bits) {
    cpu_set_t set{};
    for (int id = 0; id < 8; ++id) if (bits & (1u << id)) CPU_SET(id, &set);
    return set;
}

bool checkLaunch() {
    const auto tier = cpus(7);
    EfficiencyMask worker(tier), helper(tier);
    auto live = cpus(0xf8);
    auto read = [&](cpu_set_t& m) { m = live; return true; };
    int writes = 0;
    auto deny = [&](const cpu_set_t&) { ++writes; return false; };
    auto allow = [&](const cpu_set_t& m) { live = m; return true; };
    // Unknown topology and single-CPU restrictions remain serial.
    if (EfficiencyMask{}.capacityFor(live, true) != 1 ||
        worker.capacityFor(cpus(8), true) != 1 || worker.capacityFor(cpus(0), true) != 1 ||
        worker.capacityFor(live, false) != 1) return false;
    for (int frame = 0; frame < 60; ++frame) {
        if (worker.ensure(read, deny) || helper.ensure(read, deny)) return false;
        if (!worker.starting() || worker.capacityFor(live, true) != 2 ||
            helper.capacityFor(live, true) != 2) return false;
    }
    if (writes != 16) return false;
    // A changed OS mask should migrate both threads on the next frame.
    for (auto* t : {&worker, &helper}) {
        live = cpus(0xff);
        if (t->ensure(read, allow) != 3 || !CPU_EQUAL(&tier, &live) || t->starting() ||
            t->capacityFor(live, false) != 3) return false;
    }
    // A later loss of affinity is not a second startup, including if the
    // LLF stage is recreated from a copy of the worker's placement.
    live = cpus(0xf8);
    auto again = worker;
    if (again.ensure(read, deny) || again.starting() || again.capacityFor(live, true) != 1) return false;
    return true;
}

bool checkRecovery() {
    const auto tier = cpus(7);
    EfficiencyMask worker(tier), helper(tier);
    cpu_set_t live = cpus(0xf8);
    int writes = 0;
    bool denied = true;
    auto read = [&](cpu_set_t& m) { m = live; return true; };
    auto set = [&](const cpu_set_t& m) {
        ++writes;
        if (denied) return false;
        live = m;
        return true;
    };
    // Launch boost excludes the real efficiency tier. Enforce backoff without
    // reducing the size of the reusable pool or ever targeting the mid tier.
    if (worker.limit() != 3 || worker.ensure(read, set, true)) return false;
    for (int i = 0; i < 7; ++i) if (worker.ensure(read, set)) return false;
    if (writes != 1) return false;
    denied = false;
    if (worker.ensure(read, set) != 3 || !CPU_EQUAL(&live, &tier)) return false;
    if (worker.ensure(read, set) != 3 || writes != 2) return false;
    // Explicit helper pin, then a system-wide reset of the inherited mask.
    if (helper.ensure(read, set, true) != 3 || writes != 3) return false;
    live = cpus(0xff);
    if (helper.ensure(read, set) != 3 || !CPU_EQUAL(&live, &tier) || writes != 4) return false;
    live = cpus(0x0b);
    if (worker.ensure(read, set) != 2 || writes != 5) return false;
    live = cpus(1);
    if (worker.ensure(read, set) != 1 || writes != 5) return false;
    // Same number of CPUs, different IDs. Unexpected readback must not
    // authorize a helper. A failed attempt does not throttle other threads.
    live = cpus(0xff);
    auto unexpected = [&](const cpu_set_t&) { live = cpus(0x38); return true; };
    if (helper.ensure(read, unexpected)) return false;
    if (worker.ensure(read, set) != 3 || !CPU_EQUAL(&live, &tier)) return false;
    if (worker.ensure([](cpu_set_t&) { return false; }, set) ||
        EfficiencyMask{}.ensure(read, set) || writes != 6) return false;
    // A sleeping helper must not burn seven frames waiting for an expired
    // restriction after the coordinator has already recovered.
    EfficiencyMask dormant(tier);
    live = cpus(0xf8);
    denied = true;
    if (dormant.ensure(read, set, true)) return false;
    live = cpus(0xff);
    denied = false;
    return dormant.ensure(read, set) == 3 && CPU_EQUAL(&live, &tier) && writes == 8;
}
#endif

struct Core {
    std::size_t id;
    int capacity, frequency;
};

bool check(const char* name, std::initializer_list<Core> cores,
           std::initializer_list<std::size_t> expected, bool useFrequency = false) {
    Mask present, wanted, frequencyReads;
    for (auto core : cores) present[core.id] = true;
    for (auto id : expected) wanted[id] = true;
    bool unexpectedRead = false;
    const auto selected = efficiencyCores(present, [&](std::size_t id, CpuMetric metric) {
        if (!present[id] || present.count() < 2) unexpectedRead = true;
        if (metric == CpuMetric::MaxFrequency) frequencyReads[id] = true;
        for (auto core : cores) {
            if (id == core.id) return metric == CpuMetric::Capacity ? core.capacity : core.frequency;
        }
        return 0;
    });
    if (!unexpectedRead && selected == wanted && useFrequency == frequencyReads.any() &&
        (!useFrequency || wanted.none() || frequencyReads == present)) return true;
    std::fprintf(stderr, "Affinity policy failed: %s\n", name);
    return false;
}
} // namespace

int main() {
    using photon::microPipeline::parseCpuMetric;
    if (parseCpuMetric("512\n") != 512 || parseCpuMetric("1900800") != 1900800) return 1;
    for (const char* text : {"", "\n", "0", "-1", "300x", "42\n42", "999999999999999"}) {
        if (parseCpuMetric(text)) {
            std::fprintf(stderr, "Accepted invalid sysfs value: %s\n", text);
            return 1;
        }
    }

#ifdef __linux__
    if (!checkLaunch() || !checkRecovery()) {
        std::fputs("Worker/helper affinity recovery failed\n", stderr);
        return 1;
    }
#endif
    bool ok = checkLists();
    ok &= checkSm8550(false);
    ok &= checkSm8550(true);
    ok &= check("empty", {}, {});
    ok &= check("one CPU", {{5, 512, 1800}}, {});
    ok &= check("capacity wins, sparse IDs and three tiers",
                {{2, 1024, 1600}, {7, 380, 2400}, {73, 760, 2100}, {90, 380, 2400}}, {7, 90});
    ok &= check("minor differences within low tier", {{0, 400, 0}, {3, 410, 0}, {4, 850, 0}}, {0, 3});
    ok &= check("partial capacity retries every frequency",
                {{0, 400, 2400}, {1, 800, 1800}, {3, 0, 1800}}, {1, 3}, true);
    ok &= check("flat capacity", {{0, 1024, 2700}, {3, 1024, 1800}}, {3}, true);
    ok &= check("missing capacity", {{2, 0, 1800}, {7, 0, 2300}}, {2}, true);
    ok &= check("no mixed units", {{1, 400, 0}, {2, 0, 2100}, {3, 700, 1700}}, {}, true);
    ok &= check("missing last frequency", {{1, 0, 1600}, {2, 0, 2500}, {3, 0, 0}}, {}, true);
    ok &= check("homogeneous", {{1, 512, 1800}, {4, 512, 1800}}, {}, true);
    ok &= check("ambiguous tiers", {{0, 500, 1800}, {1, 545, 1801}, {2, 555, 1802}}, {}, true);
    ok &= check("large scores", {{1, INT_MAX, 0}, {7, INT_MAX / 2, 0}}, {7});
    return ok ? 0 : 1;
}
