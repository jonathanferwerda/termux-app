package com.jawnos.app;

import java.net.URLEncoder;
import java.util.Locale;

/**
 * Pure logic for the "thejawn" extension on the phone: the capture/action
 * form bodies, suggestion and thread URLs, the context form, and the saved
 * confirmation wording.
 *
 * <p>Kept off Android so scripts/t/sensors.t can pin it on a plain JVM.
 */
public final class JawnThejawn {

    private JawnThejawn() { }

    /** Native strings go through T so a catalog can be wired in one place. */
    public static String T(String text) {
        return text == null ? "" : text;
    }

    /** Strip a data:image/...;base64, prefix; raw base64 passes through trimmed. */
    public static String stripDataUri(String value) {
        if (value == null) { return ""; }
        String s = value.trim();
        if (s.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = s.indexOf(',');
            if (comma >= 0) {
                String head = s.substring(0, comma).toLowerCase(Locale.ROOT);
                if (head.contains(";base64")) {
                    return s.substring(comma + 1).trim();
                }
            }
        }
        return s;
    }

    public static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        }
        catch (Throwable ignored) {
            return "";
        }
    }

    private static void append(StringBuilder body, String key, String value) {
        if (value == null || value.isEmpty()) { return; }
        if (body.length() > 0) { body.append('&'); }
        body.append(key).append('=').append(urlEncode(value));
    }

    /**
     * POST /manager/sound/wake/look form body. Text wins when both are
     * supplied; the image is normalised to raw base64. Shape and question
     * ride only when non-empty.
     */
    public static String lookBody(String op, String text, String image,
            String shape, String question) {
        StringBuilder body = new StringBuilder();
        append(body, "op", op == null || op.isEmpty() ? "capture" : op);
        String t = text == null ? "" : text;
        if (!t.isEmpty()) {
            append(body, "text", t);
        }
        else {
            String img = stripDataUri(image);
            if (!img.isEmpty()) { append(body, "image", img); }
        }
        if (shape != null && !shape.trim().isEmpty()) {
            append(body, "shape", shape.trim());
        }
        if (question != null && !question.trim().isEmpty()) {
            append(body, "question", question.trim());
        }
        return body.toString();
    }

    /** POST /manager/thejawn/capture/save body: image, optional app and shape. */
    public static String captureSaveBody(String image, String app, String shape) {
        StringBuilder body = new StringBuilder();
        append(body, "image", stripDataUri(image));
        String target = app == null ? "" : app.trim();
        if (!target.isEmpty()) { append(body, "app", target); }
        if (shape != null && !shape.trim().isEmpty()) {
            append(body, "shape", shape.trim());
        }
        return body.toString();
    }

    public static String suggestPath(String q, int limit) {
        int lim = limit < 1 ? 6 : (limit > 8 ? 8 : limit);
        return "/manager/thejawn/apps/suggest?q=" + urlEncode(q == null ? "" : q.trim())
            + "&limit=" + lim;
    }

    public static String threadPath(int limit, String character) {
        int lim = limit < 1 ? 6 : (limit > 20 ? 20 : limit);
        String path = "/manager/thejawn/thread?limit=" + lim;
        if (character != null && !character.trim().isEmpty()) {
            path += "&character=" + urlEncode(character.trim());
        }
        return path;
    }

    /** The app key shape unformat_name uses, for the context route. */
    public static String appKey(String label) {
        if (label == null) { return ""; }
        String s = label.replaceAll("[\\x00-\\x1f\\x7f]+", "");
        s = s.toLowerCase(Locale.ROOT).trim();
        s = s.replaceAll("\\s+", "_");
        s = s.replaceAll("_+", "_");
        s = s.replaceAll("^_+|_+$", "");
        return s;
    }

    /** POST /manager/thejawn/context body: context JSON plus flat fields. */
    public static String contextBody(String contextJson, String app, String label,
            String packageName, String title, String url, String selection,
            String text, String character) {
        StringBuilder body = new StringBuilder();
        append(body, "context", contextJson == null ? "" : contextJson);
        append(body, "app", app == null ? "" : app.trim());
        append(body, "label", label == null ? "" : label.trim());
        append(body, "package", packageName == null ? "" : packageName.trim());
        append(body, "title", title == null ? "" : title.trim());
        append(body, "url", url == null ? "" : url.trim());
        append(body, "selection", selection == null ? "" : selection);
        append(body, "text", text == null ? "" : text);
        append(body, "character", character == null ? "" : character.trim());
        return body.toString();
    }

    /** Confirmation shown in the bubble after capture/save. */
    public static String savedConfirmation(boolean ok, String appName,
            boolean unclaimed, String error) {
        if (!ok) {
            String why = error == null ? "" : error.trim();
            return why.isEmpty() ? T("I could not save that.") : why;
        }
        String name = appName == null ? "" : appName.trim();
        if (unclaimed || name.isEmpty() || "camera".equalsIgnoreCase(name)) {
            name = T("Camera");
        }
        return T("Saved to") + " " + name + ".";
    }

    /** Interpret the JSON-encoded string result of evaluateJavascript for
     *  window.jawnosWebMeasureOpen(): the opener returns one of its status
     *  words, and anything unreadable is an error (not a success). */
    public static String webMeasureStatus(String raw) {
        if (raw == null) { return "empty"; }
        String s = raw.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) { return "empty"; }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        s = s.toLowerCase(Locale.ROOT);
        if (s.isEmpty() || "null".equals(s)) { return "empty"; }
        if ("clicked".equals(s) || "already".equals(s) || "opening".equals(s)
                || "no_web".equals(s) || "no_site".equals(s) || "missing".equals(s)
                || "error".equals(s)) {
            return s;
        }
        return "error";
    }

    /** The first URL in the accessibility title or text, for website context
     *  actions (the browser address bar usually carries it as visible text). */
    public static String firstUrl(String title, String text) {
        String found = findUrl(title);
        if (!found.isEmpty()) { return found; }
        return findUrl(text);
    }

    private static String findUrl(String value) {
        if (value == null || value.isEmpty()) { return ""; }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
            "https?://[^\\s\\\"'<>]+", java.util.regex.Pattern.CASE_INSENSITIVE)
            .matcher(value);
        while (m.find()) {
            String url = m.group();
            while (!url.isEmpty()) {
                char c = url.charAt(url.length() - 1);
                if (c == '.' || c == ',' || c == ';' || c == ')' || c == ']' || c == '}'
                        || c == '\'' || c == '"') {
                    url = url.substring(0, url.length() - 1);
                }
                else { break; }
            }
            if (url.length() > 8) { return url; }
        }
        return "";
    }

    /** Mark a native house request as the app's own XHR, so the manager's CSRF
     *  rule admits a cookie-authenticated POST the same way it admits the
     *  WebUI's jQuery calls. */
    public static void markNativeRequest(java.net.HttpURLConnection conn) {
        if (conn == null) { return; }
        try {
            conn.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        } catch (Throwable ignored) { }
    }

    /** The look margin around a drawn circle, in pixels, so letters near the
     *  edge of a phone-case-assisted circle are not cut off. */
    public static float circlePadPx(float density) {
        float d = density > 0f ? density : 1f;
        return 18f * d;
    }

    /** Expand a screen box by pad pixels, keeping min/max ordered. */
    public static float[] padBox(float minX, float minY, float maxX, float maxY,
            float pad) {
        if (minX > maxX) { float t = minX; minX = maxX; maxX = t; }
        if (minY > maxY) { float t = minY; minY = maxY; maxY = t; }
        float p = pad > 0f ? pad : 0f;
        return new float[]{ minX - p, minY - p, maxX + p, maxY + p };
    }

    /** Dilate a trail polygon about its box centre by pad pixels, so the black
     *  mask around the shape also leaves a margin for cut-off letters. */
    public static float[] padTrail(float[] trail, float minX, float minY,
            float maxX, float maxY, float pad) {
        if (trail == null || trail.length < 2) { return trail; }
        if (minX > maxX) { float t = minX; minX = maxX; maxX = t; }
        if (minY > maxY) { float t = minY; minY = maxY; maxY = t; }
        float p = pad > 0f ? pad : 0f;
        float[] out = new float[trail.length];
        float w = maxX - minX;
        float h = maxY - minY;
        if (p <= 0f || w < 1f || h < 1f) {
            System.arraycopy(trail, 0, out, 0, trail.length);
            return out;
        }
        float cx = (minX + maxX) / 2f;
        float cy = (minY + maxY) / 2f;
        float sx = (w + 2f * p) / w;
        float sy = (h + 2f * p) / h;
        for (int i = 0; i + 1 < trail.length; i += 2) {
            out[i] = cx + (trail[i] - cx) * sx;
            out[i + 1] = cy + (trail[i + 1] - cy) * sy;
        }
        return out;
    }

    /** True when the Web window's measure toggle was started or was already on. */
    public static boolean webMeasureOpened(String status) {
        return "clicked".equals(status) || "already".equals(status);
    }

    public static String truncate(String text, int max) {
        if (text == null) { return ""; }
        if (max < 1 || text.length() <= max) { return text; }
        return text.substring(0, max);
    }
}
