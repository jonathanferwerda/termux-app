#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#include <vector>

#include "jawn_micro_features.h"

// The microWakeWord feature front-end (the same code the watch, deck and
// desktop gate compile) for the Android wake-word service. The model itself
// runs in Java through TFLite so the APK does not need a second interpreter.

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jawnos_app_JawnWakeWord_nativeInit(JNIEnv *, jclass) {
  return jawn_features_init() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_jawnos_app_JawnWakeWord_nativeProcess(JNIEnv *env, jclass,
                                               jshortArray samples, jint count,
                                               jintArray outSlots,
                                               jint maxSlots,
                                               jintArray consumedOut) {
  if (samples == 0 || count <= 0 || outSlots == 0 || maxSlots <= 0) {
    return 0;
  }
  jsize sampleLen = env->GetArrayLength(samples);
  if (count > sampleLen) {
    count = sampleLen;
  }
  std::vector<int16_t> input(static_cast<size_t>(count));
  env->GetShortArrayRegion(samples, 0, count, input.data());

  std::vector<uint16_t> out(static_cast<size_t>(maxSlots) * JAWN_FEATURE_SIZE);
  size_t consumed = 0;
  size_t produced = jawn_features_process(input.data(),
                                          static_cast<size_t>(count),
                                          out.data(),
                                          static_cast<size_t>(maxSlots),
                                          &consumed);

  if (produced > 0) {
    std::vector<jint> slots(produced * JAWN_FEATURE_SIZE);
    for (size_t i = 0; i < slots.size(); i++) {
      slots[i] = static_cast<jint>(out[i]);
    }
    env->SetIntArrayRegion(outSlots, 0, static_cast<jsize>(slots.size()),
                           slots.data());
  }
  if (consumedOut != 0) {
    jint c = static_cast<jint>(consumed);
    env->SetIntArrayRegion(consumedOut, 0, 1, &c);
  }
  return static_cast<jint>(produced);
}
