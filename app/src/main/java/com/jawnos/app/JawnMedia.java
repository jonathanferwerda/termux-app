package com.jawnos.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The house's one playback owner.
 *
 * Before this, {@code media.player} kept a private MediaPlayer, so whatever
 * jawn played existed only inside the device bridge: no title, no lockscreen,
 * no headset buttons, and nothing a car or the Assistant could see. Here the
 * player and an {@link android.media.session.MediaSession} live together, so
 * one clip set through the bridge is the phone's now-playing for as long as it
 * plays.
 *
 * - **One of each.** A process-wide singleton holds the player, the session
 *   and the audio focus that goes with them. Setting a source replaces both
 *   the player and the metadata, so nothing can outlive a stop.
 * - **The session runs on its own looper.** {@link MediaSession} needs a
 *   thread with a Looper and the device bridge answers on pool threads, so a
 *   small "jawn-media" thread carries the callbacks; the player calls stay
 *   synchronous on the caller's thread, which is what keeps a
 *   {@code media.player} reply honest.
 * - **The metadata is the file's own.** Title, artist, album and duration come
 *   from {@link MediaMetadataRetriever}; an unreadable tag leaves an empty
 *   string rather than an error, because a clip with no tags is still a clip.
 * - **Audio focus is polite.** Focus is requested with an
 *   {@link AudioFocusRequest} before playback and abandoned on stop; any loss
 *   pauses, and nothing resumes itself afterwards.
 *
 * The player is deliberately a single clip, not a queue: there is no next or
 * previous to move to, so those actions exist only so a headset key lands on
 * this session instead of another app.
 */
public final class JawnMedia {

    private static final String LOG_TAG = "JawnMedia";
    private static final String SESSION_TAG = "JawnOS";
    private static final String CHANNEL_ID = "jawn_media";
    private static final int NOTIFICATION_ID = 0x4a4d;

    private static final String STATE_IDLE = "idle";
    private static final String STATE_PLAYING = "playing";
    private static final String STATE_PAUSED = "paused";
    private static final String STATE_STOPPED = "stopped";
    private static final String STATE_COMPLETED = "completed";

    private static final Object LOCK = new Object();
    private static volatile JawnMedia instance;

    /** The one player for the whole process; builds it on first use. */
    public static JawnMedia get(Context context) {
        JawnMedia media = instance;
        if (media != null) return media;
        synchronized (LOCK) {
            if (instance == null) {
                Context app = context == null ? null : context.getApplicationContext();
                if (app == null) app = context;
                if (app == null) return null;
                instance = new JawnMedia(app);
            }
            return instance;
        }
    }

    /** The player if one exists; never builds one (Silence, teardown). */
    public static JawnMedia current() {
        return instance;
    }

    /** Release the player and the session; the next get() builds fresh ones.
     *  Called from the device bridge's own teardown, so a stopped jawn leaves
     *  no session behind pretending the phone is still playing. */
    public static void releaseAll() {
        JawnMedia media;
        synchronized (LOCK) {
            media = instance;
            instance = null;
        }
        if (media != null) media.release();
    }

    private final Context app;
    private final HandlerThread thread;
    private final Handler handler;
    private final AudioManager audio;

    private MediaSession session;
    private MediaPlayer player;
    private AudioFocusRequest focusRequest;
    private boolean focused;

    private String state = STATE_IDLE;
    private String title = "";
    private String artist = "";
    private String album = "";
    private long durationMs = -1;

    private JawnMedia(Context context) {
        app = context;
        audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        thread = new HandlerThread("jawn-media");
        thread.start();
        handler = new Handler(thread.getLooper());
        buildSession();
    }

    /** MediaSession's own Handler needs a Looper, so it is built on the media
     *  thread even when the first caller is a device-bridge pool thread. */
    private void buildSession() {
        final CountDownLatch ready = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override public void run() {
                try {
                    MediaSession fresh = new MediaSession(app, SESSION_TAG);
                    fresh.setCallback(callback);
                    fresh.setPlaybackToLocal(audioAttributes());
                    session = fresh;
                } catch (Throwable t) {
                    Log.w(LOG_TAG, "media session could not start", t);
                } finally {
                    ready.countDown();
                }
            }
        });
        try {
            ready.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static AudioAttributes audioAttributes() {
        return new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();
    }

    /** Hardware keys, the lockscreen, a car and the Assistant all arrive here. */
    private final MediaSession.Callback callback = new MediaSession.Callback() {
        @Override public void onPlay() { resume(); }
        @Override public void onPause() { pause(); }
        @Override public void onStop() { stop(); }
        @Override public void onSkipToNext() { skip(1); }
        @Override public void onSkipToPrevious() { skip(-1); }
        @Override public void onSeekTo(long positionMs) { seekTo(positionMs); }
    };

    /** The token a {@link JawnMediaBrowserService} publishes, or null. */
    public MediaSession.Token sessionToken() {
        MediaSession current = session;
        return current == null ? null : current.getSessionToken();
    }

    /**
     * Set a source and start it. Returns the duration in milliseconds (0 when
     * the file carries none), or throws what MediaPlayer threw so the bridge
     * can answer "ok": false exactly as it did before.
     */
    public synchronized long play(String path) throws Exception {
        stopLocked();
        if (path == null || path.isEmpty()) throw new IllegalArgumentException("no path");

        String nextTitle = "";
        String nextArtist = "";
        String nextAlbum = "";
        long nextDuration = -1;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(path);
            nextTitle = tag(retriever, MediaMetadataRetriever.METADATA_KEY_TITLE);
            nextArtist = tag(retriever, MediaMetadataRetriever.METADATA_KEY_ARTIST);
            nextAlbum = tag(retriever, MediaMetadataRetriever.METADATA_KEY_ALBUM);
            nextDuration = number(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (Throwable t) {
            // A clip without readable tags still plays; only the title is blank.
            Log.w(LOG_TAG, "media metadata unreadable", t);
        } finally {
            try { retriever.release(); } catch (Throwable ignored) { }
        }

        MediaPlayer fresh = new MediaPlayer();
        try {
            fresh.setAudioAttributes(audioAttributes());
            fresh.setDataSource(path);
            fresh.prepare();
            fresh.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer finished) { completed(); }
            });
            fresh.start();
        } catch (Exception e) {
            try { fresh.release(); } catch (Throwable ignored) { }
            state = STATE_IDLE;
            throw e;
        }

        player = fresh;
        title = nextTitle;
        artist = nextArtist;
        album = nextAlbum;
        durationMs = nextDuration;
        if (durationMs <= 0) {
            try { durationMs = fresh.getDuration(); } catch (Throwable ignored) { }
        }
        if (durationMs < 0) durationMs = 0;
        state = STATE_PLAYING;
        requestFocus();
        setActive(true);
        publishMetadata();
        publishState();
        postNotification();
        return durationMs;
    }

    public synchronized void pause() {
        if (player == null) return;
        try { if (player.isPlaying()) player.pause(); } catch (Throwable t) { Log.w(LOG_TAG, "pause failed", t); }
        state = STATE_PAUSED;
        abandonFocus();
        publishState();
        postNotification();
    }

    public synchronized void resume() {
        if (player == null) return; // nothing loaded: a play key has nothing to start
        requestFocus();
        try {
            player.start();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "resume failed", t);
            return;
        }
        state = STATE_PLAYING;
        setActive(true);
        publishState();
        postNotification();
    }

    public synchronized void stop() {
        boolean had = player != null || !STATE_IDLE.equals(state);
        stopLocked();
        state = had ? STATE_STOPPED : STATE_IDLE;
        setActive(false);
        publishState();
        cancelNotification();
    }

    public synchronized void seekTo(long positionMs) {
        if (player == null || positionMs < 0) return;
        long target = positionMs;
        if (durationMs > 0 && target > durationMs) target = durationMs;
        try {
            player.seekTo((int) Math.min(target, Integer.MAX_VALUE));
        } catch (Throwable t) {
            Log.w(LOG_TAG, "seek failed", t);
        }
        publishState();
    }

    /** One source, no queue: there is nowhere to skip to, but the action is
     *  still advertised so a headset or car key stays on this session. */
    private void skip(int direction) {
        publishState();
    }

    /** Release the player and the session entirely. */
    public synchronized void release() {
        stopLocked();
        state = STATE_IDLE;
        cancelNotification();
        MediaSession gone = session;
        session = null;
        if (gone != null) {
            try { gone.setCallback(null); } catch (Throwable ignored) { }
            try { gone.setActive(false); } catch (Throwable ignored) { }
            try { gone.release(); } catch (Throwable ignored) { }
        }
        handler.post(new Runnable() {
            @Override public void run() { thread.quitSafely(); }
        });
    }

    /** What the lockscreen, Bluetooth, a car and {@code media.*} read. */
    public synchronized JSONObject nowPlaying() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("playing", STATE_PLAYING.equals(state));
            out.put("title", title);
            out.put("artist", artist);
            out.put("album", album);
            out.put("duration_ms", durationMs < 0 ? 0 : durationMs);
            out.put("position_ms", position());
            out.put("package", app.getPackageName());
            out.put("state", state);
        } catch (JSONException ignored) {
            // a fresh object cannot reject these keys and types
        }
        return out;
    }

    /**
     * One control verb for {@code media.control}:
     * play | pause | stop | toggle | next | prev | seek (position_ms).
     * Unknown actions answer ok:false with the current context, never throw.
     */
    public synchronized JSONObject control(JSONObject args) {
        String action = args == null ? "toggle" : args.optString("action", "toggle");
        if ("play".equals(action)) {
            resume();
        }
        else if ("pause".equals(action)) {
            pause();
        }
        else if ("stop".equals(action)) {
            stop();
        }
        else if ("toggle".equals(action) || "playpause".equals(action) || "play_pause".equals(action)) {
            if (STATE_PLAYING.equals(state)) pause();
            else resume();
        }
        else if ("next".equals(action)) {
            skip(1);
        }
        else if ("prev".equals(action) || "previous".equals(action)) {
            skip(-1);
        }
        else if ("seek".equals(action)) {
            seekTo(args == null ? 0 : args.optLong("position_ms", 0));
        }
        else {
            JSONObject bad = nowPlaying();
            try {
                bad.put("ok", false);
                bad.put("error", "unknown action");
            } catch (JSONException ignored) { }
            return bad;
        }
        return nowPlaying();
    }

    // --- playback internals ------------------------------------------------

    private void stopLocked() {
        if (player != null) {
            try { if (player.isPlaying()) player.pause(); } catch (Throwable ignored) { }
            try { player.stop(); } catch (Throwable ignored) { }
            try { player.release(); } catch (Throwable ignored) { }
            player = null;
        }
        abandonFocus();
    }

    /** The clip ran to its end: stop counting, give the focus back, and drop
     *  the now-playing notice without releasing the player (seek/resume work). */
    private synchronized void completed() {
        if (player == null) return;
        state = STATE_COMPLETED;
        abandonFocus();
        publishState();
        cancelNotification();
    }

    private long position() {
        if (player == null) return 0;
        try {
            long pos = player.getCurrentPosition();
            return pos < 0 ? 0 : pos;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void setActive(boolean active) {
        MediaSession current = session;
        if (current == null) return;
        try { current.setActive(active); } catch (Throwable t) { Log.w(LOG_TAG, "session active flag failed", t); }
    }

    private void publishMetadata() {
        MediaSession current = session;
        if (current == null) return;
        try {
            MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album);
            if (durationMs > 0) meta.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
            current.setMetadata(meta.build());
        } catch (Throwable t) {
            Log.w(LOG_TAG, "media metadata publish failed", t);
        }
    }

    private void publishState() {
        MediaSession current = session;
        if (current == null) return;
        try {
            current.setPlaybackState(playbackState());
        } catch (Throwable t) {
            Log.w(LOG_TAG, "playback state publish failed", t);
        }
    }

    private PlaybackState playbackState() {
        int code = PlaybackState.STATE_NONE;
        float speed = 0f;
        if (STATE_PLAYING.equals(state)) {
            code = PlaybackState.STATE_PLAYING;
            speed = 1f;
        }
        else if (STATE_PAUSED.equals(state)) {
            code = PlaybackState.STATE_PAUSED;
        }
        else if (STATE_STOPPED.equals(state) || STATE_COMPLETED.equals(state)) {
            code = PlaybackState.STATE_STOPPED;
        }
        PlaybackState.Builder built = new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO)
            .setState(code, position(), speed, SystemClock.elapsedRealtime());
        if (durationMs > 0) built.setBufferedPosition(durationMs);
        return built.build();
    }

    // --- audio focus -------------------------------------------------------

    private void requestFocus() {
        if (audio == null) return;
        try {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(audioAttributes())
                    // The media thread, not the main looper: pausing takes the
                    // player's monitor, which a clip's prepare() may hold.
                    .setOnAudioFocusChangeListener(new AudioManager.OnAudioFocusChangeListener() {
                        @Override public void onAudioFocusChange(int change) { focusChanged(change); }
                    }, handler)
                    .build();
            }
            focused = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "audio focus request failed", t);
            focused = false;
        }
    }

    private void abandonFocus() {
        if (audio == null || focusRequest == null || !focused) return;
        try { audio.abandonAudioFocusRequest(focusRequest); } catch (Throwable ignored) { }
        focused = false;
    }

    /** A call, a car prompt or another player took the stream: pause, and do
     *  not resume by ourselves when the focus comes back. */
    private void focusChanged(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS
            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            focused = false;
            pause();
        }
        else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focused = true;
        }
    }

    // --- now-playing notice ------------------------------------------------

    /** A platform MediaStyle notice is what puts transport controls on the
     *  lockscreen and in the shade; no androidx.media, no foreground service. */
    private void postNotification() {
        MediaSession current = session;
        if (current == null) return;
        try {
            NotificationManager manager =
                (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Now playing", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("What JawnOS is playing");
            channel.setShowBadge(false);
            channel.setSound(null, null);
            manager.createNotificationChannel(channel);

            String heading = title.isEmpty() ? "JawnOS" : title;
            String line = artist.isEmpty() ? album : artist;
            Notification notice = new Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(heading)
                .setContentText(line)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(STATE_PLAYING.equals(state))
                .setStyle(new Notification.MediaStyle().setMediaSession(current.getSessionToken()))
                .build();
            manager.notify(NOTIFICATION_ID, notice);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "now-playing notification failed", t);
        }
    }

    private void cancelNotification() {
        try {
            NotificationManager manager =
                (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.cancel(NOTIFICATION_ID);
        } catch (Throwable ignored) { }
    }

    // --- small readers -----------------------------------------------------

    private static String tag(MediaMetadataRetriever retriever, int key) {
        try {
            String value = retriever.extractMetadata(key);
            return value == null ? "" : value.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static long number(String value) {
        if (value == null || value.trim().isEmpty()) return -1;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
