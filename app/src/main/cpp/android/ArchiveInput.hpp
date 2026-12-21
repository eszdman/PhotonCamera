#pragma once
#include "DngInput.hpp"
#include <jni.h>
namespace photon::post {
DngInput mergeArchive(JNIEnv* env, jobject archive, jobject assets, const std::string& cache,
                      PostPipelineSettings& post, jdoubleArray mergeSettings);
}
