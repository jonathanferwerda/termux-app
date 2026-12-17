package com.jawnos.app;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.telecom.CallAudioState;
import android.telecom.Connection;
import android.telecom.DisconnectCause;
import android.telecom.TelecomManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One house call, as Telecom sees it.
 *
 * This is the self-managed path, separate from JawnInCallService: the house
 * account's calls are created here by JawnConnectionService, marked
 * PROPERTY_SELF_MANAGED so Telecom keeps the carrier out of the audio, and
 * carried with VoIP audio so a headset, the car and the call log treat them
 * like any other call. There is no media transport behind them yet - the verbs
 * in JawnVoip place, answer and end the call at the Telecom layer, and the
 * audio path is the next piece of work.
 *
 * A small static registry lets the device bridge reach a live call without the
 * caller holding a Connection object: answer, end and status all go through
 * here. The address is kept only for Telecom; it is never logged and never
 * put in a status reply.
 */
public class JawnConnection extends Connection {

    private static final String LOG_TAG = "JawnConnection";

    public static final String DIRECTION_OUTGOING = "outgoing";
    public static final String DIRECTION_INCOMING = "incoming";

    /** Live connections by id. Reads take a snapshot of the map. */
    private static final Map<String, JawnConnection> LIVE = new ConcurrentHashMap<>();
    private static final AtomicLong SEQ = new AtomicLong(0);

    /**
     * Connection callbacks and setters belong on the service's main thread.
     * The bridge calls in from a client thread, so every state change is
     * posted rather than applied where it was asked for.
     */
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final String id;
    private final String direction;
    private final Uri address;

    /** Mirrors the framework state so status can be read off the main thread. */
    private volatile int state = STATE_NEW;
    private volatile boolean answered;
    private volatile boolean muted;
    private volatile int route = CallAudioState.ROUTE_EARPIECE;
    private volatile boolean finished;

    private JawnConnection(String direction, Uri address) {
        this.id = "house-" + SEQ.incrementAndGet();
        this.direction = direction;
        this.address = address;

        // Self-managed: the app owns the call and Telecom only routes it.
        // VoIP audio keeps the call off the carrier's voice stream; hold and
        // mute are the two things the dialer can usefully ask of a scaffold
        // that has no media yet.
        setConnectionProperties(PROPERTY_SELF_MANAGED);
        setConnectionCapabilities(CAPABILITY_HOLD | CAPABILITY_SUPPORT_HOLD | CAPABILITY_MUTE);
        setAudioModeIsVoip(true);
        if (address != null) setAddress(address, TelecomManager.PRESENTATION_ALLOWED);
        LIVE.put(id, this);
    }

    static JawnConnection outgoing(Uri address) {
        JawnConnection connection = new JawnConnection(DIRECTION_OUTGOING, address);
        connection.setDialing();
        connection.state = STATE_DIALING;
        return connection;
    }

    static JawnConnection incoming(Uri address) {
        JawnConnection connection = new JawnConnection(DIRECTION_INCOMING, address);
        connection.setRinging();
        connection.state = STATE_RINGING;
        return connection;
    }

    // ---- what the bridge asks for ----------------------------------------

    /**
     * Answer whatever is ringing, and stand in for the far end on an outgoing
     * call that is still dialing: with no transport there is nothing else to
     * move it out of DIALING, and leaving it there forever would read as a
     * broken dialer. Returns how many calls were answered.
     */
    static int answerAll() {
        int answeredCount = 0;
        for (JawnConnection connection : snapshotList()) {
            if (connection.state == STATE_RINGING || connection.state == STATE_DIALING) {
                connection.answerFromBridge();
                answeredCount++;
            }
        }
        return answeredCount;
    }

    /** End every live call, locally, the way the in-call screen's hangup does. */
    static int endAll() {
        List<JawnConnection> live = snapshotList();
        for (JawnConnection connection : live) connection.endFromBridge();
        return live.size();
    }

    /** Calls as plain facts: no number, no content. */
    static JSONArray snapshot() {
        JSONArray calls = new JSONArray();
        for (JawnConnection connection : snapshotList()) {
            JSONObject one = new JSONObject();
            try {
                one.put("id", connection.id);
                one.put("direction", connection.direction);
                one.put("state", stateName(connection.state));
                one.put("answered", connection.answered);
                one.put("muted", connection.muted);
                one.put("route", routeName(connection.route));
                one.put("address_present", connection.address != null);
                one.put("voip_audio", true);
                calls.put(one);
            }
            catch (Throwable ignored) { }
        }
        return calls;
    }

    static int liveCount() {
        return LIVE.size();
    }

    private static List<JawnConnection> snapshotList() {
        return new ArrayList<>(LIVE.values());
    }

    // ---- bridge-triggered transitions ------------------------------------

    private void answerFromBridge() {
        MAIN.post(this::answerNow);
    }

    private void endFromBridge() {
        MAIN.post(() -> endNow(DisconnectCause.LOCAL));
    }

    private void answerNow() {
        if (finished) return;
        setActive();
        state = STATE_ACTIVE;
        answered = true;
    }

    private void endNow(int cause) {
        if (finished) return;
        finished = true;
        try { setDisconnected(new DisconnectCause(cause)); } catch (Throwable ignored) { }
        try { destroy(); } catch (Throwable ignored) { }
        LIVE.remove(id);
    }

    // ---- Telecom callbacks ------------------------------------------------

    @Override
    public void onAnswer() {
        answerNow();
    }

    @Override
    public void onAnswer(int videoState) {
        answerNow();
    }

    @Override
    public void onReject() {
        endNow(DisconnectCause.REJECTED);
    }

    @Override
    public void onReject(String replyMessage) {
        endNow(DisconnectCause.REJECTED);
    }

    @Override
    public void onDisconnect() {
        endNow(DisconnectCause.LOCAL);
    }

    @Override
    public void onAbort() {
        // Telecom withdrew the call before it connected (a cancel, not a hangup).
        endNow(DisconnectCause.CANCELED);
    }

    @Override
    public void onHold() {
        if (finished) return;
        setOnHold();
        state = STATE_HOLDING;
    }

    @Override
    public void onUnhold() {
        if (finished) return;
        setActive();
        state = STATE_ACTIVE;
    }

    @Override
    public void onMuteStateChanged(boolean isMuted) {
        muted = isMuted;
    }

    /**
     * The Connection API has no onSetAudioRoute callback: the app sets the
     * route with Connection.setAudioRoute(int), and Telecom reports the result
     * here. Recording it is all a scaffold without audio can do.
     */
    @Override
    public void onCallAudioStateChanged(CallAudioState audioState) {
        if (audioState == null) return;
        route = audioState.getRoute();
        muted = audioState.isMuted();
    }

    /**
     * Self-managed calls normally draw their own incoming screen. The house
     * account is registered with EXTRA_ADD_SELF_MANAGED_CALLS_TO_INCALLSERVICE,
     * so the dialer's in-call service rings instead; opening a second screen
     * here would double it.
     */
    @Override
    public void onShowIncomingCallUi() {
        Log.i(LOG_TAG, "incoming house call is left to the dialer's in-call service");
    }

    /** No transport yet, so there is nothing to send the tone over. */
    @Override
    public void onPlayDtmfTone(char digit) {
    }

    @Override
    public void onStopDtmfTone() {
    }

    private static String stateName(int state) {
        switch (state) {
            case STATE_NEW: return "new";
            case STATE_INITIALIZING: return "initializing";
            case STATE_DIALING: return "dialing";
            case STATE_RINGING: return "ringing";
            case STATE_ACTIVE: return "active";
            case STATE_HOLDING: return "holding";
            case STATE_DISCONNECTED: return "disconnected";
            default: return "unknown";
        }
    }

    private static String routeName(int route) {
        switch (route) {
            case CallAudioState.ROUTE_EARPIECE: return "earpiece";
            case CallAudioState.ROUTE_SPEAKER: return "speaker";
            case CallAudioState.ROUTE_BLUETOOTH: return "bluetooth";
            case CallAudioState.ROUTE_WIRED_HEADSET: return "wired_headset";
            case CallAudioState.ROUTE_WIRED_OR_EARPIECE: return "wired_or_earpiece";
            case CallAudioState.ROUTE_STREAMING: return "streaming";
            default: return "unknown";
        }
    }
}
