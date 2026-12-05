//
// Created by eszdman on 02.06.2025.
//
#include <jni.h>
#include <android/log.h>
#include <cstdlib>
#include <new>
#include <string>
#include <sstream>
#include <cmath>
#include <algorithm>
#include <vector>
#include <cstdint>
#include <ctime>
#include <cstdio>
#include <dlfcn.h>
#include <unistd.h>
#include <sys/types.h>
#include <tinydng.h>
#include <cstring>
#include <memory>
#include "dngCreator.h"

// libarchive public headers — used for opaque types, constants, and function
// pointer signatures.  The actual symbols come from libarchive-jni.so which is
// loaded at runtime via dlopen (the library has no prefab / CMake export).
#include <archive.h>
#include <archive_entry.h>

static const double COMPRESSION_GAMMA = 2.2;
static const int STORED_LEVELS_10 = 1024;
static const int MAX_INPUT_LEVELS = 65536;
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG,"dng_creator_native", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "dng_creator_native", __VA_ARGS__)

// ---------------------------------------------------------------------------
// libarchive runtime loader
//
// libarchive-android (me.zhanghai.android.libarchive) bundles libarchive as a
// static library inside archive-jni.so.  That AAR does not publish a prefab
// package, so we cannot link against it at CMake time.  Instead we dlopen the
// shared library at runtime and resolve the symbols we need via dlsym.
// The archive.h / archive_entry.h headers above give us the opaque struct
// declarations, constants (AE_IFREG, ARCHIVE_OK …) and the precise function
// signatures for the function-pointer typedefs below.
// ---------------------------------------------------------------------------

struct LibArchive {
    void* handle   = nullptr;
    bool  loaded   = false;   // load() has been attempted
    bool  available = false;  // load() succeeded

    // --- write API ---
    struct archive*       (*write_new)             (void)                                                   = nullptr;
    int                   (*write_set_format_zip)  (struct archive*)                                        = nullptr;
    int                   (*write_set_format_option)(struct archive*, const char*, const char*, const char*) = nullptr;
    int                   (*write_add_filter_none) (struct archive*)                                        = nullptr;
    int                   (*write_open_fd)         (struct archive*, int)                                   = nullptr;
    int                   (*write_open_filename)   (struct archive*, const char*)                           = nullptr;
    int                   (*write_header)          (struct archive*, struct archive_entry*)                 = nullptr;
    la_ssize_t            (*write_data)            (struct archive*, const void*, size_t)                   = nullptr;
    int                   (*write_finish_entry)     (struct archive*)                                         = nullptr;
    int                   (*write_close)           (struct archive*)                                        = nullptr;
    int                   (*write_free)            (struct archive*)                                        = nullptr;

    // --- entry API ---
    struct archive_entry* (*entry_new)                    (void)                                                   = nullptr;
    struct archive_entry* (*entry_clear)                  (struct archive_entry*)                                  = nullptr;
    void                  (*entry_set_pathname)           (struct archive_entry*, const char*)                     = nullptr;
    void                  (*entry_set_size)               (struct archive_entry*, la_int64_t)                      = nullptr;
    void                  (*entry_set_filetype)           (struct archive_entry*, unsigned int)                    = nullptr;
    void                  (*entry_set_perm)               (struct archive_entry*, mode_t)                          = nullptr;
    void                  (*entry_set_mtime)              (struct archive_entry*, time_t, long)                    = nullptr;
    void                  (*entry_free)                   (struct archive_entry*)                                  = nullptr;

    bool load() {
        if (loaded) return available;
        loaded = true;

        handle = dlopen("libarchive-jni.so", RTLD_NOW);
        if (!handle) {
            LOGE("LibArchive dlopen failed: %s", dlerror());
            return false;
        }

#define LOAD_SYM(member, sym)                                                  \
        member = reinterpret_cast<decltype(member)>(dlsym(handle, sym));       \
        if (!member) LOGE("LibArchive dlsym '%s' failed", sym)

        LOAD_SYM(write_new,              "archive_write_new");
        LOAD_SYM(write_set_format_zip,   "archive_write_set_format_zip");
        LOAD_SYM(write_set_format_option,"archive_write_set_format_option");
        LOAD_SYM(write_add_filter_none,  "archive_write_add_filter_none");
        LOAD_SYM(write_open_fd,          "archive_write_open_fd");
        LOAD_SYM(write_open_filename,    "archive_write_open_filename");
        LOAD_SYM(write_header,           "archive_write_header");
        LOAD_SYM(write_data,             "archive_write_data");
        write_finish_entry = reinterpret_cast<decltype(write_finish_entry)>(
                dlsym(handle, "archive_write_finish_entry"));
        LOAD_SYM(write_close,            "archive_write_close");
        LOAD_SYM(write_free,             "archive_write_free");
        LOAD_SYM(entry_new,                     "archive_entry_new");
        LOAD_SYM(entry_clear,                   "archive_entry_clear");
        LOAD_SYM(entry_set_pathname,            "archive_entry_set_pathname");
        LOAD_SYM(entry_set_size,                "archive_entry_set_size");
        LOAD_SYM(entry_set_filetype,            "archive_entry_set_filetype");
        LOAD_SYM(entry_set_perm,                "archive_entry_set_perm");
        LOAD_SYM(entry_set_mtime,               "archive_entry_set_mtime");
        LOAD_SYM(entry_free,                    "archive_entry_free");
#undef LOAD_SYM

        available = (write_new != nullptr && write_header != nullptr && entry_new != nullptr);
        if (available)
            LOGD("LibArchive loaded successfully from libarchive-jni.so");
        else
            LOGE("LibArchive: one or more required symbols missing");
        return available;
    }
};

static LibArchive g_libarchive;

extern "C" {

class DngCreator {
    tinydng_context *context = tinydng_context_create(nullptr, nullptr);
    tinydng_camera_metadata camera{};
    tinydng_video_metadata video{};
    std::string make, model, uniqueModel, software, description, dateTime;
    std::vector<uint8_t> xmp;
    std::vector<double> noise;
    tinydng_gainmap gainMaps[4]{};
    std::vector<float> gains[4];
    size_t stripBytes = 0, timecodeOffset = 0;


    // libarchive write state (nullptr when no archive is open)
    struct archive*       archive_handle  = nullptr;
    struct archive_entry* archive_entry_h = nullptr;
    // Detached SAF descriptor owned by this archive; libarchive does not
    // close it, and the storage provider only finalizes the document when
    // the descriptor closes.
    int                   archive_fd      = -1;


    /** Build linearization + encoding tables when input white level > 10-bit and target bps is 10. Uses gamma curve. */
    void build_compression_tables(double whiteLevel) {
        if (whiteLevel <= 1023.0 || metadata.bps != 10) return;
        const int inputLevels = static_cast<int>(whiteLevel) + 1;
        const int tableSize = std::min(inputLevels, MAX_INPUT_LEVELS);
        if (encoding_table) {
            delete[] encoding_table;
            encoding_table = nullptr;
        }
        encoding_table = new unsigned short[static_cast<size_t>(tableSize)];
        encoding_table_size = tableSize;
        /* Encoding: linear x in [0, whiteLevel] -> stored s in [0, 1023]: s = 1023 * (x/whiteLevel)^(1/gamma) */
        for (int i = 0; i < tableSize; i++) {
            double x = static_cast<double>(i) / whiteLevel;
            if (x <= 0.0) {
                encoding_table[i] = 0;
                continue;
            }
            double s = 1023.0 * std::pow(x, 1.0 / COMPRESSION_GAMMA);
            encoding_table[i] = static_cast<unsigned short>(std::min(1023.0, std::round(s)));
        }
        /* Linearization: stored s in [0, 1023] -> linear for DNG (0..65535). Inverse: linear = whiteLevel * (s/1023)^gamma; DNG value = linear*65535/whiteLevel */
        for (int s = 0; s < STORED_LEVELS_10; s++) {
            double t = static_cast<double>(s) / 1023.0;
            double linear = whiteLevel * std::pow(t, COMPRESSION_GAMMA);
            double dngLinear = (linear / whiteLevel) * 65535.0;
            linearization_table[s] = static_cast<unsigned short>(std::min(65535.0, std::round(dngLinear)));
        }
        LOGD("DNG compression tables: whiteLevel=%.0f gamma=%.2f encoding_table_size=%d", whiteLevel, COMPRESSION_GAMMA, encoding_table_size);
    }

public:
    /** When input white level > 10-bit and bps==10: linearization table for DNG tag (stored value -> linear 0..65535). */
    unsigned short linearization_table[STORED_LEVELS_10];
    /** Encoding table: linear input value -> 10-bit stored value. Allocated when needed, size up to MAX_INPUT_LEVELS. */
    unsigned short* encoding_table = nullptr;
    int encoding_table_size = 0;
    DngMetadata metadata;
    DngCreator() {
        LOGD("DngCreator initialized");
        static const uint8_t exifVersion[] = "0220";
        camera.exif_version = exifVersion;
        camera.resolution = 72;
        camera.resolution_unit = 2;
        camera.black_repeat_dim[0] = camera.black_repeat_dim[1] = 2;
        metadata.bps = 16;
    }

    ~DngCreator() {
        if (archive_handle) closeArchive();
        closeArchiveFd();
        tinydng_context_destroy(context);
        if (encoding_table) {
            delete[] encoding_table;
            encoding_table = nullptr;
        }
    }

    // --- Archive API (backed by libarchive via dlopen) ---

    // Shared init: ZIP format, STORED entries (no compression — fastest possible).
    void setupArchiveFormat() {
        g_libarchive.write_set_format_zip(archive_handle);
        // No outer filter wrapper; ZIP handles per-entry compression internally.
        g_libarchive.write_add_filter_none(archive_handle);

        if (g_libarchive.write_set_format_option) {
            // Current: STORED — zero CPU cost, maximum write speed.
            g_libarchive.write_set_format_option(archive_handle, "zip", "compression", "store");

            // To switch to DEFLATE instead, replace the line above with:
            //   g_libarchive.write_set_format_option(archive_handle, "zip", "compression", "deflate");
            // Optionally also set the level (1 = fastest, 9 = best ratio):
            //   g_libarchive.write_set_format_option(archive_handle, "zip", "compression-level", "1");
        }
        LOGD("Archive: ZIP stored (no compression)");
    }

    void openArchive(const std::string& path) {
        if (archive_handle) closeArchive();
        if (!g_libarchive.load()) {
            LOGE("openArchive: libarchive not available");
            return;
        }
        archive_handle = g_libarchive.write_new();
        setupArchiveFormat();
        if (g_libarchive.write_open_filename(archive_handle, path.c_str()) != ARCHIVE_OK) {
            LOGE("archive_write_open_filename failed: %s", path.c_str());
            g_libarchive.write_free(archive_handle);
            archive_handle = nullptr;
            return;
        }
        archive_entry_h = g_libarchive.entry_new();
        LOGD("Archive opened (path): %s", path.c_str());
    }

    void openArchiveByFd(int fd) {
        if (archive_handle) closeArchive();
        if (!g_libarchive.load()) {
            LOGE("openArchiveByFd: libarchive not available");
            ::close(fd);
            return;
        }
        archive_handle = g_libarchive.write_new();
        setupArchiveFormat();
        if (g_libarchive.write_open_fd(archive_handle, fd) != ARCHIVE_OK) {
            LOGE("archive_write_open_fd failed for fd=%d", fd);
            g_libarchive.write_free(archive_handle);
            archive_handle = nullptr;
            ::close(fd);
            return;
        }
        archive_entry_h = g_libarchive.entry_new();
        archive_fd = fd;
        LOGD("Archive opened (fd=%d)", fd);
    }

    void writeToArchive(const std::string& entryName, const void* data, size_t size) {
        if (!archive_handle || !archive_entry_h) return;

        g_libarchive.entry_clear(archive_entry_h);
        g_libarchive.entry_set_pathname(archive_entry_h, entryName.c_str());
        g_libarchive.entry_set_size(archive_entry_h, static_cast<la_int64_t>(size));
        g_libarchive.entry_set_filetype(archive_entry_h, AE_IFREG);
        g_libarchive.entry_set_perm(archive_entry_h, 0644);
        if (g_libarchive.entry_set_mtime)
            g_libarchive.entry_set_mtime(archive_entry_h, time(nullptr), 0);

        int r = g_libarchive.write_header(archive_handle, archive_entry_h);
        if (r != ARCHIVE_OK) {
            LOGE("archive_write_header failed (%d) for %s", r, entryName.c_str());
            return;
        }
        const la_ssize_t written = g_libarchive.write_data(archive_handle, data, size);
        if (written >= 0 && static_cast<size_t>(written) != size)
            LOGE("archive_write_data short write: %lld of %zu for %s",
                 static_cast<long long>(written), size, entryName.c_str());
        // Flush the entry's buffered tail now; without this the final entry
        // stays incomplete until close and any fd-level truncation shows up
        // as a corrupted last file in the archive.
        if (g_libarchive.write_finish_entry) {
            const int r = g_libarchive.write_finish_entry(archive_handle);
            if (r != ARCHIVE_OK)
                LOGE("archive_write_finish_entry failed (%d) for %s", r, entryName.c_str());
        }
        LOGD("Archive entry: %s (%zu bytes)", entryName.c_str(), size);
    }

    void closeArchive() {
        if (!archive_handle) {
            closeArchiveFd();
            return;
        }
        g_libarchive.write_close(archive_handle);
        g_libarchive.write_free(archive_handle);
        archive_handle = nullptr;
        if (archive_entry_h) {
            g_libarchive.entry_free(archive_entry_h);
            archive_entry_h = nullptr;
        }
        // Closing the descriptor is what finalizes the document on the
        // storage provider side; do it only after libarchive has flushed.
        closeArchiveFd();
        LOGD("Archive closed");
    }

    void closeArchiveFd() {
        if (archive_fd >= 0) {
            ::close(archive_fd);
            archive_fd = -1;
        }
    }

    bool isArchiveOpen() const { return archive_handle != nullptr; }

    void setBitsPerSample(int bps) {
        metadata.bps = bps;
    }

    void setCompression(bool compression) {
        metadata.compression = compression;
    }

    void setOrientation(int orientation) {
        metadata.orientation = orientation;
    }

    void setWhiteLevel(double whiteLevel) {
        metadata.white_level = whiteLevel;
    }

    void setBlackLevel(const unsigned short* blackLevel) {
        for (int i = 0; i < 4; i++) {
            metadata.black_level[i] = blackLevel[i];
        }
    }

    void setColorMatrix1(const double* matrix) {
        for (int i = 0; i < 9; i++) {
            metadata.color_matrix1[i] = matrix[i];
        }
        metadata.has_color_matrix1 = true;
    }

    void setColorMatrix2(const double* matrix) {
        for (int i = 0; i < 9; i++) {
            metadata.color_matrix2[i] = matrix[i];
        }
        metadata.has_color_matrix2 = true;
    }

    void setForwardMatrix1(const double* matrix) {
        for (int i = 0; i < 9; i++) {
            metadata.forward_matrix1[i] = matrix[i];
        }
        metadata.has_forward_matrix1 = true;
    }

    void setForwardMatrix2(const double* matrix) {
        for (int i = 0; i < 9; i++) {
            metadata.forward_matrix2[i] = matrix[i];
        }
        metadata.has_forward_matrix2 = true;
    }

    void setCameraCalibration1(const double* matrix) {
        for (int i = 0; i < 9; i++) {
            metadata.camera_calibration1[i] = matrix[i];
        }
        metadata.has_camera_calibration1 = true;
    }

    void setCameraCalibration2(const double* matrix) {
        for (int i = 0; i < 9; i++) {
            metadata.camera_calibration2[i] = matrix[i];
        }
        metadata.has_camera_calibration2 = true;
    }

    void setAsShotNeutral(const double* neutral) {
        for (int i = 0; i < 3; i++) {
            metadata.as_shot_neutral[i] = neutral[i];
        }
        metadata.has_as_shot_neutral = true;
    }

    void setAsShotWhiteXY(double x, double y) {
        metadata.as_shot_white_xy[0] = x;
        metadata.as_shot_white_xy[1] = y;
        metadata.has_as_shot_white_xy = true;
    }

    void setAnalogBalance(const double* balance) {
        for (int i = 0; i < 3; i++) {
            metadata.analog_balance[i] = balance[i];
        }
        metadata.has_analog_balance = true;
    }

    void setCalibrationIlluminant1(unsigned short illuminant) {
        metadata.calibration_illuminant1 = illuminant;
    }

    void setCalibrationIlluminant2(unsigned short illuminant) {
        metadata.calibration_illuminant2 = illuminant;
    }

    void setUniqueCameraModel(const std::string& model) {
        uniqueModel = model;
    }

    void setDescription(std::string description){
        this->description = description;
    }

    void setXmp(const unsigned char* packet, size_t size) {
        if (size) xmp.assign(packet, packet + size);
        else xmp.clear();
    }

    void setSoftware(std::string software){
        this->software = software;
    }

    void setIso(unsigned short iso) {
        camera.iso = iso;
    }

    void setExposureTime(double exposureTime) {
        camera.exposure_seconds = exposureTime;
    }

    void setAperture(double aperture) {
        camera.f_number = aperture;
    }

    void setFocalLength(double focalLength) {
        camera.focal_length_mm = focalLength;
    }

    void setMake(const std::string& make) {
        this->make = make;
    }

    void setModel(const std::string& model) {
        this->model = model;
    }

    void setTimeCode(const unsigned char* timecode) {
        memcpy(video.timecode, timecode, sizeof(video.timecode));
        video.has_timecode = 1;
    }

    void setDateTime(const std::string& datetime) {
        dateTime = datetime;
    }

    void setNoiseProfile(const double* noiseProfile, int numValues) {
        if (numValues >= 0 && numValues <= 8 && numValues % 2 == 0)
            noise.assign(noiseProfile, noiseProfile + numValues);
    }

    void setFrameRate(double frameRate) {
        if (std::isfinite(frameRate) && frameRate > 0 && frameRate <= 2000) {
            // Preserve common NTSC rates exactly when supplied as N/1001.
            int denominator = 1000000;
            if (std::floor(frameRate) == frameRate) denominator = 1;
            else if (std::abs(frameRate * 1001 - std::round(frameRate * 1001)) < 1e-6)
                denominator = 1001;
            video.frame_rate_num = static_cast<int32_t>(std::llround(frameRate * denominator));
            video.frame_rate_den = denominator;
        }
    }

    void setCFAPattern(int pattern) {
        // Define CFA patterns based on enum values
        metadata.cfa = pattern;
        switch (metadata.cfa) {
            case 0: // CFA_PATTERN_RGGB
                metadata.cfa_pattern[0] = 0; // Red
                metadata.cfa_pattern[1] = 1; // Green
                metadata.cfa_pattern[2] = 1; // Green
                metadata.cfa_pattern[3] = 2; // Blue
                break;
            case 1: // CFA_PATTERN_GRBG
                metadata.cfa_pattern[0] = 1; // Green
                metadata.cfa_pattern[1] = 0; // Red
                metadata.cfa_pattern[2] = 2; // Blue
                metadata.cfa_pattern[3] = 1; // Green
                break;
            case 2: // CFA_PATTERN_GBRG
                metadata.cfa_pattern[0] = 1; // Green
                metadata.cfa_pattern[1] = 2; // Blue
                metadata.cfa_pattern[2] = 0; // Red
                metadata.cfa_pattern[3] = 1; // Green
                break;
            case 3: // CFA_PATTERN_BGGR
                metadata.cfa_pattern[0] = 2; // Blue
                metadata.cfa_pattern[1] = 1; // Green
                metadata.cfa_pattern[2] = 1; // Green
                metadata.cfa_pattern[3] = 0; // Red
                break;
            default:
                // Default to RGGB
                metadata.cfa_pattern[0] = 0; // Red
                metadata.cfa_pattern[1] = 1; // Green
                metadata.cfa_pattern[2] = 1; // Green
                metadata.cfa_pattern[3] = 2; // Blue
                break;
        }
    }

    void setGainMap(const float* gainMap, int xmin, int ymin, int xmax, int ymax, int width, int height) {
        // Camera2 lens shading map: row-major grid of [R, G, G, B] gain factors.
        // One DNG GainMap opcode per CFA channel. RowPitch/ColPitch = 2 (set by
        // the GainMap constructor) makes each map address only its channel's
        // pixels, so all maps share the same Area bounds (top/left/bottom/right
        // from the active array rect) and differ only in the Area's top/left
        // corner, offset to that channel's position in the 2x2 Bayer cell.
        for (int c = 0; c < 4; ++c) {
            auto &g = gainMaps[c];
            auto &plane = gains[c];
            plane.resize(size_t(width) * height);
            for (size_t i = 0; i < plane.size(); ++i) {
                float value = gainMap[4 * i + c];
                plane[i] = std::isfinite(value) ? value : 1.0f;
            }
            g.opcode_list = 2;
            g.planes = g.map_planes = 1;
            g.row_pitch = g.col_pitch = 2;
            g.right = xmax;
            g.bottom = ymax;
            g.map_points_h = width;
            g.map_points_v = height;
            g.map_spacing_h = 1.0 / std::max(width - 1, 1);
            g.map_spacing_v = 1.0 / std::max(height - 1, 1);
            g.pixels = plane.data();
            g.pixel_count = plane.size();
        }
        // Camera2 channel order is fixed (R, G, G, B); each channel's position
        // in the Bayer cell depends on the CFA pattern.
        static const int phaseRow[4][4] = {
                {0, 0, 1, 1}, // RGGB: R(0,0) G(0,1) G(1,0) B(1,1)
                {0, 0, 1, 1}, // GRBG: R(0,1) G(0,0) G(1,1) B(1,0)
                {1, 0, 1, 0}, // GBRG: R(1,0) G(0,0) G(1,1) B(0,1)
                {1, 0, 1, 0}, // BGGR: R(1,1) G(0,1) G(1,0) B(0,0)
        };
        static const int phaseCol[4][4] = {
                {0, 1, 0, 1}, // RGGB
                {1, 0, 1, 0}, // GRBG
                {0, 0, 1, 1}, // GBRG
                {1, 1, 0, 0}, // BGGR
        };
        const int pattern = (metadata.cfa >= 0 && metadata.cfa <= 3) ? metadata.cfa : 0;
        for (int c = 0; c < 4; c++) {
            gainMaps[c].top = static_cast<unsigned int>(ymin + phaseRow[pattern][c]);
            gainMaps[c].left = static_cast<unsigned int>(xmin + phaseCol[pattern][c]);
        }

    }

    void setBinning(bool binning) {
        metadata.binning = binning;
    }

    /**
     * CFA-aware Bayer 2x2 binning: output stays Bayer at half resolution.
     *
     * R and B outputs combine 4 same-colour pixels (2x2 box on their own
     * lattice). Green outputs mix the two green phases 2+2 in a quincunx
     * diamond around the output anchor: a vertical pair from the even-row
     * green lattice plus a horizontal pair from the odd-row lattice (GRBG/
     * GBRG use the transposed geometry). Mixing both phases into every
     * green pixel cancels the G1/G2 sensitivity checkerboard that green
     * line artifacts come from, and the diamond nulls the quincunx alias
     * folds of the half-resolution green lattice.
     *
     * useAverage=true  → average the 4 taps (levels unchanged, for 16-bit full-range input).
     * useAverage=false → sum the 4 taps      (white/black levels ×4, for sub-16-bit input).
     */
    uint16_t* applyBayerBinning(const void* inputData, int srcWidth, int srcHeight,
                                int& outWidth, int& outHeight, bool useAverage) {
        outWidth  = srcWidth  / 2;
        outHeight = srcHeight / 2;
        uint16_t* output = new uint16_t[static_cast<size_t>(outWidth) * static_cast<size_t>(outHeight)];
        const uint16_t* input = reinterpret_cast<const uint16_t*>(inputData);
        // Greens sit on the (0,1)/(1,0) slots for RGGB(0)/BGGR(3) and on the
        // (0,0)/(1,1) slots for GRBG(1)/GBRG(2). Unknown patterns fall back
        // to the legacy phase-pure kernel for every slot.
        const bool knownCfa = (metadata.cfa >= 0 && metadata.cfa <= 3);
        const bool oddDiag = (metadata.cfa == 0 || metadata.cfa == 3);

        for (int oy = 0; oy < outHeight; oy++) {
            const int Y = 2 * oy + 1; // green anchor row (odd)
            for (int ox = 0; ox < outWidth; ox++) {
                const int X = 2 * ox + 1; // green anchor col (odd)
                const bool greenSlot = knownCfa && (oddDiag ? (oy % 2) != (ox % 2)
                                                            : (oy % 2) == (ox % 2));
                uint32_t sum;
                if (greenSlot && oddDiag) {
                    // vertical pair on even-row greens (odd cols) +
                    // horizontal pair on odd-row greens (even cols)
                    const int xp = std::min(X + 1, srcWidth  - 2); // even col
                    const int yp = std::min(Y + 1, srcHeight - 2); // even row
                    sum =
                        (uint32_t)input[(Y - 1) * srcWidth + X]       +
                        (uint32_t)input[yp       * srcWidth + X]      +
                        (uint32_t)input[ Y       * srcWidth + (X - 1)] +
                        (uint32_t)input[ Y       * srcWidth + xp];
                } else if (greenSlot) {
                    // diagonal pair on (even,even) greens +
                    // vertical pair on (odd,odd) greens
                    const int xp  = std::min(X + 1, srcWidth  - 2); // even col
                    const int yp  = std::min(Y + 1, srcHeight - 2); // even row
                    const int ym  = std::max(Y - 2, 1);             // odd row
                    const int yp2 = std::min(Y + 2, srcHeight - 1); // odd row
                    sum =
                        (uint32_t)input[(Y - 1) * srcWidth + (X - 1)] +
                        (uint32_t)input[yp      * srcWidth + xp]      +
                        (uint32_t)input[ym      * srcWidth + X]       +
                        (uint32_t)input[yp2     * srcWidth + X];
                } else {
                    // R/B: 4 same-colour taps arranged symmetrically about
                    // the output anchor (X, Y) so every colour samples the
                    // same sub-pixel position — a block-framed 2x2 box puts
                    // the (1,1) slot half an output pixel off, which shows
                    // as a diagonal red/blue shift on edges. The colour that
                    // owns the anchor site gets a cross of its 4 nearest
                    // sites; the others their nearest 4 around the anchor.
                    const int dr = oy % 2, dc = ox % 2;
                    if (dr == 0 && dc == 0) {
                        // (X±1, Y±1)
                        const int c1 = std::max(X - 1, 0), c2 = std::min(X + 1, srcWidth - 2);
                        const int r1 = std::max(Y - 1, 0), r2 = std::min(Y + 1, srcHeight - 2);
                        sum =
                            (uint32_t)input[r1 * srcWidth + c1] + (uint32_t)input[r1 * srcWidth + c2] +
                            (uint32_t)input[r2 * srcWidth + c1] + (uint32_t)input[r2 * srcWidth + c2];
                    } else if (dr == 1 && dc == 1) {
                        // (X±2, Y) + (X, Y±2): cross around the anchor site
                        const int c1 = std::max(X - 2, 1), c2 = std::min(X + 2, srcWidth - 1);
                        const int r1 = std::max(Y - 2, 1), r2 = std::min(Y + 2, srcHeight - 1);
                        sum =
                            (uint32_t)input[Y  * srcWidth + c1] + (uint32_t)input[Y  * srcWidth + c2] +
                            (uint32_t)input[r1 * srcWidth + X ] + (uint32_t)input[r2 * srcWidth + X ];
                    } else if (dr == 0) {
                        // (X±2, Y±1)
                        const int c1 = std::max(X - 2, 1), c2 = std::min(X + 2, srcWidth - 1);
                        const int r1 = std::max(Y - 1, 0), r2 = std::min(Y + 1, srcHeight - 2);
                        sum =
                            (uint32_t)input[r1 * srcWidth + c1] + (uint32_t)input[r1 * srcWidth + c2] +
                            (uint32_t)input[r2 * srcWidth + c1] + (uint32_t)input[r2 * srcWidth + c2];
                    } else {
                        // (X±1, Y±2)
                        const int c1 = std::max(X - 1, 0), c2 = std::min(X + 1, srcWidth - 2);
                        const int r1 = std::max(Y - 2, 1), r2 = std::min(Y + 2, srcHeight - 1);
                        sum =
                            (uint32_t)input[r1 * srcWidth + c1] + (uint32_t)input[r1 * srcWidth + c2] +
                            (uint32_t)input[r2 * srcWidth + c1] + (uint32_t)input[r2 * srcWidth + c2];
                    }
                }
                output[oy * outWidth + ox] = useAverage
                    ? static_cast<uint16_t>(sum >> 2)
                    : static_cast<uint16_t>(std::min(sum, (uint32_t)65535u));
            }
        }
        LOGD("Bayer binning: %dx%d -> %dx%d (%s, cfa=%d)", srcWidth, srcHeight, outWidth, outHeight,
             useAverage ? "average" : "sum", metadata.cfa);
        return output;
    }

    int sourceStride = 0;
    bool sourceRaw10 = false;

    // Camera2 RAW10 has four high bytes followed by four two-bit tails.
    // TIFF stores a continuous MSB-first bitstream for each scanline.
    const uint16_t *sourcePixels(const void *data, jlong capacity, int width, int height,
                                 std::vector<uint16_t> &scratch) const {
        if (!data || width <= 0 || height <= 0 || capacity < 0 ||
            (sourceRaw10 && width % 4)) return nullptr;
        const int64_t rowBytes = sourceRaw10 ? int64_t(width) * 5 / 4 : int64_t(width) * 2;
        const int64_t stride = sourceStride ? sourceStride : rowBytes;
        if (stride < rowBytes || rowBytes + (height - 1) * stride > capacity ||
            uint64_t(width) * height > SIZE_MAX / sizeof(uint16_t)) return nullptr;
        if (!sourceRaw10 && stride == rowBytes && (uintptr_t(data) & 1u) == 0)
            return static_cast<const uint16_t *>(data);
        scratch.resize(size_t(width) * height);
        for (int y = 0; y < height; ++y) {
            const auto *row = static_cast<const uint8_t *>(data) + size_t(y) * stride;
            auto *dst = scratch.data() + size_t(y) * width;
            if (!sourceRaw10) {
                memcpy(dst, row, rowBytes);
                continue;
            }
            for (int x = 0; x < width; x += 4, row += 5)
                for (int c = 0; c < 4; ++c)
                    dst[x + c] = (uint16_t(row[c]) << 2) | ((row[4] >> (2*c)) & 3);
        }
        return scratch.data();
    }

    void* createDng(const void* imageData, int width, int height, size_t &size) {
        metadata.original_width  = width;
        metadata.original_height = height;

        const void* dataToProcess = imageData;
        int       actualWidth   = width;
        int       actualHeight  = height;
        uint16_t* binnedData    = nullptr;

        double whiteLevel = metadata.white_level;
        unsigned short blackLevel[4];
        memcpy(blackLevel, metadata.black_level, sizeof(blackLevel));
        if (metadata.binning) {
            bool useAverage = (whiteLevel >= 65535.0);
            metadata.binning_uses_average = useAverage;
            binnedData    = applyBayerBinning(imageData, width, height,
                                              actualWidth, actualHeight, useAverage);
            dataToProcess = binnedData;
            // Green outputs mix 2 taps from each green lattice (quincunx
            // diamond), so their black level is 2*(bGe+bGb) when summing or
            // the mean when averaging — not 4x/1x of a single phase like R/B.
            const bool oddDiag = (metadata.cfa == 0 || metadata.cfa == 3);
            const uint32_t gsum =
                (uint32_t)blackLevel[oddDiag ? 1 : 0] +
                (uint32_t)blackLevel[oddDiag ? 2 : 3];
            if (!useAverage) {
                whiteLevel = std::min(whiteLevel * 4.0, 65535.0);
            }
            for (int i = 0; i < 4; i++) {
                uint32_t bl;
                if (metadata.cfa_pattern[i] == 1)
                    bl = useAverage ? (gsum + 1) / 2 : 2u * gsum;
                else
                    bl = useAverage ? blackLevel[i]
                                    : static_cast<uint32_t>(blackLevel[i]) * 4u;
                blackLevel[i] = static_cast<unsigned short>(
                    std::min(bl, (uint32_t)65535u));
            }
        }

        metadata.width  = actualWidth;
        metadata.height = actualHeight;
        std::unique_ptr<uint16_t[]> ownedBinned(binnedData);
        tinydng_raw_info raw{};
        tinydng_cfa cfa{};
        tinydng_write_image image{};
        tinydng_write_options options{};
        image.width = actualWidth;
        image.height = actualHeight;
        image.bits_per_sample = metadata.bps;
        image.samples_per_pixel = 1;
        image.raw = &raw;
        image.cfa = &cfa;
        image.camera = &camera;
        image.video = &video;
        image.xmp_packet = xmp.data();
        image.xmp_size = static_cast<uint32_t>(xmp.size());
        options.as_dng = 1;
        options.compression = metadata.compression && metadata.bps == 16
                ? TINYDNG_COMPRESSION_NEW_JPEG : TINYDNG_COMPRESSION_NONE;

        cfa.present = 1;
        cfa.pattern_size = 4;
        cfa.pattern_dim[0] = cfa.pattern_dim[1] = 2;
        memcpy(cfa.pattern, metadata.cfa_pattern, 4);
        raw.has_dng_version = 1;
        raw.dng_version[0] = 1;
        raw.dng_version[1] = 3;
        raw.has_active_area = 1;
        raw.active_area[2] = actualHeight;
        raw.active_area[3] = actualWidth;
        raw.black_level_present = raw.white_level_present = 1;
        raw.white_level[0] = static_cast<int>(whiteLevel);
        std::copy(blackLevel, blackLevel + 4, raw.black_level);
        if (metadata.has_color_matrix1) {
            raw.color_matrix_present = 1;
            memcpy(raw.color_matrix1, metadata.color_matrix1, sizeof(raw.color_matrix1));
        }
        if (metadata.has_camera_calibration1) {
            raw.camera_calibration_present = 1;
            memcpy(raw.camera_calibration1, metadata.camera_calibration1, sizeof(raw.camera_calibration1));
        }
        raw.has_as_shot_neutral = metadata.has_as_shot_neutral;
        memcpy(raw.as_shot_neutral, metadata.as_shot_neutral, sizeof(raw.as_shot_neutral));
        raw.has_analog_balance = metadata.has_analog_balance;
        memcpy(raw.analog_balance, metadata.analog_balance, sizeof(raw.analog_balance));
        raw.calibration_illuminant1 = metadata.calibration_illuminant1;
        raw.calibration_illuminant2 = metadata.calibration_illuminant2;
        raw.noise_profile_count = static_cast<uint16_t>(noise.size());
        std::copy(noise.begin(), noise.end(), raw.noise_profile);
        raw.gainmaps = gainMaps;
        raw.gainmap_count = gains[0].empty() ? 0 : 4;

        camera.make = make.c_str();
        camera.model = model.c_str();
        camera.unique_model = uniqueModel.c_str();
        camera.software = software.c_str();
        camera.description = description.c_str();
        camera.datetime = dateTime.c_str();
        camera.orientation = metadata.orientation;
        camera.color_matrix2 = metadata.has_color_matrix2 ? metadata.color_matrix2 : nullptr;
        camera.forward_matrix1 = metadata.has_forward_matrix1 ? metadata.forward_matrix1 : nullptr;
        camera.forward_matrix2 = metadata.has_forward_matrix2 ? metadata.forward_matrix2 : nullptr;
        camera.camera_calibration2 = metadata.has_camera_calibration2 ? metadata.camera_calibration2 : nullptr;
        camera.as_shot_white_xy = metadata.has_as_shot_white_xy ? metadata.as_shot_white_xy : nullptr;

        std::vector<uint8_t> packed;
        image.data_size = size_t(((uint64_t(actualWidth) * metadata.bps + 7) / 8) * actualHeight);
        image.data = static_cast<const uint8_t *>(dataToProcess);
        if (metadata.bps == 10) {
            if (whiteLevel > 1023) {
                build_compression_tables(whiteLevel);
                raw.linearization_table = linearization_table;
                raw.linearization_table_count = STORED_LEVELS_10;
                raw.white_level[0] = 65535;
                for (int i = 0; i < 4; ++i)
                    raw.black_level[i] = static_cast<int>(65535.0 * blackLevel[i] / whiteLevel);
            } else {
                delete[] encoding_table;
                encoding_table = nullptr;
                encoding_table_size = 0;
            }
            packed.resize(packedRowBytes(actualWidth) * actualHeight);
            packRows(static_cast<const uint16_t *>(dataToProcess), packed.data());
            image.data = packed.data();
            image.data_size = packed.size();
        }
        tinydng_error err{};
        tinydng_write_layout layout{};
        uint8_t *buffer = nullptr;
        if (tinydng_write_memory_with_layout(context, &image, &options, &buffer, &size,
                                             &layout, &err) != TINYDNG_OK) {
            LOGE("DNG write failed: %s", err.message);
            return nullptr;
        }
        metadata.strip_offset = layout.strip_offset;
        stripBytes = layout.strip_bytes;
        timecodeOffset = layout.timecode_offset;
        return buffer;
    }

    void freeBuffer(void *buffer) {
        tinydng_buffer_free(context, static_cast<uint8_t *>(buffer));
    }

    static size_t packedRowBytes(int width) { return (size_t(width) * 10 + 7) / 8; }

    void packRows(const uint16_t *src, uint8_t *dst) {
        for (int y = 0; y < metadata.height; ++y)
            pack_10bit_big_endian_fast(src + size_t(y) * metadata.width,
                                      dst + size_t(y) * packedRowBytes(metadata.width),
                                      metadata.width, encoding_table, encoding_table_size);
    }

    bool updateFrame(uint8_t *data, size_t size, const uint16_t *pixels, const uint8_t *tc) {
        if (metadata.bps != 10 || stripBytes != packedRowBytes(metadata.width) * metadata.height ||
            metadata.strip_offset > size || stripBytes > size - metadata.strip_offset ||
            (tc && (!timecodeOffset || timecodeOffset > size || size - timecodeOffset < 8))) return false;
        packRows(pixels, data + metadata.strip_offset);
        if (tc) memcpy(data + timecodeOffset, tc, 8);
        return true;
    }

    /** Packs 10-bit samples to big-endian bytes. If encoding_table is non-null, input values are mapped through it first (for >10-bit linear to 10-bit gamma-compressed). */
    void pack_10bit_big_endian_fast(const uint16_t* input, uint8_t* output, size_t num_samples,
                                    const unsigned short* encoding_table = nullptr, int encoding_table_size = 0) {
        auto to_10bit = [encoding_table, encoding_table_size](const uint16_t* inp, size_t idx) -> uint16_t {
            if (encoding_table && encoding_table_size > 0) {
                unsigned int v = inp[idx];
                if (v >= static_cast<unsigned int>(encoding_table_size)) return 1023;
                return encoding_table[v] & 0x3FF;
            }
            return inp[idx] & 0x3FF;
        };
        uint8_t* out = output;
        size_t i = 0;

        // Process blocks of 4 samples -> 5 bytes
        for (; i + 3 < num_samples; i += 4) {
            uint16_t a = to_10bit(input, i);
            uint16_t b = to_10bit(input, i + 1);
            uint16_t c = to_10bit(input, i + 2);
            uint16_t d = to_10bit(input, i + 3);

            // Pack into 5 bytes (big‑endian bit order)
            out[0] = (a >> 2) & 0xFF;                    // bits 9..2 of a
            out[1] = ((a & 0x3) << 6) | ((b >> 4) & 0x3F); // lower 2 bits of a + top 6 bits of b
            out[2] = ((b & 0xF) << 4) | ((c >> 6) & 0xF);  // lower 4 bits of b + top 4 bits of c
            out[3] = ((c & 0x3F) << 2) | ((d >> 8) & 0x3); // lower 6 bits of c + top 2 bits of d
            out[4] = d & 0xFF;                             // lower 8 bits of d

            out += 5;
        }

        // Handle remaining samples (0..3) using a fast 64‑bit accumulator
        if (i < num_samples) {
            uint64_t accumulator = 0;
            int bits_in_acc = 0;

            while (i < num_samples) {
                uint16_t value = to_10bit(input, i);
                // Append 10 bits to the accumulator (big‑endian style)
                accumulator = (accumulator << 10) | value;
                bits_in_acc += 10;

                // While we have at least 8 bits in the accumulator, output a byte
                while (bits_in_acc >= 8) {
                    bits_in_acc -= 8;
                    *out++ = (accumulator >> bits_in_acc) & 0xFF;
                }
                i++;
            }
            // If there are leftover bits (<8), they remain in the accumulator.
            // The DNG spec requires that the final byte be padded with zeros in the LSBs.
            // Our accumulator already has the bits left‑justified, so we must shift right
            // to align the leftover bits to the MSB of the next byte.
            if (bits_in_acc > 0) {
                // The leftover bits are the highest bits of accumulator.
                // We need to output them as the MSBs of the final byte.
                // Since we've been shifting out full bytes from the accumulator,
                // the remaining bits are already in the correct position (aligned to the left).
                *out = (accumulator << (8 - bits_in_acc)) & 0xFF;
                // Note: no need to increment out; we're done.
            }
        }
    }
};

    // JNI Functions

    JNIEXPORT jlong JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_create(JNIEnv *env, jobject obj) {
        DngCreator* creator = new DngCreator();
        LOGD("DngCreator created at %p", creator);
        return reinterpret_cast<jlong>(creator);
    }

    JNIEXPORT jobject JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_createDNG(JNIEnv *env, jobject obj, jlong creatorPtr, jint width, jint height, jobject imageData, jint stride, jboolean raw10) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (!creator) {
            LOGE("DngCreator is null");
            return nullptr;
        }
        void* data = env->GetDirectBufferAddress(imageData);
        creator->sourceStride = stride;
        creator->sourceRaw10 = raw10;
        std::vector<uint16_t> scratch;
        const void *pixels = data;
        jlong capacity = env->GetDirectBufferCapacity(imageData);
        const auto &m = creator->metadata;
        if (m.bps == 10 || m.bps == 16) {
            pixels = creator->sourcePixels(data, capacity, width, height, scratch);
        } else {
            // Other v3 depths pass through in the writer's native/packed row format.
            if ((m.bps != 8 && m.bps != 12 && m.bps != 14 && m.bps != 32) ||
                m.binning || raw10 || stride || width <= 0 || height <= 0 ||
                capacity < 0 || ((uint64_t(width) * m.bps + 7) / 8) > uint64_t(capacity) / height)
                return nullptr;
        }
        if (!pixels || (m.binning && (width < 4 || height < 4))) return nullptr;
        size_t size = 0;
        void* dngData = creator->createDng(pixels, width, height, size);
        if (!dngData) {
            return nullptr;
        }
        
        // Create ByteBuffer to return
        jobject byteBuffer = env->NewDirectByteBuffer(dngData, size);
        if (!byteBuffer) creator->freeBuffer(dngData);
        return byteBuffer;
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setOrientation(
        JNIEnv *env, jobject obj, jlong creatorPtr, jint orientation) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setOrientation(orientation);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setWhiteLevel(JNIEnv *env, jobject obj, jlong creatorPtr, jdouble whiteLevel) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setWhiteLevel(whiteLevel);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setBlackLevel(JNIEnv *env, jobject obj, jlong creatorPtr, jshortArray blackLevel) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && blackLevel) {
            jshort* levels = env->GetShortArrayElements(blackLevel, nullptr);
            if (levels) {
                unsigned short bl[4];
                for (int i = 0; i < 4; i++) {
                    bl[i] = static_cast<unsigned short>(levels[i]);
                }
                creator->setBlackLevel(bl);
                env->ReleaseShortArrayElements(blackLevel, levels, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setColorMatrix1(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray matrix) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && matrix) {
            jdouble* values = env->GetDoubleArrayElements(matrix, nullptr);
            if (values) {
                creator->setColorMatrix1(values);
                env->ReleaseDoubleArrayElements(matrix, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setColorMatrix2(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray matrix) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && matrix) {
            jdouble* values = env->GetDoubleArrayElements(matrix, nullptr);
            if (values) {
                creator->setColorMatrix2(values);
                env->ReleaseDoubleArrayElements(matrix, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setForwardMatrix1(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray matrix) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && matrix) {
            jdouble* values = env->GetDoubleArrayElements(matrix, nullptr);
            if (values) {
                creator->setForwardMatrix1(values);
                env->ReleaseDoubleArrayElements(matrix, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setForwardMatrix2(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray matrix) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && matrix) {
            jdouble* values = env->GetDoubleArrayElements(matrix, nullptr);
            if (values) {
                creator->setForwardMatrix2(values);
                env->ReleaseDoubleArrayElements(matrix, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setCameraCalibration1(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray matrix) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && matrix) {
            jdouble* values = env->GetDoubleArrayElements(matrix, nullptr);
            if (values) {
                creator->setCameraCalibration1(values);
                env->ReleaseDoubleArrayElements(matrix, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setCameraCalibration2(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray matrix) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && matrix) {
            jdouble* values = env->GetDoubleArrayElements(matrix, nullptr);
            if (values) {
                creator->setCameraCalibration2(values);
                env->ReleaseDoubleArrayElements(matrix, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setAsShotNeutral(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray neutral) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && neutral) {
            jdouble* values = env->GetDoubleArrayElements(neutral, nullptr);
            if (values) {
                creator->setAsShotNeutral(values);
                env->ReleaseDoubleArrayElements(neutral, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setAsShotWhiteXY(JNIEnv *env, jobject obj, jlong creatorPtr, jdouble x, jdouble y) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setAsShotWhiteXY(x, y);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setAnalogBalance(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray balance) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && balance) {
            jdouble* values = env->GetDoubleArrayElements(balance, nullptr);
            if (values) {
                creator->setAnalogBalance(values);
                env->ReleaseDoubleArrayElements(balance, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setCalibrationIlluminant1(JNIEnv *env, jobject obj, jlong creatorPtr, jshort illuminant) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setCalibrationIlluminant1(static_cast<unsigned short>(illuminant));
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setCalibrationIlluminant2(JNIEnv *env, jobject obj, jlong creatorPtr, jshort illuminant) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setCalibrationIlluminant2(static_cast<unsigned short>(illuminant));
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setUniqueCameraModel(JNIEnv *env, jobject obj, jlong creatorPtr, jstring model) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && model) {
            const char* modelStr = env->GetStringUTFChars(model, nullptr);
            if (modelStr) {
                creator->setUniqueCameraModel(std::string(modelStr));
                env->ReleaseStringUTFChars(model, modelStr);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setDescription(JNIEnv *env, jobject obj, jlong creatorPtr, jstring model) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && model) {
            const char* desc = env->GetStringUTFChars(model, nullptr);
            if (desc) {
                creator->setDescription(std::string(desc));
                env->ReleaseStringUTFChars(model, desc);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setXmp(
            JNIEnv *env, jobject, jlong creatorPtr, jbyteArray packet) {
        auto* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (!creator) return;
        if (!packet) {
            creator->setXmp(nullptr, 0);
            return;
        }
        const auto size = env->GetArrayLength(packet);
        jbyte* bytes = env->GetByteArrayElements(packet, nullptr);
        if (!bytes) return;
        try {
            creator->setXmp(reinterpret_cast<const unsigned char*>(bytes), size);
        } catch (const std::bad_alloc&) {
            env->ThrowNew(env->FindClass("java/lang/OutOfMemoryError"), "Cannot store DNG XMP packet");
        }
        env->ReleaseByteArrayElements(packet, bytes, JNI_ABORT);
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setSoftware(JNIEnv *env, jobject obj, jlong creatorPtr, jstring model) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && model) {
            const char* soft = env->GetStringUTFChars(model, nullptr);
            if (soft) {
                creator->setSoftware(std::string(soft));
                env->ReleaseStringUTFChars(model, soft);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setIso(JNIEnv *env, jobject obj, jlong creatorPtr, jshort iso) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setIso(static_cast<unsigned short>(iso));
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setExposureTime(JNIEnv *env, jobject obj, jlong creatorPtr, jdouble exposureTime) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setExposureTime(exposureTime);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setAperture(JNIEnv *env, jobject obj, jlong creatorPtr, jdouble aperture) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setAperture(aperture);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setFocalLength(JNIEnv *env, jobject obj, jlong creatorPtr, jdouble focalLength) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setFocalLength(focalLength);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setMake(JNIEnv *env, jobject obj, jlong creatorPtr, jstring make) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && make) {
            const char* makeStr = env->GetStringUTFChars(make, nullptr);
            if (makeStr) {
                creator->setMake(std::string(makeStr));
                env->ReleaseStringUTFChars(make, makeStr);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setModel(JNIEnv *env, jobject obj, jlong creatorPtr, jstring model) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && model) {
            const char* modelStr = env->GetStringUTFChars(model, nullptr);
            if (modelStr) {
                creator->setModel(std::string(modelStr));
                env->ReleaseStringUTFChars(model, modelStr);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setTimeCode(JNIEnv *env, jobject obj, jlong creatorPtr, jbyteArray timecode) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && timecode) {
            jbyte* tc = env->GetByteArrayElements(timecode, nullptr);
            if (tc) {
                creator->setTimeCode(reinterpret_cast<const unsigned char*>(tc));
                env->ReleaseByteArrayElements(timecode, tc, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setDateTime(JNIEnv *env, jobject obj, jlong creatorPtr, jstring datetime) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && datetime) {
            const char* dt = env->GetStringUTFChars(datetime, nullptr);
            if (dt) {
                creator->setDateTime(std::string(dt));
                env->ReleaseStringUTFChars(datetime, dt);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setNoiseProfile(JNIEnv *env, jobject obj, jlong creatorPtr, jdoubleArray noiseProfile) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && noiseProfile) {
            jsize arrayLength = env->GetArrayLength(noiseProfile);
            jdouble* values = env->GetDoubleArrayElements(noiseProfile, nullptr);
            if (values) {
                creator->setNoiseProfile(values, static_cast<int>(arrayLength));
                env->ReleaseDoubleArrayElements(noiseProfile, values, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setFrameRate(JNIEnv *env, jobject obj, jlong creatorPtr, jdouble frameRate) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setFrameRate(frameRate);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setCFAPattern(JNIEnv *env, jobject obj, jlong creatorPtr, jint pattern) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setCFAPattern(pattern);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setGainMap(JNIEnv *env, jobject obj, jlong creatorPtr, jfloatArray gainMap, jint xmin, jint ymin, jint xmax, jint ymax, jint width, jint height) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator && gainMap && width > 0 && height > 0 &&
            int64_t(width) * height <= env->GetArrayLength(gainMap) / 4) {
            jfloat* map = env->GetFloatArrayElements(gainMap, nullptr);
            if (map) {
                creator->setGainMap(map, xmin, ymin, xmax, ymax, width, height);
                env->ReleaseFloatArrayElements(gainMap, map, 0);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setCompression(JNIEnv *env, jobject obj, jlong creatorPtr, jboolean useCompression) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setCompression(useCompression);
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setBinning(JNIEnv *env, jobject obj, jlong creatorPtr, jboolean binning) {
        DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
        if (creator) {
            creator->setBinning(binning);
        }
    }

JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_setBitsPerSample(JNIEnv *env, jobject obj, jlong creatorPtr, jint bps) {
    DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
    if (creator) {
        creator->setBitsPerSample(bps);
    }
}

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_destroy(JNIEnv *env, jobject obj, jlong creatorPtr) {
    DngCreator* creator = reinterpret_cast<DngCreator*>(creatorPtr);
    if (creator) {
        LOGD("DngCreator destroyed at %p", creator);
        delete creator;
    }
}

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_writeFile(JNIEnv *env, jobject obj, jlong creatorPtr, jobject dngData, jobject rawData, jstring path, jint offset, jbyteArray timecode) {
        DngCreator *creator = reinterpret_cast<DngCreator *>(creatorPtr);
        if (creator) {
            void *data = env->GetDirectBufferAddress(dngData);
            const jlong size = env->GetDirectBufferCapacity(dngData);
            const jlong capacity = env->GetDirectBufferCapacity(rawData);
            const auto *raw = static_cast<const uint8_t *>(env->GetDirectBufferAddress(rawData));
            if (!data || !raw || offset < 0 || offset > capacity || size < 0) return;
            std::vector<uint16_t> scratch;
            const auto &m = creator->metadata;
            const auto *pixels = creator->sourcePixels(raw + offset, capacity - offset,
                                                       m.original_width, m.original_height, scratch);
            if (!pixels) return;
            std::unique_ptr<uint16_t[]> binned;
            if (m.binning) {
                int w, h;
                binned.reset(creator->applyBayerBinning(pixels, m.original_width, m.original_height,
                                                        w, h, m.binning_uses_average));
                pixels = binned.get();
            }
            uint8_t tc[8];
            if (timecode) {
                if (env->GetArrayLength(timecode) != 8) return;
                env->GetByteArrayRegion(timecode, 0, 8, reinterpret_cast<jbyte *>(tc));
            }
            if (!creator->updateFrame(static_cast<uint8_t *>(data), size, pixels, timecode ? tc : nullptr)) {
                LOGE("Invalid CinemaDNG template layout");
                return;
            }

            const char *pathStr = env->GetStringUTFChars(path, nullptr);
            if (pathStr) {
                if (creator->isArchiveOpen()) {
                    // Derive just the filename component for the archive entry name
                    std::string fullPath(pathStr);
                    size_t sep = fullPath.find_last_of("/\\");
                    std::string entryName = (sep != std::string::npos)
                        ? fullPath.substr(sep + 1)
                        : fullPath;
                    creator->writeToArchive(entryName, data, size);
                } else {
                    FILE *file = fopen(pathStr, "wb");
                    if (file) {
                        fwrite(data, 1, size, file);
                        fclose(file);
                        LOGD("DNG file written to %s", pathStr);
                    } else {
                        LOGE("Failed to open file %s for writing", pathStr);
                    }
                }
                env->ReleaseStringUTFChars(path, pathStr);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_openArchive(JNIEnv *env, jobject obj, jlong creatorPtr, jstring path) {
        DngCreator *creator = reinterpret_cast<DngCreator *>(creatorPtr);
        if (creator && path) {
            const char *pathStr = env->GetStringUTFChars(path, nullptr);
            if (pathStr) {
                creator->openArchive(std::string(pathStr));
                env->ReleaseStringUTFChars(path, pathStr);
            }
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_openArchiveByFd(JNIEnv *env, jobject obj, jlong creatorPtr, jint fd) {
        DngCreator *creator = reinterpret_cast<DngCreator *>(creatorPtr);
        if (creator) {
            creator->openArchiveByFd(static_cast<int>(fd));
        }
    }

    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_closeArchive(JNIEnv *env, jobject obj, jlong creatorPtr) {
        DngCreator *creator = reinterpret_cast<DngCreator *>(creatorPtr);
        if (creator) {
            creator->closeArchive();
        }
    }

    // The v3 context owns buffers returned by createDNG.
    // Java direct buffers do not release their native backing storage.
    JNIEXPORT void JNICALL Java_com_particlesdevs_photoncamera_processing_DngCreator_freeDNG(JNIEnv *env, jobject obj, jlong creatorPtr, jobject dngData) {
        if (dngData == nullptr) {
            return;
        }
        void* ptr = env->GetDirectBufferAddress(dngData);
        if (ptr == nullptr) {
            return;
        }
        reinterpret_cast<DngCreator *>(creatorPtr)->freeBuffer(ptr);
    }
}
