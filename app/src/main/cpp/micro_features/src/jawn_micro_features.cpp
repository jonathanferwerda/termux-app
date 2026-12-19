#include "jawn_micro_features.h"
#include <string.h>
#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"

static struct FrontendState g_state;
static bool g_ready = false;

// Populate is a one-time cost: it mallocs the window, filterbank, FFT and
// noise-reduction buffers, and repeating it on every listener arm leaked
// ~11.7 KB of internal RAM per screen wake until the watch aborted.
bool jawn_features_init() {
  if (g_ready) { return true; }
  struct FrontendConfig config;
  FrontendFillConfigWithDefaults(&config);
  // the microWakeWord preprocessor settings (ESPHome preprocessor_settings.h)
  config.window.size_ms = 30;
  config.window.step_size_ms = 10;
  config.filterbank.num_channels = 40;
  config.filterbank.lower_band_limit = 125.0f;
  config.filterbank.upper_band_limit = 7500.0f;
  config.noise_reduction.smoothing_bits = 10;
  config.noise_reduction.even_smoothing = 0.025f;
  config.noise_reduction.odd_smoothing = 0.06f;
  config.noise_reduction.min_signal_remaining = 0.05f;
  config.pcan_gain_control.enable_pcan = 1;
  config.pcan_gain_control.strength = 0.95f;
  config.pcan_gain_control.offset = 80.0f;
  config.pcan_gain_control.gain_bits = 21;
  config.log_scale.enable_log = 1;
  config.log_scale.scale_shift = 6;
  g_ready = FrontendPopulateState(&config, &g_state, 16000) != 0;
  return g_ready;
}

size_t jawn_features_process(const int16_t *samples, size_t num_samples,
                             uint16_t *slots, size_t num_slots, size_t *consumed) {
  if (consumed) { *consumed = 0; }
  if (!g_ready) { return 0; }
  size_t produced = 0;
  size_t offset = 0;
  while (offset < num_samples && produced < num_slots) {
    size_t read = 0;
    struct FrontendOutput out =
        FrontendProcessSamples(&g_state, samples + offset, num_samples - offset, &read);
    offset += read;
    if (out.size == JAWN_FEATURE_SIZE) {
      memcpy(slots + produced * JAWN_FEATURE_SIZE, out.values,
             JAWN_FEATURE_SIZE * sizeof(uint16_t));
      produced++;
    }
    if (read == 0) { break; }  // no progress; would loop forever
  }
  if (consumed) { *consumed = offset; }
  return produced;
}
