add_library(photon_gpu STATIC ComputeContext.cpp PipelineCache.cpp)
target_compile_features(photon_gpu PUBLIC cxx_std_17)
target_include_directories(photon_gpu PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}/../..")
target_link_libraries(photon_gpu PUBLIC kompute::kompute)
