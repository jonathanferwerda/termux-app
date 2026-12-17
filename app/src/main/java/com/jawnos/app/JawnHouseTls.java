package com.jawnos.app;

import android.content.Context;
import android.net.http.SslCertificate;
import android.net.http.SslError;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URL;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The identity of the house on the wire.
 *
 * <p>The house serves its own certificate ({@code server/fullchain.pem}, or the
 * peer leaf in {@code server/peer-fullchain.pem}). The app and jawn share one
 * UID, so those files are readable here. They are the pin: a manager call on a
 * configured domain accepts only a leaf that byte-for-byte matches one of them.
 * No certificate file means the platform CA store is used - never a trust-all
 * manager, so a host with no pin fails closed.
 *
 * <p>Loopback is different: it is this same machine, and its certificate is the
 * same house leaf. It keeps the permissive manager the app has always used,
 * because there is no network to impersonate and a bootstrapping house may not
 * have written the leaf yet.
 *
 * <p>Deliberately free of JawnOS types except {@link JawnLauncher#getJawnDirPath}
 * so the pure decisions ({@link #isLoopbackHost}, {@link #matchesDer},
 * {@link #sha256Hex}) run on a plain JVM (JawnHouseTlsTest).
 */
final class JawnHouseTls {

    private static final Object LOCK = new Object();
    private static List<byte[]> pins = Collections.emptyList();
    private static long pinsStamp = Long.MIN_VALUE;

    /** Loopback only: no network identity to check. */
    private static final X509TrustManager LOOPBACK = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };

    private JawnHouseTls() {
    }

    /** True for a host that is this same machine. */
    static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1") || h.equals("localhost")
            || h.equals("::1") || h.equals("[::1]");
    }

    /** Two DER blobs are the same certificate. */
    static boolean matchesDer(byte[] leaf, byte[] pinned) {
        return leaf != null && pinned != null && MessageDigest.isEqual(leaf, pinned);
    }

    /** Lower-case SHA-256, for diagnostics and tests. */
    static String sha256Hex(byte[] data) {
        if (data == null) return "";
        try {
            StringBuilder out = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
                out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return out.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** The pinned leaves, refreshed when either file changes. */
    static List<byte[]> pins(Context context) {
        File dir = new File(JawnLauncher.getJawnDirPath(context), "server");
        File full = new File(dir, "fullchain.pem");
        File peer = new File(dir, "peer-fullchain.pem");
        long stamp = stamp(full, peer);
        synchronized (LOCK) {
            if (stamp == pinsStamp) return pins;
            List<byte[]> next = new ArrayList<>();
            readPins(full, next);
            readPins(peer, next);
            pins = next;
            pinsStamp = stamp;
            return pins;
        }
    }

    /**
     * A trust manager that accepts only a pinned leaf, or null when no
     * certificate is readable (the caller then uses the platform CA store).
     */
    static X509TrustManager trustManager(Context context) {
        final List<byte[]> wanted = pins(context);
        if (wanted.isEmpty()) return null;
        return new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("the house presents no client certificates");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("no server certificate");
                }
                X509Certificate leaf = chain[0];
                leaf.checkValidity();
                try {
                    byte[] der = leaf.getEncoded();
                    for (byte[] pin : wanted) {
                        if (matchesDer(der, pin)) return;
                    }
                } catch (CertificateEncodingException e) {
                    throw new CertificateException("unreadable server certificate", e);
                }
                throw new CertificateException("not the house certificate");
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
    }

    /** True when {@code leaf} is one of the pinned house leaves and is current. */
    static boolean accepts(Context context, X509Certificate leaf) {
        if (leaf == null) return false;
        try {
            leaf.checkValidity();
            byte[] der = leaf.getEncoded();
            for (byte[] pin : pins(context)) {
                if (matchesDer(der, pin)) return true;
            }
        } catch (Throwable ignored) {
            // an unreadable or expired certificate is not the house
        }
        return false;
    }

    /** The WebView's form of the same check. */
    static boolean accepts(Context context, SslCertificate cert) {
        return cert != null && accepts(context, cert.getX509Certificate());
    }

    /** True when an SSL error on {@code url} is the house's own certificate. */
    static boolean shouldProceed(Context context, String url, SslError error) {
        String host = JawnWebUrl.hostOf(url);
        if (isLoopbackHost(host)) return true;
        return error != null && accepts(context, error.getCertificate());
    }

    /**
     * Apply the house identity to one HTTPS connection. Loopback keeps the
     * existing permissive manager; a real host pins the leaf; no pin at all
     * leaves the platform trust store and default hostname verifier in place.
     */
    static void apply(HttpsURLConnection conn, Context context, String host) {
        if (conn == null) return;
        try {
            if (isLoopbackHost(host)) {
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, new TrustManager[] { LOOPBACK }, new SecureRandom());
                conn.setSSLSocketFactory(sc.getSocketFactory());
                conn.setHostnameVerifier((h, s) -> isLoopbackHost(h));
                return;
            }
            X509TrustManager pinned = trustManager(context);
            if (pinned != null) {
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, new TrustManager[] { pinned }, new SecureRandom());
                conn.setSSLSocketFactory(sc.getSocketFactory());
                conn.setHostnameVerifier((h, s) -> h != null && h.equalsIgnoreCase(host));
            }
        } catch (Throwable ignored) {
            // the platform stack is the safe fallback; never install trust-all
        }
    }

    /** Convenience for a connection whose URL is already built. */
    static void apply(HttpsURLConnection conn, Context context) {
        apply(conn, context, conn == null || conn.getURL() == null ? "" : conn.getURL().getHost());
    }

    private static long stamp(File... files) {
        long s = 17L;
        for (File f : files) {
            s = s * 31L + (f != null && f.isFile() ? (f.lastModified() ^ f.length()) : -1L);
        }
        return s;
    }

    private static void readPins(File file, List<byte[]> out) {
        if (file == null || !file.isFile()) return;
        try (InputStream in = new FileInputStream(file)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (Certificate c : cf.generateCertificates(in)) {
                if (c instanceof X509Certificate) out.add(c.getEncoded());
            }
        } catch (Throwable ignored) {
            // an unreadable file simply contributes no pin
        }
    }
}
