# The Studio page's native low-latency path. Oboe arrives as a prefab package
# from the Gradle dependency (com.google.oboe:oboe), so this file compiles the
# C++ monitor bridge and its JNI shim, and links the library the AAR ships. The
# APK is arm64-v8a only, and the ndk { abiFilters } in app/build.gradle is what
# CMake builds.
#
# JawnAudioEngineJni.cpp exports the Java_com_jawnos_app_JawnAudioEngine_*
# symbols and dlopen()s the Rust engine's libjawn_audio.so at first use; it does
# not link that library (docs/studio-oboe-slice.md §5).
cmake_minimum_required(VERSION 3.22.1)

project(jawnaudio LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(oboe REQUIRED CONFIG)

add_library(jawnaudio SHARED JawnAudioOboe.cpp JawnAudioEngineJni.cpp JawnUsbIso.cpp JawnNativeUiJni.cpp JawnWebAndroidJni.cpp)
target_link_libraries(jawnaudio PRIVATE oboe::oboe android log dl)

# The wake-word feature front-end: the same micro_features code the watch, deck
# and desktop gate compile (microWakeWord: 16 kHz, 30 ms window, 10 ms step, 40
# channels, PCAN, 125-7500 Hz). The model inference is the Java TFLite runtime.
set(JAWN_WAKE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/micro_features")
file(GLOB JAWN_WAKE_LIB_SRC
    "${JAWN_WAKE_DIR}/src/tensorflow/lite/experimental/microfrontend/lib/*.c"
    "${JAWN_WAKE_DIR}/src/tensorflow/lite/experimental/microfrontend/lib/*.cc")
add_library(jawnwake SHARED
    JawnWakeWordJni.cpp
    "${JAWN_WAKE_DIR}/src/jawn_micro_features.cpp"
    ${JAWN_WAKE_LIB_SRC})
target_include_directories(jawnwake PRIVATE
    "${JAWN_WAKE_DIR}/src"
    "${JAWN_WAKE_DIR}/src/tensorflow/lite/experimental/microfrontend/lib"
    "${JAWN_WAKE_DIR}/kissfft")
target_compile_options(jawnwake PRIVATE
    -O2 -Wno-unused-parameter -Wno-sign-compare -Wno-missing-field-initializers)
