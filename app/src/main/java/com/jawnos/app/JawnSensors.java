package com.jawnos.app;

import android.app.Activity;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;

/**
 * {@code window.JawnSensors}: the phone's compass answer without a socket.
 *
 * The Travel compass used to poll the manager for a heading the manager had to
 * ask this device for. The rotation vector is already sampled here at 20 ms, so
 * the page reads the last value straight out of the WebView instead.
 * TYPE_ROTATION_VECTOR is a virtual sensor: no permission is needed. The
 * heading is remapped to the display's current rotation, so the page's rose
 * points along the top of the screen in landscape as well as portrait.
 */
public class JawnSensors {
    /** SENSOR_DELAY_GAME: 50 Hz, the rate the compass needs. */
    private static final int INTERVAL_US = SensorManager.SENSOR_DELAY_GAME;

    private final Handler main;
    private final SensorManager sensors;
    private final Sensor rotation;
    private final WindowManager windows;
    private final float[] matrix = new float[9];
    private final float[] remapped = new float[9];
    private final float[] orientation = new float[3];

    private SensorEventListener listener;
    private volatile double heading = -1;
    private volatile long stamped;

    /**
     * Reads the sensor service and the window at construction. A context with
     * neither - a null one, in the test - leaves the bridge unavailable rather
     * than throwing: available() is the page's only question.
     */
    public JawnSensors(Context context) {
        SensorManager service = null;
        Sensor sensor = null;
        Handler handler = null;
        try {
            handler = new Handler(Looper.getMainLooper());
            Context app = context.getApplicationContext();
            service = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
            if (service != null) sensor = service.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        } catch (Throwable ignored) {
            // a device with no sensor service reports unavailable below
        }
        sensors = service;
        rotation = sensor;
        main = handler;
        windows = (context instanceof Activity) ? ((Activity) context).getWindowManager() : null;
    }

    @JavascriptInterface
    public boolean available() {
        return sensors != null && rotation != null;
    }

    @JavascriptInterface
    public boolean start() {
        if (!available()) return false;
        synchronized (this) {
            if (listener != null) return true;
            SensorEventListener l = new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    read(event);
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {
                }
            };
            try {
                // One listener on the main looper, so start()/stop() pair up
                // no matter which thread the page calls them from.
                if (!sensors.registerListener(l, rotation, INTERVAL_US, main)) return false;
            } catch (Throwable t) {
                return false;
            }
            listener = l;
            return true;
        }
    }

    @JavascriptInterface
    public void stop() {
        SensorEventListener l;
        synchronized (this) {
            l = listener;
            listener = null;
        }
        if (l == null || sensors == null) return;
        try {
            sensors.unregisterListener(l);
        } catch (Throwable ignored) {
            // the registry went away with the process
        }
    }

    @JavascriptInterface
    public double heading() {
        synchronized (this) {
            if (listener == null) return -1;
        }
        if (stamped == 0) return -1;
        return heading;
    }

    @JavascriptInterface
    public void destroy() {
        stop();
        // Sensor events already queued on the looper would outlive the view.
        if (main != null) main.removeCallbacksAndMessages(null);
    }

    /**
     * Not a JS method: onPause() asks this so it can put the sensor back the
     * way the page left it on the next resume. The page never sees it.
     */
    boolean running() {
        synchronized (this) {
            return listener != null;
        }
    }

    /**
     * The device axes that carry the screen's X and Y for a display rotation,
     * or null when the screen is already in the device's natural frame.
     *
     * remapCoordinateSystem's second and third arguments name the device axes
     * that become the screen's X and Y, so each rotation is one signed
     * permutation: 90 is +Y/-X, 180 is -X/-Y, 270 is -Y/+X. Not a JS method.
     * {@code JawnSensorsTest} pins the table and the turn it produces.
     */
    static int[] displayAxes(int turn) {
        switch (turn) {
            case Surface.ROTATION_90:
                return new int[] { SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X };
            case Surface.ROTATION_180:
                return new int[] { SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y };
            case Surface.ROTATION_270:
                return new int[] { SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X };
            default:
                return null;
        }
    }

    /**
     * getOrientation's azimuth is -180..180; the compass wants 0..360, so a
     * negative one wraps. A residue a hair below zero rounds to 360.0 once 360
     * is added, and a compass that reads 360 is a compass that reads 0, so the
     * top of the range folds to zero. Not a JS method; {@code JawnSensorsTest}
     * pins it.
     */
    static double wrapHeading(double degrees) {
        double wrapped = degrees % 360;
        if (wrapped < 0) wrapped += 360;
        return wrapped >= 360 ? 0 : wrapped;
    }

    @SuppressWarnings("deprecation")
    private void read(SensorEvent event) {
        try {
            SensorManager.getRotationMatrixFromVector(matrix, event.values);
            // The rotation vector is in the device's natural frame. A compass
            // drawn on the screen wants the top of the screen, so remap the
            // axes by the display's rotation before reading the azimuth.
            int turn = 0;
            if (windows != null) {
                try { turn = windows.getDefaultDisplay().getRotation(); } catch (Throwable ignored) {}
            }
            float[] axes = matrix;
            int[] pair = displayAxes(turn);
            if (pair != null) {
                SensorManager.remapCoordinateSystem(matrix, pair[0], pair[1], remapped);
                axes = remapped;
            }
            SensorManager.getOrientation(axes, orientation);
        } catch (Throwable t) {
            return; // a malformed vector is not a heading
        }
        heading = wrapHeading(Math.toDegrees(orientation[0]));
        stamped = System.currentTimeMillis();
    }
}
