#pragma once

#include <craw/Writer.h>
#include <memory>
#include <string_view>

namespace photon {
// Duplicate the provider's write grant. The caller retains ownership of fd.
std::unique_ptr<craw::Writer> openCrawWriter(int fd, std::string_view metadata);
}
