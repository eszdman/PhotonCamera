include_guard(GLOBAL)
include(FetchContent)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()

# Use the same unmodified upstream sources for Android and the host tests.
set(CRAW_BUILD_TOOLS OFF CACHE BOOL "Build CRAW upstream tools" FORCE)
set(CRAW_BUILD_TESTS OFF CACHE BOOL "Build CRAW upstream conformance tests" FORCE)
FetchContent_Declare(craw_encoder
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Encoder/tar.gz/6eebac686eef53f002a9f415b5e44d4579b5f157
    URL_HASH SHA256=bcffbfb3b66b9accb37840f00dd4668f4e2b28dcc2840ec2e7e0662ec9984647)
FetchContent_MakeAvailable(craw_encoder)

# Link the official decoder for frame payloads, without its desktop tools.
FetchContent_Declare(craw_decoder
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Decoder/tar.gz/552a6910d7fd4d4fac8580b5ebc0e2a6811bbd0a
    URL_HASH SHA256=7e40d1684af336542dce81a0b5f6de4ae433883955e2d4c4a1de7e8119f0d2a6)
FetchContent_MakeAvailable(craw_decoder)

# Bind the path-only writer to a provider stream in the JNI library and its
# integration test only. No process-wide hooks or changes to the codec sources.
add_library(photon_craw_output STATIC "${CMAKE_CURRENT_LIST_DIR}/../android/CrawOutput.cpp")
target_link_libraries(photon_craw_output PUBLIC CRAW::Encoder)
target_link_options(photon_craw_output INTERFACE "LINKER:--wrap=fopen")
set_target_properties(photon_craw_output PROPERTIES POSITION_INDEPENDENT_CODE ON)

# Calibrate the subsampled Bayer data in the app, then encode a CRAW thumbnail.
add_library(photon_craw_preview INTERFACE)
target_link_libraries(photon_craw_preview INTERFACE CRAW::Encoder CRAW::Decoder)
target_include_directories(photon_craw_preview INTERFACE
    "${CMAKE_CURRENT_LIST_DIR}/../android" "${craw_encoder_SOURCE_DIR}/examples/preview"
    "${craw_encoder_SOURCE_DIR}/src")

# Keep only the app-specific bounded streaming adapter for still-burst chunks.
add_library(photon_craw_still STATIC "${CMAKE_CURRENT_LIST_DIR}/../android/StillReader.cpp")
target_link_libraries(photon_craw_still PRIVATE CRAW::Decoder)
target_include_directories(photon_craw_still
    PUBLIC "${CMAKE_CURRENT_LIST_DIR}/../android"
    PRIVATE "${craw_encoder_SOURCE_DIR}/src")
set_target_properties(photon_craw_still PROPERTIES POSITION_INDEPENDENT_CODE ON)
