package com.jawnos.app;

import android.Manifest;
import android.hardware.Sensor;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The sensor bridge's vocabulary: bridge type names, the permission a type
 * needs, spec resolution, and the keys a snapshot captures.
 *
 * The keys are the contract - the house stores a reading under each one - so
 * this pins the default list, that every key agrees with its type's own name,
 * and that a repeated requested key gets a suffix instead of overwriting. It
 * runs on a plain JVM: only compile-time android constants are used.
 */
public class JawnSensorSpecsTest {

    @Test public void aPlatformNameNormalisesToTheBridgeName() {
        assertEquals("light", JawnSensorSpecs.normType("android.sensor.TYPE_LIGHT"));
        assertEquals("step_counter", JawnSensorSpecs.normType("TYPE_STEP_COUNTER"));
        assertEquals("light", JawnSensorSpecs.normType(" Light "));
        assertEquals("device_orientation", JawnSensorSpecs.normType(" Device-Orientation "));
        assertEquals("linear_acceleration", JawnSensorSpecs.normType("linear acceleration"));
        assertEquals("", JawnSensorSpecs.normType(null));
        assertEquals("", JawnSensorSpecs.normType("   "));
    }

    @Test public void everyKnownTypeHasTheHouseName() {
        assertEquals("light", JawnSensorSpecs.typeName(Sensor.TYPE_LIGHT));
        assertEquals("rotation_vector", JawnSensorSpecs.typeName(Sensor.TYPE_ROTATION_VECTOR));
        assertEquals("significant_motion", JawnSensorSpecs.typeName(Sensor.TYPE_SIGNIFICANT_MOTION));
        assertEquals("tilt_detector", JawnSensorSpecs.typeName(JawnSensorSpecs.JAWN_TYPE_TILT_DETECTOR));
        assertEquals("device_orientation",
                JawnSensorSpecs.typeName(JawnSensorSpecs.JAWN_TYPE_DEVICE_ORIENTATION));
    }

    @Test public void anUnknownTypeKeepsItsNumber() {
        assertEquals("type_999", JawnSensorSpecs.typeName(999));
        assertEquals("type_200", JawnSensorSpecs.typeName(200));
    }

    @Test public void onlyStepsAndHeartRateNeedAPermission() {
        assertEquals(Manifest.permission.ACTIVITY_RECOGNITION,
                JawnSensorSpecs.requiredPermission(Sensor.TYPE_STEP_COUNTER));
        assertEquals(Manifest.permission.ACTIVITY_RECOGNITION,
                JawnSensorSpecs.requiredPermission(Sensor.TYPE_STEP_DETECTOR));
        assertEquals(Manifest.permission.BODY_SENSORS,
                JawnSensorSpecs.requiredPermission(Sensor.TYPE_HEART_RATE));
        assertEquals("", JawnSensorSpecs.requiredPermission(Sensor.TYPE_LIGHT));
        assertEquals("", JawnSensorSpecs.requiredPermission(Sensor.TYPE_ROTATION_VECTOR));
    }

    @Test public void onlyAOneShotSensorIsArmed() {
        assertTrue("significant motion is one-shot",
                JawnSensorSpecs.armsTrigger(Sensor.REPORTING_MODE_ONE_SHOT,
                        Sensor.TYPE_SIGNIFICANT_MOTION));
        assertTrue(JawnSensorSpecs.armsTrigger(Sensor.REPORTING_MODE_ONE_SHOT,
                JawnSensorSpecs.JAWN_TYPE_PICK_UP_GESTURE));
        assertFalse("tilt is special-trigger on this phone, and arming one answers false",
                JawnSensorSpecs.armsTrigger(Sensor.REPORTING_MODE_SPECIAL_TRIGGER,
                        JawnSensorSpecs.JAWN_TYPE_TILT_DETECTOR));
        assertFalse("the mode decides, not the type: a special-trigger gesture is not armed",
                JawnSensorSpecs.armsTrigger(Sensor.REPORTING_MODE_SPECIAL_TRIGGER,
                        Sensor.TYPE_SIGNIFICANT_MOTION));
        assertFalse(JawnSensorSpecs.armsTrigger(Sensor.REPORTING_MODE_ON_CHANGE,
                Sensor.TYPE_STEP_COUNTER));
        assertFalse(JawnSensorSpecs.armsTrigger(Sensor.REPORTING_MODE_CONTINUOUS,
                Sensor.TYPE_LIGHT));
        assertTrue("no mode reported: the one-shot gestures stand in",
                JawnSensorSpecs.armsTrigger(-1, Sensor.TYPE_SIGNIFICANT_MOTION));
        assertFalse(JawnSensorSpecs.armsTrigger(-1, JawnSensorSpecs.JAWN_TYPE_TILT_DETECTOR));
        assertFalse(JawnSensorSpecs.armsTrigger(-1, Sensor.TYPE_LIGHT));
    }

    @Test public void aSpecIsANumberOrATypeName() {
        assertEquals(Sensor.TYPE_LIGHT,
                JawnSensorSpecs.typeFromSpec(null, Integer.valueOf(Sensor.TYPE_LIGHT)));
        assertEquals(Sensor.TYPE_LIGHT, JawnSensorSpecs.typeFromSpec(null, "5"));
        assertEquals(Sensor.TYPE_ROTATION_VECTOR,
                JawnSensorSpecs.typeFromSpec(null, "rotation_vector"));
        assertEquals(Sensor.TYPE_ROTATION_VECTOR,
                JawnSensorSpecs.typeFromSpec(null, "TYPE_ROTATION_VECTOR"));
        assertEquals(JawnSensorSpecs.JAWN_TYPE_DEVICE_ORIENTATION,
                JawnSensorSpecs.typeFromSpec(null, "device_orientation"));
        assertEquals("a name no type answers is the caller's problem, not a type",
                Sensor.TYPE_ALL, JawnSensorSpecs.typeFromSpec(null, "nonsense"));
        assertEquals(Sensor.TYPE_ALL, JawnSensorSpecs.typeFromSpec(null, null));
        assertEquals(Sensor.TYPE_ALL, JawnSensorSpecs.typeFromSpec(null, ""));
    }

    @Test public void theDefaultSnapshotIsTheHouseList() {
        List<String> keys = new ArrayList<String>();
        List<Integer> types = new ArrayList<Integer>();
        JawnSensorSpecs.snapshotTargets(null, null, keys, types);

        assertEquals("the house list is 27 sensors", 27, keys.size());
        assertEquals(keys.size(), types.size());
        Set<String> unique = new HashSet<String>(keys);
        assertEquals("no key repeats", keys.size(), unique.size());

        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            int type = types.get(i);
            assertFalse("key " + key + " is never empty", key.isEmpty());
            assertEquals("key and type name agree for " + key,
                    key, JawnSensorSpecs.normType(JawnSensorSpecs.typeName(type)));
        }

        assertTrue(unique.containsAll(java.util.Arrays.asList(
                "light", "proximity", "pressure", "step_counter", "step_detector",
                "rotation_vector", "magnetic_field", "device_orientation",
                "tilt_detector", "significant_motion")));
        assertEquals("light", keys.get(0));
        assertEquals(Sensor.TYPE_LIGHT, (int) types.get(0));
        int device = keys.indexOf("device_orientation");
        assertEquals(JawnSensorSpecs.JAWN_TYPE_DEVICE_ORIENTATION, (int) types.get(device));
    }

    @Test public void aRequestedListIsResolvedKeyByKey() {
        List<String> keys = new ArrayList<String>();
        List<Integer> types = new ArrayList<Integer>();
        JawnSensorSpecs.snapshotTargets(null,
                new Object[] { Integer.valueOf(Sensor.TYPE_LIGHT), "rotation_vector", "nonsense" },
                keys, types);

        assertEquals(java.util.Arrays.asList("light", "rotation_vector", "nonsense"), keys);
        assertEquals(Integer.valueOf(Sensor.TYPE_LIGHT), types.get(0));
        assertEquals(Integer.valueOf(Sensor.TYPE_ROTATION_VECTOR), types.get(1));
        assertEquals("an unresolvable name keeps its own key",
                Integer.valueOf(Sensor.TYPE_ALL), types.get(2));
    }

    @Test public void aRepeatedKeyGetsASuffixRatherThanOverwriting() {
        List<String> keys = new ArrayList<String>();
        List<Integer> types = new ArrayList<Integer>();
        JawnSensorSpecs.snapshotTargets(null,
                new Object[] { "light", "light", "light" }, keys, types);

        assertEquals(java.util.Arrays.asList("light", "light_2", "light_3"), keys);
        assertEquals(3, types.size());
    }

    @Test public void anUnusableSpecStillGetsAKey() {
        List<String> keys = new ArrayList<String>();
        List<Integer> types = new ArrayList<Integer>();
        JawnSensorSpecs.snapshotTargets(null, new Object[] { null, "" }, keys, types);

        assertEquals(java.util.Arrays.asList("sensor_0", "sensor_1"), keys);
        assertEquals(Integer.valueOf(Sensor.TYPE_ALL), types.get(1));
    }
}
