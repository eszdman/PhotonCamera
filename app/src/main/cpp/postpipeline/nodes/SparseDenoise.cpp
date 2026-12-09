#include "postpipeline/PostState.hpp"
#include "kernel_sparse_nlm.hpp"
#include "kernel_sparse_scatter.hpp"
#include <algorithm>

namespace photon::post {
namespace {
constexpr int tileSize = 16;

// A deficient quad can affect output pixels four positions away after feathering.
// Build a compact tile list before dispatch. Atlas coordinates are independent of CFA phase.
std::vector<Size> sparseTiles(const DenoiseSupport& info, Size image, Size shift) {
    const int tilesX = (image.x + tileSize - 1) / tileSize;
    const int tilesY = (image.y + tileSize - 1) / tileSize;
    std::vector<uint8_t> active(size_t(tilesX) * tilesY);
    const float cutoff = .70f * info.frames;
    // Per-axis tile ranges are position-only; precompute them once instead
    // of clamping/dividing per support sample. The shader clamps its
    // support fetches at the raw boundary, mirrored by the edge cases here.
    std::vector<int> tileX0(info.width), tileX1(info.width), tileY0(info.height), tileY1(info.height);
    for (int x = 0; x < info.width; ++x) {
        const int px = 2 * x - shift.x;
        const int left = x == 0 ? 0 : std::max(0, px - 4);
        const int right = x + 1 == info.width ? image.x - 1 : std::min(image.x - 1, px + 5);
        tileX0[x] = left / tileSize;
        tileX1[x] = right / tileSize;
    }
    for (int y = 0; y < info.height; ++y) {
        const int py = 2 * y - shift.y;
        const int top = y == 0 ? 0 : std::max(0, py - 4);
        const int bottom = y + 1 == info.height ? image.y - 1 : std::min(image.y - 1, py + 5);
        tileY0[y] = top / tileSize;
        tileY1[y] = bottom / tileSize;
    }
    for (int y = 0; y < info.height; ++y) {
        const float* row = info.effective.data() + size_t(y) * info.width;
        for (int x = 0; x < info.width; ++x) {
            if (row[x] >= cutoff) continue;
            if (tileX0[x] > tileX1[x] || tileY0[y] > tileY1[y]) continue;
            for (int ty = tileY0[y]; ty <= tileY1[y]; ++ty) {
                uint8_t* tileRow = &active[size_t(ty) * tilesX];
                for (int tx = tileX0[x]; tx <= tileX1[x]; ++tx) tileRow[tx] = 1;
            }
        }
    }
    std::vector<Size> tiles;
    for (int ty = 0; ty < tilesY; ++ty) {
        for (int tx = 0; tx < tilesX; ++tx) {
            if (active[size_t(ty) * tilesX + tx]) tiles.push_back({tileSize * tx, tileSize * ty});
        }
    }
    return tiles;
}

} // namespace

void PostState::sparseNlm(const DenoiseSupport& info, const std::array<float, 3>& gains,
                          Plane<Format::words> effective, int iterations) {
    using namespace shaders;
    const auto shift = kernelOrigin;
    auto tiles = sparseTiles(info, image, shift);
    if (tiles.empty()) return;
    if (!effective.memory) {
        effective = {gpu.tensorT(info.effective, kp::Memory::MemoryTypes::eHost), {info.width, info.height}};
    }
    const int tileCount = static_cast<int>(tiles.size());
    const int columns = std::min(tileCount, (image.x + tileSize - 1) / tileSize);
    const Size atlasSize{columns * tileSize, tileSize * ((tileCount + columns - 1) / columns)};
    const Size dispatch{atlasSize.x, atlasSize.y / 2};
    const auto atlas = rgba(atlasSize);
    auto origins = gpu.tensor(tiles.data(), tiles.size(), sizeof(Size), kp::Memory::DataTypes::eCustom,
                                kp::Memory::MemoryTypes::eHost);
    const Plane<Format::words> list{origins, {tileCount, 1}};
    for (int pass = 0; pass < iterations; ++pass) {
        auto filter = passes.useProgram<kernel_sparse_nlm>(dispatch);
        filter.setVar(kernel_sparse_nlm::Shift, shift);
        filter.setVar(kernel_sparse_nlm::SupportSize, {info.width, info.height});
        filter.setVar(kernel_sparse_nlm::Frames, float(info.frames));
        filter.setVar(kernel_sparse_nlm::Gain, gains);
        filter.setVar(kernel_sparse_nlm::NoiseModel, info.singleFrameNoise);
        filter.setVar(kernel_sparse_nlm::TileCount, tileCount);
        filter.setVar(kernel_sparse_nlm::Columns, columns);
        filter.bindInputs(kernel_sparse_nlm::Base(rgb), kernel_sparse_nlm::Counts(effective),
                          kernel_sparse_nlm::Tiles(list)).writeTo(kernel_sparse_nlm::Output(atlas));
        // All neighborhoods were read before this scatter so adjacent tiles cannot race.
        auto scatter = passes.useProgram<kernel_sparse_scatter>(dispatch);
        scatter.setVar(kernel_sparse_scatter::TileCount, tileCount);
        scatter.setVar(kernel_sparse_scatter::Columns, columns);
        scatter.setVar(kernel_sparse_scatter::FullSize, image);
        scatter.bindInputs(kernel_sparse_scatter::Atlas(atlas), kernel_sparse_scatter::Tiles(list))
               .writeTo(kernel_sparse_scatter::Output(rgb));
    }
}
} // namespace photon::post
