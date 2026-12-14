#include "CrawOutput.hpp"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <stdexcept>
#include <system_error>
#include <thread>
#include <unistd.h>
#include <utility>

namespace {
// The path-only upstream constructor calls fopen(path.c_str(), "wb") synchronously.
// Identify that exact argument by address. An empty path fails closed if the
// upstream implementation changes. No provider path or fd number is resolved.
const std::string outputToken;
thread_local std::FILE* pendingStream = nullptr;
}

extern "C" std::FILE* __real_fopen(const char*, const char*);
extern "C" __attribute__((visibility("hidden")))
std::FILE* __wrap_fopen(const char* path, const char* mode) {
    if (pendingStream && path == outputToken.c_str() && std::strcmp(mode, "wb") == 0)
        return std::exchange(pendingStream, nullptr);
    return __real_fopen(path, mode);
}

std::unique_ptr<craw::Writer> photon::openCrawWriter(int fd, std::string_view metadata) {
    const int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || (flags & O_ACCMODE) == O_RDONLY)
        throw std::invalid_argument("CRAW requires a writable descriptor");
    const int copy = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (copy < 0) throw std::system_error(errno, std::generic_category(), "Duplicate CRAW output");
    const auto closeStream = [](std::FILE* file) { std::fclose(file); };
    std::unique_ptr<std::FILE, decltype(closeStream)> stream(fdopen(copy, "wb"), closeStream);
    if (!stream) {
        const int error = errno;
        close(copy);
        throw std::system_error(error, std::generic_category(), "Open CRAW stream");
    }

    // Keep the FILE guarded until the header and META have been written: the
    // upstream destructor cannot run if the constructor throws.
    pendingStream = stream.get();
    try {
        // addFrame parallelizes tiles, not whole RAW frames. Video submits
        // already encoded frames, so its worker pool is unaffected.
        const unsigned workers = std::clamp(std::thread::hardware_concurrency(), 1u, 8u);
        auto writer = std::make_unique<craw::Writer>(outputToken, metadata, workers);
        if (pendingStream) throw std::runtime_error("CRAW writer did not accept provider stream");
        stream.release();
        return writer;
    } catch (...) {
        pendingStream = nullptr;
        throw;
    }
}
