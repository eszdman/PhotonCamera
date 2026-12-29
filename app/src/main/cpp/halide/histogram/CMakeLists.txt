cmake_minimum_required(VERSION 3.22)
project(photon_histogram LANGUAGES CXX)

set(llf_dir "${CMAKE_CURRENT_SOURCE_DIR}/../../microPipeline/llf")
add_library(photon_histogram SHARED photon_histogram.cpp "${llf_dir}/PreviewLlf.cpp")
find_package(Threads REQUIRED)
target_link_libraries(photon_histogram PRIVATE Threads::Threads)
target_include_directories(photon_histogram PRIVATE "${llf_dir}")
set_target_properties(photon_histogram PROPERTIES WINDOWS_EXPORT_ALL_SYMBOLS ON)
target_compile_features(photon_histogram PRIVATE cxx_std_17)
target_include_directories(photon_histogram PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}" PRIVATE ../include)

set(kernels hist_serial hist_parallel hist_scene hist_half hist_unorm hist_preview develop_preview preview_meter)
if(ANDROID)
    set(aot "${CMAKE_CURRENT_SOURCE_DIR}/${ANDROID_ABI}")
    target_include_directories(photon_histogram PRIVATE "${aot}")
    foreach(kernel IN LISTS kernels)
        target_link_libraries(photon_histogram PRIVATE "${aot}/${kernel}.a")
    endforeach()
    set(llf_aot "${llf_dir}/${ANDROID_ABI}")
    target_include_directories(photon_histogram PRIVATE "${llf_aot}")
    target_link_libraries(photon_histogram PRIVATE
            "${llf_aot}/micro_llf_tilt.a" "${llf_aot}/micro_llf_three.a"
            "${llf_aot}/micro_llf_four.a" "${llf_aot}/micro_llf_lut.a"
            "${aot}/hist_runtime.a" log dl)
else()
    find_package(Halide 21 REQUIRED)
    add_halide_generator(photon_histogram_generator SOURCES generator.cpp)
    target_compile_features(photon_histogram_generator PRIVATE cxx_std_17)
    add_halide_runtime(photon_histogram_runtime)
    add_halide_generator(micro_llf_generator SOURCES "${llf_dir}/generator.cpp")
    target_compile_features(micro_llf_generator PRIVATE cxx_std_17)
    add_halide_library(micro_llf_tilt FROM micro_llf_generator GENERATOR micro_llf
            FEATURES user_context PARAMS analytic=true stripes=2 USE_RUNTIME photon_histogram_runtime)
    add_halide_library(micro_llf_three FROM micro_llf_generator GENERATOR micro_llf
            FEATURES user_context PARAMS analytic=true stripes=3 USE_RUNTIME photon_histogram_runtime)
    add_halide_library(micro_llf_four FROM micro_llf_generator GENERATOR micro_llf
            FEATURES user_context PARAMS analytic=true stripes=4 USE_RUNTIME photon_histogram_runtime)
    add_halide_library(micro_llf_lut FROM micro_llf_generator GENERATOR micro_llf
            FEATURES user_context PARAMS analytic=false USE_RUNTIME photon_histogram_runtime)
    target_link_libraries(photon_histogram PRIVATE micro_llf_tilt micro_llf_three micro_llf_four micro_llf_lut)
    foreach(kernel IN LISTS kernels)
        add_halide_library(${kernel} FROM photon_histogram_generator USE_RUNTIME photon_histogram_runtime)
        target_link_libraries(photon_histogram PRIVATE ${kernel})
    endforeach()
endif()
# Do not interpose another DSO's Halide runtime or error handler.
if(ANDROID OR CMAKE_SYSTEM_NAME STREQUAL "Linux")
    target_link_options(photon_histogram PRIVATE "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
    set_property(TARGET photon_histogram APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
endif()

if(CMAKE_SOURCE_DIR STREQUAL CMAKE_CURRENT_SOURCE_DIR AND NOT CMAKE_CROSSCOMPILING)
    enable_testing()
    add_executable(histogram_data_check test_histogram.cpp)
    target_link_libraries(histogram_data_check PRIVATE photon_histogram)
    add_test(NAME histogram_pitched_data COMMAND histogram_data_check)
    add_subdirectory(../../microPipeline "${CMAKE_CURRENT_BINARY_DIR}/microPipeline")
endif()
