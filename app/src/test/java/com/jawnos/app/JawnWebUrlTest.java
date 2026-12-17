package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The pure URL gate in front of the WebView and its notification content
 * intent. Runs on a plain JVM: it touches only JawnWebUrl's static helpers and
 * never a platform method (see scripts/t/sensors.t).
 */
public class JawnWebUrlTest {

    private static final String HOUSE = "house.example.test";

    private static Set<String> trusted() {
        Set<String> hosts = new LinkedHashSet<>(JawnWebUrl.LOOPBACK_HOSTS);
        hosts.add(HOUSE);
        return hosts;
    }

    @Test
    public void allowsHouseAndLoopbackOverHttpAndHttps() {
        Set<String> trusted = trusted();
        assertTrue(JawnWebUrl.allowed("https://house.example.test:3000/manager", trusted));
        assertTrue(JawnWebUrl.allowed("http://house.example.test/phone", trusted));
        assertTrue(JawnWebUrl.allowed("https://127.0.0.1:3000/manager", trusted));
        assertTrue(JawnWebUrl.allowed("http://localhost:3000/", trusted));
        assertTrue(JawnWebUrl.allowed("http://[::1]:3000/x", trusted));
    }

    @Test
    public void hostComparisonIsCaseInsensitive() {
        assertTrue(JawnWebUrl.allowed("HTTPS://HOUSE.EXAMPLE.TEST/manager", trusted()));
    }

    @Test
    public void rejectsScriptAndDataSchemes() {
        assertFalse(JawnWebUrl.allowed("javascript:alert(1)", trusted()));
        assertFalse(JawnWebUrl.allowed("javascript://house.example.test/%0aalert(1)", trusted()));
        assertFalse(JawnWebUrl.allowed("data:text/html,<script>alert(1)</script>", trusted()));
    }

    @Test
    public void rejectsFileAndIntentSchemes() {
        assertFalse(JawnWebUrl.allowed("file:///etc/passwd", trusted()));
        assertFalse(JawnWebUrl.allowed("file://house.example.test/x", trusted()));
        assertFalse(JawnWebUrl.allowed("intent://scan/#Intent;end", trusted()));
    }

    @Test
    public void rejectsProtocolRelativeAndUserInfo() {
        assertFalse(JawnWebUrl.allowed("//evil.example", trusted()));
        assertFalse(JawnWebUrl.allowed("https://house.example.test@evil.example/", trusted()));
        assertFalse(JawnWebUrl.allowed("https://evil.example@house.example.test/", trusted()));
    }

    @Test
    public void rejectsArbitraryHosts() {
        assertFalse(JawnWebUrl.allowed("https://evil.example/", trusted()));
        assertFalse(JawnWebUrl.allowed("https://127.0.0.1.evil.example/", trusted()));
        assertFalse(JawnWebUrl.allowed("https://house.example.test.evil.example/", trusted()));
        assertFalse(JawnWebUrl.allowed("https://house.example.test:notaport/", trusted()));
    }

    @Test
    public void rejectsEmptyAndMalformed() {
        assertFalse(JawnWebUrl.allowed(null, trusted()));
        assertFalse(JawnWebUrl.allowed("", trusted()));
        assertFalse(JawnWebUrl.allowed("house.example.test", trusted()));
        assertFalse(JawnWebUrl.allowed("https://", trusted()));
    }

    @Test
    public void hostOfReadsOnlyTheAuthority() {
        assertEquals("house.example.test", JawnWebUrl.hostOf("https://house.example.test:3000/a?b#c"));
        assertEquals("127.0.0.1", JawnWebUrl.hostOf("http://127.0.0.1:3000"));
        assertEquals("[::1]", JawnWebUrl.hostOf("http://[::1]:3000/x"));
        assertEquals("", JawnWebUrl.hostOf("javascript:alert(1)"));
        assertEquals("", JawnWebUrl.hostOf("//evil.example"));
        assertEquals("", JawnWebUrl.hostOf("https://house.example.test@evil.example/"));
    }
}
