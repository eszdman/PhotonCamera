#pragma once

// Discovery needs only the field type. Native preferences own the selected path.
#ifdef PHOTON_DISCOVER_TUNABLES
namespace photon::tuning { struct FilePath {}; }
#else
#include <string>
namespace photon::tuning { using FilePath = std::string; }
#endif
