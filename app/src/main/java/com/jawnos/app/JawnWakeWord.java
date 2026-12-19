package com.jawnos.app;

import android.content.Context;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The phone's always-on wake-word gate: the same microWakeWord model and
 * micro_features front-end the watch, deck and desktop listener use, run on
 * TFLite for Android.
 *
 * The front-end is native ({@link #nativeProcess}); the model inference is the
 * standard TFLite Java interpreter. The model files are the same bytes
 * (assets/wake/{hey_jawn,jawn_do,vad}.tflite), so a retrained phrase reaches
 * the phone as an asset drop. Settings and the foreground service live in
 * {@link JawnWakeService}.
 */
public final class JawnWakeWord {

    public static final String MODE_HEY_JAWN = "hey_jawn";
    public static final String MODE_JAWN_DO = "jawn_do";
    public static final String MODE_VAD = "vad";

    private static final int RATE = 16000;
    private static final int FEATURE_SIZE = 40;
    private static final int WINDOW = 5;

    static {
        System.loadLibrary("jawnwake");
    }

    private static native boolean nativeInit();
    private static native int nativeProcess(short[] samples, int count,
                                            int[] outSlots, int maxSlots,
                                            int[] consumed);

    /** True when the front-end allocated its buffers. */
    public static boolean init() {
        try {
            return nativeInit();
        } catch (Throwable t) {
            return false;
        }
    }

    /** One loaded wake-word model. */
    public static final class Detector {
        private final Interpreter interp;
        private final ByteBuffer inputBuf;
        private final ByteBuffer outputBuf;
        private final DataType inputType;
        private final DataType outputType;
        private final int stride;
        private final int cutoffQ;
        private final int[] features = new int[FEATURE_SIZE * 4];
        private final int[] consumed = new int[1];
        private final int[] probs = new int[WINDOW];
        private int probIdx = 0;
        private int step = 0;
        private boolean closed = false;

        public Detector(Context context, String mode, float cutoff) throws Exception {
            String name = (mode == null) ? "" : mode.trim().toLowerCase();
            if (!MODE_HEY_JAWN.equals(name) && !MODE_JAWN_DO.equals(name)
                    && !MODE_VAD.equals(name)) {
                name = MODE_HEY_JAWN;
            }
            float useCutoff = cutoff;
            if (!(useCutoff > 0.0f && useCutoff < 1.0f)) {
                useCutoff = MODE_VAD.equals(name) ? 0.30f : 0.55f;
            }
            cutoffQ = Math.max(0, Math.min(255, Math.round(useCutoff * 255.0f)));
            if (!init()) {
                throw new Exception("the feature front-end did not start");
            }
            byte[] model = readAsset(context, "wake/" + name + ".tflite");
            ByteBuffer modelBuf = ByteBuffer.allocateDirect(model.length);
            modelBuf.order(ByteOrder.LITTLE_ENDIAN);
            modelBuf.put(model);
            modelBuf.rewind();
            Interpreter.Options options = new Interpreter.Options();
            options.setNumThreads(1);
            interp = new Interpreter(modelBuf, options);
            Tensor in = interp.getInputTensor(0);
            Tensor out = interp.getOutputTensor(0);
            inputType = in.dataType();
            outputType = out.dataType();
            int[] inShape = in.shape();
            int s = 1;
            if (inShape.length >= 2 && inShape[1] > 0) {
                s = inShape[1];
            } else {
                int total = 1;
                for (int v : inShape) { total *= Math.max(1, v); }
                s = Math.max(1, total / FEATURE_SIZE);
            }
            stride = Math.max(1, Math.min(16, s));
            int inBytes = inputType == DataType.FLOAT32 ? stride * FEATURE_SIZE * 4
                    : stride * FEATURE_SIZE;
            inputBuf = ByteBuffer.allocateDirect(Math.max(1, inBytes));
            inputBuf.order(ByteOrder.nativeOrder());
            int outCount = 1;
            for (int v : out.shape()) { outCount *= Math.max(1, v); }
            int outElem = outputType == DataType.FLOAT32 ? 4 : 1;
            outputBuf = ByteBuffer.allocateDirect(Math.max(1, outCount) * outElem);
            outputBuf.order(ByteOrder.nativeOrder());
            if (inputType != DataType.INT8 && inputType != DataType.UINT8) {
                throw new Exception("unsupported wake-word input type " + inputType);
            }
            for (int i = 0; i < WINDOW; i++) { probs[i] = 0; }
        }

        private static byte[] readAsset(Context context, String path) throws Exception {
            try (InputStream in = context.getAssets().open(path)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); }
                return out.toByteArray();
            }
        }

        /** Clear the sliding window after a pause or a fresh microphone. */
        public void reset() {
            step = 0;
            probIdx = 0;
            for (int i = 0; i < WINDOW; i++) { probs[i] = 0; }
        }

        /**
         * Feed one buffer of 16 kHz mono s16le samples. Returns the model
         * probability 0-255, or -1 when no frame completed.
         */
        public int feed(short[] pcm, int count) {
            if (closed || count <= 0) { return -1; }
            int produced = nativeProcess(pcm, count, features, 4, consumed);
            if (produced <= 0) { return -1; }
            int last = -1;
            for (int s = 0; s < produced; s++) {
                int p = feedOne(features, s * FEATURE_SIZE);
                if (p >= 0) { last = p; }
            }
            return last;
        }

        private int feedOne(int[] feats, int base) {
            for (int i = 0; i < FEATURE_SIZE; i++) {
                int v = ((feats[base + i] & 0xFFFF) * 256 + 333) / 666 - 128;
                if (v < -128) { v = -128; }
                if (v > 127) { v = 127; }
                int at = (step * FEATURE_SIZE + i);
                if (inputType == DataType.INT8) {
                    inputBuf.put(at, (byte) v);
                } else {
                    inputBuf.put(at, (byte) (v + 128));
                }
            }
            step++;
            if (step < stride) { return -1; }
            step = 0;
            try {
                outputBuf.rewind();
                interp.run(inputBuf, outputBuf);
            } catch (Throwable t) {
                return -1;
            }
            int p = 0;
            if (outputType == DataType.FLOAT32) {
                p = Math.round(outputBuf.getFloat(0) * 255.0f);
            } else if (outputType == DataType.UINT8) {
                p = outputBuf.get(0) & 0xFF;
            } else if (outputType == DataType.INT8) {
                p = (int) outputBuf.get(0) + 128;
            }
            if (p < 0) { p = 0; }
            if (p > 255) { p = 255; }
            probs[probIdx] = p;
            probIdx = (probIdx + 1) % WINDOW;
            return p;
        }

        /** True when all five recent windows are over the cutoff. */
        public boolean overCutoff() {
            int sum = 0;
            for (int i = 0; i < WINDOW; i++) { sum += probs[i]; }
            return sum > cutoffQ * WINDOW;
        }

        public void close() {
            closed = true;
            try { interp.close(); } catch (Throwable ignored) { }
        }
    }

    /** The one-pole high pass the watch and desktop gate use. */
    public static final class HighPass {
        private static final float R = 0.995f;
        private float x1 = 0.0f;
        private float y1 = 0.0f;
        private boolean primed = false;

        public void reset() {
            x1 = 0.0f;
            y1 = 0.0f;
            primed = false;
        }

        public void apply(short[] samples, int count) {
            for (int i = 0; i < count; i++) {
                float x = samples[i];
                if (!primed) {
                    x1 = x;
                    y1 = 0.0f;
                    primed = true;
                }
                float y = x - x1 + R * y1;
                x1 = x;
                y1 = y;
                if (y > 32767.0f) { y = 32767.0f; }
                else if (y < -32768.0f) { y = -32768.0f; }
                samples[i] = (short) y;
            }
        }
    }

    public static int rate() { return RATE; }

    private JawnWakeWord() { }
}
