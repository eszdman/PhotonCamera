cmake_minimum_required(VERSION 3.6)

project(dngCreator)

set(CMAKE_CXX_STANDARD 14)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_link_options("-Wl,-z,max-page-size=16384")
if(ANDROID AND NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    # The NDK hashes path-dependent debug data before stripping the shared libraries.
    add_link_options("-Wl,--build-id=none")
endif()

# Gallery, RAW viewfinder and PostPipeline share the CPU histogram library.
add_subdirectory(halide/histogram)
add_library(galleryHistogram SHARED android/halideGalleryHistogram.cpp android/rawPreview.cpp
        android/microPipeline.cpp android/workerAffinity.cpp)
target_compile_features(galleryHistogram PRIVATE cxx_std_17)
# Keep the per-frame Bayer gather optimized even in debuggable builds.
set_source_files_properties(android/rawPreview.cpp PROPERTIES COMPILE_OPTIONS "-O3")
target_link_libraries(galleryHistogram PRIVATE photon_histogram jnigraphics)

# Offline DNG replay is an opt-in instrumentation helper, absent from release.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    add_library(burstreplay SHARED ../../androidTest/cpp/burst_replay.cpp)
    target_compile_options(burstreplay PRIVATE -O2)
endif()

file(READ ${CMAKE_CURRENT_SOURCE_DIR}/../../../version.properties ver)
string(REGEX MATCH "VERSION_BUILD=([0-9]*)" _ ${ver})
set(VERSION_BUILD ${CMAKE_MATCH_1})
string(REGEX MATCH "VERSION_NAME=([0-9,.]*)" _ ${ver})
set(VERSION_NAME ${CMAKE_MATCH_1})

# PhotonCamera's v3 CinemaDNG writer.
include(FetchContent)
FetchContent_Declare(tinydng_v3
    URL https://codeload.github.com/ParticlesDevs/tinydng/tar.gz/90968ed327f9ba181d9c77019e6827a039a21681
    URL_HASH SHA256=65e677fb5a69235019dff716197f8c3b508225cbefd9d71b850a6c9019a211f0)
FetchContent_MakeAvailable(tinydng_v3)
target_include_directories(galleryHistogram PRIVATE "${tinydng_v3_SOURCE_DIR}")

if(NOT EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/deps/technicallyflac.h)
    file(DOWNLOAD
            https://raw.githubusercontent.com/ParticlesDevs/technicallyflac/main/technicallyflac.h
            ${CMAKE_CURRENT_SOURCE_DIR}/deps/technicallyflac.h)
endif()

if(NOT EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/deps/archive.h)
    file(DOWNLOAD
            https://raw.githubusercontent.com/libarchive/libarchive/master/libarchive/archive.h
            ${CMAKE_CURRENT_SOURCE_DIR}/deps/archive.h)
endif()

if(NOT EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/deps/archive_entry.h)
    file(DOWNLOAD
            https://raw.githubusercontent.com/libarchive/libarchive/master/libarchive/archive_entry.h
            ${CMAKE_CURRENT_SOURCE_DIR}/deps/archive_entry.h)
endif()

include_directories(${CMAKE_CURRENT_SOURCE_DIR}/deps)

set(SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR})

find_program(PYTHON3_EXECUTABLE python3)

# ---------------------------------------------------------------------------
# ncnn (prebuilt static lib under ncnn/<ABI>/)
#
# Both ML networks (FlowNet + KernelNet) are compiled into ONE shared library
# (libncnnMl.so) that
# links ncnn statically. The FlowNet model requires three custom layers
# (FlownetUpsample / FlownetCorrLookup / FlownetCorrFused) compiled from source
# and registered at runtime via Net::register_custom_layer().
#
# arm64-v8a: ncnn built with Vulkan → GPU inference, glslang .a linked.
# armeabi-v7a: ncnn built without Vulkan → CPU-only, no glslang needed.
# ---------------------------------------------------------------------------
option(ESD4D_FLOWNET "Include the FlowNet aligner" ON)
set(NCNN_ABI_DIR "${CMAKE_CURRENT_SOURCE_DIR}/ncnn/${ANDROID_ABI}")
set(NCNN_INC_DIR "${NCNN_ABI_DIR}/include/ncnn")
set(NCNN_LIB_DIR "${NCNN_ABI_DIR}/lib")

if(EXISTS "${NCNN_LIB_DIR}/libncnn.a")
    # --- generate shader headers from .comp files (configure-time) ---
    set(SHADER_DIR "${CMAKE_CURRENT_SOURCE_DIR}/shaders/flownet")
    set(GEN_SCRIPT "${CMAKE_CURRENT_SOURCE_DIR}/flownet/gen_shader_header.py")
    set(GEN_OUT_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated")
    file(MAKE_DIRECTORY "${GEN_OUT_DIR}")

    set(VULKAN_LAYER_SRCS "")
    set(VULKAN_LIBS "")
    set(NCNN_VULKAN OFF)

    if(EXISTS "${NCNN_LIB_DIR}/libSPIRV.a")
        set(NCNN_VULKAN ON)
        set(VULKAN_LIBS
            "${NCNN_LIB_DIR}/libglslang.a"
            "${NCNN_LIB_DIR}/libMachineIndependent.a"
            "${NCNN_LIB_DIR}/libGenericCodeGen.a"
            "${NCNN_LIB_DIR}/libglslang-default-resource-limits.a"
            "${NCNN_LIB_DIR}/libOSDependent.a"
            "${NCNN_LIB_DIR}/libSPIRV.a"
        )
    endif()
    if(NCNN_VULKAN AND ESD4D_FLOWNET)
        # Vulkan layer sources — only compiled when glslang is present
        set(VULKAN_LAYER_SRCS
            "${CMAKE_CURRENT_SOURCE_DIR}/flownet/layer/vulkan/flownetupsample_vulkan.cpp"
            "${CMAKE_CURRENT_SOURCE_DIR}/flownet/layer/vulkan/flownetcorrlookup_vulkan.cpp"
            "${CMAKE_CURRENT_SOURCE_DIR}/flownet/layer/vulkan/flownetcorrfused_vulkan.cpp"
        )
        # Generate shader headers (only needed for Vulkan path)
        foreach(shader flownetcorrfused flownetcorrlookup flownetupsample)
            set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
                "${SHADER_DIR}/${shader}.comp" "${GEN_SCRIPT}")
            set(out "${GEN_OUT_DIR}/${shader}_comp.h")
            execute_process(
                COMMAND "${PYTHON3_EXECUTABLE}" "${GEN_SCRIPT}"
                        "${SHADER_DIR}/${shader}.comp" "${shader}_comp_data"
                OUTPUT_FILE "${out}"
                RESULT_VARIABLE gen_result
            )
            if(NOT gen_result EQUAL 0)
                message(WARNING "Failed to generate ${shader}_comp.h")
            endif()
        endforeach()
    endif()

    add_library(ncnnMl SHARED
        ${SRC_DIR}/ncnnMl.cpp
        ${VULKAN_LAYER_SRCS}
    )

    target_include_directories(ncnnMl PRIVATE
        "${NCNN_INC_DIR}"
        "${GEN_OUT_DIR}"
        "${CMAKE_CURRENT_SOURCE_DIR}/flownet"
        "${CMAKE_CURRENT_SOURCE_DIR}/flownet/layer"
        "${CMAKE_CURRENT_SOURCE_DIR}/flownet/layer/vulkan"
    )

    # The arm64 runtime leaves CPU placement to the Android scheduler.
    target_compile_options(ncnnMl PRIVATE -fno-rtti -fno-exceptions -fopenmp)

    target_link_libraries(ncnnMl PRIVATE
        "${NCNN_LIB_DIR}/libncnn.a"
        ${VULKAN_LIBS}
        android
        log
    )

    if(ANDROID_ABI STREQUAL "arm64-v8a")
        target_link_libraries(ncnnMl PRIVATE "${NCNN_LIB_DIR}/libomp.a")
    else()
        target_link_options(ncnnMl PRIVATE -fopenmp -static-openmp)
    endif()

    set_target_properties(ncnnMl PROPERTIES
        CXX_STANDARD 17
        CXX_STANDARD_REQUIRED ON
        CXX_EXTENSIONS OFF
    )

    message(STATUS "ncnn enabled for ${ANDROID_ABI} (Vulkan: ${NCNN_VULKAN})")
else()
    message(WARNING "ncnn prebuilt not found for ${ANDROID_ABI}; NcnnML disabled")
    # Generate stub JNI functions so the library loads without ncnn.
    file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/ncnnMl_stub.cpp"
        "#include <jni.h>\n"
        "extern \"C\" {\n"
        "JNIEXPORT jboolean JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_NcnnMl_nativeEnsureInit(JNIEnv*, jclass) { return JNI_TRUE; }\n"
        "#ifdef ESD4D_HAS_FLOWNET\n"
        "JNIEXPORT jlong JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_FlowNetNcnnProcessor_nativeCreate(JNIEnv*, jclass, jobject, jstring) { return 0; }\n"
        "JNIEXPORT jboolean JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_FlowNetNcnnProcessor_nativeRun(JNIEnv*, jclass, jlong, jobject, jobject, jint, jint, jobject) { return JNI_FALSE; }\n"
        "JNIEXPORT void JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_FlowNetNcnnProcessor_nativeDestroy(JNIEnv*, jclass, jlong) {}\n"
        "#endif\n"
        "JNIEXPORT jlong JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_KernelNetNcnnProcessor_nativeCreate(JNIEnv*, jclass, jobject, jstring) { return 0; }\n"
        "JNIEXPORT jboolean JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_KernelNetNcnnProcessor_nativeRun(JNIEnv*, jclass, jlong, jobject, jint, jint, jfloat, jobject) { return JNI_FALSE; }\n"
        "JNIEXPORT void JNICALL\n"
        "Java_com_particlesdevs_photoncamera_processing_ml_KernelNetNcnnProcessor_nativeDestroy(JNIEnv*, jclass, jlong) {}\n"
        "}\n"
    )
    add_library(ncnnMl SHARED
        "${CMAKE_CURRENT_BINARY_DIR}/ncnnMl_stub.cpp"
    )
    target_link_libraries(ncnnMl PRIVATE
        log
    )
endif()

add_library(${CMAKE_PROJECT_NAME} SHARED
    ${SRC_DIR}/dngCreator.cpp
)
add_library(allocator SHARED
    ${SRC_DIR}/allocator.cpp
    ${SRC_DIR}/rawF16.cpp
)
add_library(flacRecorder SHARED
    ${SRC_DIR}/flacRecorder.cpp
)

include(cmake/Craw.cmake)
target_compile_options(CrawEncoder PRIVATE -O3)
add_library(craw SHARED android/craw_jni.cpp)
target_compile_features(craw PRIVATE cxx_std_20)
target_compile_options(craw PRIVATE -O3)
target_link_libraries(craw PRIVATE photon_craw_preview photon_craw_output log)

add_library(
        camera2native SHARED ${SRC_DIR}/native-engine.cpp
)

target_compile_definitions(${CMAKE_PROJECT_NAME} PRIVATE
        VERSION_BUILD="${VERSION_BUILD}"
        VERSION_NAME="${VERSION_NAME}"
)

target_link_libraries(${CMAKE_PROJECT_NAME} PRIVATE
        tinydng
        log
        dl
)

target_link_libraries(allocator PRIVATE log)

target_link_libraries(flacRecorder PRIVATE
        log
)

target_link_libraries(
        camera2native
        log
)

# --- Halide CPU burst alignment (arm64-v8a only) ----------------------------
# The matcher exports its raw/2 guide directly to refineNet in libncnnMl.
# armeabi-v7a builds skip this library; HalideAlignment.java falls back to
# the GL pyramid path when it is absent.
if (${ANDROID_ABI} STREQUAL "arm64-v8a"
        AND EXISTS ${SRC_DIR}/halide/arm64-v8a/libhalide_runtime_android.a)
    if(EXISTS "${NCNN_LIB_DIR}/libncnn.a")
        add_subdirectory(halide/refineNet)
        target_sources(ncnnMl PRIVATE $<TARGET_OBJECTS:refine_net>)
    else()
        target_sources(ncnnMl PRIVATE halide/refineNet/unavailable.cpp)
    endif()
    add_library(halidealign SHARED ${SRC_DIR}/halide/align_jni.cpp)
    target_include_directories(halidealign PRIVATE
            ${SRC_DIR}/halide/include
            ${SRC_DIR}/halide/arm64-v8a)
    set_target_properties(halidealign PROPERTIES CXX_STANDARD 17)
    add_library(alignburst_base_f16 STATIC IMPORTED)
    set_target_properties(alignburst_base_f16 PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_base_f16.a)
    add_library(alignburst_f16 STATIC IMPORTED)
    set_target_properties(alignburst_f16 PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16.a)
    add_library(alignburst_f16_reference STATIC IMPORTED)
    set_target_properties(alignburst_f16_reference PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_reference.a)
    add_library(alignburst_f16_global STATIC IMPORTED)
    set_target_properties(alignburst_f16_global PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_global.a)
    add_library(alignburst_f16_gaussian STATIC IMPORTED)
    set_target_properties(alignburst_f16_gaussian PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_gaussian.a)
    add_library(alignburst_base_precise_f16 STATIC IMPORTED)
    set_target_properties(alignburst_base_precise_f16 PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_base_precise_f16.a)
    add_library(alignburst_f16_precise STATIC IMPORTED)
    set_target_properties(alignburst_f16_precise PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_precise.a)
    add_library(alignburst_f16_precise_l0 STATIC IMPORTED)
    set_target_properties(alignburst_f16_precise_l0 PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_precise_l0.a)
    add_library(alignburst_f16_reference_l0 STATIC IMPORTED)
    set_target_properties(alignburst_f16_reference_l0 PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_reference_l0.a)
    add_library(alignburst_f16_l0 STATIC IMPORTED)
    set_target_properties(alignburst_f16_l0 PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/alignburst_f16_l0.a)
    add_library(halide_runtime_android STATIC IMPORTED)
    set_target_properties(halide_runtime_android PROPERTIES
            IMPORTED_LOCATION ${SRC_DIR}/halide/arm64-v8a/libhalide_runtime_android.a)
    target_link_libraries(halidealign PRIVATE
            alignburst_base_f16
            alignburst_f16
            alignburst_f16_reference
            alignburst_f16_global
            alignburst_f16_gaussian
            alignburst_base_precise_f16
            alignburst_f16_precise
            alignburst_f16_reference_l0
            alignburst_f16_l0
            alignburst_f16_precise_l0
            ncnnMl
            halide_runtime_android
            android
            log
            dl)
endif()

add_subdirectory(esd4d)
add_subdirectory(microPipeline)
target_link_libraries(galleryHistogram PRIVATE microPipeline)

# Android Studio imports files attached to native targets, not custom command inputs.
# Compilation and embedding stay with ESD4D, postpipeline and FlowNet.
file(GLOB_RECURSE photon_shader_sources CONFIGURE_DEPENDS
        "${CMAKE_CURRENT_SOURCE_DIR}/shaders/*.comp"
        "${CMAKE_CURRENT_SOURCE_DIR}/shaders/*.glsl")
set_source_files_properties(${photon_shader_sources} PROPERTIES HEADER_FILE_ONLY ON)
target_sources(ncnnMl PRIVATE ${photon_shader_sources})

# Keep exceptions enabled in the JNI wrappers. All captures use native post rendering.
add_library(image_noise_jni OBJECT noise/imageNoiseJni.cpp)
target_compile_features(image_noise_jni PRIVATE cxx_std_17)
add_library(esd4d_jni OBJECT android/tunableMetadata.cpp android/esd4dStartup.cpp android/postCapture.cpp
        android/NativeFrame.cpp android/esd4dCapture.cpp android/UnlimitedRaw.cpp android/DngInput.cpp
        android/ArchiveInput.cpp)
set_property(SOURCE android/UnlimitedRaw.cpp APPEND PROPERTY COMPILE_OPTIONS "$<$<CONFIG:Debug>:-O2>")
option(PHOTON_RAW_TELEMETRY "Sample 16 sites across packed camera burst stages" ON)
if(PHOTON_RAW_TELEMETRY)
    target_compile_definitions(allocator PRIVATE PHOTON_RAW_TELEMETRY)
    target_compile_definitions(esd4d_jni PRIVATE PHOTON_RAW_TELEMETRY)
endif()
if(TARGET burstreplay)
    target_compile_definitions(esd4d_jni PRIVATE PHOTON_BURST_REPLAY)
    target_include_directories(esd4d_jni PRIVATE ../../androidTest/cpp)
endif()
target_include_directories(esd4d_jni PRIVATE "${tinydng_v3_SOURCE_DIR}" "${tinydng_v3_SOURCE_DIR}/examples/common")
target_link_libraries(esd4d_jni PUBLIC photon_esd4d PRIVATE photon_craw_still)
target_link_libraries(ncnnMl PRIVATE image_noise_jni esd4d_jni allocator jnigraphics dl tinydng)

if(ANDROID AND NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    # Clang embeds absolute paths in OpenMP location strings even after stripping
    # and ignores -ffile-prefix-map for them. Limit -g0 to OpenMP sources.
    foreach(target ncnnMl refine_net esd4d_flownet_layers)
        if(TARGET ${target})
            target_compile_options(${target} PRIVATE -g0)
        endif()
    endforeach()
endif()
