package com.jawnos.app;

import android.hardware.SensorManager;
import android.view.Surface;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

/**
 * The compass's frame maths: which device axes stand in for the screen's for a
 * display rotation, and the 0..360 heading the page reads.
 *
 * Only JawnSensors's two pure helpers are exercised, so this runs on a plain
 * JVM: the android constants named here are compile-time values and no
 * platform method is called. The remap's reference below is the result
 * remapCoordinateSystem documents (the screen's X row, its Y row, their cross
 * product), and the expectations are the phone's own readings: 171.2 in
 * portrait, 261.2 with the display at ROTATION_90, 81.2 at ROTATION_270.
 *
 * Run: perl scripts/t/sensors.t   (or ./gradlew :app:testDebugUnitTest)
 */
public class JawnSensorsTest {

    private static final double TOLERANCE = 1e-4;

    /** North, a diagonal, the phone's live reading, west, and just short of north. */
    private static final double[] AZIMUTHS = { 0.0, 45.0, 171.2, 270.0, 359.5 };

    @Test public void theNaturalFrameNeedsNoRemap() {
        assertNull("portrait is the device's own frame", JawnSensors.displayAxes(Surface.ROTATION_0));
    }

    @Test public void anUnknownRotationFallsBackToTheNaturalFrame() {
        assertNull(JawnSensors.displayAxes(-1));
    }

    @Test public void eachDisplayRotationNamesItsSignedAxes() {
        assertAxes(Surface.ROTATION_90, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X);
        assertAxes(Surface.ROTATION_180, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y);
        assertAxes(Surface.ROTATION_270, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X);
    }

    @Test public void theScreenHeadingTurnsWithTheDisplay() {
        assertEquals("portrait reads the natural azimuth",
                171.2, screenHeading(171.2, Surface.ROTATION_0), TOLERANCE);
        assertEquals("a quarter turn to the right adds 90",
                261.2, screenHeading(171.2, Surface.ROTATION_90), TOLERANCE);
        assertEquals("a quarter turn to the left subtracts 90",
                81.2, screenHeading(171.2, Surface.ROTATION_270), TOLERANCE);
    }

    @Test public void everyRotationTurnsTheHeadingByItsOwnAngle() {
        int[] rotations = { Surface.ROTATION_0, Surface.ROTATION_90,
                Surface.ROTATION_180, Surface.ROTATION_270 };
        int[] turns = { 0, 90, 180, 270 };
        for (int i = 0; i < rotations.length; i++) {
            for (double base : AZIMUTHS) {
                assertEquals("rotation " + rotations[i] + " at " + base,
                        (base + turns[i]) % 360, screenHeading(base, rotations[i]), TOLERANCE);
            }
        }
    }

    @Test public void aPhoneWithoutTheSensorStaysIdle() {
        // A null context is the honest no-platform case: no sensor service,
        // no window. It is what a tablet with no rotation vector looks like to
        // the page, and the page hides the compass on available() == false.
        JawnSensors sensors = new JawnSensors(null);
        assertFalse("no sensor service", sensors.available());
        assertFalse("nothing to start", sensors.start());
        assertFalse(sensors.running());
        assertEquals("no heading until an event", -1.0, sensors.heading(), 0.0);
        sensors.stop();
        sensors.destroy();
        assertFalse(sensors.running());
        assertEquals(-1.0, sensors.heading(), 0.0);
    }

    @Test public void theHeadingWrapsIntoZeroToThreeSixty() {
        assertEquals(180.0, JawnSensors.wrapHeading(-180.0), TOLERANCE);
        assertEquals(270.0, JawnSensors.wrapHeading(-90.0), TOLERANCE);
        assertEquals(359.5, JawnSensors.wrapHeading(-0.5), TOLERANCE);
        assertEquals(0.0, JawnSensors.wrapHeading(0.0), TOLERANCE);
        assertEquals(180.0, JawnSensors.wrapHeading(180.0), TOLERANCE);
    }

    private static void assertAxes(int turn, int axisX, int axisY) {
        int[] pair = JawnSensors.displayAxes(turn);
        if (pair == null) {
            throw new AssertionError("rotation " + turn + " named no axes");
        }
        assertEquals("X axis for rotation " + turn, axisX, pair[0]);
        assertEquals("Y axis for rotation " + turn, axisY, pair[1]);
    }

    /**
     * The heading the page reads for a phone flat on a table with its top
     * pointing at {@code deg} in the device's natural frame, screen turned.
     */
    private static double screenHeading(double deg, int turn) {
        float[] r = flat(deg);
        int[] pair = JawnSensors.displayAxes(turn);
        if (pair != null) r = remap(r, pair[0], pair[1]);
        return JawnSensors.wrapHeading(Math.toDegrees(Math.atan2(r[1], r[4])));
    }

    /** A rotation about the vertical: row 0 is the device's X, row 1 its top. */
    private static float[] flat(double deg) {
        double a = Math.toRadians(deg);
        return new float[] {
                (float) Math.cos(a), (float) Math.sin(a), 0,
                (float) -Math.sin(a), (float) Math.cos(a), 0,
                0, 0, 1 };
    }

    /** remapCoordinateSystem's result: the screen's X row, its Y row, their cross product. */
    private static float[] remap(float[] r, int axisX, int axisY) {
        float[] x = axis(r, axisX);
        float[] y = axis(r, axisY);
        return new float[] {
                x[0], x[1], x[2],
                y[0], y[1], y[2],
                x[1] * y[2] - x[2] * y[1],
                x[2] * y[0] - x[0] * y[2],
                x[0] * y[1] - x[1] * y[0] };
    }

    /** One row of the rotation matrix, negated for the AXIS_MINUS_* form. */
    private static float[] axis(float[] r, int axis) {
        int base = axis & 0x7f;
        if (base < 1 || base > 3) throw new IllegalArgumentException("not an axis: " + axis);
        float sign = (axis & 0x80) == 0 ? 1f : -1f;
        int row = (base - 1) * 3;
        return new float[] { sign * r[row], sign * r[row + 1], sign * r[row + 2] };
    }
}
