package com.jawnos.app;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The displays this device offers, and the launch that puts the house's own
 * surface onto one of them.
 *
 * A phone on a dock, or a tablet with a USB-C/HDMI screen, has more than its
 * built-in panel: DisplayManager lists the logical displays and
 * ActivityOptions.setLaunchDisplayId() starts an activity on one. That surface
 * draws local state only - nothing here touches the network.
 */
final class JawnDisplays {

    /** setLaunchDisplayId arrived in API 26; below it there is one display. */
    static final int MIN_API = 26;

    private JawnDisplays() { }

    static boolean supported() {
        return Build.VERSION.SDK_INT >= MIN_API;
    }

    static DisplayManager manager(Context context) {
        if (context == null) return null;
        try {
            return (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Display display(Context context, int displayId) {
        if (!supported() || displayId < 0) return null;
        try {
            DisplayManager dm = manager(context);
            return dm == null ? null : dm.getDisplay(displayId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * One row per display in the system's own order (the default is first):
     * {id, name, flags, state, width, height, refresh, presentation}.
     */
    static JSONArray list(Context context) {
        JSONArray out = new JSONArray();
        try {
            DisplayManager dm = manager(context);
            Display[] displays = dm == null ? null : dm.getDisplays();
            if (displays == null) return out;
            for (Display d : displays) {
                JSONObject entry = entry(d);
                if (entry != null) out.put(entry);
            }
        } catch (Throwable t) {
            JawnLog.append("display: list failed: " + t);
        }
        return out;
    }

    /** The same row as {@link #list} for one display, or null when it is gone. */
    static JSONObject describe(Context context, int displayId) {
        return entry(display(context, displayId));
    }

    private static JSONObject entry(Display display) {
        if (display == null) return null;
        try {
            JSONObject o = new JSONObject();
            String name = display.getName();
            o.put("id", display.getDisplayId());
            o.put("name", name == null || name.isEmpty()
                ? "Display " + display.getDisplayId() : name);
            o.put("flags", display.getFlags());
            o.put("state", display.getState());
            o.put("width", display.getWidth());
            o.put("height", display.getHeight());
            // A float's last bits are noise in a status payload.
            o.put("refresh", Math.round(display.getRefreshRate() * 100.0) / 100.0);
            o.put("presentation", (display.getFlags() & Display.FLAG_PRESENTATION) != 0);
            return o;
        } catch (Throwable t) {
            JawnLog.append("display: describe failed: " + t);
            return null;
        }
    }

    /** The activity, marked so it is a separate task on that display. */
    static Intent intent(Context context, int displayId) {
        Intent intent = new Intent(context, JawnDisplayActivity.class);
        intent.putExtra(JawnDisplayActivity.EXTRA_DISPLAY_ID, displayId);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        return intent;
    }

    /**
     * The launch options that place the activity on the display. Null when the
     * API or the display cannot do it - the caller then does not launch at all,
     * so the status never appears on the phone by accident.
     */
    static Bundle launchOptions(int displayId) {
        if (!supported() || displayId < 0) return null;
        try {
            return ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
        } catch (Throwable t) {
            JawnLog.append("display: options for " + displayId + " failed: " + t);
            return null;
        }
    }

    /** Start {@link JawnDisplayActivity} on one display; true when it launched. */
    static boolean present(Context context, int displayId) {
        if (context == null) return false;
        if (display(context, displayId) == null) return false;
        Bundle options = launchOptions(displayId);
        if (options == null) return false;
        try {
            context.startActivity(intent(context, displayId), options);
            return true;
        } catch (Throwable t) {
            JawnLog.append("display: present " + displayId + " failed: " + t);
            return false;
        }
    }
}
