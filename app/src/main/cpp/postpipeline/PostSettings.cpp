//
// Created by eszdman on 22.11.2026.
//

#include "PostSettingsLayout.inc"
#include "framework/tuning/ReadGroups.hpp"
#include "PostNodeReaders.inc"

namespace photon::post {

void PostPipelineSettings::loadTunables(const Preferences& preferences) {
    tuning::readGroups(settingsLayout(*this), preferences);
}

} // namespace photon::post
