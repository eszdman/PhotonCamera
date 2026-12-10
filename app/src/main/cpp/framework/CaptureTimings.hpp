#pragma once

#include <algorithm>
#include <chrono>
#include <iomanip>
#include <locale>
#include <sstream>
#include <string_view>
#include <vector>

namespace photon {
// One timeline per synchronous capture call. Repeated stages accumulate across frames.
class CaptureTimings {
  public:
    using Clock = std::chrono::steady_clock;
    using Duration = std::chrono::nanoseconds;

    void mark(std::string_view stage) {
        const auto end = Clock::now();
        add(stage, std::chrono::duration_cast<Duration>(end - last_));
        last_ = end;
    }

    void start() { last_ = Clock::now(); }

    Duration total() const {
        Duration elapsed{};
        for (const auto& entry : entries_) elapsed += entry.elapsed;
        return elapsed;
    }

    void add(std::string_view stage, Duration elapsed) {
        auto it = std::find_if(entries_.begin(), entries_.end(),
                               [stage](const Entry& entry) { return entry.stage == stage; });
        if (it == entries_.end()) entries_.push_back({stage, elapsed});
        else it->elapsed += elapsed;
    }

    std::string summary() const {
        std::ostringstream out;
        out.imbue(std::locale::classic());
        out << std::fixed << std::setprecision(1);
        for (const auto& entry : entries_)
            out << ' ' << entry.stage << '='
                << std::chrono::duration<double, std::milli>(entry.elapsed).count();
        return out.str();
    }

  private:
    struct Entry { std::string_view stage; Duration elapsed; };
    Clock::time_point last_ = Clock::now();
    std::vector<Entry> entries_;
};
} // namespace photon
