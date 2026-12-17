package com.jawnos.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android 16 live updates: a progress-centric notification the system promotes
 * above ordinary notices, in the status bar, while an appointment, a trip or a
 * delivery is running.
 *
 * The shell posts one with notification.progress_start, refreshes it with
 * notification.progress_update and takes it down with notification.progress_end.
 * Every live update rides its own channel (jawn_live): low importance and no
 * sound, because the same notice is redrawn on each step; the promotion is what
 * makes it visible, not an alert. JawnNotify and the app's other channels are
 * untouched.
 *
 * Android 16 (API 36) is the first release with Notification.ProgressStyle, and
 * only a promoted-ongoing notice gets the chip. Below 36 the same verbs post a
 * plain progress notification: no crash, no missing verb, no chip.
 *
 * On promotion: the platform stub this app compiles against (API 36, platform
 * revision 2) has Notification.FLAG_PROMOTED_ONGOING and
 * Notification.Builder.setFlag(int, boolean), but not
 * setRequestPromotedOngoing (checked with javap against the SDK's android.jar;
 * only the newer published API reference lists that method). setFlag is the
 * same request and is what runs here.
 *
 * Ids: a caller names its notice with an int, but the value is folded into a
 * fixed window above ID_BASE, so a bad id can neither cancel another notice nor
 * overflow. At most MAX_ACTIVE are live at once; the oldest is evicted.
 *
 * Nothing here logs a notice's text or id: a live update names a person's
 * appointment or trip.
 */
final class JawnLiveUpdate {
    static final String CHANNEL = "jawn_live";
    private static final String TAG = "JawnLiveUpdate";
    // One tag keeps live updates out of JawnNotify's groups and summaries.
    private static final String NOTIFY_TAG = "jawn-live";
    private static final int DEFAULT_MAX = 100;
    private static final int ID_BASE = 0x6a772000;
    private static final int ID_SPAN = 1000;
    private static final int MAX_ACTIVE = 8;
    private static final int MAX_SEGMENTS = 8;
    // setShortCriticalText fills a chip: the platform asks for about seven glyphs.
    private static final int SHORT_TEXT_MAX = 8;

    // Insertion order is the eviction order; bounded by MAX_ACTIVE.
    private static final Map<Integer, Live> ACTIVE = new LinkedHashMap<>();

    private JawnLiveUpdate() { }

    /** Post (or replace) a live update. */
    static JSONObject start(Context context, JSONObject args) throws Exception {
        return post(context, args, false);
    }

    /** Refresh a live update; an id that is no longer live is posted afresh. */
    static JSONObject update(Context context, JSONObject args) throws Exception {
        return post(context, args, true);
    }

    /** Take a live update down. Safe when it is already gone. */
    static JSONObject end(Context context, int id) throws Exception {
        // An id-less end would fold to the first slot and cancel a notice the
        // caller never owned, so it is refused rather than guessed.
        if (id <= 0) throw new IllegalArgumentException("progress_end needs the id progress_start returned");
        int bounded = boundId(id);
        synchronized (ACTIVE) {
            ACTIVE.remove(bounded);
        }
        NotificationManager manager = manager(context);
        if (manager != null) manager.cancel(NOTIFY_TAG, bounded);
        JSONObject result = new JSONObject();
        result.put("id", bounded);
        result.put("active", size());
        return result;
    }

    private static JSONObject post(Context context, JSONObject args, boolean isUpdate) throws Exception {
        JSONObject spec = args == null ? new JSONObject() : args;
        NotificationManager manager = manager(context);
        if (manager == null) throw new IllegalStateException("no notification manager");
        // An id-less caller still gets a slot, spread by the clock so a burst
        // does not overwrite one notice with the next.
        int id = boundId(spec.has("id") ? spec.optInt("id", 1)
                                        : (int) (System.currentTimeMillis() & 0x7fffffff));
        Notification built;
        synchronized (ACTIVE) {
            Live live = isUpdate ? ACTIVE.get(id) : null;
            if (live == null) {
                while (ACTIVE.size() >= MAX_ACTIVE) evictOldest(manager);
                live = new Live(id);
                ACTIVE.put(id, live);
            }
            live.apply(spec);
            // Built under the lock so a concurrent update cannot be half-read.
            built = build(context, live);
        }
        manager.notify(NOTIFY_TAG, id, built);

        JSONObject result = new JSONObject();
        result.put("id", id);
        result.put("live", Build.VERSION.SDK_INT >= 36);
        result.put("promoted", promotes(manager));
        result.put("active", size());
        return result;
    }

    private static Notification build(Context context, Live live) {
        Notification.Builder builder = new Notification.Builder(context, ensureChannel(context));
        int max = Math.max(1, live.max);
        int progress = Math.max(0, Math.min(live.progress, max));
        builder.setSmallIcon(JawnNotify.smallIcon(context, live.icon))
               .setContentText(live.text)
               .setOngoing(true)
               .setOnlyAlertOnce(true)
               .setShowWhen(false)
               .setCategory(Notification.CATEGORY_PROGRESS);
        // No title means the notice keeps the app's own name in the header
        // rather than an English fallback invented here.
        if (!live.title.isEmpty()) builder.setContentTitle(live.title);
        PendingIntent content = contentIntent(context, live);
        if (content != null) builder.setContentIntent(content);
        if (Build.VERSION.SDK_INT >= 36) {
            progressStyle(builder, context, live, max, progress);
        }
        else {
            // Android 15 and below: an ordinary progress bar, no chip.
            builder.setProgress(max, progress, live.indeterminate);
        }
        return builder.build();
    }

    /**
     * The Android 16 style, plus the promotion request. Kept in its own method
     * so no reference to ProgressStyle is in the path older releases run.
     */
    private static void progressStyle(Notification.Builder builder, Context context, Live live,
                                      int max, int progress) {
        List<Notification.ProgressStyle.Segment> segments = segments(live.segments, max);
        int total = 0;
        for (Notification.ProgressStyle.Segment segment : segments) total += segment.getLength();
        if (total <= 0) total = max;

        Notification.ProgressStyle style = new Notification.ProgressStyle();
        style.setProgressSegments(segments);
        style.setProgressIndeterminate(live.indeterminate);
        if (!live.indeterminate) style.setProgress(scale(progress, max, total));
        // The bar is the whole story here; the notice's text and icon keep the
        // app's own colours instead of being recoloured by the progress.
        style.setStyledByProgress(false);
        style.setProgressTrackerIcon(Icon.createWithResource(
            context, JawnNotify.smallIcon(context, live.icon)));
        builder.setStyle(style);

        if (!live.shortText.isEmpty()) {
            builder.setShortCriticalText(live.shortText.length() > SHORT_TEXT_MAX
                ? live.shortText.substring(0, SHORT_TEXT_MAX) : live.shortText);
        }
        // The promoted-ongoing request; see the class comment for why this is
        // setFlag and not setRequestPromotedOngoing.
        builder.setFlag(Notification.FLAG_PROMOTED_ONGOING, true);
    }

    /**
     * The caller's segments, each a length and an optional colour. This API
     * revision's Segment has no label field (verified with javap), so a label is
     * accepted and simply not drawn; with no usable segment, one spans max.
     */
    private static List<Notification.ProgressStyle.Segment> segments(JSONArray spec, int max) {
        List<Notification.ProgressStyle.Segment> out = new ArrayList<>();
        if (spec != null) {
            for (int i = 0; i < spec.length() && out.size() < MAX_SEGMENTS; i++) {
                JSONObject row = spec.optJSONObject(i);
                int length = row == null ? spec.optInt(i, 0)
                                         : row.optInt("length", row.optInt("max", 0));
                if (length < 1) continue;
                Notification.ProgressStyle.Segment segment =
                    new Notification.ProgressStyle.Segment(length);
                if (row != null && row.has("color")) {
                    segment.setColor((int) row.optLong("color", 0));
                }
                out.add(segment);
            }
        }
        if (out.isEmpty()) out.add(new Notification.ProgressStyle.Segment(max));
        return out;
    }

    /** Map progress on 0..max onto the segments' 0..total, rounding up. */
    private static int scale(int progress, int max, int total) {
        if (max <= 0 || total <= 0) return 0;
        long scaled = (long) progress * total;
        int out = (int) ((scaled + max - 1) / max);
        return Math.max(0, Math.min(out, total));
    }

    private static PendingIntent contentIntent(Context context, Live live) {
        if (live.app.isEmpty() && live.url.isEmpty()) return null;
        Intent open;
        if (!live.app.isEmpty()) {
            open = new Intent(context, JawnAppActivity.class);
            open.putExtra(JawnAppActivity.EXTRA_APP, live.app);
        }
        else {
            open = new Intent(context, JawnWebViewActivity.class);
            open.putExtra(JawnWebViewActivity.EXTRA_URL, live.url);
        }
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
            | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getActivity(context, live.id, open, flags);
    }

    private static String ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < 26) return CHANNEL;
        NotificationManager manager = manager(context);
        if (manager == null) return CHANNEL;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL, "Live updates", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Appointments, travel and deliveries in progress");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
        return CHANNEL;
    }

    /** True when the platform will actually draw the promoted chip. */
    private static boolean promotes(NotificationManager manager) {
        if (Build.VERSION.SDK_INT < 36 || manager == null) return false;
        try {
            return manager.canPostPromotedNotifications();
        }
        catch (Throwable t) {
            return false;
        }
    }

    /**
     * Fold any caller id into the window. Idempotent, so the id a verb returns
     * comes back to the next update or end in the same slot.
     */
    private static int boundId(int raw) {
        if (raw >= ID_BASE && raw < ID_BASE + ID_SPAN) return raw;
        return ID_BASE + Math.floorMod(raw, ID_SPAN);
    }

    // Caller holds ACTIVE.
    private static void evictOldest(NotificationManager manager) {
        Iterator<Map.Entry<Integer, Live>> it = ACTIVE.entrySet().iterator();
        if (!it.hasNext()) return;
        Map.Entry<Integer, Live> oldest = it.next();
        it.remove();
        if (manager != null) manager.cancel(NOTIFY_TAG, oldest.getKey());
        Log.d(TAG, "evicted the oldest live update");
    }

    private static int size() {
        synchronized (ACTIVE) {
            return ACTIVE.size();
        }
    }

    private static NotificationManager manager(Context context) {
        return (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    /** What a live update keeps between calls; a later call applies over it. */
    private static final class Live {
        final int id;
        String icon = "";
        String app = "";
        String url = "";
        String title = "";
        String text = "";
        String shortText = "";
        int max = DEFAULT_MAX;
        int progress = 0;
        boolean indeterminate = false;
        JSONArray segments = null;

        Live(int id) {
            this.id = id;
        }

        void apply(JSONObject args) {
            if (args == null) return;
            if (args.has("icon")) icon = args.optString("icon", "");
            if (args.has("app")) app = args.optString("app", "").trim();
            if (args.has("url")) url = args.optString("url", "");
            if (args.has("title")) title = args.optString("title", "");
            if (args.has("text")) text = args.optString("text", "");
            if (args.has("short")) shortText = args.optString("short", "").trim();
            if (args.has("max")) max = Math.max(1, args.optInt("max", DEFAULT_MAX));
            if (args.has("progress")) progress = args.optInt("progress", 0);
            if (args.has("indeterminate")) indeterminate = args.optBoolean("indeterminate", false);
            JSONArray next = args.optJSONArray("segments");
            if (next != null) segments = next;
        }
    }
}
