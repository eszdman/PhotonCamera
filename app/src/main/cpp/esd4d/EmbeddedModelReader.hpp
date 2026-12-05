#pragma once
#include <cmrc/cmrc.hpp>
#include <datareader.h>
#include <algorithm>
#include <cstring>

namespace photon {
// ncnn can retain references to model memory. Copy from the embedded asset into
// ncnn-owned weights, which also avoids alignment requirements on CMakeRC data.
class EmbeddedModelReader final : public ncnn::DataReader {
  public:
    explicit EmbeddedModelReader(cmrc::file file) : current_(file.begin()), end_(file.end()) {}
    size_t read(void* dest, size_t bytes) const override {
        bytes = std::min(bytes, size_t(end_ - current_));
        std::memcpy(dest, current_, bytes);
        current_ += bytes;
        return bytes;
    }
  private:
    mutable const char* current_;
    const char* end_;
};
}
