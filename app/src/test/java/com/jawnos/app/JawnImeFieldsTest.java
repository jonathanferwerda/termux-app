package com.jawnos.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.text.InputType;

import org.junit.Test;

/**
 * The URL gate the input method reports to the keyboard page. Runs on a plain
 * JVM: it touches only JawnImeFields's static helper and the compile-time
 * InputType constants, never a platform method (see scripts/t/sensors.t).
 */
public class JawnImeFieldsTest {

    @Test
    public void urlVariationIsRecognised() {
        assertTrue(JawnImeFields.isUrlVariation(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
    }

    @Test
    public void otherTextVariationsAreNotUrl() {
        assertFalse(JawnImeFields.isUrlVariation(InputType.TYPE_CLASS_TEXT));
        assertFalse(JawnImeFields.isUrlVariation(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS));
        assertFalse(JawnImeFields.isUrlVariation(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertFalse(JawnImeFields.isUrlVariation(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT));
    }

    @Test
    public void nonTextClassesAreNotUrl() {
        assertFalse(JawnImeFields.isUrlVariation(InputType.TYPE_CLASS_NUMBER));
        assertFalse(JawnImeFields.isUrlVariation(InputType.TYPE_CLASS_PHONE));
        assertFalse(JawnImeFields.isUrlVariation(0));
    }
}
