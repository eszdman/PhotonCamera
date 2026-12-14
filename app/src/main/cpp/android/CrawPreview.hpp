#pragma once

#include "CrawChecksum.hpp"
#include <Preview.h>
#include <craw/Writer.h>
#include <craw/Decoder.h>

namespace photon {
// Layout shared with CrawWriter.Preview: rotation, white, black[4], neutral[3], matrix[9], directSrgb.
using PreviewCalibration = std::array<double, 19>;

inline std::vector<uint8_t> encodePreview(const uint16_t* raw, const craw::FrameDesc& frame,
                                          const PreviewCalibration& calibration) {
    const unsigned phase = static_cast<unsigned>(frame.cfa);
    const unsigned cw = frame.width / 2, ch = frame.height / 2;
    if (!raw || !cw || !ch || phase > 3) throw std::invalid_argument("Invalid preview Bayer frame");
    const double scale = std::min(1.0, 320.0 / std::max(cw, ch));
    const unsigned w = std::max(1u, unsigned(cw * scale + 0.5));
    const unsigned h = std::max(1u, unsigned(ch * scale + 0.5));
    const int turns = ((int(calibration[0]) % 360 + 405) / 90) % 4;
    const unsigned width = turns % 2 ? h : w, height = turns % 2 ? w : h;

    // Sample at most four Bayer cells per output pixel, even for a full-resolution burst.
    // Keep the site-specific black levels in sensor order before converting to RGB.
    std::array<float, 4> range;
    for (int i = 0; i < 4; ++i) range[i] = 1.0 / std::max(1.0, calibration[1] - calibration[i + 2]);
    std::vector<std::array<float, 3>> linear(w * h);
    for (unsigned y = 0; y < h; ++y) {
        const unsigned y0 = y * ch / h, y1 = (y + 1) * ch / h;
        for (unsigned x = 0; x < w; ++x) {
            const unsigned x0 = x * cw / w, x1 = (x + 1) * cw / w;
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
                cell[i ^ phase] = (float(sum[i]) / count - calibration[2 + i]) * range[i];
            const unsigned ox = turns == 1 ? h - 1 - y : turns == 2 ? w - 1 - x : turns == 3 ? y : x;
            const unsigned oy = turns == 1 ? x : turns == 2 ? h - 1 - y : turns == 3 ? w - 1 - x : y;
            linear[oy * width + ox] = {cell[0], (cell[1] + cell[2]) * .5f, cell[3]};
        }
    }

    std::array<double, 3> neutral{calibration[6], calibration[7], calibration[8]};
    if (std::min({neutral[0], neutral[1], neutral[2]}) <= 0) {
        // Grey-world fallback only when neither gains nor an as-shot neutral were available.
        neutral.fill(1e-6);
        for (const auto& p : linear) if (std::max({p[0], p[1], p[2]}) < .95f)
            for (int c = 0; c < 3; ++c) neutral[c] += std::max(0.f, p[c]);
    }
    std::array<double, 9> matrix;
    std::copy_n(calibration.begin() + 9, 9, matrix.begin());
    if (!calibration[18]) matrix = preview::detail::cameraToSrgb(matrix);
    // Fold WB into the columns so highlights are clipped only after color conversion.
    const double top = std::max({neutral[0], neutral[1], neutral[2]});
    for (int i = 0; i < 9; ++i) matrix[i] *= std::min(64.0, top / neutral[i % 3]);
    static const auto srgb = [] {
        std::array<uint8_t, 4096> curve;
        for (size_t i = 0; i < curve.size(); ++i) {
            const double l = double(i) / 4095;
            curve[i] = uint8_t(255 * (l <= .0031308 ? 12.92 * l : 1.055 * std::pow(l, 1 / 2.4) - .055) + .5);
        }
        return curve;
    }();
    std::vector<uint8_t> rgb(linear.size() * 3);
    auto out = rgb.begin();
    for (const auto& p : linear) {
        for (int i = 0; i < 9; i += 3) {
            const double l = matrix[i] * p[0] + matrix[i+1] * p[1] + matrix[i+2] * p[2];
            *out++ = srgb[size_t(std::clamp(l, 0.0, 1.0) * 4095 + .5)];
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
