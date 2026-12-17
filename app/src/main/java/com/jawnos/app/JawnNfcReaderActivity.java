package com.jawnos.app;

import android.app.Activity;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

/**
 * One clean tag read at the app's request, without waking a WebView.
 *
 * The manager page already reads tags through {@link JawnNfcBridge}'s reader
 * mode while a view is foregrounded. This translucent activity is the native
 * path for the device bridge's {@code nfc.reader_start} verb: it arms reader
 * mode for NDEF-less tags too (A/B/F/V), posts the compact
 * {@code {id, tech, at}} through {@link JawnNfcBridge#recordReaderTap}, and
 * finishes on the first tap. {@code nfc.reader_stop} finishes it early.
 *
 * It is never exported: only the app itself starts it.
 */
public class JawnNfcReaderActivity extends Activity implements NfcAdapter.ReaderCallback {

    private static final String LOG_TAG = "JawnNfcReader";

    private static volatile JawnNfcReaderActivity current;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private NfcAdapter adapter;
    private boolean resumed;

    // Reader mode can refuse an enable that arrives before this window is the
    // foreground one ("Caller is not in foreground"), which is when onResume
    // runs; one retry after the window settles lands.
    private final Runnable rearm = new Runnable() {
        @Override public void run() {
            if (resumed) enable();
        }
    };

    /** Is a read open? The device bridge's status verb asks this. */
    public static boolean isRunning() {
        return current != null;
    }

    /** Finish the open read from outside the UI thread; true when one existed. */
    public static boolean stop() {
        final JawnNfcReaderActivity activity = current;
        if (activity == null) return false;
        activity.runOnUiThread(new Runnable() {
            @Override public void run() { activity.finish(); }
        });
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        adapter = NfcAdapter.getDefaultAdapter(this);
        if (adapter == null) {
            Log.w(LOG_TAG, "no NFC adapter");
            finish();
            return;
        }
        current = this;
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        enable();
        handler.removeCallbacks(rearm);
        handler.postDelayed(rearm, 700);
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(rearm);
        disable();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        disable();
        super.onDestroy();
    }

    private void enable() {
        if (adapter == null) return;
        int flags = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V;
        Bundle extras = new Bundle();
        extras.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250);
        try {
            adapter.enableReaderMode(this, this, flags, extras);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "reader mode could not start");
        }
    }

    private void disable() {
        if (adapter == null) return;
        try { adapter.disableReaderMode(this); } catch (Throwable ignored) { }
    }

    @Override
    public void onTagDiscovered(Tag tag) {
        JSONObject tap = new JSONObject();
        try {
            tap.put("id", hex(tag.getId()));
            String[] tech = tag.getTechList();
            tap.put("tech", tech == null ? "" : android.text.TextUtils.join(",", tech));
            tap.put("at", System.currentTimeMillis());
        } catch (Throwable ignored) { }
        JawnNfcBridge.recordReaderTap(this, tap);
        runOnUiThread(new Runnable() {
            @Override public void run() { finish(); }
        });
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
