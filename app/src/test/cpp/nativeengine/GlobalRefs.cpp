#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <jni.h>
#include <jvmti.h>

// The NDK declares AttachCurrentThread with JNIEnv** instead of void**.
struct AndroidJavaVM : JavaVM {
    jint AttachCurrentThread(JNIEnv** env, void* args) {
        return JavaVM::AttachCurrentThread(reinterpret_cast<void**>(env), args);
    }
};
#define JavaVM AndroidJavaVM
#include "../../../main/cpp/native-engine.cpp"
#undef JavaVM

static jniNativeInterface* original;
static std::atomic<int> liveGlobals{0};

static jobject JNICALL countNewGlobalRef(JNIEnv* env, jobject object) {
    jobject ref = original->NewGlobalRef(env, object);
    if (ref != nullptr) liveGlobals++;
    return ref;
}

static void JNICALL countDeleteGlobalRef(JNIEnv* env, jobject ref) {
    if (ref != nullptr) liveGlobals--;
    original->DeleteGlobalRef(env, ref);
}

static void check(bool condition, const char* message) {
    if (!condition) {
        std::fprintf(stderr, "FAILED: %s (live global refs: %d)\n", message, liveGlobals.load());
        std::exit(1);
    }
}

static void checkMember(JNIEnv* env, jobject member, jclass memberClass, const char* expected) {
    check(member != nullptr, "member is resolved");
    check(env->IsInstanceOf(member, memberClass), "member has the expected type");
    check(env->GetObjectRefType(member) == JNILocalRefType, "member is a local ref");
    auto name = static_cast<jstring>(env->CallObjectMethod(
            member, env->GetMethodID(memberClass, "getName", "()Ljava/lang/String;")));
    const char* chars = env->GetStringUTFChars(name, nullptr);
    check(std::string(chars) == expected, "member has the expected name");
    env->ReleaseStringUTFChars(name, chars);
}

int main() {
    JavaVM* vm = nullptr;
    JNIEnv* env = nullptr;
    JavaVMInitArgs args{};
    args.version = JNI_VERSION_1_6;
    check(JNI_CreateJavaVM(&vm, reinterpret_cast<void**>(&env), &args) == JNI_OK, "JVM starts");
    gJavaVM = static_cast<AndroidJavaVM*>(vm);

    jvmtiEnv* jvmti = nullptr;
    jniNativeInterface* counting = nullptr;
    check(vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2) == JNI_OK, "JVMTI is available");
    jvmti->GetJNIFunctionTable(&original);
    jvmti->GetJNIFunctionTable(&counting);
    counting->NewGlobalRef = countNewGlobalRef;
    counting->DeleteGlobalRef = countDeleteGlobalRef;
    check(jvmti->SetJNIFunctionTable(counting) == JVMTI_ERROR_NONE, "ref counting is installed");

    jclass string = env->FindClass("java/lang/String");
    jclass classClass = env->FindClass("java/lang/Class");
    jclass fieldClass = env->FindClass("java/lang/reflect/Field");
    jclass methodClass = env->FindClass("java/lang/reflect/Method");
    jobjectArray parameters = env->NewObjectArray(2, classClass, string);
    env->SetObjectArrayElement(parameters, 0, env->FindClass("java/lang/CharSequence"));
    env->SetObjectArrayElement(parameters, 1, env->FindClass("java/lang/CharSequence"));

    auto getField = [&](const char* name) {
        return Java_com_particlesdevs_photoncamera_api_NativeEngine_nativeGetCameraField(
                env, nullptr, string, env->NewStringUTF(name));
    };
    auto getMethod = [&](const char* name, jobjectArray types) {
        return Java_com_particlesdevs_photoncamera_api_NativeEngine_nativeGetCameraMethod(
                env, nullptr, string, env->NewStringUTF(name), types);
    };

    checkMember(env, getField("CASE_INSENSITIVE_ORDER"), fieldClass, "CASE_INSENSITIVE_ORDER");
    check(liveGlobals == 0, "field lookup releases its global refs");
    checkMember(env, getMethod("replace", parameters), methodClass, "replace");
    check(liveGlobals == 0, "method lookup releases its global refs");
    checkMember(env, getMethod("length", nullptr), methodClass, "length");
    check(liveGlobals == 0, "method lookup without parameters releases its global refs");

    check(getField("missing") == nullptr, "missing field is null");
    check(getMethod("missing", parameters) == nullptr, "missing method is null");
    check(liveGlobals == 0, "failed lookups release their global refs");

    std::puts("NativeEngine global refs OK");
    return 0;
}
