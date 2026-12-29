#include "microPipeline/WorkerAffinity.hpp"
#include "microPipeline/ThreadPlacement.hpp"
#include <cstdio>
#include <jni.h>
#include <sched.h>

namespace {
using photon::microPipeline::CpuMetric;

// Pass the physical tier to one stream even if the first pin is denied.
thread_local photon::microPipeline::ThreadPlacement pending{};

std::bitset<CPU_SETSIZE> readCpuList(const char* path) noexcept {
    auto* file = std::fopen(path, "re");
    if (!file) return {};
    char text[4096];
    const auto size = std::fread(text, 1, sizeof(text), file);
    const bool complete = std::feof(file) && !std::ferror(file);
    std::fclose(file);
    if (!complete) return {};
    return photon::microPipeline::parseCpuList<CPU_SETSIZE>({text, size});
}

int readMetric(std::size_t cpu, CpuMetric metric) noexcept {
    const char* attribute = metric == CpuMetric::Capacity ? "cpu_capacity" : "cpufreq/cpuinfo_max_freq";
    char path[128];
    const int length = std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%zu/%s", cpu, attribute);
    if (length < 0 || static_cast<std::size_t>(length) >= sizeof(path)) return 0;
    auto* file = std::fopen(path, "re");
    if (!file) return 0;
    char text[32];
    const auto size = std::fread(text, 1, sizeof(text), file);
    const bool complete = std::feof(file) && !std::ferror(file);
    std::fclose(file);
    return complete ? photon::microPipeline::parseCpuMetric({text, size}) : 0;
}
} // namespace

namespace photon::microPipeline {
ThreadPlacement consumeWorkerPlacement() noexcept {
    auto result = pending;
    pending = {};
    return result;
}
} // namespace photon::microPipeline

// Called only on the dedicated preview worker. Neither the inherited mask
// nor the currently online CPUs describe the physical CPU tiers at launch.
extern "C" JNIEXPORT jint JNICALL
Java_com_particlesdevs_photoncamera_processing_microPipeline_MicroPipeline_preferEfficiencyCores(
        JNIEnv*, jclass) noexcept {
    using namespace photon::microPipeline;
    pending = {};
    auto present = readCpuList("/sys/devices/system/cpu/present");
    if (present.none()) present = readCpuList("/sys/devices/system/cpu/possible");
    const auto selected = efficiencyCores(present, readMetric);
    if (selected.none()) return 0;
    cpu_set_t tier{};
    for (int cpu = 0; cpu < CPU_SETSIZE; ++cpu) {
        if (selected[cpu]) CPU_SET(cpu, &tier);
    }
    pending = ThreadPlacement(tier);
    return pending.ensureCurrent(true);
}
