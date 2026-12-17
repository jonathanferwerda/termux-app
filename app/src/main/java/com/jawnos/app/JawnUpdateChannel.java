package com.jawnos.app;

import java.util.regex.Pattern;

/**
 * Which staged APK filename a build's channel consumes.
 *
 * The stable and working products share an applicationId and version; only the
 * filename differs, so each build must read its own. A stable build (any
 * channel other than "working") reads
 * {@code jawnos-app-<versionCode>-<versionName>.apk}; the working build reads
 * {@code jawnos-working-<versionCode>-<versionName>.apk}. Keeping the prefix
 * here means neither can offer the other's APK.
 *
 * Pure - no Android, no BuildConfig - so it is unit-tested on a plain JVM
 * (JawnUpdateChannelTest).
 */
public final class JawnUpdateChannel {

    public static final String WORKING = "working";
    public static final String STABLE_PREFIX = "jawnos-app-";
    public static final String WORKING_PREFIX = "jawnos-working-";

    private JawnUpdateChannel() {
    }

    /** The APK-name prefix for a channel. Unknown/empty means stable. */
    public static String prefix(String channel) {
        return WORKING.equals(channel) ? WORKING_PREFIX : STABLE_PREFIX;
    }

    /** The anchored APK-name pattern for a channel. */
    public static Pattern pattern(String channel) {
        return Pattern.compile("^" + Pattern.quote(prefix(channel)) + "(\\d+)-(.+)\\.apk$");
    }
}
