#include "StillReader.hpp"

#include <algorithm>
#include <chrono>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string_view>
#include <vector>

int main(int argc, char** argv) {
    if (argc < 2 || argc > 3 || (argc == 3 && std::string_view(argv[2]) != "--hash")) {
        std::cerr << "Usage: craw_still_bench path.craw [--hash]\n";
        return 2;
    }
    const bool hash = argc == 3;
    using Clock = std::chrono::steady_clock;
    auto start = Clock::now();
    std::vector<double> decode;
    uint64_t pixelHash = 14695981039346656037ULL;
    double io = 0, crc = 0;
    std::cout << std::fixed << std::setprecision(3);
    try {
        photon::crawstill::read(argv[1], [](const auto&) {}, [&](const auto&, auto frame) {
            if (hash) for (uint16_t px : frame.pixels) {
                pixelHash = (pixelHash ^ (px & 255)) * 1099511628211ULL;
                pixelHash = (pixelHash ^ (px >> 8)) * 1099511628211ULL;
            }
        }, [&](const photon::crawstill::FrameTiming& timing) {
            io += timing.readNs / 1e6;
            crc += timing.checksumNs / 1e6;
            decode.push_back(timing.decodeNs / 1e6);
            std::cout << "frame=" << decode.size() - 1 << " read_ms=" << timing.readNs / 1e6
                      << " crc_ms=" << timing.checksumNs / 1e6 << " decode_ms=" << decode.back() << '\n';
        });
    } catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
    std::sort(decode.begin(), decode.end());
    double sum = 0;
    for (double time : decode) sum += time;
    std::cout << "frames=" << decode.size() << " read_ms=" << io << " crc_ms=" << crc
              << " decode_sum_ms=" << sum << " decode_median_ms="
              << (decode[decode.size()/2] + decode[(decode.size()-1)/2])/2
              << " decode_max_ms=" << decode.back() << " wall_ms="
              << std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    if (hash) std::cout << " fnv64=" << std::hex << pixelHash;
    std::cout << '\n';
}
