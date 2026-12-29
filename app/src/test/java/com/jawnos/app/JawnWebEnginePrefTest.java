package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The pure web-engine choice (JawnWebEnginePref): the WebView is the default
 * for every absent or unknown value, the own engine only when asked for by
 * name, the selector positions clamp, and only a bare installed launch
 * forwards from the WebView activity to the native host. Plain JVM.
 */
public class JawnWebEnginePrefTest {

    @Test public void defaultIsWebViewForAbsentAndUnknown() {
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.normalize(null));
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.normalize(""));
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.normalize("webview"));
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.normalize("Chrome"));
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.normalize("bogus"));
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.DEFAULT);
        assertFalse(JawnWebEnginePref.isNative(null));
        assertEquals(0, JawnWebEnginePref.indexFor(null));
    }

    @Test public void nativeOnlyWhenAskedByName() {
        assertEquals(JawnWebEnginePref.NATIVE, JawnWebEnginePref.normalize("jawn-web"));
        assertEquals(JawnWebEnginePref.NATIVE, JawnWebEnginePref.normalize(" Jawn-Web "));
        assertEquals(JawnWebEnginePref.NATIVE, JawnWebEnginePref.normalize("native"));
        assertEquals(JawnWebEnginePref.NATIVE, JawnWebEnginePref.normalize("jawnternet"));
        assertTrue(JawnWebEnginePref.isNative("jawn-web"));
        assertEquals(1, JawnWebEnginePref.indexFor("jawn-web"));
        // A near miss is not a request: only the named values choose it.
        assertFalse(JawnWebEnginePref.isNative("jawnweb"));
        assertFalse(JawnWebEnginePref.isNative("jawn-web-pilot"));
    }

    @Test public void selectorPositionsPairAndClamp() {
        assertEquals(2, JawnWebEnginePref.count());
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.valueAt(0));
        assertEquals(JawnWebEnginePref.NATIVE, JawnWebEnginePref.valueAt(1));
        assertEquals(JawnWebEnginePref.WEBVIEW, JawnWebEnginePref.valueAt(-3));
        assertEquals(JawnWebEnginePref.NATIVE, JawnWebEnginePref.valueAt(99));
        assertEquals("WebView/Chrome", JawnWebEnginePref.labelAt(0));
        assertEquals("Jawnternet", JawnWebEnginePref.labelAt(1));
        assertEquals("WebView/Chrome", JawnWebEnginePref.labelAt(-1));
        assertEquals("Jawnternet", JawnWebEnginePref.labelAt(42));
        assertEquals("WebView/Chrome", JawnWebEnginePref.labelFor(null));
        assertEquals("Jawnternet", JawnWebEnginePref.labelFor("jawn-web"));
    }

    @Test public void onlyBareInstalledLaunchesForward() {
        // The bare UI entry (launcher icon, dashboard) forwards when the
        // own engine is chosen and the house is installed.
        assertTrue(JawnWebEnginePref.shouldForwardToNative("jawn-web", false, false, true));
        // A URL destination stays in the WebView: the native host would
        // drop it, loading the Manager root instead.
        assertFalse(JawnWebEnginePref.shouldForwardToNative("jawn-web", true, false, true));
        // A trusted one-time launch never forwards.
        assertFalse(JawnWebEnginePref.shouldForwardToNative("jawn-web", false, true, true));
        // Before the house is installed the WebView provisions first.
        assertFalse(JawnWebEnginePref.shouldForwardToNative("jawn-web", false, false, false));
        // The default engine never forwards.
        assertFalse(JawnWebEnginePref.shouldForwardToNative("webview", false, false, true));
        assertFalse(JawnWebEnginePref.shouldForwardToNative(null, false, false, true));
    }
}
