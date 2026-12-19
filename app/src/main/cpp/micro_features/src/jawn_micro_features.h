#pragma once
#include <stddef.h>
#include <stdint.h>

// microWakeWord spectrogram front-end. Every microWakeWord model was trained on
// these exact features, so the settings here must not drift: 16 kHz, 30 ms
// window, 10 ms step, 40 channels, PCAN + noise reduction, 125-7500 Hz.
#define JAWN_FEATURE_SIZE 40

bool jawn_features_init();
// Feed int16 mono samples (16 kHz). Writes up to num_slots slices of
// JAWN_FEATURE_SIZE uint16 values into slots and reports how many input samples
// were consumed; returns the number of slices written.
size_t jawn_features_process(const int16_t *samples, size_t num_samples,
                             uint16_t *slots, size_t num_slots, size_t *consumed);
