package com.jawnos.app;

import android.content.Context;
import android.graphics.Rect;
import android.net.Uri;
import android.util.Log;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.MlKitException;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * On-device OCR: Play services' ML Kit text recognition over one image file.
 *
 * The bridge calls this on its own worker thread, so a slow read blocks only
 * that call. Nothing leaves the phone and nothing is written; the recognised
 * text goes back to the caller in the answer and is never logged.
 *
 * The model is the unbundled one ({@code play-services-mlkit-text-recognition}),
 * so the first call on a fresh device can find it not yet downloaded. ML Kit
 * answers that with {@code MlKitException} code 14 and a "waiting for the ...
 * module to be downloaded" message; it is reported as
 * {@code {error:"model_downloading"}} and the next call succeeds once Play
 * services has fetched it. A device without Play services (or below the
 * library's minimum) answers {@code {error:"play_services_unavailable"}}.
 */
public final class JawnOcr {

    private static final String LOG_TAG = "JawnOcr";

    /** The bridge already caps payloads; keep OCR text inside the same budget. */
    private static final int MAX_TEXT_CHARS = 100 * 1024;

    /** A screenshot or tag reads in well under a second; 15 s leaves room for
     *  the model's first-run initialisation without stalling a client. */
    private static final long TIMEOUT_SECONDS = 15;

    private JawnOcr() {
    }

    /** Recognise the text in one image file, as an answer-shaped JSON object. */
    public static JSONObject recognize(Context context, String path) {
        if (path == null || path.isEmpty()) return failure("no_path");
        File file = new File(path);
        if (!file.isFile()) return failure("not_found");
        if (!playServicesAvailable(context)) return failure("play_services_unavailable");

        TextRecognizer recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        try {
            InputImage image = InputImage.fromFilePath(context, Uri.fromFile(file));
            Text text = Tasks.await(recognizer.process(image), TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return success(text);
        } catch (TimeoutException e) {
            return failure("timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure("interrupted");
        } catch (ExecutionException e) {
            return fromException(e.getCause());
        } catch (Throwable t) {
            // IOException from decoding, a bad file, or an ML Kit failure we
            // have no specific answer for. Never log the image or its text.
            Log.w(LOG_TAG, "ocr failed: " + t.getClass().getSimpleName());
            return failure("could_not_read_image");
        } finally {
            try {
                recognizer.close();
            } catch (Throwable ignored) {
                // closing a client that never initialised is harmless
            }
        }
    }

    private static JSONObject success(Text text) {
        try {
            JSONObject result = new JSONObject();
            result.put("ok", true);

            String full = text == null ? "" : text.getText();
            if (full == null) full = "";
            boolean truncated = full.length() > MAX_TEXT_CHARS;
            result.put("text", truncated ? full.substring(0, MAX_TEXT_CHARS) : full);
            result.put("truncated", truncated);

            JSONArray blocks = new JSONArray();
            int lineCount = 0;
            List<Text.TextBlock> found = text == null ? null : text.getTextBlocks();
            if (found != null) {
                for (Text.TextBlock block : found) {
                    JSONObject row = new JSONObject();
                    row.put("text", block.getText());

                    JSONArray lines = new JSONArray();
                    List<Text.Line> blockLines = block.getLines();
                    if (blockLines != null) {
                        for (Text.Line line : blockLines) {
                            lines.put(line.getText());
                            lineCount++;
                        }
                    }
                    row.put("lines", lines);
                    row.put("bounding_box", box(block.getBoundingBox()));
                    blocks.put(row);
                }
            }
            result.put("blocks", blocks);
            result.put("line_count", lineCount);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "ocr result could not be shaped");
            return failure("could_not_read_image");
        }
    }

    /** A rect as plain JSON; ML Kit omits it when a block has no geometry. */
    private static JSONObject box(Rect rect) throws org.json.JSONException {
        JSONObject box = new JSONObject();
        box.put("left", rect == null ? 0 : rect.left);
        box.put("top", rect == null ? 0 : rect.top);
        box.put("right", rect == null ? 0 : rect.right);
        box.put("bottom", rect == null ? 0 : rect.bottom);
        return box;
    }

    /**
     * Turn an ML Kit failure into an answer. Code 14 (UNAVAILABLE) is the
     * unbundled model not yet downloaded; 5 (NOT_FOUND) can mean the same on
     * some Play services versions. Anything else is a plain failure, with the
     * numeric code kept for diagnosis.
     */
    private static JSONObject fromException(Throwable cause) {
        int code = -1;
        String message = "";
        if (cause instanceof MlKitException) {
            code = ((MlKitException) cause).getErrorCode();
            message = String.valueOf(cause.getMessage());
        }
        if (code == MlKitException.UNAVAILABLE
                || (code == MlKitException.NOT_FOUND && message.toLowerCase().contains("download"))) {
            return failure("model_downloading");
        }
        if (code == MlKitException.NOT_ENOUGH_SPACE) return failure("model_download_failed");
        if (code == MlKitException.DEADLINE_EXCEEDED) return failure("timeout");
        Log.w(LOG_TAG, "ocr failed: " + (cause == null ? "unknown" : cause.getClass().getSimpleName())
                + " code=" + code);
        JSONObject answer = failure("could_not_read_image");
        if (code >= 0) {
            try {
                answer.put("mlkit_code", code);
            } catch (Throwable ignored) {
            }
        }
        return answer;
    }

    static JSONObject failure(String error) {
        JSONObject answer = new JSONObject();
        try {
            answer.put("ok", false);
            answer.put("error", error);
        } catch (Throwable ignored) {
            // JSONObject.put(String, Object) does not throw for these values
        }
        return answer;
    }

    private static boolean playServicesAvailable(Context context) {
        try {
            return GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
                    == ConnectionResult.SUCCESS;
        } catch (Throwable t) {
            return false;
        }
    }
}
