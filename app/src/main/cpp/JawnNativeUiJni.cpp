// Bridge from the Android app to the Rust UI engine's plain C ABI.
// Compiled into libjawnaudio.so; dlopen()s libjawn_ui.so at first use.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <string>

#include "JawnEngineLib.h"

namespace {
constexpr const char *kTag = "JawnNativeUiJni";
constexpr const char *kLibrary = "libjawn_ui.so";
using AttachFn = int (*)(void *, void *, int, int);
using DetachFn = int (*)();
using ResizeFn = int (*)(int, int);
using SetStateFn = int (*)(const char *);
using TickFn = int (*)();
using PresentFn = int (*)();
using PointerFn = int (*)(int, int, int);

struct UiEngine {
    AttachFn attach = nullptr;
    DetachFn detach = nullptr;
    ResizeFn resize = nullptr;
    SetStateFn set_state = nullptr;
    TickFn tick = nullptr;
    PresentFn present = nullptr;
    PointerFn pointer = nullptr;
    std::string error;
};

UiEngine &engine() {
    static UiEngine cached;
    static bool tried = false;
    if (tried) return cached;
    tried = true;
    void *stl = dlopen("libc++_shared.so", RTLD_NOW | RTLD_GLOBAL);
    if (stl == nullptr) {
        const char *why = dlerror();
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "libc++_shared.so not promoted: %s",
                            why == nullptr ? "unknown" : why);
    }
    bool from_runtime = false;
    void *handle = jawn_engine_lib::open(kLibrary, kTag, &from_runtime);
    if (handle == nullptr) {
        const char *why = dlerror();
        cached.error = std::string("the UI engine is not in this build: ")
                + (why == nullptr ? kLibrary : why);
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", cached.error.c_str());
        return cached;
    }
    auto resolve = [](void *lib) {
        cached.attach = reinterpret_cast<AttachFn>(dlsym(lib, "jawn_ui_android_attach"));
        cached.detach = reinterpret_cast<DetachFn>(dlsym(lib, "jawn_ui_android_detach"));
        cached.resize = reinterpret_cast<ResizeFn>(dlsym(lib, "jawn_ui_android_resize"));
        cached.set_state = reinterpret_cast<SetStateFn>(dlsym(lib, "jawn_ui_android_set_state"));
        cached.tick = reinterpret_cast<TickFn>(dlsym(lib, "jawn_ui_android_tick"));
        cached.present = reinterpret_cast<PresentFn>(dlsym(lib, "jawn_ui_android_present"));
        cached.pointer = reinterpret_cast<PointerFn>(dlsym(lib, "jawn_ui_android_pointer"));
    };
    resolve(handle);
    if ((cached.attach == nullptr || cached.detach == nullptr || cached.resize == nullptr
            || cached.set_state == nullptr || cached.tick == nullptr
            || cached.present == nullptr || cached.pointer == nullptr) && from_runtime) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "runtime libjawn_ui.so is missing symbols; using the APK copy");
        dlclose(handle);
        handle = dlopen(kLibrary, RTLD_NOW | RTLD_LOCAL);
        if (handle != nullptr) resolve(handle);
    }
    if (handle == nullptr || cached.attach == nullptr || cached.detach == nullptr
            || cached.resize == nullptr || cached.set_state == nullptr
            || cached.tick == nullptr || cached.present == nullptr
            || cached.pointer == nullptr) {
        cached.error = "libjawn_ui.so does not export the jawn_ui_android_* symbols";
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", cached.error.c_str());
    }
    return cached;
}
}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeSetLibraryDir(
        JNIEnv *env, jclass, jstring dir) {
    jawn_engine_lib::setRuntimeDir(env, dir);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeAttach(
        JNIEnv *env, jclass, jobject surface, jint width, jint height) {
    UiEngine &e = ::engine();
    if (!e.error.empty()) return 0;
    return e.attach(env, surface, static_cast<int>(width), static_cast<int>(height));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeDetach(JNIEnv *, jclass) {
    UiEngine &e = ::engine();
    if (!e.error.empty()) return 0;
    return e.detach();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeResize(JNIEnv *, jclass, jint width, jint height) {
    UiEngine &e = ::engine();
    if (!e.error.empty()) return 0;
    return e.resize(static_cast<int>(width), static_cast<int>(height));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeSetState(JNIEnv *env, jclass, jstring json) {
    UiEngine &e = ::engine();
    if (!e.error.empty() || json == nullptr) return 0;
    const char *text = env->GetStringUTFChars(json, nullptr);
    if (text == nullptr) return 0;
    int ok = e.set_state(text);
    env->ReleaseStringUTFChars(json, text);
    return ok;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeTick(JNIEnv *, jclass) {
    UiEngine &e = ::engine();
    return e.error.empty() ? e.tick() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativePresent(JNIEnv *, jclass) {
    UiEngine &e = ::engine();
    return e.error.empty() ? e.present() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnNativeUi_nativePointer(
        JNIEnv *, jclass, jint x, jint y, jint phase) {
    UiEngine &e = ::engine();
    return e.error.empty()
        ? e.pointer(static_cast<int>(x), static_cast<int>(y), static_cast<int>(phase)) : 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jawnos_app_JawnNativeUi_nativeError(JNIEnv *env, jclass) {
    UiEngine &e = ::engine();
    return env->NewStringUTF(e.error.c_str());
}
