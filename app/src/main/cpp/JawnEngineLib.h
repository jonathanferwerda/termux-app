// Shared loader for the two native engine libraries (libjawn_audio.so and
// libjawn_ui.so).
//
// The APK carries a copy in nativeLibraryDir for first run, but the runtime
// part "engine" installs a newer copy under $PREFIX/lib. The app process
// cannot dlopen a path in app data directly (the classloader linker namespace
// refuses it), so the updated file is copied into a memfd and loaded with
// android_dlopen_ext + ANDROID_DLEXT_USE_LIBRARY_FD. The linker deliberately
// skips its accessibility check for a tmpfs (memfd) descriptor, which is the
// documented way for an app to load a writable-storage library. When the
// runtime copy is absent or cannot be opened, the APK's copy is used.
#pragma once

#include <jni.h>
#include <android/log.h>
#include <android/dlext.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>
#include <string>

namespace jawn_engine_lib {

inline std::string &runtimeDir() {
    static std::string value;
    return value;
}

inline void setRuntimeDir(JNIEnv *env, jstring jpath) {
    if (jpath == nullptr) return;
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    if (path != nullptr) {
        runtimeDir() = path;
        env->ReleaseStringUTFChars(jpath, path);
    }
}

inline bool writeAll(int fd, const char *data, size_t length) {
    size_t done = 0;
    while (done < length) {
        ssize_t n = write(fd, data + done, length - done);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        done += static_cast<size_t>(n);
    }
    return true;
}

inline void *openFromRuntimePath(const std::string &path, const char *tag) {
    int source = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (source < 0) return nullptr;
    int memfd = static_cast<int>(syscall(SYS_memfd_create, "jawn-engine", 0));
    if (memfd < 0) {
        close(source);
        return nullptr;
    }
    char buffer[65536];
    ssize_t n;
    bool ok = true;
    while ((n = read(source, buffer, sizeof(buffer))) > 0) {
        if (!writeAll(memfd, buffer, static_cast<size_t>(n))) {
            ok = false;
            break;
        }
    }
    if (n < 0) ok = false;
    close(source);
    if (!ok || lseek(memfd, 0, SEEK_SET) < 0) {
        close(memfd);
        return nullptr;
    }
    android_dlextinfo info;
    memset(&info, 0, sizeof(info));
    info.flags = ANDROID_DLEXT_USE_LIBRARY_FD;
    info.library_fd = memfd;
    void *handle = android_dlopen_ext(path.c_str(), RTLD_NOW | RTLD_LOCAL, &info);
    if (handle == nullptr) {
        const char *why = dlerror();
        __android_log_print(ANDROID_LOG_WARN, tag, "runtime %s failed: %s",
                            path.c_str(), why == nullptr ? "unknown error" : why);
    }
    close(memfd);
    return handle;
}

inline void *open(const char *library, const char *tag, bool *from_runtime = nullptr) {
    if (from_runtime != nullptr) *from_runtime = false;
    const std::string &dir = runtimeDir();
    if (!dir.empty()) {
        std::string path = dir + "/" + library;
        void *handle = openFromRuntimePath(path, tag);
        if (handle != nullptr) {
            if (from_runtime != nullptr) *from_runtime = true;
            __android_log_print(ANDROID_LOG_INFO, tag, "loaded %s from %s",
                                library, path.c_str());
            return handle;
        }
    }
    return dlopen(library, RTLD_NOW | RTLD_LOCAL);
}

}  // namespace jawn_engine_lib
