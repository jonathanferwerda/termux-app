package com.jawnos.app;

import android.Manifest;
import android.hardware.Sensor;
import android.hardware.SensorManager;

import java.util.List;

/**
 * The sensor bridge's vocabulary: the bridge name for each Android sensor
 * type, the runtime permission a type needs, and the (key, type) pairs a
 * snapshot captures.
 *
 * These were private statics on DeviceService, where no test could reach them.
 * They are the half of the bridge that never touches the platform - only
 * compile-time constants - so {@code JawnSensorSpecsTest} drives them on a
 * plain JVM, and the key names the house stores are pinned.
 */
final class JawnSensorSpecs {

    // Public SDK stubs omit these Sensor type constants (the platform still
    // reports the sensors); keep their documented numeric ids here.
    static final int JAWN_TYPE_TILT_DETECTOR = 22;
    static final int JAWN_TYPE_WAKE_GESTURE = 23;
    static final int JAWN_TYPE_GLANCE_GESTURE = 24;
    static final int JAWN_TYPE_PICK_UP_GESTURE = 25;
    static final int JAWN_TYPE_WRIST_TILT_GESTURE = 26;
    static final int JAWN_TYPE_DEVICE_ORIENTATION = 27;

    private JawnSensorSpecs() { }

    /** The bridge name the house keys on, for a type: heart_rate, light, ... */
    static String typeName(int type) {
        switch (type) {
            case Sensor.TYPE_ACCELEROMETER: return "accelerometer";
            case Sensor.TYPE_MAGNETIC_FIELD: return "magnetic_field";
            case Sensor.TYPE_ORIENTATION: return "orientation";
            case Sensor.TYPE_GYROSCOPE: return "gyroscope";
            case Sensor.TYPE_LIGHT: return "light";
            case Sensor.TYPE_PRESSURE: return "pressure";
            case Sensor.TYPE_TEMPERATURE: return "temperature";
            case Sensor.TYPE_PROXIMITY: return "proximity";
            case Sensor.TYPE_GRAVITY: return "gravity";
            case Sensor.TYPE_LINEAR_ACCELERATION: return "linear_acceleration";
            case Sensor.TYPE_ROTATION_VECTOR: return "rotation_vector";
            case Sensor.TYPE_RELATIVE_HUMIDITY: return "relative_humidity";
            case Sensor.TYPE_AMBIENT_TEMPERATURE: return "ambient_temperature";
            case Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED: return "magnetic_field_uncalibrated";
            case Sensor.TYPE_GAME_ROTATION_VECTOR: return "game_rotation_vector";
            case Sensor.TYPE_GYROSCOPE_UNCALIBRATED: return "gyroscope_uncalibrated";
            case Sensor.TYPE_SIGNIFICANT_MOTION: return "significant_motion";
            case Sensor.TYPE_STEP_DETECTOR: return "step_detector";
            case Sensor.TYPE_STEP_COUNTER: return "step_counter";
            case Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR: return "geomagnetic_rotation_vector";
            case Sensor.TYPE_HEART_RATE: return "heart_rate";
            case JAWN_TYPE_TILT_DETECTOR: return "tilt_detector";
            case JAWN_TYPE_WAKE_GESTURE: return "wake_gesture";
            case JAWN_TYPE_GLANCE_GESTURE: return "glance_gesture";
            case JAWN_TYPE_PICK_UP_GESTURE: return "pick_up_gesture";
            case JAWN_TYPE_WRIST_TILT_GESTURE: return "wrist_tilt_gesture";
            case JAWN_TYPE_DEVICE_ORIENTATION: return "device_orientation";
            case Sensor.TYPE_POSE_6DOF: return "pose_6dof";
            case Sensor.TYPE_STATIONARY_DETECT: return "stationary_detect";
            case Sensor.TYPE_MOTION_DETECT: return "motion_detect";
            case Sensor.TYPE_HEART_BEAT: return "heart_beat";
            case Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT: return "low_latency_offbody_detect";
            case Sensor.TYPE_ACCELEROMETER_UNCALIBRATED: return "accelerometer_uncalibrated";
            case Sensor.TYPE_HINGE_ANGLE: return "hinge_angle";
            case Sensor.TYPE_HEAD_TRACKER: return "head_tracker";
            case Sensor.TYPE_HEADING: return "heading";
            default: return "type_" + type;
        }
    }

    /** The same, for a vendor sensor the type table does not know. */
    static String typeName(Sensor sensor) {
        if (sensor == null) return "";
        String friendly = typeName(sensor.getType());
        if (!friendly.startsWith("type_")) return friendly;
        try {
            String s = sensor.getStringType();
            if (s != null && !s.isEmpty()) return s;
        } catch (Throwable ignored) { }
        return friendly;
    }

    /** A type's name as a comparison key: lowercase, no TYPE_/android.sensor. */
    static String normType(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.startsWith("android.sensor.")) s = s.substring("android.sensor.".length());
        if (s.startsWith("type_")) s = s.substring("type_".length());
        s = s.replace(' ', '_').replace('-', '_');
        return s;
    }

    static String requiredPermission(int type) {
        if (type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR) {
            return Manifest.permission.ACTIVITY_RECOGNITION;
        }
        if (type == Sensor.TYPE_HEART_RATE) return Manifest.permission.BODY_SENSORS;
        return "";
    }

    /**
     * True when the bridge arms the sensor with requestTriggerSensor, which
     * takes only a one-shot sensor.
     *
     * A special-trigger sensor is read through a normal listener instead: tilt
     * detector reports special-trigger on the Samsungs, and arming one answers
     * false, which is why every tilt snapshot used to come back "armed": false.
     * Step detector is special-trigger too and already read as a listener. When
     * the platform reports no mode (-1), the two one-shot gestures stand in.
     */
    static boolean armsTrigger(int reportingMode, int type) {
        if (reportingMode >= 0) return reportingMode == Sensor.REPORTING_MODE_ONE_SHOT;
        return type == Sensor.TYPE_SIGNIFICANT_MOTION || type == JAWN_TYPE_PICK_UP_GESTURE;
    }

    /**
     * A snapshot target: a numeric Android type, a friendly type name or a name.
     * A null spec is the caller's "nothing usable" and answers TYPE_ALL; the
     * JSON side normalises JSONObject.NULL to null before it gets here.
     */
    static int typeFromSpec(SensorManager manager, Object raw) {
        if (raw == null) return Sensor.TYPE_ALL;
        if (raw instanceof Number) return ((Number) raw).intValue();
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) return Sensor.TYPE_ALL;
        try { return Integer.parseInt(text); } catch (NumberFormatException ignored) { }
        String wanted = normType(text);
        if (wanted.isEmpty()) return Sensor.TYPE_ALL;
        // Friendly bridge names first (device_orientation, tilt_detector, ...),
        // then whatever the platform and the vendor call the same type.
        for (int type = 0; type <= 40; type++) {
            if (wanted.equals(normType(typeName(type)))) return type;
        }
        if (manager != null) {
            List<Sensor> all = manager.getSensorList(Sensor.TYPE_ALL);
            if (all != null) {
                for (Sensor s : all) {
                    if (s == null) continue;
                    if (wanted.equals(normType(typeName(s)))) return s.getType();
                    String platform = "";
                    try { platform = s.getStringType(); } catch (Throwable ignored) { }
                    if (wanted.equals(normType(platform))) return s.getType();
                }
            }
        }
        return Sensor.TYPE_ALL;
    }

    /**
     * Fill the (key, type) targets for a snapshot: the default house list, or
     * the caller's optional specs of numeric types and/or type names. A name
     * that matches no type stays in the answer as sensor_unavailable.
     *
     * The keys are a contract: the house stores a snapshot under them, so a
     * key may be renamed only with the manager's readers.
     */
    static void snapshotTargets(SensorManager manager, Object[] requested,
                                List<String> keys, List<Integer> types) {
        if (requested == null || requested.length == 0) {
            String[] defaultKeys = {
                "light", "proximity", "pressure", "accelerometer", "linear_acceleration",
                "gravity", "gyroscope", "rotation_vector", "game_rotation_vector",
                "magnetic_field", "magnetic_field_uncalibrated", "gyroscope_uncalibrated",
                "accelerometer_uncalibrated", "orientation", "ambient_temperature",
                "relative_humidity", "step_counter", "step_detector", "device_orientation",
                "tilt_detector", "pick_up_gesture", "significant_motion",
                "geomagnetic_rotation_vector", "stationary_detect", "motion_detect",
                "pose_6dof", "hinge_angle"
            };
            int[] defaultTypes = {
                Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY, Sensor.TYPE_PRESSURE,
                Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION,
                Sensor.TYPE_GRAVITY, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ROTATION_VECTOR,
                Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_MAGNETIC_FIELD,
                Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
                Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, Sensor.TYPE_ORIENTATION,
                Sensor.TYPE_AMBIENT_TEMPERATURE, Sensor.TYPE_RELATIVE_HUMIDITY,
                Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR,
                JAWN_TYPE_DEVICE_ORIENTATION, JAWN_TYPE_TILT_DETECTOR,
                JAWN_TYPE_PICK_UP_GESTURE, Sensor.TYPE_SIGNIFICANT_MOTION,
                Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, Sensor.TYPE_STATIONARY_DETECT,
                Sensor.TYPE_MOTION_DETECT, Sensor.TYPE_POSE_6DOF, Sensor.TYPE_HINGE_ANGLE
            };
            for (int i = 0; i < defaultKeys.length; i++) {
                keys.add(defaultKeys[i]);
                types.add(defaultTypes[i]);
            }
            return;
        }
        for (int i = 0; i < requested.length; i++) {
            Object spec = requested[i];
            int type = typeFromSpec(manager, spec);
            String key = type == Sensor.TYPE_ALL
                ? normType(spec == null ? "" : String.valueOf(spec))
                : typeName(type);
            if (key.isEmpty()) key = "sensor_" + i;
            String unique = key;
            int suffix = 2;
            while (keys.contains(unique)) unique = key + "_" + (suffix++);
            keys.add(unique);
            types.add(type);
        }
    }
}
