package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The pure gate in front of the Autofill service's origin. Runs on a plain JVM:
 * it touches only JawnAutofillScope's static helpers and never a platform
 * method (see scripts/t/sensors.t).
 */
public class JawnAutofillScopeTest {

    @Test
    public void browserDomainBecomesOrigin() {
        assertEquals("bank.example", JawnAutofillScope.originFor("com.android.chrome", "bank.example"));
        assertEquals("bank.example", JawnAutofillScope.originFor("org.mozilla.firefox", "bank.example"));
        assertEquals("bank.example", JawnAutofillScope.originFor("com.sec.android.app.sbrowser", "bank.example"));
    }

    @Test
    public void nonBrowserDomainIsNotAnOrigin() {
        assertEquals("", JawnAutofillScope.originFor("com.example.app", "bank.example"));
        assertEquals("", JawnAutofillScope.originFor("com.evil.fake", "bank.example"));
        assertFalse(JawnAutofillScope.isBrowser("com.example.app"));
    }

    @Test
    public void browserWithoutDomainHasNoOrigin() {
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", ""));
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", null));
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", "   "));
    }

    @Test
    public void packageMatchIsCaseInsensitive() {
        assertTrue(JawnAutofillScope.isBrowser("COM.ANDROID.CHROME"));
        assertTrue(JawnAutofillScope.isBrowser("Org.Mozilla.Firefox"));
        assertEquals("bank.example", JawnAutofillScope.originFor("COM.ANDROID.CHROME", " bank.example "));
    }

    @Test
    public void nullBrowserIsNotABrowser() {
        assertFalse(JawnAutofillScope.isBrowser(null));
        assertEquals("", JawnAutofillScope.originFor(null, "bank.example"));
    }

    @Test
    public void whitespaceAndControlCharactersAreRejected() {
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", "bank example"));
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", "bank\texample"));
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", "bank.example\nx"));
        assertEquals("", JawnAutofillScope.originFor("com.android.chrome", "bank.example\u0000"));
    }
}
