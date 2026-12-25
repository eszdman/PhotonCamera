#ifndef PHOTON_ESD4D_REPAIRHOTPIXELS_NODE
#define PHOTON_ESD4D_REPAIRHOTPIXELS_NODE

#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

struct RepairHotPixelsSettings {
    TUNABLE("Merge", "Max hotPixels",
            "Maximum candidate sites to verify per burst. Strong peaks get priority",
            16384, 262144, 1000)
    int MAX_HOT_PIXELS = 65535;

    TUNABLE("Merge", "Max reasonable hotPixels",
            "Maximum saved sites per sensor profile. A smaller map does not disable live correction",
            1000, 16000, 100)
    int MAX_REASONABLE_HOTPIXELS = 16000;

    TUNABLE_OPTION("Merge", "Enable hot-pixel correction",
            "Repair isolated bright sensor defects before alignment or after averaging in Unlimited")
    bool enableHotPixelCorrection = false;

    TUNABLE_OPTION("Merge", "Detect hot pixels",
            "Search matching bursts and the final Unlimited average. Turn off for saved map only")
    bool enableHotPixelDetection = true;

    TUNABLE_OPTION("Merge", "Update adaptive hot-pixel map",
            "Learn from matching burst frames only. Unlimited never changes the map")
    bool updateHotPixelMap = true;

    TUNABLE("Merge", "HotPixels detect threshold",
            "Higher values require stronger isolated peaks",
            0.5, 5.0, 0.1)
    double detectThr = 1.5;
};

} // namespace photon::esd4d
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "BurstPipeline.hpp"
#include "EsdShaders.hpp"
#include "HotPixelMap.hpp"
#include "RawTasks.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include "normalizeRaw.hpp"
#include "packedRaw.hpp"
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <future>
#include <mutex>

namespace photon::esd4d {
namespace {
class RepairHotPixels final : public BurstNode {
    void run(BurstState&) override;
};

// Read just the candidate and its neighbors, including from still-packed
// alternates. Keep the RAW10 lookup small even for higher-depth bursts.
struct Samples : std::vector<const BurstFrame*> {
    explicit Samples(const Sensor& sensor) : width(sensor.width), black(sensor.black) {
        for (int c = 0; c < 4; ++c) {
            inv[c] = inverseRawRange(sensor.white, black[c]);
            for (unsigned i = 0; i < 1024; ++i) normalized[c][i] = halfValue(normalizeSample(i, black[c], inv[c]));
        }
    }
    int lane(size_t site) const { return int(2 * ((site / width) & 1) + (site & 1)); }
    float read(const BurstFrame& frame, size_t i, int channel) const {
        if (!frame.packedBits) return halfValue(frame.pixels[i]);
        if (frame.packedBits == 10) return normalized[channel][packedSensorSample(frame.packedData(), i, 10)];
        const auto raw = packedSensorSample(frame.packedData(), i, frame.packedBits);
        return halfValue(normalizeSample(raw, black[channel], inv[channel]));
    }
    int width;
    std::array<float, 4> black, inv;
    float normalized[4][1024];
};

constexpr int maxSamples = 15;
constexpr float shadowCeiling = .012f;

// At low read noise, texture in dark scenes is more likely than a blinking
// defect. Retain strict verification and skip the alternate upload there.
bool useShadowVotes(const Samples& samples, NoiseModel noise) {
    return samples.size() >= 5 && noise.o >= 1e-6;
}

// Both paths use the same eight rays in row-major order. Live inputs can
// still read packed RAW directly; archive traces keep the exact binary16 bits.
using Rays = std::array<int, 8>;
struct ResidentTrace {
    const Samples& samples;
    const Rays& rays;
    size_t site;
    int lane;
    float center(int i) const { return samples.read(*samples[i], site, lane); }
    float ray(int i, int k, int radius) const {
        const auto pos = site + radius * rays[k];
        return samples.read(*samples[i], pos, radius & 1 ? samples.lane(pos) : lane);
    }
};

struct SparseTrace {
    const uint16_t* data;
    size_t stride;
    static size_t words(bool shadows) { return 1 + 8 * (shadows ? 4 : 3); }
    float center(int i) const { return halfValue(data[i * stride]); }
    float ray(int i, int k, int radius) const {
        return halfValue(data[i * stride + 1 + (radius - 1) * 8 + k]);
    }
};

template <class Trace>
float strictPersistence(const Trace& trace, int n, NoiseModel noise, float sigma) {
    const int allowedMisses = n == 3 ? 0 : (n + 2) / 5;
    int misses = 0, strong = 0;
    float sum = 0, squares = 0, signal = 0;
    std::array<float, 8> surround{};
    for (int i = 0; i < n; ++i) {
        const float center = trace.center(i);
        std::array<float, 8> ring;
        for (int k = 0; k < 8; ++k) {
            ring[k] = trace.ray(i, k, 2);
            surround[k] += ring[k];
        }
        std::sort(ring.begin(), ring.end());
        const float bg = .5f * (ring[3] + ring[4]), excess = center - bg;
        const float limit = std::max(.006f, sigma * std::sqrt(float(noise.s * bg + noise.o)));
        if (center <= ring.back() || excess <= .5f * limit) {
            if (++misses > allowedMisses) return 0;
        } else if (excess > limit) ++strong;
        sum += excess;
        squares += excess * excess;
        signal += center;
    }
    if (strong <= n / 2 || sum <= 0) return 0;
    const float variance = squares / n - (sum / n) * (sum / n);
    if (variance > std::max(.000036, 4 * (noise.s * signal / n + noise.o))) return 0;
    const auto range = std::minmax_element(surround.begin(), surround.end());
    if (*range.second - *range.first > .65f * sum) return 0;
    // A real point source can also be persistent. Its light spills into other
    // colors: compare radius 1 against radius 3 along each ray (same CFA lane).
    // Ignore the strongest ray in case it contains another defect.
    float spill = 0, largest = 0;
    for (int k = 0; k < 8; ++k) {
        float delta = 0;
        for (int i = 0; i < n; ++i) delta += trace.ray(i, k, 1) - trace.ray(i, k, 3);
        spill += std::abs(delta);
        largest = std::max(largest, std::abs(delta));
    }
    if (spill - largest > 7 * .25f * sum) return 0;
    return float(n - misses + strong) / (2 * n);
}

// Use the entire temporal trace for blinking defects, but sample the spatial
// background less often. In shadows a second bright site need not veto a pair.
template <class Trace>
float persistence(const Trace& trace, int n, bool shadows, NoiseModel noise, float sigma) {
    if (!shadows) return strictPersistence(trace, n, noise, sigma);
    const int m = std::min(n, 7);
    std::array<float, 8> surround{};
    for (int i = 0; i < m; ++i) {
        const int t = i * (n - 1) / (m - 1);
        for (int k = 0; k < 8; ++k) surround[k] += trace.ray(t, k, 2);
    }
    std::sort(surround.begin(), surround.end());
    const float bg = (surround[3] + surround[4]) / (2 * m);
    if (bg >= shadowCeiling) return strictPersistence(trace, n, noise, sigma);
    const float unit = std::max(.001f, std::sqrt(float(noise.s * bg + noise.o)));
    const float limit = sigma * .5f * unit;
    int votes = 0, strong = 0;
    float sum = 0;
    for (int i = 0; i < n; ++i) {
        const float excess = trace.center(i) - bg;
        votes += excess > limit;
        strong += excess > 2 * limit;
        // A pair of extreme flashes must not carry an otherwise dark trace.
        sum += std::min(excess, 4 * limit);
    }
    if (strong < 3 && (votes < std::max(3, (n + 3) / 4) || sum < .7f * limit * n)) return 0;
    if (sum < .45f * limit * n) return 0;
    const float excess = sum / n;
    // Permit a second outlier only for a tight cluster with a flat outer ring.
    if (surround[6] - surround[0] > .65f * excess * m) {
        if (surround[5] - surround[0] > .65f * excess * m) return 0;
        for (int k = 0; k < 8; ++k) {
            float outer = 0;
            for (int i = 0; i < m; ++i)
                outer += trace.ray(i * (n - 1) / (m - 1), k, 4);
            if (outer > (bg + .5f * excess) * m) return 0;
        }
    }
    float spill = 0, largest = 0;
    for (int k = 0; k < 8; ++k) {
        float delta = 0;
        for (int i = 0; i < m; ++i) {
            const int t = i * (n - 1) / (m - 1);
            delta += trace.ray(t, k, 1) - trace.ray(t, k, 3);
        }
        spill += std::abs(delta);
        largest = std::max(largest, std::abs(delta));
    }
    if (spill - largest > 7 * .25f * excess * m) return 0;
    return .5f + .5f * votes / n;
}

// Bound verification work, not GPU output. Evenly sample a tier if it exceeds
// its budget instead of taking the first racing workgroups or dropping a burst.
std::vector<size_t> selectCandidates(const uint32_t* words, size_t planeWords, size_t budget, HotPixelStats& stats) {
    std::vector<size_t> sites;
    size_t strong = 0;
    for (int tier = 0; tier < 2; ++tier, words += planeWords) {
        size_t count = 0;
        for (size_t i = 0; i < planeWords; ++i) count += __builtin_popcount(words[i]);
        stats.candidates += count;
        const size_t take = std::min(count, budget - sites.size());
        if (!take) continue;
        if (tier == 0) strong = take;
        sites.reserve(sites.size() + take);
        size_t phase = count / 2;
        for (size_t i = 0; i < planeWords; ++i) {
            for (uint32_t mask = words[i]; mask; mask &= mask - 1) {
                phase += take;
                if (phase < count) continue;
                phase -= count;
                sites.push_back(32 * i + __builtin_ctz(mask));
            }
        }
    }
    stats.verifiedCandidates = sites.size();
    std::inplace_merge(sites.begin(), sites.begin() + strong, sites.end());
    return sites;
}

std::vector<std::size_t> detectHotPixelCandidates(gpu::ComputeContext& context, const Sensor& sensor,
                                                 const PackedReference& reference, const BurstFrame& alternate, bool shadows,
                                                 NoiseModel noise, float threshold, unsigned budget, HotPixelStats& stats) {
    const auto geometry = geometryFor(sensor);
    const int width = geometry.rawHalfWidth + geometry.shiftX;
    const int height = geometry.rawHalfHeight + geometry.shiftY;
    auto& gpu = context.device();
    const size_t pixels = size_t(sensor.width) * sensor.height;
    const unsigned planeWords = unsigned((pixels + 31) / 32);
    const unsigned packedBits = alternate.packedBits;
    const size_t bytes = packedBits ? (uint64_t(pixels) * packedBits + 7) / 8 : pixels * 2;
    const size_t probeWords = shadows ? (bytes + 3) / 4 : 1;
    const auto maxRange = gpu.getDeviceProperties().limits.maxStorageBufferRange;
    const unsigned listCapacity = std::min<size_t>(budget, pixels);
    const size_t countIndex = 2 * planeWords;
    if (4ull * (countIndex + 1 + listCapacity) > maxRange || 4ull * probeWords > maxRange ||
        (shadows && packedBits && pixels > UINT32_MAX / packedBits))
        throw std::invalid_argument("Hot-pixel inputs exceed device range");

    // On shared-memory GPUs, scan the coherent upload directly.
    using Memory = kp::Memory::MemoryTypes;
    using Access = vk::AccessFlagBits;
    using Stage = vk::PipelineStageFlagBits;
    using Shader = shaders::hot_pixels;
    using Buffers = std::vector<std::shared_ptr<kp::Memory>>;
    const bool discrete = gpu.getDeviceProperties().deviceType == vk::PhysicalDeviceType::eDiscreteGpu;
    const auto memory = discrete ? Memory::eDevice : Memory::eHost;
    auto packedReference = gpu.tensorT(reference.quads, memory);
    auto probe = gpu.tensorT<uint32_t>(probeWords, memory);
    probe->data()[probeWords - 1] = 0;
    if (shadows) {
        if (packedBits) std::memcpy(probe->data(), alternate.packedData(), bytes);
        else std::memcpy(probe->data(), alternate.pixels.data(), bytes);
    }
    auto candidates = gpu.tensorT<uint32_t>(countIndex + 1 + listCapacity, Memory::eHost);
    std::fill_n(candidates->data(), countIndex + 1, 0u);
    auto sequence = gpu.sequence();
    if (discrete) {
        sequence->record<kp::OpSyncDevice>(Buffers{packedReference, probe});
        sequence->record<kp::OpMemoryBarrier>(Buffers{packedReference, probe}, Access::eTransferWrite,
                Access::eShaderRead, Stage::eTransfer, Stage::eComputeShader);
    }
    TensorPass detector;
    auto program = detector.useProgram(gpu, *sequence, assets::hot_pixels, width, height);
    program.setVar(Shader::rawSize, {sensor.width, sensor.height});
    program.setVar(Shader::shift, {geometry.shiftX, geometry.shiftY});
    program.setVar(Shader::exposure, reference.exposure);
    program.setVar(Shader::noiseS, float(noise.s));
    program.setVar(Shader::noiseO, float(noise.o));
    program.setVar(Shader::threshold, threshold);
    program.setVar(Shader::black, sensor.black);
    program.setVar(Shader::white, sensor.white);
    program.setVar(Shader::shadowCeiling, shadows ? shadowCeiling : 0.f);
    program.setVar(Shader::packedBits, packedBits);
    program.setVar(Shader::planeWords, planeWords);
    program.setVar(Shader::listCapacity, listCapacity);
    program.bindInputs(Shader::Reference(packedReference), Shader::Alternate(probe)).writeTo(Shader::Proposals(candidates));
    sequence->record<kp::OpMemoryBarrier>(Buffers{candidates}, Access::eShaderWrite,
            Access::eHostRead, Stage::eComputeShader, Stage::eHost)->eval();

    // Mapped Vulkan memory can be uncached. Read it once in bulk, not one
    // word per popcount, and never select a partial list in GPU arrival order.
    const auto* mapped = candidates->data();
    const auto count = mapped[countIndex];
    if (count <= listCapacity) {
        stats.candidates = stats.verifiedCandidates = count;
        if (!count) return {};
        std::vector<uint32_t> sites(mapped + countIndex + 1, mapped + countIndex + 1 + count);
        std::sort(sites.begin(), sites.end());
        return {sites.begin(), sites.end()};
    }
    std::vector<uint32_t> cached(mapped, mapped + countIndex);
    return selectCandidates(cached.data(), planeWords, budget, stats);
}

// A single full-resolution scratch plane suffices. Read the proposal probe
// first, but store samples in their original temporal order for identical sums.
void gatherTraces(BurstState& state, const Samples& samples, const Rays& rays, bool shadows,
                  const std::vector<size_t>& sites, size_t first, size_t last,
                  std::vector<uint16_t>& scratch, std::vector<uint16_t>& traces) {
    const size_t stride = (last - first) * SparseTrace::words(shadows);
    const int radius = shadows ? 4 : 3;
    traces.resize(samples.size() * stride);
    const size_t probe = shadows ? samples.size() / 2 : 0;
    for (size_t i = 0; i < samples.size(); ++i) {
        const size_t t = (probe + i) % samples.size();
        const size_t index = samples[t] - state.frames.data();
        const bool reuseProbe = shadows && first == 0 && i == 0;
        if (index && !reuseProbe) state.loadNormalized(index, scratch);
        const auto& pixels = index ? scratch : state.frames.front().pixels;
        auto* dest = traces.data() + t * stride;
        for (size_t j = first; j < last; ++j) {
            const size_t site = sites[j];
            *dest++ = pixels[site];
            for (int r = 1; r <= radius; ++r)
                for (int d : rays) *dest++ = pixels[site + r * d];
        }
        if (index && last == sites.size()) state.cacheSample(index, scratch);
    }
}

HotPixelMap detect(BurstState& state, const Samples& samples, HotPixelStats& stats) {
    const auto& opt = state.options;
    const auto& settings = opt.tunables;
    const int width = opt.sensor.width;
    // These are individual sensor samples, not the denoised merge. A very low
    // learned read-noise estimate must not turn ordinary shadows into defects.
    const auto noise = opt.sensorNoise.o > 0 ? opt.sensorNoise : state.result.appliedNoise;
    const float sigma = std::max(6.f, 4 * float(settings.detectThr));
    const bool shadows = useShadowVotes(samples, noise);
    const auto& middle = *samples[samples.size() / 2];
    BurstFrame scratch;
    const size_t probeIndex = &middle - state.frames.data();
    if (state.loader && shadows) state.loadNormalized(probeIndex, scratch.pixels);
    const auto candidates = detectHotPixelCandidates(state.context, opt.sensor, state.reference,
            state.loader ? scratch : middle, shadows, noise, sigma * .5f, settings.MAX_HOT_PIXELS, stats);
    if (candidates.empty()) {
        if (state.loader && shadows) state.cacheSample(probeIndex, scratch.pixels);
        return {};
    }
    const Rays rays = {-width-1, -width, -width+1, -1, 1, width-1, width, width+1};
    const int n = int(samples.size());
    std::vector<float> scores(candidates.size());
    // At most 15 samples x 33 half words x 65536 sites (<62 MiB). The default
    // proposal budget fits in one pass. Larger budgets never truncate votes.
    const size_t batch = state.loader ? 65536 : candidates.size();
    std::vector<uint16_t> traces;
    for (size_t first = 0; first < candidates.size(); first += batch) {
        const auto last = std::min(first + batch, candidates.size());
        if (state.loader) gatherTraces(state, samples, rays, shadows, candidates, first, last, scratch.pixels, traces);
        auto verify = [&](size_t begin, size_t end) {
            for (size_t i = begin; i < end; ++i) {
                if (state.loader) {
                    const size_t words = SparseTrace::words(shadows);
                    SparseTrace trace{traces.data() + (i - first) * words, (last - first) * words};
                    scores[i] = persistence(trace, n, shadows, noise, sigma);
                } else {
                    const size_t site = candidates[i];
                    ResidentTrace trace{samples, rays, site, samples.lane(site)};
                    scores[i] = persistence(trace, n, shadows, noise, sigma);
                }
            }
        };
        if (last - first >= 4096) {
            const size_t chunk = (last - first) / 3;
            auto a = std::async(std::launch::async, verify, first, first + chunk);
            auto b = std::async(std::launch::async, verify, first + chunk, first + 2 * chunk);
            verify(first + 2 * chunk, last);
            a.get();
            b.get();
        } else verify(first, last);
    }
    HotPixelMap confirmed;
    for (size_t i = 0; i < candidates.size(); ++i) {
        const auto site = candidates[i];
        const float confidence = scores[i];
        if (!confidence) continue;
        // The user's retention limit (including older 2,000-site settings)
        // must not veto a live burst. Reject implausible detections separately.
        if (confirmed.size() >= maxHotPixelEntries) {
            stats.rejectedOverfull = true;
            return {};
        }
        confirmed.push_back({samples.front()->exposureNs, uint32_t(site % width), uint32_t(site / width),
                             confidence, samples.front()->iso});
    }
    return confirmed;
}

// Keep old evidence when a site simply misses the proposal threshold. Only
// a consistent return to black under comparable conditions is a negative vote.
bool learn(HotPixelMap& history, const HotPixelMap& found, const Samples& samples,
           const Sensor& sensor, NoiseModel noise, size_t limit) {
    bool changed = false;
    size_t matches = 0;
    const auto& ref = *samples.front();
    const float dark = std::max(.003f, 2.f * std::sqrt(float(noise.o)));
    auto next = found.begin();
    for (auto& p : history) {
        auto site = p.site(sensor.width);
        while (next != found.end() && next->site(sensor.width) < site) ++next;
        if (next != found.end() && next->site(sensor.width) == site) {
            ++matches;
            const float prior = p.confidence;
            p.confidence += (1 - prior) * next->confidence * .5f;
            changed |= prior != p.confidence;
            if (ref.exposureNs < p.exposureNs) {
                changed = true;
                p.exposureNs = ref.exposureNs;
                p.iso = ref.iso;
            }
        } else if (ref.exposureNs >= p.exposureNs && ref.iso >= p.iso &&
                   std::all_of(samples.begin(), samples.end(), [&](const BurstFrame* f) {
                       return samples.read(*f, site, samples.lane(site)) < dark;
                   })) {
            changed = true;
            p.confidence -= .15f;
        }
    }
    if (!changed && matches == found.size()) return false;
    history.erase(std::remove_if(history.begin(), history.end(), [](const HotPixel& p) {
        return p.confidence < .3f;
    }), history.end());
    auto bySite = [&](const HotPixel& a, const HotPixel& b) { return a.site(sensor.width) < b.site(sensor.width); };
    HotPixelMap updated;
    std::set_union(history.begin(), history.end(), found.begin(), found.end(), std::back_inserter(updated), bySite);
    if (updated.size() > limit) {
        std::stable_sort(updated.begin(), updated.end(), [](const HotPixel& a, const HotPixel& b) {
            return a.confidence > b.confidence;
        });
        updated.resize(limit);
        std::sort(updated.begin(), updated.end(), bySite);
    }
    history = std::move(updated);
    return true;
}

struct Repair {
    size_t site;
    int64_t minExposureNs;
    std::array<int, 4> offsets;
    int diagonal;
};

// Precompute which interpolation pairs are usable once, not for every frame.
std::vector<Repair> makeRepairs(const Sensor& sensor, int64_t longest,
                                const HotPixelMap& history, const HotPixelMap& found, std::vector<size_t>& sites) {
    int w = sensor.width;
    std::vector<Repair> repairs;
    auto add = [&](const HotPixel& p, int64_t minimum) {
        if (minimum > longest || !p.trusted()) return;
        const bool odd = (p.x + p.y) % 2;
        const bool green = odd == (sensor.cfa == 0 || sensor.cfa == 3);
        const int d = green ? 1 : 2;
        repairs.push_back({p.site(w), minimum, {2, 2 * w, d * (w + 1), d * (w - 1)}, d});
    };
    auto prior = history.begin();
    for (const auto& p : found) {
        while (prior != history.end() && prior->site(w) < p.site(w)) {
            add(*prior, prior->minExposureNs());
            ++prior;
        }
        auto minimum = p.minExposureNs();
        if (prior != history.end() && prior->site(w) == p.site(w)) {
            if (prior->trusted()) minimum = std::min(minimum, prior->minExposureNs());
            ++prior;
        }
        add(p, minimum);
    }
    for (; prior != history.end(); ++prior) add(*prior, prior->minExposureNs());
    for (const auto& r : repairs) sites.push_back(r.site);
    // Each color class has constant offsets. Walk its sorted neighbors once
    // instead of doing eight binary searches per correction.
    size_t cursor[2][4][2]{};
    for (auto& r : repairs) {
        for (int k = 0; k < 4; ++k) {
            int& d = r.offsets[k];
            auto& pair = cursor[r.diagonal - 1][k];
            auto contains = [&](size_t& i, size_t target) {
                while (i < sites.size() && sites[i] < target) ++i;
                return i < sites.size() && sites[i] == target;
            };
            if (contains(pair[0], r.site - d) || contains(pair[1], r.site + d)) d = 0;
        }
    }
    return repairs;
}

template<class Read, class Write>
int repairRange(const std::vector<Repair>& repairs, int64_t exposureNs, NoiseModel noise,
                int begin, int end, Read read, Write write) {
    int count = 0;
    for (int i = begin; i < end; ++i) {
        const auto& r = repairs[i];
        if (r.minExposureNs && exposureNs < r.minExposureNs) continue;
        float sum = 0, mass = 0;
        for (int k = 0; k < 4; ++k) {
            const int d = r.offsets[k];
            if (!d) continue;
            const float a = read(r.site - d), b = read(r.site + d);
            const float mean = .5f * (a + b);
            const float epsilon = std::max(1.f / 65535, std::sqrt(float(noise.s * mean + noise.o)));
            const float weight = 1 / ((k < 2 ? 2.f : 1.41421356f * r.diagonal) * (std::abs(a - b) + epsilon));
            sum += weight * mean;
            mass += weight;
        }
        if (mass > 0) {
            write(r.site, sum / mass);
            ++count;
        }
    }
    return count;
}

// The merged plane supplies one observation. Use the strict spatial tests
// (same-site contrast and cross-color spill), never temporal map learning.
struct StackTrace {
    const uint16_t* pixel;
    const Rays& rays;
    float center(int) const { return *pixel / 65535.f; }
    float ray(int, int k, int radius) const { return pixel[radius * rays[k]] / 65535.f; }
};

HotPixelMap detectStack(const BurstOptions& opt, const uint16_t* pixels) {
    HotPixelMap found;
    const auto& settings = opt.tunables;
    if (!settings.enableHotPixelDetection || settings.MAX_HOT_PIXELS <= 0) return found;
    const int w = opt.sensor.width;
    const Rays rays = {-w-1, -w, -w+1, -1, 1, w-1, w, w+1};
    const float sigma = std::max(6.f, 4 * float(settings.detectThr));
    for (int y = 3; y < opt.sensor.height - 3; ++y) {
        const auto* row = pixels + size_t(y) * w;
        for (int x = 3; x < w - 3; ++x) {
            // Reject non-peaks before sorting the ring. The strict test requires
            // at least .006 excess, with ring spread at most 65% of that excess.
            constexpr int gap = int(.006f * .35f * 65535);
            if (row[x] <= row[x-2] + gap || row[x] <= row[x+2] + gap) continue;
            if (!strictPersistence(StackTrace{row + x, rays}, 1, opt.sensorNoise, sigma)) continue;
            found.push_back({0, uint32_t(x), uint32_t(y), 1.f, 0});
            if (found.size() >= size_t(settings.MAX_HOT_PIXELS)) return found;
        }
    }
    return found;
}

int repairFrame(BurstFrame& f, const std::vector<Repair>& repairs, NoiseModel noise) {
    const int size = int(repairs.size());
    auto repair = [&](int begin, int end) {
        return repairRange(repairs, f.exposureNs, noise, begin, end,
                           [&](size_t i) { return halfValue(f.pixels[i]); },
                           [&](size_t i, float value) { f.pixels[i] = f32ToF16(value); });
    };
    if (size < 4096) return repair(0, size);
    // makeRepairs excludes all repair sites from every interpolation pair.
    // Each chunk writes distinct sites and only reads immutable neighbors.
    std::atomic<int> count{0};
    forRawChunks(size, 512, [&](int begin, int end) {
        count.fetch_add(repair(begin, end), std::memory_order_relaxed);
    });
    return count.load(std::memory_order_relaxed);
}
} // namespace

void repairMappedStack(const BurstOptions& opt, int64_t exposureNs, uint16_t* pixels) {
    const auto& sensor = opt.sensor;
    if (!opt.tunables.enableHotPixelCorrection ||
        sensor.cfa < 0 || sensor.cfa > 3 || sensor.width < 10 || sensor.height < 10) return;
    HotPixelMap history;
    if (exposureNs > 0 && !opt.hotPixelDirectory.empty()) {
        std::lock_guard lock(hotPixelStorageMutex);
        history = loadHotPixels(opt, {});
    }
    // Unlimited never aligns or crops frames. Repair once in the final U16
    // plane without quantizing the rest of the stack to half precision.
    std::vector<size_t> sites;
    const auto found = detectStack(opt, pixels);
    auto repairs = makeRepairs(sensor, std::max<int64_t>(0, exposureNs), history, found, sites);
    repairRange(repairs, exposureNs, opt.sensorNoise, 0, int(repairs.size()),
                [&](size_t i) { return pixels[i] / 65535.f; },
                [&](size_t i, float value) { pixels[i] = std::lround(std::clamp(value, 0.f, 1.f) * 65535.f); });
}

void RepairHotPixels::run(BurstState& state) {
    const auto& opt = state.options;
    const auto& sensor = opt.sensor;
    const auto& settings = opt.tunables;
    auto& frames = state.frames;
    const auto& ref = frames.front();
    HotPixelStats local;
    auto& stats = opt.hotPixelStats ? *opt.hotPixelStats : local;
    stats = {};
    if (sensor.cfa < 0 || sensor.cfa > 3 || sensor.width < 10 || sensor.height < 10) return;
    Samples samples(sensor);
    auto matches = [&](const BurstFrame& f) { return f.exposureNs == ref.exposureNs && f.iso == ref.iso; };
    uint64_t matching = 0;
    int64_t longest = 0;
    for (const auto& f : frames) {
        if (f.cropOrigin != ref.cropOrigin || f.binned != ref.binned) return;
        longest = std::max(longest, f.exposureNs);
        if (matches(f)) ++matching;
    }
    // Select the same evenly spaced ranks without retaining a pointer per frame.
    uint64_t rank = 0;
    for (const auto& f : frames) {
        if (!matches(f)) continue;
        if (matching <= maxSamples || rank == samples.size() * (matching - 1) / (maxSamples - 1))
            samples.push_back(&f);
        ++rank;
    }
    const bool search = settings.enableHotPixelDetection && samples.size() >= 3;
    HotPixelMap history;
    if (!opt.hotPixelDirectory.empty()) {
        std::lock_guard lock(hotPixelStorageMutex);
        history = loadHotPixels(opt, ref);
    }

    // Start Halide from the last trustworthy map. Never correct the detector's
    // input in place: doing so would hide real defects and decay their confidence.
    // A local promise also unblocks the worker on exception before its owner joins.
    std::optional<std::promise<FrameRepair>> pending;
    if (search && !state.loader && state.useHalide && !history.empty()) {
        std::vector<size_t> sites;
        auto prior = makeRepairs(sensor, longest, history, {}, sites);
        if (std::any_of(prior.begin(), prior.end(), [&](const Repair& r) { return r.minExposureNs <= ref.exposureNs; })) {
            BurstFrame preview;
            preview.pixels = ref.pixels;
            preview.exposureNs = ref.exposureNs;
            if (repairFrame(preview, prior, state.result.appliedNoise)) {
                auto applyHistory = [prior = std::move(prior), noise = state.result.appliedNoise](BurstFrame& f) {
                    repairFrame(f, prior, noise);
                };
                startAlignment(state, {std::move(preview.pixels), std::move(sites), std::move(applyHistory),
                                       pending.emplace().get_future()});
                state.mark("startMappedAlignment");
            }
        }
    }
    auto found = search ? detect(state, samples, stats) : HotPixelMap{};
    if (search && !state.loader && settings.updateHotPixelMap && !stats.rejectedOverfull && !opt.hotPixelDirectory.empty() &&
        ref.exposureNs > 0 && ref.iso > 0) {
        // A reset or another capture may have committed during detection. Learn
        // against current storage, not the provisional alignment snapshot.
        std::lock_guard lock(hotPixelStorageMutex);
        history = loadHotPixels(opt, ref);
        if (learn(history, found, samples, sensor, state.result.appliedNoise, settings.MAX_REASONABLE_HOTPIXELS))
            saveHotPixels(opt, ref, history);
    }
    auto& sites = state.result.hotPixelSites;
    auto repairs = makeRepairs(sensor, longest, history, found, sites);
    if (opt.hotPixelStats) stats.correctedPerFrame.resize(frames.size());
    if (!repairs.empty()) {
        state.repairFrame = [repairs = std::move(repairs), noise = state.result.appliedNoise,
                             stats = opt.hotPixelStats](BurstFrame& f, size_t index) {
            int count = repairFrame(f, repairs, noise);
            if (stats) stats->correctedPerFrame[index] = count;
        };
        // Packed and loader-backed alternates are repaired when consumed, even without Halide.
        const size_t count = state.streamAlternates ? 1 : frames.size();
        for (size_t i = 0; i < count; ++i) state.repairFrame(frames[i], i);
        refreshRepairedReference(state.reference, sensor, state.result.geometry, ref, sites);
    }
    // Even an empty final plan must release the first alternate.
    if (pending) {
        pending->set_value(std::move(state.repairFrame));
        // Halide owns its preview; the final reference is already packed.
        std::vector<uint16_t>().swap(frames.front().pixels);
    }
}

PHOTON_NODE(RepairHotPixels, ());
} // namespace photon::esd4d
#endif // PHOTON_DISCOVER_TUNABLES
