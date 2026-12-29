#pragma once

#include <bitset>
#include <charconv>
#include <cstddef>
#include <initializer_list>
#include <limits>
#include <string_view>
#include <system_error>

namespace photon::microPipeline {
enum class CpuMetric { Capacity, MaxFrequency };

// Sysfs reports a single decimal integer, normally followed by a newline.
// Zero is the unavailable sentinel; never rank a failed read as the slowest CPU.
inline int parseCpuMetric(std::string_view text) noexcept {
    if (!text.empty() && text.back() == '\n') text.remove_suffix(1);
    if (text.empty()) return 0;
    int value = 0;
    const auto end = text.data() + text.size();
    const auto result = std::from_chars(text.data(), end, value);
    return result.ec == std::errc{} && result.ptr == end && value > 0 ? value : 0;
}

// Linux present/possible lists contain ascending, non-overlapping decimal IDs
// and inclusive ranges. Reject the whole list rather than rank a partial tier.
template<std::size_t N>
std::bitset<N> parseCpuList(std::string_view text) noexcept {
    if (!text.empty() && text.back() == '\n') text.remove_suffix(1);
    auto number = [&](std::size_t& id) {
        if (text.empty()) return false;
        // Bound even an arbitrarily long run of digits. Any unconsumed digit
        // will fail the delimiter check below.
        constexpr auto digits = std::numeric_limits<std::size_t>::digits10 + 1;
        const auto token = text.substr(0, digits);
        const auto parsed = std::from_chars(token.data(), token.data() + token.size(), id);
        if (parsed.ec != std::errc{} || id >= N) return false;
        text.remove_prefix(parsed.ptr - token.data());
        return true;
    };
    std::bitset<N> present;
    std::size_t next = 0;
    for (;;) {
        std::size_t first;
        if (!number(first) || first < next) return {};
        std::size_t last = first;
        if (!text.empty() && text.front() == '-') {
            text.remove_prefix(1);
            if (!number(last) || last < first) return {};
        }
        for (auto id = first; id <= last; ++id) present[id] = true;
        if (text.empty()) return present;
        if (text.front() != ',') return {};
        text.remove_prefix(1);
        next = last + 1;
    }
}

// Rank the physical topology, never a transient inherited affinity subset.
// Intersect with scheduling restrictions only after identifying the low tier.
template<std::size_t N, class Read>
std::bitset<N> efficiencyCores(const std::bitset<N>& present, Read read) {
    if (present.count() < 2) return {};
    int scores[N];
    for (auto metric : {CpuMetric::Capacity, CpuMetric::MaxFrequency}) {
        int lowest = 0;
        for (std::size_t cpu = 0; cpu < N; ++cpu) {
            if (!present[cpu]) continue;
            scores[cpu] = read(cpu, metric);
            if (scores[cpu] <= 0) {
                lowest = 0;
                break;
            }
            if (!lowest || scores[cpu] < lowest) lowest = scores[cpu];
        }
        if (!lowest) continue;

        // Allow small differences within a cluster, but require a clear gap
        // (>10%) above it. Don't split nearly identical cores at the cutoff.
        std::bitset<N> selected;
        int highestLow = lowest, next = 0;
        for (std::size_t cpu = 0; cpu < N; ++cpu) {
            if (!present[cpu]) continue;
            const int score = scores[cpu];
            if (10LL * score <= 11LL * lowest) {
                selected[cpu] = true;
                if (score > highestLow) highestLow = score;
            } else if (!next || score < next) {
                next = score;
            }
        }
        if (10LL * next > 11LL * highestLow) return selected;
    }
    return {};
}
} // namespace photon::microPipeline
