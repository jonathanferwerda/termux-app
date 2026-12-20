package com.jawnos.app;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

/** The whole display in physical pixels, system bars included, in the current rotation. */
public final class JawnDisplayMetrics {
    private JawnDisplayMetrics() {}

    public static int[] fullSize(Context context) {
        int w = 1;
        int h = 1;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (Build.VERSION.SDK_INT >= 30 && wm != null) {
                Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                w = Math.max(1, bounds.width());
                h = Math.max(1, bounds.height());
                return new int[] { w, h };
            }
            DisplayMetrics dm = new DisplayMetrics();
            Display display = wm == null ? null : wm.getDefaultDisplay();
            if (display != null) {
                display.getRealMetrics(dm);
            } else {
                dm = context.getResources().getDisplayMetrics();
            }
            w = Math.max(1, dm.widthPixels);
            h = Math.max(1, dm.heightPixels);
        } catch (Throwable ignored) { }
        return new int[] { w, h };
    }
}
