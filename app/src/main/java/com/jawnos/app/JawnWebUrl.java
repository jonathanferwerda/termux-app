package com.jawnos.app;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Which URLs the app's WebView, and its notifications, may open.
 *
 * The WebView carries every native bridge (SMS, contacts, camera, location,
 * admin, VPN, and the rest). The exported launcher alias can hand it an
 * EXTRA_URL from any installed app, so a URL is trusted only when it is an
 * http(s) URL on a host the house actually answers on: the configured domain,
 * the manager host (loopback or that domain), or loopback itself. Everything
 * else - javascript:, data:, file:, intent:, a protocol-relative //host, a
 * userinfo trick such as https://house@evil, or any other host - is rejected.
 *
 * This class is deliberately free of Android and JawnOS types so it runs on a
 * plain JVM (JawnWebUrlTest). The device's own trusted hosts are supplied by
 * {@link JawnWebGuard}; the host is always taken from the URL string here, never
 * from a URL the caller already derived trust from.
 */
public final class JawnWebUrl {

    /** Loopback, in every spelling a URL authority may use. */
    public static final Set<String> LOOPBACK_HOSTS;

    static {
        Set<String> hosts = new LinkedHashSet<>();
        hosts.add("127.0.0.1");
        hosts.add("localhost");
        hosts.add("::1");
        hosts.add("[::1]");
        LOOPBACK_HOSTS = Collections.unmodifiableSet(hosts);
    }

    private JawnWebUrl() {
    }

    /** True when {@code url} is an http(s) URL whose host is one of
     *  {@code trustedHosts}. */
    public static boolean allowed(String url, Collection<String> trustedHosts) {
        String host = hostOf(url);
        if (host.isEmpty() || trustedHosts == null) return false;
        for (String trusted : trustedHosts) {
            if (trusted != null && host.equals(trusted.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /** The lower-case host of an http(s) URL, or "" when the string is not one.
     *  Rejects a missing or other scheme, a protocol-relative //host, any
     *  userinfo (user@host), a malformed authority and an unbracketed IPv6
     *  literal - so a caller cannot dress a host up to slip past
     *  {@link #allowed}. */
    public static String hostOf(String url) {
        if (url == null) return "";
        String s = url.trim();
        int schemeEnd = s.indexOf("://");
        if (schemeEnd <= 0) return "";  // no scheme, or //host
        String scheme = s.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return "";
        String rest = s.substring(schemeEnd + 3);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = rest.substring(0, end);
        if (authority.isEmpty()) return "";
        // Backslash and whitespace are not part of an authority; a browser may
        // read them as a delimiter, so reject rather than guess.
        if (authority.indexOf('\\') >= 0 || authority.indexOf(' ') >= 0
                || authority.indexOf('\t') >= 0) return "";
        // Any userinfo hides the real host behind "@"; reject it outright.
        if (authority.indexOf('@') >= 0) return "";

        String host;
        String port;
        if (authority.charAt(0) == '[') {
            int close = authority.indexOf(']');
            if (close < 0) return "";
            host = authority.substring(0, close + 1);
            String after = authority.substring(close + 1);
            if (!after.isEmpty() && after.charAt(0) != ':') return "";
            port = after.isEmpty() ? "" : after.substring(1);
        } else {
            int colon = authority.indexOf(':');
            if (colon >= 0) {
                host = authority.substring(0, colon);
                // A second colon is an unbracketed IPv6 literal, not host:port.
                if (host.indexOf(':') >= 0) return "";
                port = authority.substring(colon + 1);
            } else {
                host = authority;
                port = "";
            }
        }
        if (host.isEmpty()) return "";
        if (!port.isEmpty() && !isPort(port)) return "";
        return host.toLowerCase(Locale.ROOT);
    }

    private static boolean isPort(String port) {
        if (port.length() > 5) return false;
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }
}
