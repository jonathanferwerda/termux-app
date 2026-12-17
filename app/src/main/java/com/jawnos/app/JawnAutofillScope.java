package com.jawnos.app;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Whether a caller-reported web domain may be used as a site origin.
 *
 * The Autofill framework hands the service a bare domain from the view
 * structure, but Android does not check it: any installed app can set one on a
 * fake password form. The manager matches a saved login by origin alone, so a
 * domain is passed on only when the calling package is one of the browsers the
 * manager trusts with an origin (its %credential_browser_app allowlist).
 * Otherwise the screen stays scoped by its package, never by a domain the app
 * made up.
 *
 * This class is deliberately free of Android and JawnOS types so it runs on a
 * plain JVM (JawnAutofillScopeTest).
 */
final class JawnAutofillScope {

    /** The manager's %credential_browser_app, lower-case. */
    private static final Set<String> BROWSERS = new HashSet<>(Arrays.asList(
        "com.android.chrome", "com.brave.browser", "com.microsoft.emmx",
        "org.mozilla.firefox", "com.sec.android.app.sbrowser", "com.opera.browser",
        "com.opera.mini.native", "com.duckduckgo.mobile.android",
        "com.vivaldi.browser", "com.ecosia.android"));

    private JawnAutofillScope() {
    }

    /** True when {@code pkg} is a browser the manager trusts with an origin.
     *  The comparison is case-insensitive. */
    static boolean isBrowser(String pkg) {
        return pkg != null && BROWSERS.contains(pkg.toLowerCase(Locale.ROOT));
    }

    /** The origin to send for a package and the web domain it reported: the
     *  trimmed domain for a browser, or "" when the package is not one, the
     *  domain is empty, or it holds whitespace or a control character. The
     *  framework supplies a bare domain, so no scheme or path is parsed here.
     *  ISO controls are checked before any trimming: trim() drops a trailing
     *  NUL, which must still be refused. */
    static String originFor(String pkg, String webDomain) {
        if (!isBrowser(pkg) || webDomain == null) { return ""; }
        for (int i = 0; i < webDomain.length(); i++) {
            if (Character.isISOControl(webDomain.charAt(i))) { return ""; }
        }
        String domain = webDomain.trim();
        if (domain.isEmpty()) { return ""; }
        for (int i = 0; i < domain.length(); i++) {
            if (Character.isWhitespace(domain.charAt(i))) { return ""; }
        }
        return domain;
    }
}
