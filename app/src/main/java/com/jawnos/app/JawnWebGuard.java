package com.jawnos.app;

import android.content.Context;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The device's trusted WebView hosts, read from {@link JawnLauncher}, handed to
 * the pure {@link JawnWebUrl} decision.
 *
 * Kept separate from JawnWebUrl so that class stays free of Android and
 * JawnOS types and can be unit-tested on a plain JVM (JawnWebUrlTest).
 */
final class JawnWebGuard {

    private JawnWebGuard() {
    }

    /** Loopback, the configured domain, and the manager host (loopback or the
     *  domain) - nothing derived from an incoming URL. */
    static Set<String> trustedHosts(Context context) {
        Set<String> hosts = new LinkedHashSet<>(JawnWebUrl.LOOPBACK_HOSTS);
        try {
            String domain = JawnLauncher.getJawnDomain(context);
            if (domain != null && !domain.isEmpty()) {
                hosts.add(domain.toLowerCase(Locale.ROOT));
                String host = JawnWebUrl.hostOf("https://" + domain);
                if (!host.isEmpty()) hosts.add(host);
            }
        } catch (Throwable ignored) {
            // no config, no domain
        }
        try {
            String manager = JawnLauncher.getManagerUrl(context, JawnLauncher.getJawnPort(context));
            String host = JawnWebUrl.hostOf(manager);
            if (!host.isEmpty()) hosts.add(host);
        } catch (Throwable ignored) {
            // no config, no manager host
        }
        return hosts;
    }

    /** True when the app may load {@code url} in the bridged WebView. */
    static boolean allowed(Context context, String url) {
        return JawnWebUrl.allowed(url, trustedHosts(context));
    }
}
