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
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Encoder/tar.gz/07ed3df29e33f22979178986691540dc3cf1bbbc
    URL_HASH SHA256=d1da9506c56384290cf00f2c97953f0875c5c5dd64c63f24e85fdfc4815bc6c6
    PATCH_COMMAND "${CMAKE_COMMAND}" "-DGIT_EXECUTABLE=${GIT_EXECUTABLE}"
        -P "${CMAKE_CURRENT_LIST_DIR}/PatchCrawEncoder.cmake")
FetchContent_MakeAvailable(craw_encoder)

# Link the official decoder for frame payloads, without its desktop tools.
FetchContent_Declare(craw_decoder
    URL https://codeload.github.com/matthew777777/CinematicRAWStudio-Decoder/tar.gz/a902ec922c1ab2f36195c80438d03611e9718569
    URL_HASH SHA256=76c904bc9d42b5f91972969422fa828b6cbaae6426a1d34498a169b1171bcb71)
FetchContent_MakeAvailable(craw_decoder)

# Keep only the app-specific bounded streaming adapter for still-burst chunks.
add_library(photon_craw_still STATIC "${CMAKE_CURRENT_LIST_DIR}/../android/StillReader.cpp")
target_link_libraries(photon_craw_still PRIVATE CRAW::Decoder)
target_include_directories(photon_craw_still
    PUBLIC "${CMAKE_CURRENT_LIST_DIR}/../android"
    PRIVATE "${craw_encoder_SOURCE_DIR}/src")
set_target_properties(photon_craw_still PROPERTIES POSITION_INDEPENDENT_CODE ON)
