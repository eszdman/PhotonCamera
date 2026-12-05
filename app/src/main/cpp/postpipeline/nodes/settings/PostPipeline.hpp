#pragma once
// Compatibility entry point for settings discovery by the legacy build.
#ifdef PHOTON_DISCOVER_TUNABLES
#include "../../PostPipeline.cpp"
#else
#include "nodes/PostPipeline.hpp"
#endif
