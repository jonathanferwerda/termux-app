package com.jawnos.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Process;

import androidx.core.content.ContextCompat;

/**
 * Wake the host from outside the app. A peer with adb (or an on-phone
 * automation) sends:
 *
 *   adb shell am broadcast -a com.jawnos.app.JAWN_WAKE \
 *       -n com.jawnos/.app.JawnWakeReceiver
 *
 * Only the shell UID (adb) and this app may use it. Starting jawn is harmless
 * in itself, but the guard keeps another app from keeping the phone awake.
 *
 * The same receiver opens the permission screen for the tree (M4): an
 * `am start` on that non-exported activity is refused when it comes from the
 * app's own shell child, because the tool reports the shell's package and not
 * ours ("package=com.android.shell does not belong to uid=10321"). A broadcast
 * to this exported receiver is allowed, and the start then happens in-process.
 *
 * The tailnet and permission actions exist only in the working build
 * (BuildConfig.SHIPPED is false). A shipped build refuses both, so no stable
 * install accepts a caller-supplied control_url or auth_key; JAWN_WAKE stays
 * available because starting jawn is low risk.
 */
public class JawnWakeReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.jawnos.app.JAWN_WAKE";
    public static final String PERMISSIONS_ACTION = "com.jawnos.app.JAWN_PERMISSIONS";
    /** Turn the tailnet on and start its service. Startup is the app's job
     *  (the VpnService is not exported and the dashboard is not reachable from
     *  the tree), so the tree asks through this receiver. A "control_url"
     *  extra sets the Headscale server; an "auth_key" string extra joins with a
     *  preauth key; without one the node reports a login URL to approve. */
    public static final String TAILNET_ACTION = "com.jawnos.app.JAWN_TAILNET";

    /** The chirp's phone half: capture/play at 48 kHz through the built-in
     *  microphone and speaker, refusing while a Studio USB take is live, and a
     *  slot-paced listener that keeps the neighbour table fresh. The house
     *  sends {@code op} ({@code capture}, {@code play}, {@code listen},
     *  {@code stop}), {@code seconds}, {@code out}/{@code in}, {@code status}
     *  and, for a parsed capture and for {@code listen}, a {@code key} (the
     *  derived chirp key as hex) extra. A {@code listen} without a key idles
     *  with a notification instead of recording. */
    public static final String CHIRP_ACTION = "com.jawnos.app.JAWN_CHIRP";

    /** The always-on wake-word foreground service: op start/stop, with the
     *  mode, preference, cutoff and the voice-state.json path the house's
     *  Sound page reads back. The receiver accepts only the shell UID and its
     *  own, like the other phone controls. */
    public static final String WAKE_WORD_ACTION = "com.jawnos.app.JAWN_WAKE_WORD";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (PERMISSIONS_ACTION.equals(action)) {
            if (com.jawnos.BuildConfig.SHIPPED) {
                JawnLog.append("permissions: refused in a shipped build");
                return;
            }
            if (!allowed()) return;
            JawnLog.append("permissions: opening the grant screen");
            Intent open = new Intent(context, JawnPermissionsActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(open);
            return;
        }
        if (TAILNET_ACTION.equals(action)) {
            if (com.jawnos.BuildConfig.SHIPPED) {
                JawnLog.append("tailnet: refused in a shipped build");
                return;
            }
            if (!allowed()) return;
            String key = intent.getStringExtra("auth_key");
            String server = intent.getStringExtra("control_url");
            if (server != null && !server.trim().isEmpty()
                    && !JawnTailnetController.setControlUrl(context, server)) {
                JawnLog.append("tailnet: refused invalid control_url");
                return;
            }
            android.content.SharedPreferences.Editor e = context
                .getSharedPreferences(JawnTailnetController.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", true);
            if (key != null) e.putString("auth_key", key.trim());
            e.commit();
            JawnLog.append("tailnet: starting (key " + (key != null && !key.trim().isEmpty() ? "given" : "none") + ")");
            JawnTailnetController.startService(context);
            return;
        }
        if (WAKE_WORD_ACTION.equals(action)) {
            if (!allowed()) { return; }
            String op = intent.getStringExtra("op");
            String state = intent.getStringExtra("state");
            if ("stop".equals(op)) {
                String mode = intent.getStringExtra("mode");
                String preference = intent.getStringExtra("preference");
                JawnWakeService.stop(context);
                JawnWakeService.writeStopped(state, mode, preference);
            }
            else if ("start".equals(op)) {
                JawnWakeService.start(context,
                        intent.getStringExtra("mode"),
                        intent.getStringExtra("preference"),
                        intent.getStringExtra("cutoff"),
                        state);
            }
            else {
                JawnLog.append("wake word: unknown op " + op);
            }
            return;
        }
        if (CHIRP_ACTION.equals(action)) {
            if (!allowed()) return;
            String op = intent.getStringExtra("op");
            String status = intent.getStringExtra("status");
            if ("capture".equals(op)) {
                JawnChirpService.startCapture(context,
                        intent.getDoubleExtra("seconds", 3d),
                        intent.getStringExtra("out"), status,
                        intent.getStringExtra("key"));
            }
            else if ("play".equals(op)) {
                JawnChirpService.startPlay(context, intent.getStringExtra("in"), status);
            }
            else if ("listen".equals(op)) {
                JawnChirpService.startListen(context, status, intent.getStringExtra("key"));
            }
            else if ("stop".equals(op)) {
                JawnChirpService.stopListen(context, status);
            }
            else {
                JawnLog.append("chirp: unknown op " + op);
            }
            return;
        }
        if (!ACTION.equals(action)) return;
        int uid = sentFromUid();
        if (!allowed(uid)) {
            JawnLog.append("wake: refused uid " + uid);
            return;
        }
        JawnLog.append("wake: starting jawn (uid " + uid + ")");
        JawnLauncher.setKeepRunning(context, true);
        JawnLauncher.startJawnBackground(context);
        // A peer waking the phone is also the chance to heal a tunnel that died
        // quietly: the service reads the stored enabled and autoconnect choices
        // and the last status, and only then chases it. Started after jawn,
        // because an app with a foreground service is allowed to start another
        // one and a broadcast receiver on its own is background.
        if (JawnTailnetController.isEnabled(context)) {
            try {
                Intent tailnet = new Intent(context, JawnTailnetService.class);
                tailnet.setAction(JawnTailnetService.ACTION_SUPERVISE);
                ContextCompat.startForegroundService(context, tailnet);
            } catch (RuntimeException e) {
                JawnLog.append("wake: tailnet check refused (" + e.getClass().getSimpleName() + ")");
            }
        }
    }

    /** The sender's uid, or -1 when the platform cannot say (API < 34). */
    private int sentFromUid() {
        // getSentFromUid() arrived in API 34 and this tree compiles against 30;
        // reflect so older phones simply skip the guard. An older phone still
        // starts jawn, which is all this receiver is for.
        int uid = -1;
        try {
            Object v = BroadcastReceiver.class.getMethod("getSentFromUid").invoke(this);
            if (v instanceof Integer) uid = (Integer) v;
        } catch (Throwable ignored) {
        }
        return uid;
    }

    private boolean allowed() {
        return allowed(sentFromUid());
    }

    /** Only the shell (adb) and ourselves. */
    private boolean allowed(int uid) {
        return uid == -1 || uid == 2000 || uid == Process.myUid();
    }
}
