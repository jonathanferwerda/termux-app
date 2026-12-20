package com.jawnos.app;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JawnPointerMathTest {
    @Test public void mapsTheEdgesAndCenter() {
        assertEquals(0, JawnPointerMath.pixelFor(0, 1080));
        assertEquals(1079, JawnPointerMath.pixelFor(1, 1080));
        assertEquals(540, JawnPointerMath.pixelFor(0.5, 1080));
        assertEquals(1170, JawnPointerMath.pixelFor(0.5, 2340));
    }

    @Test public void clampsOutOfRangeAndNaN() {
        assertEquals(0, JawnPointerMath.pixelFor(-2, 1080));
        assertEquals(1079, JawnPointerMath.pixelFor(2, 1080));
        assertEquals(0, JawnPointerMath.pixelFor(Double.NaN, 1080));
        assertEquals(0, JawnPointerMath.pixelFor(0.5, 0));
    }

    @Test public void validatesFractions() {
        assertTrue(JawnPointerMath.validFraction(0));
        assertTrue(JawnPointerMath.validFraction(0.5));
        assertTrue(JawnPointerMath.validFraction(1));
        assertFalse(JawnPointerMath.validFraction(-0.1));
        assertFalse(JawnPointerMath.validFraction(1.1));
        assertFalse(JawnPointerMath.validFraction(Double.NaN));
    }
}
