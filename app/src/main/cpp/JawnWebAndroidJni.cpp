// Bridge from the Android app to the Rust web engine's plain C ABI
// (engine/crates/jawn-web-android, libjawn_web_android.so).
//
// The engine exports jawn_web_android_* as extern "C", not as JNI symbols, so
// a Java `native` method cannot bind to them directly. This file is compiled
// into libjawnaudio.so (the library the app's other JNI shims already load),
// resolves libjawn_web_android.so on first use with the shared runtime-first
// loader (JawnEngineLib.h), and exports the Java_com_jawnos_app_JawnWebEngine_*
// entry points. Nothing here links the Rust library, so a build without it
// still loads and answers 0 with an error string instead of throwing.
#include <jni.h>

#include <android/log.h>
#include <dlfcn.h>

#include <cstdlib>
#include <cstring>
#include <string>

#include "JawnEngineLib.h"

namespace {

constexpr const char *kTag = "JawnWebAndroidJni";
constexpr const char *kLibrary = "libjawn_web_android.so";

using AttachFn = int (*)(void *, void *, int, int);
using DetachFn = int (*)();
using ResizeFn = int (*)(int, int);
using LoadHtmlFn = int (*)(const char *, const char *, int);
using PresentFn = int (*)();
using TouchFn = int (*)(int, int, int, int);
using ImeNoArgFn = int (*)();
using ImeTextFn = int (*)(const char *);
using ImeDeleteFn = int (*)(int, int);
using LifecycleFn = int (*)(int);
using BridgeCallback = char *(*)(void *, const char *, const char *, const char *);
using BridgeFree = void (*)(char *);
using SetBridgeFn = int (*)(BridgeCallback, BridgeFree, void *);
using ErrorFn = const char *(*)();
using NotifyCallback = int (*)(void *, const char *, const char *, const char *,
                               const char *, int, const char *);
using SetNotifyFn = int (*)(NotifyCallback, void *);
using PermissionRequestFn = int (*)(const char *, int);
using PermissionAskFn = int (*)(const char *);
using PermissionResultFn = int (*)(int, int);
using ChooserOpenFn = int (*)(int);
using ChooserResultFn = int (*)(const char *);
using AccessibilityJsonFn = const char *(*)();
using AccessibilityActionFn = int (*)(int, int, const char *);
using BackFn = int (*)(int);
using SetDisplayFn = int (*)(int, int, int, int, int, int, int, int);
using ContentAttachFn = int (*)(void *, void *, int, int);
using ContentLoadFn = int (*)(const char *, const char *, const char *, int);
using ContentResizeFn = int (*)(int, int);
using ContentPresentFn = int (*)();
using ContentInputFn = int (*)(const char *, const char *);
using ContentPumpFn = int (*)();
using ContentStepFn = int (*)(unsigned long long);
using ContentDetachFn = int (*)();
using ContentJsonFn = const char *(*)();

struct WebEngine {
    AttachFn attach = nullptr;
    DetachFn detach = nullptr;
    ResizeFn resize = nullptr;
    LoadHtmlFn load_html = nullptr;
    PresentFn present = nullptr;
    TouchFn touch = nullptr;
    ImeNoArgFn ime_begin = nullptr;
    ImeNoArgFn ime_cancel = nullptr;
    ImeTextFn ime_update = nullptr;
    ImeTextFn ime_commit = nullptr;
    ImeTextFn ime_key = nullptr;
    ImeDeleteFn ime_delete = nullptr;
    ImeDeleteFn ime_selection = nullptr;
    LifecycleFn lifecycle = nullptr;
    SetBridgeFn set_bridge = nullptr;
    ErrorFn error_text = nullptr;
    SetNotifyFn set_notify = nullptr;
    PermissionRequestFn permission_request = nullptr;
    PermissionAskFn permission_ask = nullptr;
    PermissionResultFn permission_result = nullptr;
    ChooserOpenFn chooser_open = nullptr;
    ChooserResultFn chooser_result = nullptr;
    AccessibilityJsonFn accessibility_json = nullptr;
    AccessibilityActionFn accessibility_action = nullptr;
    BackFn back = nullptr;
    SetDisplayFn set_display = nullptr;
    ContentAttachFn content_attach = nullptr;
    ContentLoadFn content_load = nullptr;
    ContentResizeFn content_resize = nullptr;
    ContentPresentFn content_present = nullptr;
    ContentInputFn content_input = nullptr;
    ContentPumpFn content_pump = nullptr;
    ContentStepFn content_step = nullptr;
    ContentDetachFn content_detach = nullptr;
    ContentJsonFn content_json = nullptr;
    std::string error;
    bool parity = false;
    bool content = false;
};

WebEngine &engine() {
    static WebEngine cached;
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
        cached.error = std::string("the web engine is not in this build: ")
                + (why == nullptr ? kLibrary : why);
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", cached.error.c_str());
        return cached;
    }
    auto resolve = [](void *lib, WebEngine &e) {
        e.attach = reinterpret_cast<AttachFn>(dlsym(lib, "jawn_web_android_attach"));
        e.detach = reinterpret_cast<DetachFn>(dlsym(lib, "jawn_web_android_detach"));
        e.resize = reinterpret_cast<ResizeFn>(dlsym(lib, "jawn_web_android_resize"));
        e.load_html = reinterpret_cast<LoadHtmlFn>(dlsym(lib, "jawn_web_android_load_html"));
        e.present = reinterpret_cast<PresentFn>(dlsym(lib, "jawn_web_android_present"));
        e.touch = reinterpret_cast<TouchFn>(dlsym(lib, "jawn_web_android_touch"));
        e.ime_begin = reinterpret_cast<ImeNoArgFn>(dlsym(lib, "jawn_web_android_ime_begin"));
        e.ime_cancel = reinterpret_cast<ImeNoArgFn>(dlsym(lib, "jawn_web_android_ime_cancel"));
        e.ime_update = reinterpret_cast<ImeTextFn>(dlsym(lib, "jawn_web_android_ime_update"));
        e.ime_commit = reinterpret_cast<ImeTextFn>(dlsym(lib, "jawn_web_android_ime_commit"));
        e.ime_key = reinterpret_cast<ImeTextFn>(dlsym(lib, "jawn_web_android_ime_key"));
        e.ime_delete = reinterpret_cast<ImeDeleteFn>(dlsym(lib, "jawn_web_android_ime_delete"));
        e.ime_selection =
            reinterpret_cast<ImeDeleteFn>(dlsym(lib, "jawn_web_android_ime_selection"));
        e.lifecycle = reinterpret_cast<LifecycleFn>(dlsym(lib, "jawn_web_android_lifecycle"));
        e.set_bridge = reinterpret_cast<SetBridgeFn>(dlsym(lib, "jawn_web_android_set_bridge"));
        e.error_text = reinterpret_cast<ErrorFn>(dlsym(lib, "jawn_web_android_error"));
        e.set_notify =
            reinterpret_cast<SetNotifyFn>(dlsym(lib, "jawn_web_android_set_notify"));
        e.permission_request = reinterpret_cast<PermissionRequestFn>(
            dlsym(lib, "jawn_web_android_permission_request"));
        e.permission_ask = reinterpret_cast<PermissionAskFn>(
            dlsym(lib, "jawn_web_android_permission_ask"));
        e.permission_result = reinterpret_cast<PermissionResultFn>(
            dlsym(lib, "jawn_web_android_permission_result"));
        e.chooser_open = reinterpret_cast<ChooserOpenFn>(
            dlsym(lib, "jawn_web_android_file_chooser_open"));
        e.chooser_result = reinterpret_cast<ChooserResultFn>(
            dlsym(lib, "jawn_web_android_file_chooser_result"));
        e.accessibility_json = reinterpret_cast<AccessibilityJsonFn>(
            dlsym(lib, "jawn_web_android_accessibility_json"));
        e.accessibility_action = reinterpret_cast<AccessibilityActionFn>(
            dlsym(lib, "jawn_web_android_accessibility_action"));
        e.back = reinterpret_cast<BackFn>(dlsym(lib, "jawn_web_android_back"));
        e.set_display =
            reinterpret_cast<SetDisplayFn>(dlsym(lib, "jawn_web_android_set_display"));
        e.content_attach = reinterpret_cast<ContentAttachFn>(
            dlsym(lib, "jawn_web_android_content_attach"));
        e.content_load = reinterpret_cast<ContentLoadFn>(
            dlsym(lib, "jawn_web_android_content_load"));
        e.content_resize = reinterpret_cast<ContentResizeFn>(
            dlsym(lib, "jawn_web_android_content_resize"));
        e.content_present = reinterpret_cast<ContentPresentFn>(
            dlsym(lib, "jawn_web_android_content_present"));
        e.content_input = reinterpret_cast<ContentInputFn>(
            dlsym(lib, "jawn_web_android_content_input"));
        e.content_pump = reinterpret_cast<ContentPumpFn>(
            dlsym(lib, "jawn_web_android_content_pump"));
        e.content_step = reinterpret_cast<ContentStepFn>(
            dlsym(lib, "jawn_web_android_content_step"));
        e.content_detach = reinterpret_cast<ContentDetachFn>(
            dlsym(lib, "jawn_web_android_content_detach"));
        e.content_json = reinterpret_cast<ContentJsonFn>(
            dlsym(lib, "jawn_web_android_content_json"));
        e.content = e.content_attach != nullptr && e.content_load != nullptr
                && e.content_resize != nullptr && e.content_present != nullptr
                && e.content_input != nullptr && e.content_pump != nullptr
                && e.content_step != nullptr && e.content_detach != nullptr
                && e.content_json != nullptr;
        e.parity = e.set_notify != nullptr && e.permission_request != nullptr
                && e.permission_ask != nullptr && e.permission_result != nullptr
                && e.chooser_open != nullptr && e.chooser_result != nullptr
                && e.accessibility_json != nullptr && e.accessibility_action != nullptr
                && e.back != nullptr && e.set_display != nullptr;
    };
    resolve(handle, cached);
    if ((cached.attach == nullptr || cached.detach == nullptr || cached.resize == nullptr
            || cached.load_html == nullptr || cached.present == nullptr
            || cached.touch == nullptr || cached.lifecycle == nullptr
            || cached.error_text == nullptr) && from_runtime) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "runtime libjawn_web_android.so is missing symbols; using the APK copy");
        dlclose(handle);
        handle = dlopen(kLibrary, RTLD_NOW | RTLD_LOCAL);
        if (handle != nullptr) resolve(handle, cached);
    }
    if (handle == nullptr || cached.attach == nullptr || cached.detach == nullptr
            || cached.resize == nullptr || cached.load_html == nullptr
            || cached.present == nullptr || cached.touch == nullptr
            || cached.lifecycle == nullptr || cached.error_text == nullptr) {
        cached.error = "libjawn_web_android.so does not export the jawn_web_android_* symbols";
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", cached.error.c_str());
    } else if (!cached.parity) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "libjawn_web_android.so predates the A8 parity symbols");
    }
    return cached;
}

// --- Java callback hosts ------------------------------------------------------

JavaVM *gVm = nullptr;
jobject gBridgeHost = nullptr;
jmethodID gBridgeCall = nullptr;
jobject gNotifyHost = nullptr;
jmethodID gNotifyPost = nullptr;

JNIEnv *envFor() {
    if (gVm == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    jint rc = gVm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (rc == JNI_OK) return env;
    if (rc == JNI_EDETACHED) {
        if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return nullptr;
        }
        return env;
    }
    return nullptr;
}

std::string toStd(JNIEnv *env, jstring value) {
    if (value == nullptr) return std::string();
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return std::string();
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

// The engine calls this with the Java bridge class, method and the unit-separator
// joined arguments; the Java host returns the call's result string.
extern "C" char *bridgeCallback(void *, const char *javaClass, const char *method,
                                const char *args) {
    JNIEnv *env = envFor();
    if (env == nullptr || gBridgeHost == nullptr || gBridgeCall == nullptr) return nullptr;
    jstring jClass = env->NewStringUTF(javaClass == nullptr ? "" : javaClass);
    jstring jMethod = env->NewStringUTF(method == nullptr ? "" : method);
    jstring jArgs = env->NewStringUTF(args == nullptr ? "" : args);
    jstring result = static_cast<jstring>(
        env->CallObjectMethod(gBridgeHost, gBridgeCall, jClass, jMethod, jArgs));
    std::string out = result == nullptr ? std::string() : toStd(env, result);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        out.clear();
    }
    env->DeleteLocalRef(jClass);
    env->DeleteLocalRef(jMethod);
    env->DeleteLocalRef(jArgs);
    if (result != nullptr) env->DeleteLocalRef(result);
    char *copy = static_cast<char *>(std::malloc(out.size() + 1));
    if (copy == nullptr) return nullptr;
    std::memcpy(copy, out.c_str(), out.size() + 1);
    return copy;
}

extern "C" void bridgeFree(char *pointer) {
    std::free(pointer);
}

// The engine posts one notice through this callback; Java answers true when the
// notice was posted (JawnNotifyReceiver / DeviceService), false to fail it.
extern "C" int notifyCallback(void *, const char *title, const char *body, const char *app,
                              const char *tag, int flags, const char *url) {
    JNIEnv *env = envFor();
    if (env == nullptr || gNotifyHost == nullptr || gNotifyPost == nullptr) return 0;
    jstring jTitle = env->NewStringUTF(title == nullptr ? "" : title);
    jstring jBody = env->NewStringUTF(body == nullptr ? "" : body);
    jstring jApp = env->NewStringUTF(app == nullptr ? "" : app);
    jstring jTag = env->NewStringUTF(tag == nullptr ? "" : tag);
    jstring jUrl = env->NewStringUTF(url == nullptr ? "" : url);
    jboolean ok = env->CallBooleanMethod(gNotifyHost, gNotifyPost, jTitle, jBody, jApp, jTag,
                                         static_cast<jint>(flags), jUrl);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        ok = JNI_FALSE;
    }
    env->DeleteLocalRef(jTitle);
    env->DeleteLocalRef(jBody);
    env->DeleteLocalRef(jApp);
    env->DeleteLocalRef(jTag);
    env->DeleteLocalRef(jUrl);
    return ok == JNI_TRUE ? 1 : 0;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeSetLibraryDir(JNIEnv *env, jclass, jstring dir) {
    jawn_engine_lib::setRuntimeDir(env, dir);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeAttach(
        JNIEnv *env, jclass, jobject surface, jint width, jint height) {
    WebEngine &e = ::engine();
    if (!e.error.empty()) return 0;
    return e.attach(env, surface, static_cast<int>(width), static_cast<int>(height));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeDetach(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() ? e.detach() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeResize(JNIEnv *, jclass, jint width, jint height) {
    WebEngine &e = ::engine();
    return e.error.empty() ? e.resize(static_cast<int>(width), static_cast<int>(height)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeLoadHtml(
        JNIEnv *env, jclass, jstring html, jstring origin, jboolean firstParty) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || html == nullptr) return 0;
    std::string htmlText = toStd(env, html);
    std::string originText = origin == nullptr ? std::string() : toStd(env, origin);
    return e.load_html(htmlText.c_str(), originText.c_str(), firstParty ? 1 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativePresent(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() ? e.present() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeTouch(
        JNIEnv *, jclass, jint pointerId, jint x, jint y, jint actionMasked) {
    WebEngine &e = ::engine();
    return e.error.empty()
        ? e.touch(static_cast<int>(pointerId), static_cast<int>(x), static_cast<int>(y),
                  static_cast<int>(actionMasked))
        : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeBegin(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.ime_begin != nullptr ? e.ime_begin() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeUpdate(JNIEnv *env, jclass, jstring text) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.ime_update == nullptr) return 0;
    std::string value = toStd(env, text);
    return e.ime_update(value.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeCommit(JNIEnv *env, jclass, jstring text) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.ime_commit == nullptr) return 0;
    std::string value = toStd(env, text);
    return e.ime_commit(value.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeCancel(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.ime_cancel != nullptr ? e.ime_cancel() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeDelete(JNIEnv *, jclass, jint before, jint after) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.ime_delete != nullptr
        ? e.ime_delete(static_cast<int>(before), static_cast<int>(after)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeSelection(JNIEnv *, jclass, jint start, jint end) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.ime_selection != nullptr
        ? e.ime_selection(static_cast<int>(start), static_cast<int>(end)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeImeKey(JNIEnv *env, jclass, jstring key) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.ime_key == nullptr) return 0;
    std::string value = toStd(env, key);
    return e.ime_key(value.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeLifecycle(JNIEnv *, jclass, jint event) {
    WebEngine &e = ::engine();
    return e.error.empty() ? e.lifecycle(static_cast<int>(event)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeSetBridge(JNIEnv *env, jclass, jobject host) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || host == nullptr || e.set_bridge == nullptr) return 0;
    if (gBridgeHost != nullptr) {
        env->DeleteGlobalRef(gBridgeHost);
        gBridgeHost = nullptr;
    }
    if (gVm == nullptr) env->GetJavaVM(&gVm);
    jclass hostClass = env->GetObjectClass(host);
    gBridgeCall = env->GetMethodID(hostClass, "call",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    env->DeleteLocalRef(hostClass);
    if (gBridgeCall == nullptr) {
        env->ExceptionClear();
        return 0;
    }
    gBridgeHost = env->NewGlobalRef(host);
    return e.set_bridge(bridgeCallback, bridgeFree, nullptr);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeError(JNIEnv *env, jclass) {
    std::string text = engine().error;
    return env->NewStringUTF(text.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeSetNotify(JNIEnv *env, jclass, jobject host) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || host == nullptr || e.set_notify == nullptr) return 0;
    if (gNotifyHost != nullptr) {
        env->DeleteGlobalRef(gNotifyHost);
        gNotifyHost = nullptr;
    }
    if (gVm == nullptr) env->GetJavaVM(&gVm);
    jclass hostClass = env->GetObjectClass(host);
    gNotifyPost = env->GetMethodID(hostClass, "post",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I"
        "Ljava/lang/String;)Z");
    env->DeleteLocalRef(hostClass);
    if (gNotifyPost == nullptr) {
        env->ExceptionClear();
        return 0;
    }
    gNotifyHost = env->NewGlobalRef(host);
    return e.set_notify(notifyCallback, nullptr);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativePermissionRequest(
        JNIEnv *env, jclass, jstring permission, jboolean gesture) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.permission_request == nullptr) return 1;
    std::string name = toStd(env, permission);
    return e.permission_request(name.c_str(), gesture ? 1 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativePermissionAsk(JNIEnv *env, jclass, jstring permission) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.permission_ask == nullptr) return 0;
    std::string name = toStd(env, permission);
    return e.permission_ask(name.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativePermissionResult(
        JNIEnv *, jclass, jint requestCode, jboolean granted) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.permission_result != nullptr
        ? e.permission_result(static_cast<int>(requestCode), granted ? 1 : 0) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeFileChooserOpen(JNIEnv *, jclass, jint elementId) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.chooser_open != nullptr
        ? e.chooser_open(static_cast<int>(elementId)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeFileChooserResult(JNIEnv *env, jclass, jstring names) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.chooser_result == nullptr) return -1;
    std::string joined = toStd(env, names);
    return e.chooser_result(joined.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeAccessibilityJson(JNIEnv *env, jclass) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.accessibility_json == nullptr) {
        return env->NewStringUTF("[]");
    }
    const char *json = e.accessibility_json();
    return env->NewStringUTF(json == nullptr ? "[]" : json);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeAccessibilityAction(
        JNIEnv *env, jclass, jint nodeId, jint action, jstring text) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.accessibility_action == nullptr) return 0;
    std::string value = text == nullptr ? std::string() : toStd(env, text);
    return e.accessibility_action(static_cast<int>(nodeId), static_cast<int>(action),
                                  value.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeBack(JNIEnv *, jclass, jboolean keyboardShown) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.back != nullptr ? e.back(keyboardShown ? 1 : 0) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeSetDisplay(
        JNIEnv *, jclass, jint widthPx, jint heightPx, jint densityE4, jint rotation,
        jint insetTop, jint insetRight, jint insetBottom, jint insetLeft) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.set_display != nullptr
        ? e.set_display(static_cast<int>(widthPx), static_cast<int>(heightPx),
                        static_cast<int>(densityE4), static_cast<int>(rotation),
                        static_cast<int>(insetTop), static_cast<int>(insetRight),
                        static_cast<int>(insetBottom), static_cast<int>(insetLeft))
        : 0;
}


// --- A8.2 content-process host -------------------------------------------------

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentAvailable(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.content ? 1 : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentAttach(
        JNIEnv *env, jclass, jobject surface, jint width, jint height) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || !e.content_attach) return 0;
    return e.content_attach(env, surface, static_cast<int>(width), static_cast<int>(height));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentLoad(
        JNIEnv *env, jclass, jstring program, jstring url, jstring html, jboolean firstParty) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || !e.content_load || program == nullptr || url == nullptr
            || html == nullptr) {
        return 0;
    }
    std::string programText = toStd(env, program);
    std::string urlText = toStd(env, url);
    std::string htmlText = toStd(env, html);
    return e.content_load(programText.c_str(), urlText.c_str(), htmlText.c_str(),
                          firstParty ? 1 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentResize(JNIEnv *, jclass, jint width, jint height) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.content_resize != nullptr
        ? e.content_resize(static_cast<int>(width), static_cast<int>(height)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentPresent(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.content_present != nullptr ? e.content_present() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentInput(
        JNIEnv *env, jclass, jstring kind, jstring detail) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || !e.content_input) return 0;
    std::string kindText = toStd(env, kind);
    std::string detailText = toStd(env, detail);
    return e.content_input(kindText.c_str(), detailText.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentPump(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.content_pump != nullptr ? e.content_pump() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentStep(JNIEnv *, jclass, jlong nowMs) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.content_step != nullptr
        ? e.content_step(static_cast<unsigned long long>(nowMs)) : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentDetach(JNIEnv *, jclass) {
    WebEngine &e = ::engine();
    return e.error.empty() && e.content_detach != nullptr ? e.content_detach() : 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jawnos_app_JawnWebEngine_nativeContentJson(JNIEnv *env, jclass) {
    WebEngine &e = ::engine();
    if (!e.error.empty() || e.content_json == nullptr) return env->NewStringUTF("null");
    const char *json = e.content_json();
    return env->NewStringUTF(json == nullptr ? "null" : json);
}
