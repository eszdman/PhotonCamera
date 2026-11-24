//
// Created by eszdman on 20.11.2026.
//

#pragma once

namespace photon::tuning { template<class Group> struct Schema; }

// Clang exposes the metadata to the build tool. The fields have their normal
// C++ types, layout and initializers with every target compiler.
#ifdef PHOTON_DISCOVER_TUNABLES
#define TUNABLE_GROUP(name) [[clang::annotate("photon", "photon.group", name)]]
#define PHOTON_TUNABLE_FIELD(...) [[clang::annotate("photon", "photon.field", __VA_ARGS__)]]
#define TUNABLE_VALUE(value) [[clang::annotate("photon", "photon.value", value)]]
#define TUNABLE_LABEL(label) [[clang::annotate("photon", "photon.label", label)]]
#else
#define TUNABLE_GROUP(name)
#define PHOTON_TUNABLE_FIELD(...)
#define TUNABLE_VALUE(value)
#define TUNABLE_LABEL(label)
#endif

#define TUNABLE(category, title, description, min, max, step) \
    PHOTON_TUNABLE_FIELD(category, title, description, min, max, step)
#define TUNABLE_OPTION(category, title, description) PHOTON_TUNABLE_FIELD(category, title, description)
// File pickers accept one or more allowed PNG dimensions.
#define TUNABLE_FILE(category, title, description, ...) \
    PHOTON_TUNABLE_FIELD(category, title, description, __VA_ARGS__)
