package com.jawnos.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The WRITE_SECURE_SETTINGS whitelist and value normalisation, on a plain JVM.
 *
 * Run: perl scripts/t/sensors.t   (or ./gradlew :app:testDebugUnitTest)
 */
public class JawnSecureSettingsTest {

    @Test public void theTableNamesEveryProfileSetting() {
        assertEquals("system", JawnSecureSettings.entry("brightness").namespace);
        assertEquals("screen_brightness", JawnSecureSettings.entry("brightness").key);
        assertEquals("system", JawnSecureSettings.entry("adaptive_brightness").namespace);
        assertEquals("screen_brightness_mode", JawnSecureSettings.entry("adaptive_brightness").key);
        assertEquals("secure", JawnSecureSettings.entry("refresh_rate").namespace);
        assertEquals("peak_refresh_rate", JawnSecureSettings.entry("refresh_rate").key);
        assertEquals("ui_night_mode", JawnSecureSettings.entry("dark_mode").key);
        assertEquals("low_power", JawnSecureSettings.entry("battery_saver").key);
        assertEquals("global", JawnSecureSettings.entry("private_dns_mode").namespace);
        assertEquals("private_dns_mode", JawnSecureSettings.entry("private_dns_mode").key);
        assertEquals("private_dns_specifier", JawnSecureSettings.entry("private_dns_hostname").key);
    }

    @Test public void unknownSettingsAreRefused() {
        assertNull(JawnSecureSettings.entry(null));
        assertNull(JawnSecureSettings.entry(""));
        assertNull(JawnSecureSettings.entry("adb_enabled"));
        assertNull(JawnSecureSettings.entry("screen_brightness"));
        assertNotNull(JawnSecureSettings.entry(" brightness "));
    }

    @Test public void refreshRateModesMapToThePanel() {
        assertEquals("auto", JawnSecureSettings.refreshRateMode("Auto"));
        assertEquals("standard", JawnSecureSettings.refreshRateMode("STANDARD"));
        assertEquals("high", JawnSecureSettings.refreshRateMode(" high "));
        assertEquals("", JawnSecureSettings.refreshRateMode("120"));
        assertEquals(0.0f, JawnSecureSettings.refreshRatePeak("auto", 120.0f), 0.001f);
        assertEquals(60.0f, JawnSecureSettings.refreshRatePeak("standard", 120.0f), 0.001f);
        assertEquals(120.0f, JawnSecureSettings.refreshRatePeak("high", 120.0f), 0.001f);
        assertEquals("auto", JawnSecureSettings.refreshRateModeFor(0.0f, 120.0f));
        assertEquals("high", JawnSecureSettings.refreshRateModeFor(120.0f, 120.0f));
        assertEquals("standard", JawnSecureSettings.refreshRateModeFor(60.0f, 120.0f));
    }

    @Test public void brightnessIsClampedAndScaled() {
        assertEquals(0, JawnSecureSettings.clampBrightness(-20));
        assertEquals(100, JawnSecureSettings.clampBrightness(140));
        assertEquals(55, JawnSecureSettings.clampBrightness(55));
        assertEquals(0, JawnSecureSettings.brightnessRaw(0));
        assertEquals(255, JawnSecureSettings.brightnessRaw(100));
        assertEquals(140, JawnSecureSettings.brightnessRaw(55));
        assertEquals(100, JawnSecureSettings.brightnessPercent(255));
        assertEquals(55, JawnSecureSettings.brightnessPercent(140));
        assertEquals(0, JawnSecureSettings.brightnessPercent(-1));
    }

    @Test public void adaptiveBrightnessUsesYesAndNo() {
        assertEquals("yes", JawnSecureSettings.adaptiveBrightnessValue(true));
        assertEquals("no", JawnSecureSettings.adaptiveBrightnessValue(false));
        assertTrue(JawnSecureSettings.adaptiveBrightnessFrom("1"));
        assertTrue(JawnSecureSettings.adaptiveBrightnessFrom("yes"));
        assertFalse(JawnSecureSettings.adaptiveBrightnessFrom("0"));
        assertFalse(JawnSecureSettings.adaptiveBrightnessFrom(null));
    }

    @Test public void darkModeUsesYesAndNo() {
        assertEquals("yes", JawnSecureSettings.darkModeValue(true));
        assertEquals("no", JawnSecureSettings.darkModeValue(false));
        assertTrue(JawnSecureSettings.darkModeFrom("yes"));
        assertTrue(JawnSecureSettings.darkModeFrom("2"));
        assertFalse(JawnSecureSettings.darkModeFrom("no"));
        assertFalse(JawnSecureSettings.darkModeFrom(null));
    }

    @Test public void privateDnsModesAndHostnames() {
        assertEquals("off", JawnSecureSettings.privateDnsMode("OFF"));
        assertEquals("opportunistic", JawnSecureSettings.privateDnsMode("opportunistic"));
        assertEquals("hostname", JawnSecureSettings.privateDnsMode("hostname"));
        assertEquals("", JawnSecureSettings.privateDnsMode("automatic"));
        assertEquals("", JawnSecureSettings.privateDnsMode(null));
        assertTrue(JawnSecureSettings.privateDnsHostnameValid("dns.quad9.net"));
        assertTrue(JawnSecureSettings.privateDnsHostnameValid("one.one.one.one"));
        assertFalse(JawnSecureSettings.privateDnsHostnameValid("localhost"));
        assertFalse(JawnSecureSettings.privateDnsHostnameValid("1.1.1.1"));
        assertFalse(JawnSecureSettings.privateDnsHostnameValid("https://dns.quad9.net/dns-query"));
        assertFalse(JawnSecureSettings.privateDnsHostnameValid("-bad.example"));
        assertFalse(JawnSecureSettings.privateDnsHostnameValid("bad..example"));
        assertFalse(JawnSecureSettings.privateDnsHostnameValid(null));
    }
}
