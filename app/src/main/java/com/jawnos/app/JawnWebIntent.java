package com.jawnos.app;

import java.util.ArrayList;
import java.util.List;

/**
 * The pure decision for a page-initiated intent, kept free of Android types so
 * a plain JVM can test it (JawnWebIntentTest).
 *
 * The web engine's Android host does not implement its own Activity intents:
 * it asks the app's Java shell. These are the rules the shell applies before
 * it touches the platform:
 *
 *  - a notification destination is kept only when it stays inside the house
 *    Manager (the engine already drops anything else; the shell is the second
 *    gate);
 *  - a permission prompt's answer is a stored Allow/Deny for one origin and
 *    one capability, never a Prompt (the engine refuses Prompt as an answer);
 *  - a refused file picker leaves the input untouched, and a pick's names are
 *    handed over joined with the unit separator the JNI callback uses;
 *  - the display density Android reports is expressed in ten-thousandths
 *    (DisplayMetrics.densityDoc = density * 10000) so the JNI call passes an
 *    integer.
 */
public final class JawnWebIntent {

    /** The ASCII unit separator the JNI bridge joins arguments and file names with. */
    public static final char UNIT_SEPARATOR = 0x1f;

    private JawnWebIntent() {
    }

    /** The house Manager origin path gate: a notice tap destination must stay
     *  under /manager (never another scheme, host or absolute path). */
    public static boolean houseDestination(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        if (trimmed.equals("/manager") || trimmed.startsWith("/manager/")
                || trimmed.startsWith("/manager?")) {
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c < 0x20 || c == 0x7f || Character.isWhitespace(c)) return false;
            }
            // A dot-dot segment escapes the Manager tree even on the same host.
            String path = trimmed;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            for (String segment : path.split("/")) {
                if (segment.equals("..") || segment.equals(".")) return false;
            }
            return true;
        }
        return false;
    }

    /** Join picked file display names for the JNI result call. */
    public static String joinPicks(List<String> names) {
        if (names == null || names.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            if (name == null || name.isEmpty()) continue;
            if (out.length() > 0) out.append(UNIT_SEPARATOR);
            out.append(name.replace(UNIT_SEPARATOR, ' '));
        }
        return out.toString();
    }

    /** Split a joined argument string back into values (the bridge transport's shape). */
    public static List<String> splitArgs(String joined) {
        List<String> out = new ArrayList<>();
        if (joined == null || joined.isEmpty()) return out;
        int start = 0;
        for (int i = 0; i < joined.length(); i++) {
            if (joined.charAt(i) == UNIT_SEPARATOR) {
                out.add(joined.substring(start, i));
                start = i + 1;
            }
        }
        out.add(joined.substring(start));
        return out;
    }

    /** DisplayMetrics.density in ten-thousandths for the JNI set_display call. */
    public static int densityE4(float density) {
        if (!(density > 0f) || Float.isNaN(density) || Float.isInfinite(density)) return 10000;
        long scaled = Math.round(density * 10000.0f);
        if (scaled < 1) scaled = 1;
        if (scaled > 100000) scaled = 100000;
        return (int) scaled;
    }

    /** The engine lifecycle code for an Activity callback, or -1 for none. */
    public static int lifecycleEvent(boolean resumed, boolean stopped, boolean destroyed) {
        if (destroyed) return 3;
        if (stopped) return 2;
        if (resumed) return 1;
        return 0;
    }

    /** Whether the engine's back result means the activity should finish. */
    public static boolean backShouldExit(int outcome) {
        return outcome == 0;
    }

    /** Whether the engine's back result means the soft keyboard was hidden. */
    public static boolean backHidKeyboard(int outcome) {
        return outcome == 1;
    }
}
