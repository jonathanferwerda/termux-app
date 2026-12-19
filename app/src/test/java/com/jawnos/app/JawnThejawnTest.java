package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The thejawn extension's pure form/URL rules. Runs on a plain JVM
 * (scripts/t/sensors.t).
 */
public class JawnThejawnTest {

    @Test public void dataUriPrefixIsStrippedAndRawBase64Kept() {
        assertEquals("QUJD", JawnThejawn.stripDataUri("data:image/png;base64,QUJD"));
        assertEquals("QUJD", JawnThejawn.stripDataUri("DATA:image/jpeg;base64, QUJD "));
        assertEquals("QUJD", JawnThejawn.stripDataUri("  QUJD  "));
        assertEquals("", JawnThejawn.stripDataUri(null));
        assertEquals("data:image/png,raw", JawnThejawn.stripDataUri("data:image/png,raw"));
    }

    @Test public void lookBodyCarriesOpAndOneCapturePayload() {
        String text = JawnThejawn.lookBody("capture", "hello world", "QUJD", "circle", null);
        assertTrue(text.contains("op=capture"));
        assertTrue(text.contains("text=hello+world"));
        assertTrue(text.contains("shape=circle"));
        assertFalse("text wins over image", text.contains("image="));

        String image = JawnThejawn.lookBody("detect", "", "data:image/png;base64,QUJD",
            "square", "what is this?");
        assertTrue(image.contains("op=detect"));
        assertTrue(image.contains("image=QUJD"));
        assertTrue(image.contains("shape=square"));
        assertTrue(image.contains("question=what+is+this%3F"));
        assertFalse(image.contains("text="));

        assertEquals("op=capture", JawnThejawn.lookBody(null, "", "", "", null));
    }

    @Test public void captureSaveOmitsBlankAppForCamera() {
        String named = JawnThejawn.captureSaveBody("data:image/png;base64,QUJD", "Libro", "circle");
        assertTrue(named.startsWith("image=QUJD"));
        assertTrue(named.contains("app=Libro"));
        assertTrue(named.contains("shape=circle"));

        String unnamed = JawnThejawn.captureSaveBody("QUJD", "   ", null);
        assertEquals("image=QUJD", unnamed);
    }

    @Test public void suggestionAndThreadPathsEncodeAndClamp() {
        assertEquals("/manager/thejawn/apps/suggest?q=lib+ro&limit=6",
            JawnThejawn.suggestPath("lib ro", 0));
        assertEquals("/manager/thejawn/apps/suggest?q=&limit=8",
            JawnThejawn.suggestPath("", 99));
        assertEquals("/manager/thejawn/thread?limit=6",
            JawnThejawn.threadPath(6, ""));
        assertEquals("/manager/thejawn/thread?limit=20&character=jawn",
            JawnThejawn.threadPath(99, "jawn"));
    }

    @Test public void appKeyMatchesUnformatShape() {
        assertEquals("libro", JawnThejawn.appKey("Libro"));
        assertEquals("my_app", JawnThejawn.appKey("  My   App  "));
        assertEquals("", JawnThejawn.appKey(null));
    }

    @Test public void contextBodyCarriesContextAndFlatFields() {
        String body = JawnThejawn.contextBody("{\"package\":\"ca.libro\"}", "libro",
            "Libro", "ca.libro", "Activity", "https://example.test", "selected",
            "screen text", "jawn");
        assertTrue(body.contains("context=%7B%22package%22%3A%22ca.libro%22%7D"));
        assertTrue(body.contains("app=libro"));
        assertTrue(body.contains("package=ca.libro"));
        assertTrue(body.contains("selection=selected"));
        assertTrue(body.contains("text=screen+text"));
        assertTrue(body.contains("character=jawn"));
    }

    @Test public void savedConfirmationNamesAppOrCamera() {
        assertEquals("Saved to Libro.", JawnThejawn.savedConfirmation(true, "Libro", false, ""));
        assertEquals("Saved to Camera.", JawnThejawn.savedConfirmation(true, "", true, ""));
        assertEquals("Saved to Camera.", JawnThejawn.savedConfirmation(true, "Camera", false, ""));
        assertEquals("Saved to Camera.", JawnThejawn.savedConfirmation(true, "camera", false, ""));
        assertEquals("no picture", JawnThejawn.savedConfirmation(false, "", false, "no picture"));
        assertEquals("I could not save that.",
            JawnThejawn.savedConfirmation(false, "", false, ""));
    }

    @Test public void webMeasureStatusParsesTheOpenerResult() {
        assertEquals("clicked", JawnThejawn.webMeasureStatus("\"clicked\""));
        assertEquals("already", JawnThejawn.webMeasureStatus(" \"already\" "));
        assertEquals("no_web", JawnThejawn.webMeasureStatus("\"no_web\""));
        assertEquals("no_site", JawnThejawn.webMeasureStatus("\"no_site\""));
        assertEquals("missing", JawnThejawn.webMeasureStatus("\"missing\""));
        assertEquals("empty", JawnThejawn.webMeasureStatus(null));
        assertEquals("empty", JawnThejawn.webMeasureStatus("\"\""));
        assertEquals("empty", JawnThejawn.webMeasureStatus("null"));
        assertEquals("error", JawnThejawn.webMeasureStatus("\"unexpected\""));
        assertTrue(JawnThejawn.webMeasureOpened("clicked"));
        assertTrue(JawnThejawn.webMeasureOpened("already"));
        assertFalse(JawnThejawn.webMeasureOpened("no_web"));
        assertFalse(JawnThejawn.webMeasureOpened("no_site"));
        assertFalse(JawnThejawn.webMeasureOpened(""));
    }

    @Test public void circlePaddingWidensTheBoxAndTrail() {
        float[] box = JawnThejawn.padBox(100f, 200f, 300f, 400f, 20f);
        assertEquals(80f, box[0], 0.01f);
        assertEquals(180f, box[1], 0.01f);
        assertEquals(320f, box[2], 0.01f);
        assertEquals(420f, box[3], 0.01f);
        float[] swapped = JawnThejawn.padBox(300f, 400f, 100f, 200f, 0f);
        assertEquals(100f, swapped[0], 0.01f);
        assertEquals(200f, swapped[1], 0.01f);
        assertEquals(300f, swapped[2], 0.01f);
        assertEquals(400f, swapped[3], 0.01f);
        assertEquals(18f, JawnThejawn.circlePadPx(1f), 0.01f);
        assertEquals(54f, JawnThejawn.circlePadPx(3f), 0.01f);
        assertEquals(18f, JawnThejawn.circlePadPx(0f), 0.01f);

        float[] trail = { 100f, 200f, 300f, 400f };
        float[] out = JawnThejawn.padTrail(trail, 100f, 200f, 300f, 400f, 20f);
        assertEquals(80f, out[0], 0.01f);
        assertEquals(180f, out[1], 0.01f);
        assertEquals(320f, out[2], 0.01f);
        assertEquals(420f, out[3], 0.01f);
        assertEquals(100f, trail[0], 0.01f);
    }

    @Test public void firstUrlFindsTheAddressInTitleOrText() {
        assertEquals("https://example.com/data",
            JawnThejawn.firstUrl("Example", "Address: https://example.com/data, read more"));
        assertEquals("https://example.com/a",
            JawnThejawn.firstUrl("https://example.com/a", "body text"));
        assertEquals("", JawnThejawn.firstUrl("No link", "plain words"));
        assertEquals("", JawnThejawn.firstUrl(null, null));
        assertEquals("http://localhost:8765/x",
            JawnThejawn.firstUrl("", "http://localhost:8765/x)"));
    }

    @Test public void nativeRequestsAreMarkedAsXhr() throws Exception {
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
            new java.net.URL("https://127.0.0.1:1/").openConnection();
        JawnThejawn.markNativeRequest(conn);
        assertEquals("XMLHttpRequest", conn.getRequestProperty("X-Requested-With"));
    }

    @Test public void webMeasureStatusAcceptsOpening() {
        assertEquals("opening", JawnThejawn.webMeasureStatus("\"opening\""));
        assertFalse(JawnThejawn.webMeasureOpened("opening"));
    }

    @Test public void truncateCapsText() {
        assertEquals("abcde", JawnThejawn.truncate("abcdefgh", 5));
        assertEquals("abc", JawnThejawn.truncate("abc", 8));
        assertEquals("", JawnThejawn.truncate(null, 4));
    }
}
