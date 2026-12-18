package com.jawnos.app;

import android.text.InputType;

/**
 * The editor facts the input method reads without touching the platform.
 *
 * <p>Kept pure so scripts/t/sensors.t can run it on a plain JVM, the same way
 * JawnSensors and JawnWebUrl are (see AGENTS.md).
 */
public final class JawnImeFields {

    private JawnImeFields() { }

    /**
     * Whether the editor is a URL/URI field, so the keyboard can show the URL
     * row ({@code /}, {@code www.}, Go) in place of the calculator and hide
     * keys. A browser's address bar reports TYPE_TEXT_VARIATION_URI.
     */
    public static boolean isUrlVariation(int inputType) {
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        return cls == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_URI;
    }
}
