include_guard(GLOBAL)
include(FetchContent)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()

# Use the same unmodified upstream sources for Android and the host tests.
set(CRAW_BUILD_TOOLS OFF CACHE BOOL "Build CRAW upstream tools" FORCE)
set(CRAW_BUILD_TESTS OFF CACHE BOOL "Build CRAW upstream conformance tests" FORCE)
FetchContent_Declare(craw_encoder
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Encoder/tar.gz/cfed0e5b62f1ef88950ad8aa5de366503b25fbed
    URL_HASH SHA256=df7f376b006eeaa34c8a73e5f589cf8a6647c42eb981e06007798fbb6c195a7c)
FetchContent_MakeAvailable(craw_encoder)

# Link the official decoder for frame payloads, without its desktop tools.
FetchContent_Declare(craw_decoder
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Decoder/tar.gz/da9631c064b172ef1952e746fd721ed48ad3ebf8
    URL_HASH SHA256=81baac4d5b4d2da7098d609488047a05842912729a3e448c884757d360f5be4f)
FetchContent_MakeAvailable(craw_decoder)

# Bind the path-only writer to a provider stream in the JNI library and its
# integration test only. No process-wide hooks or changes to the codec sources.
add_library(photon_craw_output STATIC "${CMAKE_CURRENT_LIST_DIR}/../android/CrawOutput.cpp")
target_link_libraries(photon_craw_output PUBLIC CRAW::Encoder)
target_link_options(photon_craw_output INTERFACE "LINKER:--wrap=fopen")
set_target_properties(photon_craw_output PROPERTIES POSITION_INDEPENDENT_CODE ON)

# Calibrate the subsampled Bayer data in the app, then encode a CRAW thumbnail.
add_library(photon_craw_preview INTERFACE)
target_link_libraries(photon_craw_preview INTERFACE CRAW::Encoder CRAW::Decoder microPipeline)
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
