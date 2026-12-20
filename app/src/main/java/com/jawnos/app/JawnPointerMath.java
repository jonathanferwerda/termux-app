package com.jawnos.app;

/** Pure gaze-fraction to pixel math for the phone cursor. */
public final class JawnPointerMath {
    private JawnPointerMath() {}

    /** True for a finite fraction in 0..1 from the page's calibration. */
    public static boolean validFraction(double value) {
        return !Double.isNaN(value) && value >= 0d && value <= 1d;
    }

    /** A normalized coordinate (0..1) to a pixel within a display of size pixels. */
    public static int pixelFor(double fraction, int size) {
        if (size <= 1) return 0;
        double f = Double.isNaN(fraction) ? 0d : Math.max(0d, Math.min(1d, fraction));
        return (int) Math.round(f * (size - 1));
    }
}
