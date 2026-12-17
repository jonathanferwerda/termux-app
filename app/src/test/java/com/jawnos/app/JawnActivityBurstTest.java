package com.jawnos.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/** A JVM test for the pure burst encoder; no Play Services or Android call. */
public class JawnActivityBurstTest {

    @Test
    public void encodesEveryEventInOrder() {
        String json = JawnActivityBurst.encode(Arrays.asList(
            new JawnActivityBurst.Event("walking", "exit", 1000L, 11L),
            new JawnActivityBurst.Event("still", "enter", 1000L, 12L)
        ));
        assertEquals("[{\"type\":\"walking\",\"transition\":\"exit\",\"at\":1000,\"elapsed_ns\":11},"
            + "{\"type\":\"still\",\"transition\":\"enter\",\"at\":1000,\"elapsed_ns\":12}]", json);
    }

    @Test
    public void anEmptyBurstIsAnEmptyArray() {
        assertEquals("[]", JawnActivityBurst.encode(Collections.emptyList()));
        assertEquals("[]", JawnActivityBurst.encode(null));
    }

    @Test
    public void idIsStableForOneBroadcastAndChangesForTheNext() {
        List<JawnActivityBurst.Event> first = Arrays.asList(
            new JawnActivityBurst.Event("walking", "exit", 1000L, 11L),
            new JawnActivityBurst.Event("still", "enter", 1000L, 12L));
        List<JawnActivityBurst.Event> again = Arrays.asList(
            new JawnActivityBurst.Event("walking", "exit", 1000L, 11L),
            new JawnActivityBurst.Event("still", "enter", 1000L, 12L));
        List<JawnActivityBurst.Event> later = Collections.singletonList(
            new JawnActivityBurst.Event("walking", "enter", 2000L, 21L));
        assertEquals(JawnActivityBurst.id(first), JawnActivityBurst.id(again));
        assertNotEquals(JawnActivityBurst.id(first), JawnActivityBurst.id(later));
    }

    @Test
    public void namesAreEscaped() {
        String json = JawnActivityBurst.encode(Collections.singletonList(
            new JawnActivityBurst.Event("a\"b\\c", "enter", 1L, 2L)));
        assertEquals("[{\"type\":\"a\\\"b\\\\c\",\"transition\":\"enter\",\"at\":1,\"elapsed_ns\":2}]", json);
    }
}
