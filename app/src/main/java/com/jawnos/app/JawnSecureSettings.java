package com.jawnos.app;

import java.util.Locale;

/**
 * The pure part of the app's WRITE_SECURE_SETTINGS bridge: the phone settings
 * JawnOS profiles touch, each mapped to its Settings namespace and key, plus
 * the normalisation of the values a caller may pass.
 *
 * Kept free of platform calls so {@code JawnSecureSettingsTest} runs on a
 * plain JVM. {@code DeviceService} does the actual Settings reads/writes and
 * refuses with permission_denied when WRITE_SECURE_SETTINGS was not granted
 * (adb shell pm grant com.jawnos.app android.permission.WRITE_SECURE_SETTINGS).
 *
 * A name no table row knows is refused rather than passed through: the bridge
 * is a whitelist, not a general settings writer.
 */
final class JawnSecureSettings {

    private JawnSecureSettings() { }

    static final String NAMESPACE_SYSTEM = "system";
    static final String NAMESPACE_SECURE = "secure";
    static final String NAMESPACE_GLOBAL = "global";

    /** One setting the bridge may read and write. */
    static final class Entry {
        final String name;
        final String namespace;
        final String key;
        Entry(String name, String namespace, String key) {
            this.name = name;
            this.namespace = namespace;
            this.key = key;
        }
    }

    private static final Entry[] TABLE = {
        new Entry("refresh_rate", NAMESPACE_SECURE, "peak_refresh_rate"),
        new Entry("min_refresh_rate", NAMESPACE_SECURE, "min_refresh_rate"),
        new Entry("brightness", NAMESPACE_SYSTEM, "screen_brightness"),
        new Entry("adaptive_brightness", NAMESPACE_SYSTEM, "screen_brightness_mode"),
        new Entry("dark_mode", NAMESPACE_SECURE, "ui_night_mode"),
        new Entry("battery_saver", NAMESPACE_GLOBAL, "low_power"),
        new Entry("private_dns_mode", NAMESPACE_GLOBAL, "private_dns_mode"),
        new Entry("private_dns_hostname", NAMESPACE_GLOBAL, "private_dns_specifier"),
    };

    /** The whitelisted table entry for a bridge setting name, or null. */
    static Entry entry(String name) {
        if (name == null) return null;
        String clean = name.trim();
        for (Entry e : TABLE) {
            if (e.name.equals(clean)) return e;
        }
        return null;
    }

    /**
     * The refresh-rate mode a profile asks for, or "" when the caller left it
     * alone. "auto" restores the display's own choice (peak 0, min 0);
     * "standard" pins the peak at the standard 60 Hz; "high" raises the peak
     * to the panel's highest supported rate.
     */
    static String refreshRateMode(String mode) {
        if (mode == null) return "";
        String clean = mode.trim().toLowerCase(Locale.ROOT);
        if (clean.equals("auto") || clean.equals("standard") || clean.equals("high")) return clean;
        return "";
    }

    /** The peak rate in Hz to write for a mode (0 means the system default). */
    static float refreshRatePeak(String mode, float panelMaxHz) {
        String clean = refreshRateMode(mode);
        if (clean.equals("standard")) return 60.0f;
        if (clean.equals("high")) return panelMaxHz > 0 ? panelMaxHz : 60.0f;
        return 0.0f;
    }

    /** The readback mode for a stored peak rate and the panel's maximum. */
    static String refreshRateModeFor(float peakHz, float panelMaxHz) {
        if (peakHz <= 0) return "auto";
        if (panelMaxHz > 0 && peakHz >= panelMaxHz - 0.5f) return "high";
        return "standard";
    }

    /** Brightness as a percentage, clamped to 0..100. */
    static int clampBrightness(int percent) {
        if (percent < 0) return 0;
        if (percent > 100) return 100;
        return percent;
    }

    /** The Settings.System screen_brightness value (0..255) for a percent. */
    static int brightnessRaw(int percent) {
        int pct = clampBrightness(percent);
        return Math.round(pct * 255.0f / 100.0f);
    }

    /** The percentage for a stored screen_brightness value (0..255). */
    static int brightnessPercent(int raw) {
        if (raw <= 0) return 0;
        if (raw >= 255) return 100;
        return Math.round(raw * 100.0f / 255.0f);
    }

    /** Settings.System.screen_brightness_mode: "yes" for adaptive, "no" for manual. */
    static String adaptiveBrightnessValue(boolean on) {
        return on ? "yes" : "no";
    }

    /** Whether a stored screen_brightness_mode asks for adaptive brightness. */
    static boolean adaptiveBrightnessFrom(String value) {
        if (value == null) return false;
        String clean = value.trim().toLowerCase(Locale.ROOT);
        return clean.equals("yes") || clean.equals("1") || clean.equals("true") || clean.equals("on");
    }

    /** Settings.Secure.ui_night_mode: "yes" when the night filter is requested. */
    static String darkModeValue(boolean on) {
        return on ? "yes" : "no";
    }

    /** Whether a stored ui_night_mode value asks for dark mode. */
    static boolean darkModeFrom(String value) {
        if (value == null) return false;
        String clean = value.trim().toLowerCase(Locale.ROOT);
        return clean.equals("yes") || clean.equals("2") || clean.equals("true") || clean.equals("1");
    }

    /**
     * Settings.Global.private_dns_mode: "off", "opportunistic" or "hostname".
     * Empty means "leave it alone"; anything else is refused.
     */
    static String privateDnsMode(String mode) {
        if (mode == null) return "";
        String clean = mode.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) return "";
        if (clean.equals("off") || clean.equals("opportunistic") || clean.equals("hostname")) return clean;
        return "";
    }

    /**
     * A private DNS hostname: dot-separated labels, at least one dot, each
     * label 1..63 of letters, digits and hyphens and not starting or ending
     * with a hyphen. A DoT URL or an IP address is refused.
     */
    static boolean privateDnsHostnameValid(String host) {
        if (host == null) return false;
        String clean = host.trim();
        if (clean.isEmpty() || clean.length() > 253) return false;
        if (clean.endsWith(".")) clean = clean.substring(0, clean.length() - 1);
        String[] labels = clean.split("\\.", -1);
        if (labels.length < 2) return false;
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) return false;
            if (label.startsWith("-") || label.endsWith("-")) return false;
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-';
                if (!ok) return false;
            }
        }
        // All-numeric labels are an IPv4 literal, not a name.
        boolean numeric = true;
        for (String label : labels) {
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                if (c < '0' || c > '9') { numeric = false; break; }
            }
            if (!numeric) break;
        }
        return !numeric;
    }
}
