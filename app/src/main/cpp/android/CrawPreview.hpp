#pragma once

#include "CrawChecksum.hpp"
#include "microPipeline/MicroPipeline.hpp"
#include "raw_preview.hpp"
#include <Preview.h>
#include <craw/Writer.h>
#include <craw/Decoder.h>

namespace photon {
// Layout shared with CrawWriter.Preview: rotation, white, black[4], neutral[3], matrix[9],
// matrix type (0 = XYZ-to-camera, 1 = balanced RGB to sRGB, 2 = sensor to sRGB including WB).
using PreviewCalibration = std::array<double, 19>;

// Both writers supply the first frame in contiguous sensor order, after any video
// crop/bin. Keep the four-cell antialiasing used for CRAW, not a full RAW conversion.
inline std::vector<uint8_t> encodePreview(const uint16_t* raw, const craw::FrameDesc& frame,
                                          const PreviewCalibration& calibration,
                                          microPipeline::MicroPipeline& pipeline,
                                          microPipeline::Frame tone,
                                          const preview::ShadingMap& shading = {}) {
    const unsigned phase = static_cast<unsigned>(frame.cfa);
    const unsigned cw = frame.width / 2, ch = frame.height / 2;
    if (!raw || !cw || !ch || phase > 3) throw std::invalid_argument("Invalid preview Bayer frame");
    constexpr unsigned W = preview::width, H = preview::height;
    const double scale = std::min(1.0, double(W) / std::max(cw, ch));
    const unsigned w = std::max(1u, unsigned(cw * scale + 0.5));
    const unsigned h = std::max(1u, unsigned(ch * scale + 0.5));
    const int turns = ((int(calibration[0]) % 360 + 405) / 90) % 4;
    const unsigned width = turns % 2 ? h : w, height = turns % 2 ? w : h;

    std::array<double, 3> neutral{calibration[6], calibration[7], calibration[8]};
    const bool estimate = std::min({neutral[0], neutral[1], neutral[2]}) <= 0;
    if (estimate) neutral.fill(1e-6);
    std::array<float, 4> range;
    for (int i = 0; i < 4; ++i) range[i] = 1.0 / std::max(1.0, calibration[1] - calibration[i + 2]);
    // Cover the full image without letterboxing: padding would bias the meter.
    // Tiny frames repeat cells. Restore the original aspect after development.
    // Share the live RAW grid's interpolation and CFA handling. Work entirely in
    // sensor order, before the upright thumbnail resize and rotation.
    std::vector<float> gains;
    if (shading.gains) {
        gains.resize(W * H * 4);
        if (!preview::prepareShading(shading, phase, 0, 0, frame.width, frame.height, gains.data()))
            gains.clear();
    }
    const bool linearMode = pipeline.settings().graph.tonePipeline ==
            post::settings::PostPipeline::TonePipeline::off;
    std::vector<uint16_t> linear(W * H * 4);
    for (unsigned y = 0; y < H; ++y) {
        const unsigned y0 = y * ch / H, y1 = std::max(y0 + 1, (y + 1) * ch / H);
        for (unsigned x = 0; x < W; ++x) {
            const unsigned x0 = x * cw / W, x1 = std::max(x0 + 1, (x + 1) * cw / W);
            unsigned sum[4]{};
            int count = 0;
            for (unsigned cy = y0; cy < y1; cy += (y1 - y0 + 1) / 2) {
                const auto* row = raw + size_t(cy) * 2 * frame.width;
                for (unsigned cx = x0; cx < x1; cx += (x1 - x0 + 1) / 2) {
                    sum[0] += row[2 * cx]; sum[1] += row[2 * cx + 1];
                    sum[2] += row[frame.width + 2 * cx]; sum[3] += row[frame.width + 2 * cx + 1];
                    ++count;
                }
            }
            float cell[4];
            for (int i = 0; i < 4; ++i)
                cell[i ^ phase] = std::clamp((float(sum[i]) / count - float(calibration[2 + i])) * range[i], 0.f, 1.f);
            float lens = 1.f;
            if (!gains.empty()) {
                // prepareShading returns R, Gr, B, Gb; cell is R, Gr, Gb, B.
                const auto* g = gains.data() + (y * W + x) * 4;
                cell[0] *= g[0]; cell[1] *= g[1]; cell[2] *= g[3]; cell[3] *= g[2];
                // Tone modes meter without the achromatic gain and restore it in
                // the highlight rolloff. Linear output has no restoration stage.
                if (!linearMode) lens = (g[0] + (g[1] + g[3]) * .5f + g[2]) / 3.f;
            }
            const float rgb[] = {cell[0], (cell[1] + cell[2]) * .5f, cell[3]};
            if (estimate && std::max({rgb[0], rgb[1], rgb[2]}) < .95f)
                for (int c = 0; c < 3; ++c) neutral[c] += rgb[c];
            auto* dst = linear.data() + (y * W + x) * 4;
            for (int c = 0; c < 3; ++c) dst[c] = f32ToF16(rgb[c]);
            dst[3] = f32ToF16(lens);
        }
    }
    std::array<double, 9> matrix;
    std::copy_n(calibration.begin() + 9, 9, matrix.begin());
    if (calibration[18] == 0) matrix = ::preview::detail::cameraToSrgb(matrix);
    const double top = std::max({neutral[0], neutral[1], neutral[2]});
    for (int c = 0; c < 3; ++c) tone.gains[c] = std::min(64.0, top / neutral[c]);
    // Meter and clip with the real gains, but never multiply the still matrix twice.
    for (int i = 0; i < 9; ++i)
        tone.matrix[i] = matrix[i] * (calibration[18] == 2 ? 1.f : tone.gains[i % 3]);
    std::vector<uint8_t> rgba(W * H * 4);
    if (pipeline.develop(linear.data(), tone, rgba.data()) != 0)
        throw std::runtime_error("CRAW preview development failed");
    // Embed the natural development only. Creative LUTs belong to rendered output.

    std::vector<uint8_t> rgb(width * height * 3);
    for (unsigned y = 0; y < h; ++y) {
        const float sy = std::clamp((y + .5f) * H / h - .5f, 0.f, float(H - 1));
        const unsigned iy = unsigned(sy), jy = std::min(iy + 1, H - 1);
        for (unsigned x = 0; x < w; ++x) {
            const float sx = (x + .5f) * W / w - .5f;
            const unsigned ix = unsigned(sx), jx = std::min(ix + 1, W - 1);
            const unsigned ox = turns == 1 ? h - 1 - y : turns == 2 ? w - 1 - x : turns == 3 ? y : x;
            const unsigned oy = turns == 1 ? x : turns == 2 ? h - 1 - y : turns == 3 ? w - 1 - x : y;
            for (unsigned c = 0; c < 3; ++c) {
                auto row = [&](unsigned v) {
                    const auto* p = rgba.data() + v * W * 4 + c;
                    return p[4 * ix] + (p[4 * jx] - p[4 * ix]) * (sx - ix);
                };
                const float a = row(iy);
                rgb[(oy * width + ox) * 3 + c] = uint8_t(a + (row(jy) - a) * (sy - iy) + .5f);
            }
        }
    }
    return craw::encodeThumbnail(rgb.data(), width, height);
}

struct PreviewBitmap {
    int width, height;
    std::vector<int32_t> argb;
};

// Decode just a THMB payload, including its timestamp. Do not mmap a whole
// recording or require a seekable descriptor from a document provider.
inline PreviewBitmap decodePreview(const uint8_t* chunk, size_t size, uint32_t crc) {
    if (size <= 8 || crawstill::checksum(chunk, size) != crc)
        throw craw::DecodeError("Invalid CRAW preview checksum");
    const auto info = craw::probeFrame(chunk + 8, size - 8);
    if (info.cfa != craw::Cfa::RGB || info.bitDepth != 8 || info.width > 2048 ||
            info.height > 2048 || info.tile > 1024)
        throw craw::DecodeError("Unsupported CRAW preview");
    std::vector<uint16_t> cells;
    craw::decodeFrame(chunk + 8, size - 8, cells);
    PreviewBitmap image{int(info.width / 2), int(info.height / 2), {}};
    image.argb.reserve(image.width * image.height);
    // SPEC 3.8: each 2x2 cell contains R,G / B,unused.
    for (int y = 0; y < image.height; ++y) {
        const auto* row = cells.data() + 2 * y * info.width;
        for (unsigned x = 0; x < info.width; x += 2)
            image.argb.push_back(0xff000000u | (row[x] << 16) | (row[x + 1] << 8) | row[x + info.width]);
    }
    return image;
}
}
