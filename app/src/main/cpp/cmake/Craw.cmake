include_guard(GLOBAL)
include(FetchContent)
find_package(Git REQUIRED)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()

# Use the same codec revision for Android and host tests. Retain the SAF writer
# overload as a small patch rather than copying the upstream sources.
set(CRAW_BUILD_TOOLS OFF CACHE BOOL "Build CRAW upstream tools" FORCE)
set(CRAW_BUILD_TESTS OFF CACHE BOOL "Build CRAW upstream conformance tests" FORCE)
FetchContent_Declare(craw_encoder
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Encoder/tar.gz/9bc1f30f71fe45b19344033ecb58bb3cf5a6a399
    URL_HASH SHA256=30bdd895fb0413b07b87c03089049de2b7a3964870660f09dc7440c71c8585d1
    PATCH_COMMAND "${CMAKE_COMMAND}" "-DGIT_EXECUTABLE=${GIT_EXECUTABLE}"
        -P "${CMAKE_CURRENT_LIST_DIR}/PatchCrawEncoder.cmake")
FetchContent_MakeAvailable(craw_encoder)

# Archive replay only shares the checksum implementation, not the encoder library.
add_library(photon_craw_still STATIC "${CMAKE_CURRENT_LIST_DIR}/../android/StillReader.cpp")
target_compile_features(photon_craw_still PUBLIC cxx_std_17)
target_include_directories(photon_craw_still
    PUBLIC "${CMAKE_CURRENT_LIST_DIR}/../android"
    PRIVATE "${craw_encoder_SOURCE_DIR}/src")
set_target_properties(photon_craw_still PROPERTIES POSITION_INDEPENDENT_CODE ON)
