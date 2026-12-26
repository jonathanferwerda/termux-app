package com.jawnos.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The house's notification policy, above the passive listener.
 *
 * There is no notification-assistant role here, on purpose. The platform's
 * {@code android.service.notification.NotificationAssistantService} and
 * {@code RoleManager.ROLE_NOTIFICATION_ASSISTANT} are both {@code @SystemApi}:
 * neither is in the public android-36 SDK this app compiles against (checked
 * with javap against {@code $ANDROID_SDK/platforms/android-36/android.jar}),
 * and the binding permission
 * {@code android.permission.BIND_NOTIFICATION_ASSISTANT_SERVICE} is
 * signature-only. A sideloaded build can therefore never be bound as the
 * assistant, so this class registers nothing, asks for nothing and opens no
 * dialog that cannot list the app: the assistant verbs report
 * {@code supported:false} with a reason instead.
 *
 * What is usable is the notification access the person can grant.
 * {@link JawnNotificationListener} hands each posted notification here; this
 * class coalesces the burst into one house cue (the listener's old debounce)
 * and, when the person turns "quiet noisy channels" on, snoozes a channel that
 * keeps repeating through the listener's public
 * {@link NotificationListenerService#snoozeNotification}. The platform's
 * ranking is consulted first: a high-importance or conversation notification
 * is never quieted.
 *
 * Nothing here stores a notification's title, text or reply. The repeat
 * counters are keyed by package and channel id only, live in memory, and are
 * dropped when the process ends.
 */
public final class JawnNotificationPolicy {

    private JawnNotificationPolicy() { }

    /** The refusal both assistant verbs report; the role is system API only. */
    static final String REASON_SYSTEM_API = "notification_assistant_is_system_api";

    static final String PREFS = "jawn_notification_assistant";
    static final String KEY_CONFIG = "config";

    private static final long CUE_DEBOUNCE_MS = 1500L;
    private static final long CONFIG_TTL_MS = 5000L;
    private static final int MAX_TRACKED_CHANNELS = 64;
    private static final int MAX_QUIETED_PER_SWEEP = 8;

    // Defaults are conservative: silencing is destructive, so it is off until
    // the person asks for it.
    private static final boolean DEFAULT_ENABLED = true;
    private static final boolean DEFAULT_SUMMARIZE = true;
    private static final boolean DEFAULT_SUGGEST_REPLIES = true;
    private static final boolean DEFAULT_SILENCE_NOISY = false;
    private static final int DEFAULT_QUIET_AFTER = 4;
    private static final int MIN_QUIET_AFTER = 2;
    private static final int MAX_QUIET_AFTER = 20;
    private static final int DEFAULT_QUIET_WINDOW_MINUTES = 10;
    private static final int MIN_QUIET_WINDOW_MINUTES = 1;
    private static final int MAX_QUIET_WINDOW_MINUTES = 120;
    private static final int DEFAULT_SNOOZE_MINUTES = 60;
    private static final int MIN_SNOOZE_MINUTES = 1;
    private static final int MAX_SNOOZE_MINUTES = 1440;

    private static final Object LOCK = new Object();

    /** package/channel -> {count, window start (elapsedRealtime)}. No text. */
    private static final LinkedHashMap<String, long[]> RECENT =
        new LinkedHashMap<String, long[]>();

    private static volatile JSONObject cachedConfig;
    private static volatile long cachedConfigAt;
    private static Handler cueHandler;
    private static Runnable cueRunnable;

    // --- what the listener calls -------------------------------------------

    /**
     * One posted notification: cue the house after the burst settles, then
     * apply the quiet policy. Called by {@link JawnNotificationListener} so
     * this stays the single path and the listener keeps no policy of its own.
     */
    static void onPosted(JawnNotificationListener listener, StatusBarNotification sbn,
                         NotificationListenerService.RankingMap rankingMap) {
        if (listener == null || sbn == null) return;
        Context context = listener.getApplicationContext();
        if (context == null) return;
        if (context.getPackageName().equals(sbn.getPackageName())) return;
        JSONObject config = cachedConfig(context);
        // The switch is the policy's off switch: no cue, no quiet. It defaults
        // on, so nothing changes until the person turns it off.
        if (!boolValue(config, "enabled", DEFAULT_ENABLED)) return;
        // Media/transport playback controls (browser/social video or audio, the
        // system media carousel) repost on every playback tick; they stay in the
        // shade for the person, but never cue the house or get quieted/snoozed.
        // Web push and real messages carry no media session and proceed below.
        if (isMediaNotification(sbn)) return;
        try {
            cueSoon(context);
        } catch (Throwable t) {
            JawnLog.append("assistant: cue failed: " + t);
        }
        try {
            maybeQuiet(listener, sbn, rankingMap, config);
        } catch (Throwable t) {
            JawnLog.append("assistant: quiet check failed: " + t);
        }
    }

    /**
     * Extract the media/transport signals from one posted notification and ask
     * the pure {@link JawnNotificationMedia#decide} rule. Never throws: an
     * extraction failure reports not-media so the normal cue path is kept.
     */
    static boolean isMediaNotification(StatusBarNotification sbn) {
        if (sbn == null) return false;
        Notification n = sbn.getNotification();
        if (n == null) return false;
        String category = null;
        boolean hasSession = false;
        String template = null;
        try {
            category = n.category;
        } catch (Throwable ignored) { }
        try {
            if (n.extras != null) {
                hasSession = n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION);
                CharSequence extraTemplate =
                    n.extras.getCharSequence(Notification.EXTRA_TEMPLATE);
                if (extraTemplate != null) template = extraTemplate.toString();
            }
        } catch (Throwable ignored) { }
        return JawnNotificationMedia.decide(category, hasSession, template);
    }

    /** One debounced house check per burst, as the listener always did. */
    private static void cueSoon(Context context) {
        final Context app = context.getApplicationContext();
        synchronized (LOCK) {
            Handler handler = ensureCueHandler();
            if (cueRunnable != null) handler.removeCallbacks(cueRunnable);
            cueRunnable = new Runnable() {
                @Override public void run() {
                    JawnPhoneBridge.notifyHouse(app, "notification");
                }
            };
            handler.postDelayed(cueRunnable, CUE_DEBOUNCE_MS);
        }
    }

    private static Handler ensureCueHandler() {
        if (cueHandler == null) cueHandler = new Handler(Looper.getMainLooper());
        return cueHandler;
    }

    /**
     * Quiet a channel that has repeated past the person's threshold. The
     * platform's ranking gates it: important and conversational notifications
     * are left alone, and an ongoing/foreground one is never snoozed.
     */
    private static void maybeQuiet(JawnNotificationListener listener, StatusBarNotification sbn,
                                   NotificationListenerService.RankingMap rankingMap,
                                   JSONObject config) {
        if (!boolValue(config, "enabled", DEFAULT_ENABLED)) return;
        if (!boolValue(config, "silence_noisy", DEFAULT_SILENCE_NOISY)) return;

        Notification notification = sbn.getNotification();
        if (notification == null) return;
        if (!sbn.isClearable()) return;
        int flags = notification.flags;
        if ((flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE)) != 0) {
            return;
        }
        if (isImportant(sbn, rankingMap)) return;

        String channel = channelOf(notification);
        String key = sbn.getPackageName() + "/" + channel;
        int threshold = intValue(config, "quiet_after", DEFAULT_QUIET_AFTER,
            MIN_QUIET_AFTER, MAX_QUIET_AFTER);
        long windowMs = intValue(config, "quiet_window_minutes", DEFAULT_QUIET_WINDOW_MINUTES,
            MIN_QUIET_WINDOW_MINUTES, MAX_QUIET_WINDOW_MINUTES) * 60000L;
        int snoozeMinutes = intValue(config, "snooze_minutes", DEFAULT_SNOOZE_MINUTES,
            MIN_SNOOZE_MINUTES, MAX_SNOOZE_MINUTES);

        boolean quiet;
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            long[] slot = RECENT.get(key);
            if (slot == null || now - slot[1] > windowMs) slot = new long[] {0L, now};
            slot[0]++;
            if (!RECENT.containsKey(key) && RECENT.size() >= MAX_TRACKED_CHANNELS) {
                Map.Entry<String, long[]> eldest = RECENT.entrySet().iterator().next();
                RECENT.remove(eldest.getKey());
            }
            RECENT.put(key, slot);
            quiet = slot[0] >= threshold;
            if (quiet) RECENT.remove(key);
        }
        if (!quiet) return;

        long durationMs = snoozeMinutes * 60000L;
        int quieted = snoozeChannel(listener, sbn.getPackageName(), channel, durationMs);
        if (quieted == 0 && listener.snoozeKey(sbn.getKey(), durationMs)) quieted = 1;
        if (quieted > 0) {
            JawnLog.append("assistant: quieted " + quieted + " repeating notification"
                + (quieted == 1 ? "" : "s"));
        }
    }

    /**
     * True when the platform ranks this notification as important or as a
     * conversation. Both mean "a person wants this now"; the count never
     * overrides that.
     */
    private static boolean isImportant(StatusBarNotification sbn,
                                       NotificationListenerService.RankingMap rankingMap) {
        if (rankingMap == null) return false;
        try {
            NotificationListenerService.Ranking ranking =
                new NotificationListenerService.Ranking();
            if (!rankingMap.getRanking(sbn.getKey(), ranking)) return false;
            if (ranking.getImportance() >= NotificationManager.IMPORTANCE_HIGH) return true;
            try {
                if (ranking.isConversation()) return true;
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
        return false;
    }

    /**
     * Snooze every clearable notification from this package and channel, so
     * the repeat already in the shade goes quiet with the newest one. Bounded,
     * and each key is snoozed through the listener's public API.
     */
    private static int snoozeChannel(JawnNotificationListener listener, String pkg,
                                     String channel, long durationMs) {
        int quieted = 0;
        StatusBarNotification[] active = listener.activeSnapshot();
        if (active != null) {
            for (StatusBarNotification other : active) {
                if (quieted >= MAX_QUIETED_PER_SWEEP) break;
                if (other == null || other.getNotification() == null) continue;
                if (!pkg.equals(other.getPackageName())) continue;
                if (!channel.equals(channelOf(other.getNotification()))) continue;
                if (!other.isClearable()) continue;
                int otherFlags = other.getNotification().flags;
                if ((otherFlags & (Notification.FLAG_ONGOING_EVENT
                        | Notification.FLAG_FOREGROUND_SERVICE)) != 0) continue;
                if (listener.snoozeKey(other.getKey(), durationMs)) quieted++;
            }
        }
        return quieted;
    }

    private static String channelOf(Notification notification) {
        try {
            String id = notification.getChannelId();
            return id == null ? "" : id;
        } catch (Throwable t) {
            return "";
        }
    }

    // --- config -------------------------------------------------------------

    /** The saved config, normalized. Never null. */
    static JSONObject getConfig(Context context) {
        JSONObject raw = null;
        try {
            String saved = prefs(context).getString(KEY_CONFIG, null);
            if (saved != null) raw = new JSONObject(saved);
        } catch (Throwable ignored) { }
        return normalizeConfig(raw);
    }

    /** Store a normalized config and answer with what was stored. */
    static JSONObject setConfig(Context context, JSONObject config) {
        JSONObject normalized = normalizeConfig(config);
        try {
            prefs(context).edit().putString(KEY_CONFIG, normalized.toString()).apply();
        } catch (Throwable ignored) { }
        cachedConfig = normalized;
        cachedConfigAt = SystemClock.elapsedRealtime();
        synchronized (LOCK) { RECENT.clear(); }
        return normalized;
    }

    private static JSONObject cachedConfig(Context context) {
        long now = SystemClock.elapsedRealtime();
        JSONObject config = cachedConfig;
        if (config != null && now - cachedConfigAt < CONFIG_TTL_MS) return config;
        config = getConfig(context);
        cachedConfig = config;
        cachedConfigAt = now;
        return config;
    }

    /**
     * Every key is re-derived from the raw object: unknown keys are dropped,
     * booleans accept the shapes the bridge sends, and the counts stay in
     * their band.
     */
    private static JSONObject normalizeConfig(JSONObject raw) {
        if (raw == null) raw = new JSONObject();
        JSONObject out = new JSONObject();
        try {
            out.put("enabled", boolValue(raw, "enabled", DEFAULT_ENABLED));
            out.put("summarize", boolValue(raw, "summarize", DEFAULT_SUMMARIZE));
            out.put("suggest_replies",
                boolValue(raw, "suggest_replies", DEFAULT_SUGGEST_REPLIES));
            out.put("silence_noisy",
                boolValue(raw, "silence_noisy", DEFAULT_SILENCE_NOISY));
            out.put("quiet_after", intValue(raw, "quiet_after", DEFAULT_QUIET_AFTER,
                MIN_QUIET_AFTER, MAX_QUIET_AFTER));
            out.put("quiet_window_minutes",
                intValue(raw, "quiet_window_minutes", DEFAULT_QUIET_WINDOW_MINUTES,
                    MIN_QUIET_WINDOW_MINUTES, MAX_QUIET_WINDOW_MINUTES));
            out.put("snooze_minutes", intValue(raw, "snooze_minutes", DEFAULT_SNOOZE_MINUTES,
                MIN_SNOOZE_MINUTES, MAX_SNOOZE_MINUTES));
        } catch (Throwable ignored) { }
        return out;
    }

    static boolean boolValue(JSONObject raw, String key, boolean fallback) {
        if (raw == null || !raw.has(key)) return fallback;
        Object value = raw.opt(key);
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).doubleValue() != 0;
        if (value instanceof String) {
            String text = ((String) value).trim().toLowerCase(Locale.US);
            if (text.equals("1") || text.equals("true") || text.equals("yes")
                    || text.equals("on")) {
                return true;
            }
            if (text.equals("0") || text.equals("false") || text.equals("no")
                    || text.equals("off") || text.isEmpty()) {
                return false;
            }
        }
        return fallback;
    }

    static int intValue(JSONObject raw, String key, int fallback, int min, int max) {
        int value = fallback;
        if (raw != null && raw.has(key)) {
            Object candidate = raw.opt(key);
            if (candidate instanceof Number) {
                value = ((Number) candidate).intValue();
            } else if (candidate instanceof String) {
                try {
                    value = (int) Double.parseDouble(((String) candidate).trim());
                } catch (Throwable ignored) { }
            }
        }
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    // --- what the assistant verbs answer ------------------------------------

    /**
     * The role does not exist for this app on any Android version, so the
     * answer is the same on every API level: not supported, not available,
     * not held, with the reason. The config is still the usable half.
     */
    static JSONObject status(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("supported", false);
            out.put("available", false);
            out.put("held", false);
            out.put("reason", REASON_SYSTEM_API);
            out.put("config", getConfig(context));
        } catch (Throwable ignored) { }
        return out;
    }

    /**
     * No dialog is opened: the role screen cannot list an app that does not
     * hold the signature permission, so asking would only mislead. The caller
     * gets a stable refusal with its own reason string.
     */
    static JSONObject requestRole() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("supported", false);
            out.put("available", false);
            out.put("held", false);
            out.put("opened", false);
            out.put("reason", "system_api");
        } catch (Throwable ignored) { }
        return out;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
