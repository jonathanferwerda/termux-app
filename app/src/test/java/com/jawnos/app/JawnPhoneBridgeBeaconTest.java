package com.jawnos.app;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

/** The pure half of the pre-answer beacon ranking. */
public class JawnPhoneBridgeBeaconTest {

    private static JawnPhoneBridge.Gateway gateway(String name, int rank) {
        return new JawnPhoneBridge.Gateway("key-" + name, "sig-" + name, name, name,
                "", true, true, true, false, rank);
    }

    @Test public void seenCandidatesComeFirstStrongestFirst() {
        List<JawnPhoneBridge.Gateway> house = Arrays.asList(
                gateway("jawnos-table", 1), gateway("jawnos-vivotop", 2));
        Map<String, Integer> rssi = new HashMap<>();
        rssi.put("jawnos-table", -70);
        rssi.put("jawnos-vivotop", -45);
        List<JawnPhoneBridge.Gateway> out = JawnPhoneBridge.orderByRssi(house, rssi);
        assertEquals("jawnos-vivotop", out.get(0).bluetooth);
        assertEquals("jawnos-table", out.get(1).bluetooth);
    }

    @Test public void unseenKeepTheHouseOrderAfterTheSeen() {
        List<JawnPhoneBridge.Gateway> house = Arrays.asList(
                gateway("jawnos-table", 1), gateway("jawnos-vivotop", 2),
                gateway("jawnos-odroid", 3));
        Map<String, Integer> rssi = new HashMap<>();
        rssi.put("jawnos-table", -60);
        List<JawnPhoneBridge.Gateway> out = JawnPhoneBridge.orderByRssi(house, rssi);
        assertEquals("jawnos-table", out.get(0).bluetooth);
        assertEquals("jawnos-vivotop", out.get(1).bluetooth);
        assertEquals("jawnos-odroid", out.get(2).bluetooth);
    }

    @Test public void noBeaconsKeepsTheHouseOrder() {
        List<JawnPhoneBridge.Gateway> house = Arrays.asList(
                gateway("jawnos-table", 1), gateway("jawnos-vivotop", 2));
        List<JawnPhoneBridge.Gateway> out =
                JawnPhoneBridge.orderByRssi(house, new HashMap<String, Integer>());
        assertEquals("jawnos-table", out.get(0).bluetooth);
        assertEquals("jawnos-vivotop", out.get(1).bluetooth);
    }

    @Test public void aCandidateWithoutANameStaysUnseen() {
        List<JawnPhoneBridge.Gateway> house = Arrays.asList(
                gateway("", 1), gateway("jawnos-table", 2));
        Map<String, Integer> rssi = new HashMap<>();
        rssi.put("jawnos-table", -50);
        List<JawnPhoneBridge.Gateway> out = JawnPhoneBridge.orderByRssi(house, rssi);
        assertEquals("jawnos-table", out.get(0).bluetooth);
        assertEquals("", out.get(1).bluetooth);
    }

    @Test public void anEmptyListIsEmpty() {
        assertEquals(0, JawnPhoneBridge.orderByRssi(
                new ArrayList<JawnPhoneBridge.Gateway>(), new HashMap<String, Integer>()).size());
    }
}
