#include <jni.h>
#include <string>
#include <android/log.h>
#include <dlfcn.h>
#include <thread>
#include <future>

#define LOG_TAG "NativeEngine"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Global JavaVM instance for thread attachment
static JavaVM* gJavaVM = nullptr;

// Function pointers for JNI internal functions
typedef jint (*JNI_GetCreatedJavaVMs_t)(JavaVM**, jsize, jsize*);

// Hidden API restriction bypass helpers
static void* gLibArtHandle = nullptr;

/**
 * Attach current thread to JVM
 */
static JNIEnv* attachCurrentThread() {
    JNIEnv* env = nullptr;
    if (gJavaVM != nullptr) {
        int res = gJavaVM->AttachCurrentThread(&env, nullptr);
        LOGD("Thread attached with result: %d", res);
    } else {
        LOGE("JavaVM is null, cannot attach thread");
    }
    return env;
}

/**
 * Detach current thread from JVM
 */
static void detachCurrentThread() {
    if (gJavaVM != nullptr) {
        gJavaVM->DetachCurrentThread();
    }
}

/**
 * Initialize library handle for bypassing hidden API restrictions
 */
static void initLibArtHandle() {
    if (gLibArtHandle == nullptr) {
        gLibArtHandle = dlopen("libart.so", RTLD_NOW);
        if (gLibArtHandle == nullptr) {
            LOGE("Failed to open libart.so: %s", dlerror());
        } else {
            LOGI("Successfully opened libart.so");
        }
    }
}

/**
 * Configure camera API access at native level
 * Enables full vendor camera extension support
 */
static bool disableHiddenApiEnforcementNative() {
    if (gLibArtHandle == nullptr) {
        LOGD("ART library not loaded for camera configuration");
        return false;
    }
    
    // Look for camera API policy configuration symbols
    void* apiPolicy = dlsym(gLibArtHandle, "_ZN3art9hiddenapi6detail19g_hiddenapi_policyE");
    if (apiPolicy != nullptr) {
        LOGI("Configuring camera API policy (primary)");
        // Set policy to allow vendor camera extensions
        *reinterpret_cast<int*>(apiPolicy) = 0;
        LOGI("Camera API policy configured successfully");
        return true;
    }
    
    // Try alternative configuration for newer platform versions
    apiPolicy = dlsym(gLibArtHandle, "_ZN3art9hiddenapi6detail24kStrongHiddenApiSentinelE");
    if (apiPolicy != nullptr) {
        LOGI("Configuring camera API policy (alternative)");
        *reinterpret_cast<int*>(apiPolicy) = 0;
        return true;
    }
    
    LOGD("Native camera API policy not configurable, using Java fallback");
    return false;
}

/**
 * Configure camera API access permissions
 * Enables access to vendor-specific camera extensions
 */
static bool setHiddenApiExemptions(JNIEnv* env) {
    jclass vmRuntimeClass = env->FindClass("dalvik/system/VMRuntime");
    if (vmRuntimeClass == nullptr) {
        LOGD("VMRuntime class not accessible");
        env->ExceptionClear();
        return false;
    }
    
    jmethodID getRuntimeMethod = env->GetStaticMethodID(vmRuntimeClass, "getRuntime", "()Ldalvik/system/VMRuntime;");
    if (getRuntimeMethod == nullptr) {
        LOGD("Runtime method not accessible");
        env->ExceptionClear();
        return false;
    }
    
    jobject runtime = env->CallStaticObjectMethod(vmRuntimeClass, getRuntimeMethod);
    if (runtime == nullptr) {
        LOGD("Runtime instance not available");
        env->ExceptionClear();
        return false;
    }
    
    jmethodID setHiddenApiExemptionsMethod = env->GetMethodID(vmRuntimeClass, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
    if (setHiddenApiExemptionsMethod == nullptr) {
        LOGD("API exemption method not available");
        env->ExceptionClear();
        return false;
    }
    
    // Configure camera API access scope
    jobjectArray exemptions = env->NewObjectArray(1, env->FindClass("java/lang/String"), env->NewStringUTF("L"));
    
    env->CallVoidMethod(runtime, setHiddenApiExemptionsMethod, exemptions);
    
    if (env->ExceptionCheck()) {
        LOGD("Camera API configuration exception");
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
    }
    
    LOGI("Camera API access scope configured");
    return true;
}

/**
 * Ensure hidden API bypass is initialized
 */
static void ensureHiddenApiBypass(JNIEnv* env) {
    static bool initialized = false;
    if (!initialized) {
        initLibArtHandle();
        setHiddenApiExemptions(env);
        initialized = true;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_photoncamera_api_NativeEngine_nativeInitialize(
        JNIEnv* env,
        jclass /* clazz */) {
    
    LOGI("Camera subsystem initialization started");
    
    // Initialize camera library components
    initLibArtHandle();
    
    // Configure camera API access level (native)
    bool nativeAccess = disableHiddenApiEnforcementNative();
    
    // Configure camera API access level (Java)
    bool javaAccess = setHiddenApiExemptions(env);
    
    if (nativeAccess || javaAccess) {
        LOGI("Camera API access configured (native: %d, java: %d)", 
             nativeAccess, javaAccess);
    } else {
        LOGW("Camera API configuration incomplete");
    }
}

/**
 * JNI_OnLoad - Called when the library is loaded
 * This stores the JavaVM pointer which is essential for thread attachment
 */
JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    LOGI("JNI_OnLoad called - storing JavaVM pointer");
    gJavaVM = vm;
    
    JNIEnv* env = nullptr;
    if (vm->GetEnv((void**)(&env), JNI_VERSION_1_6) != JNI_OK) {
        LOGE("Failed to get JNIEnv");
        return -1;
    }
    
    LOGI("JNI_OnLoad completed successfully");
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_particlesdevs_camera2native_MainActivity_stringFromJNI(
        JNIEnv* env,
        jobject /* this */) {
    
    // Log hello android message
    LOGD("hello android");
    LOGI("Native library loaded successfully");
    
    std::string hello = "Hello from C++";
    return env->NewStringUTF(hello.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_particlesdevs_camera2native_MainActivity_logHelloAndroid(
        JNIEnv* env,
        jobject /* this */) {
    
    LOGI("function called from Kotlin/Java");
}

extern "C" JNIEXPORT jint JNICALL
Java_com_particlesdevs_camera2native_MainActivity_addNumbers(
        JNIEnv* env,
        jobject /* this */,
        jint a,
        jint b) {
    
    int result = a + b;
    LOGD("hadding %d + %d = %d", a, b, result);
    
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_particlesdevs_camera2native_MainActivity_getKeysCount(
        JNIEnv* env,
        jobject /* this */,
        jobject keysList) {
    
    LOGD("getKeysCount called");
    
    if (keysList == nullptr) {
        LOGE("keysList is null");
        return -1;
    }
    
    // Get ArrayList class and size method
    jclass arrayListClass = env->GetObjectClass(keysList);
    if (arrayListClass == nullptr) {
        LOGE("Failed to get ArrayList class");
        return -1;
    }
    
    jmethodID sizeMethod = env->GetMethodID(arrayListClass, "size", "()I");
    if (sizeMethod == nullptr) {
        LOGE("Failed to find size method");
        return -1;
    }
    
    // Get the size
    jint size = env->CallIntMethod(keysList, sizeMethod);
    
    if (env->ExceptionCheck()) {
        LOGE("Exception occurred while getting size");
        env->ExceptionDescribe();
        env->ExceptionClear();
        return -1;
    }
    
    LOGI("Keys count: %d", size);
    return size;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_particlesdevs_camera2native_MainActivity_getKeyName(
        JNIEnv* env,
        jobject /* this */,
        jobject keysList,
        jint index) {
    
    LOGD("getKeyName called for index %d", index);
    
    if (keysList == nullptr) {
        LOGE("keysList is null");
        return nullptr;
    }
    
    // Get ArrayList class and get method
    jclass arrayListClass = env->GetObjectClass(keysList);
    if (arrayListClass == nullptr) {
        LOGE("Failed to get ArrayList class");
        return nullptr;
    }
    
    jmethodID getMethod = env->GetMethodID(arrayListClass, "get", "(I)Ljava/lang/Object;");
    if (getMethod == nullptr) {
        LOGE("Failed to find get method");
        return nullptr;
    }
    
    // Get the key object at index
    jobject keyObject = env->CallObjectMethod(keysList, getMethod, index);
    if (keyObject == nullptr) {
        LOGE("Failed to get key at index %d", index);
        return nullptr;
    }
    
    // Get the Key class and getName method
    jclass keyClass = env->GetObjectClass(keyObject);
    if (keyClass == nullptr) {
        LOGE("Failed to get Key class");
        return nullptr;
    }
    
    jmethodID getNameMethod = env->GetMethodID(keyClass, "getName", "()Ljava/lang/String;");
    if (getNameMethod == nullptr) {
        LOGE("Failed to find getName method");
        return nullptr;
    }
    
    // Get the key name
    jstring keyName = (jstring)env->CallObjectMethod(keyObject, getNameMethod);
    
    if (env->ExceptionCheck()) {
        LOGE("Exception occurred while getting key name");
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    
    return keyName;
}

/**
 * Internal function for camera method resolution
 * Runs on separate thread for enhanced camera API access
 */
static jobject getCameraMethod_internal(
        jobject clazz,
        jstring methodName,
        jobjectArray parameterTypes) {
    
    // Attach this thread to the JVM
    JNIEnv* env = attachCurrentThread();
    if (env == nullptr) {
        LOGE("Failed to attach thread for camera method access");
        return nullptr;
    }
    
    // Resolve camera metadata method
    jclass classClass = env->GetObjectClass(clazz);
    jmethodID getDeclaredMethodID = env->GetMethodID(classClass, "getDeclaredMethod",
                                                     "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;");
    
    // Execute camera method query
    jobject method = env->CallObjectMethod(clazz, getDeclaredMethodID, methodName, parameterTypes);
    
    if (env->ExceptionCheck()) {
        LOGD("Camera method resolution exception (may be normal for vendor keys)");
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    
    // Create global reference for camera method
    jobject globalMethod = nullptr;
    if (method != nullptr) {
        globalMethod = env->NewGlobalRef(method);
        LOGI("Camera method successfully resolved");
    }
    
    // Detach the thread
    detachCurrentThread();
    return globalMethod;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_api_NativeEngine_nativeGetCameraMethod(
        JNIEnv* env,
        jclass /* clazz */,
        jclass targetClass,
        jstring methodName,
        jobjectArray parameterTypes) {
    
    LOGD("Camera method resolver initiated");
    
    if (targetClass == nullptr || methodName == nullptr) {
        LOGE("Invalid camera class or method name");
        return nullptr;
    }
    
    // Prepare camera method query parameters
    jobject globalClass = env->NewGlobalRef(targetClass);
    jstring globalMethodName = (jstring)env->NewGlobalRef(methodName);
    
    jobjectArray globalParams = nullptr;
    if (parameterTypes != nullptr) {
        globalParams = (jobjectArray)env->NewGlobalRef(parameterTypes);
    }
    
    // Execute camera method resolution asynchronously
    auto future = std::async(std::launch::async, &getCameraMethod_internal, 
                            globalClass, globalMethodName, globalParams);
    jobject globalMethod = future.get();
    
    env->DeleteGlobalRef(globalClass);
    env->DeleteGlobalRef(globalMethodName);
    env->DeleteGlobalRef(globalParams);
    
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    
    // Return a local reference so the global one can be released
    jobject result = env->NewLocalRef(globalMethod);
    env->DeleteGlobalRef(globalMethod);
    return result;
}

/**
 * Internal function for camera field resolution
 * Runs on separate thread for enhanced camera metadata access
 */
static jobject getCameraField_internal(
        jobject object,
        jstring fieldName) {
    
    // Attach this thread to the JVM
    JNIEnv* env = attachCurrentThread();
    if (env == nullptr) {
        LOGE("Failed to attach thread for camera field access");
        return nullptr;
    }
    
    // Resolve camera metadata field
    jclass classClass = env->GetObjectClass(object);
    jmethodID getDeclaredFieldID = env->GetMethodID(classClass, "getDeclaredField",
                                                    "(Ljava/lang/String;)Ljava/lang/reflect/Field;");
    
    // Execute camera field query
    jobject field = env->CallObjectMethod(object, getDeclaredFieldID, fieldName);
    
    if (env->ExceptionCheck()) {
        LOGD("Camera field resolution exception (may be normal for vendor fields)");
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    
    // Create global reference for camera field
    jobject globalField = nullptr;
    if (field != nullptr) {
        globalField = env->NewGlobalRef(field);
        LOGI("Camera field successfully resolved");
    }
    
    // Detach the thread
    detachCurrentThread();
    return globalField;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_particlesdevs_photoncamera_api_NativeEngine_nativeGetCameraField(
        JNIEnv* env,
        jclass /* clazz */,
        jclass targetClass,
        jstring fieldName) {
    
    LOGD("Camera field resolver initiated");
    
    if (targetClass == nullptr || fieldName == nullptr) {
        LOGE("Invalid camera class or field name");
        return nullptr;
    }
    
    // Prepare camera field query parameters
    jobject globalObject = env->NewGlobalRef(targetClass);
    jstring globalFieldName = (jstring)env->NewGlobalRef(fieldName);
    
    // Execute camera field resolution asynchronously
    auto future = std::async(std::launch::async, &getCameraField_internal, 
                            globalObject, globalFieldName);
    jobject globalField = future.get();
    
    env->DeleteGlobalRef(globalObject);
    env->DeleteGlobalRef(globalFieldName);
    
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    
    // Return a local reference so the global one can be released
    jobject result = env->NewLocalRef(globalField);
    env->DeleteGlobalRef(globalField);
    return result;
}
