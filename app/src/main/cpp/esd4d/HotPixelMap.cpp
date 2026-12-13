#include "HotPixelMap.hpp"
#include "framework/kompute/PipelineCache.hpp"
#include <charconv>
#include <cmath>
#include <fstream>
#include <stdexcept>
#include <string_view>

namespace photon::esd4d {
std::mutex hotPixelStorageMutex;

namespace {
// Private, device-local format. Version the layout and include the geometry in
// both the filename and the checksum so renamed or damaged maps fail closed.
static_assert(sizeof(HotPixel) == 24);
std::filesystem::path mapFile(const BurstOptions& opt, const BurstFrame& frame) {
    const auto& s = opt.sensor;
    return opt.hotPixelDirectory / ("v1-" + std::to_string(s.width) + "x" + std::to_string(s.height) +
            "-" + std::to_string(s.cfa) + "-" + std::to_string(frame.cropOrigin[0]) + "-" +
            std::to_string(frame.cropOrigin[1]) + (frame.binned ? "-bin" : "") + ".bin");
}
uint64_t checksum(const std::filesystem::path& file, const HotPixelMap& map) {
    const auto key = file.parent_path().filename() / file.filename();
    return gpu::hashBytes(map.data(), map.size() * sizeof(HotPixel),
                          gpu::hashBytes(key.c_str(), key.native().size() * sizeof(*key.c_str())));
}

HotPixelMap readMap(const std::filesystem::path& file, int width, int height) {
    std::ifstream in(file, std::ios::binary | std::ios::ate);
    const std::streamoff length = in.tellg();
    if (length < 8 || length > std::streamoff(8 + maxHotPixelEntries * sizeof(HotPixel)) ||
        (length - 8) % sizeof(HotPixel)) return {};
    HotPixelMap map((length - 8) / sizeof(HotPixel));
    uint64_t hash;
    in.seekg(0);
    if (!in.read(reinterpret_cast<char*>(&hash), sizeof(hash)) ||
        (!map.empty() && !in.read(reinterpret_cast<char*>(map.data()), length - 8)) ||
        hash != checksum(file, map)) return {};
    std::size_t last = 0;
    for (const auto& p : map) {
        if (p.x < 4 || p.y < 4 || p.x >= unsigned(width - 4) || p.y >= unsigned(height - 4) ||
            p.exposureNs <= 0 || p.iso <= 0 || !(p.confidence > 0 && p.confidence <= 1) ||
            p.site(width) <= last) return {};
        last = p.site(width);
    }
    return map;
}

bool number(std::string_view& text, std::string_view prefix, int& value) {
    if (text.substr(0, prefix.size()) != prefix) return false;
    const auto [end, error] = std::from_chars(text.data() + prefix.size(), text.data() + text.size(), value);
    if (error != std::errc{}) return false;
    text.remove_prefix(end - text.data());
    return true;
}

bool isProfile(std::string_view name) {
    int camera, width, height;
    return number(name, "", camera) && number(name, "-", width) && number(name, "x", height) &&
           name.empty() && width > 0 && height > 0;
}

// Only visit our profile/map names, never nested directories or symbolic links.
// Reset also removes incomplete writes and corrupt files that cannot be counted.
std::uint64_t visitMaps(const std::filesystem::path& root, bool reset) {
    namespace fs = std::filesystem;
    std::lock_guard lock(hotPixelStorageMutex);
    const auto status = fs::symlink_status(root);
    if (!fs::exists(status)) return 0;
    if (!fs::is_directory(status)) throw std::runtime_error("Invalid hot-pixel directory");
    std::uint64_t count = 0;
    for (const auto& profile : fs::directory_iterator(root)) {
        if (!fs::is_directory(profile.symlink_status()) || !isProfile(profile.path().filename().string())) continue;
        for (const auto& entry : fs::directory_iterator(profile.path())) {
            if (!fs::is_regular_file(entry.symlink_status())) continue;
            auto file = entry.path().filename();
            if (reset && file.extension() == ".tmp") file = file.stem();
            const auto name = file.string();
            std::string_view rest(name);
            int w, h, cfa, x, y;
            if (!number(rest, "v1-", w) || !number(rest, "x", h) || !number(rest, "-", cfa) ||
                !number(rest, "-", x) || !number(rest, "-", y) || (rest != ".bin" && rest != "-bin.bin")) continue;
            if (reset) fs::remove(entry.path());
            else if (w >= 10 && h >= 10 && std::int64_t(w) * h <= INT32_MAX / 2 && cfa >= 0 && cfa <= 3)
                count += readMap(entry.path(), w, h).size();
        }
    }
    return count;
}
} // namespace

std::uint64_t countSavedHotPixels(const std::filesystem::path& root) { return visitMaps(root, false); }
void resetHotPixelMaps(const std::filesystem::path& root) { visitMaps(root, true); }

HotPixelMap loadHotPixels(const BurstOptions& opt, const BurstFrame& frame) {
    if (opt.hotPixelDirectory.empty()) return {};
    return readMap(mapFile(opt, frame), opt.sensor.width, opt.sensor.height);
}

void saveHotPixels(const BurstOptions& opt, const BurstFrame& frame, const HotPixelMap& map) {
    if (opt.hotPixelDirectory.empty() || map.size() > maxHotPixelEntries) return;
    const auto file = mapFile(opt, frame);
    auto tmp = file;
    tmp += ".tmp";
    // Failure to update history (e.g. full storage) must not fail the capture.
    std::error_code error;
    std::filesystem::create_directories(file.parent_path(), error);
    if (error) return;
    const auto hash = checksum(file, map);
    std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
    out.write(reinterpret_cast<const char*>(&hash), sizeof(hash));
    if (!map.empty()) out.write(reinterpret_cast<const char*>(map.data()), map.size() * sizeof(HotPixel));
    out.close();
    if (out) std::filesystem::rename(tmp, file, error);
    if (!out || error) std::filesystem::remove(tmp, error);
}
} // namespace photon::esd4d
