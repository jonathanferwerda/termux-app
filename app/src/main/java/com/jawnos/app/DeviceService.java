package com.jawnos.app;

import android.Manifest;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothDevice;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.res.Configuration;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.content.IntentFilter;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.pdf.PdfRenderer;
import android.graphics.ImageFormat;
import android.os.BatteryManager;
import android.os.ParcelFileDescriptor;
import android.os.Build;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.nfc.NfcAdapter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.database.ContentObserver;
import android.database.Cursor;
import android.os.Bundle;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.provider.Telephony;
import android.telephony.SmsManager;
import android.media.AudioManager;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import androidx.core.content.FileProvider;

import com.jawnos.R;

/**
 * M1 device bridge (docs/leaving-termux.md): the app's own answer to the
 * termux-* commands, so the API app can retire one call at a time.
 *
 * Loopback TCP, newline-delimited JSON, one request id per call - the shape the
 * jawn-bt bridge already proved. A filesystem unix socket would need JNI for the
 * listening side (android.net.LocalServerSocket binds the abstract namespace
 * only), and loopback is what the existing bridge uses, so this follows it and
 * adds the one thing jawn-bt lacks: a token. The app writes
 * $HOME/.jawn/device.token (mode 600) and the app and Termux share one uid, so
 * only jawn can read it; a stranger on loopback gets "denied" and nothing else.
 *
 * Started with jawn (JawnLauncher) and stopped with it (Stop), like the BLE
 * bridge. Every method it grows here replaces one termux-* command; the Perl
 * side calls it through subs::device_call and keeps the command as its fallback
 * until the new path is proven on a phone.
 */
public class DeviceService extends Service {

    private static final String LOG_TAG = "JawnDeviceService";
    public static final int PORT = 46000;
    private static final int NOTIFICATION_ID = 46001;
    private static final String CHANNEL_ID = "jawn-device";
    private static final String TOKEN_NAME = "device.token";
    private static final String CHANNEL_DEFAULT = JawnNotify.DEFAULT_CHANNEL;
    private static final String CHANNEL_SILENT = JawnNotify.SILENT_CHANNEL;
    // Connections the bridge will serve at once. A connection keeps a thread for
    // as long as its client holds the socket, so this caps threads; the pool
    // itself grows with the connections instead of capping them (see
    // JawnBridgeClients).
    private static final int MAX_CONNECTIONS = 32;
    private static final int BACKLOG = 8;

    private volatile boolean running = true;
    private static volatile DeviceService instance;
    private ServerSocket serverSocket;
    private Thread acceptor;
    private JawnBridgeClients clients;
    /**
     * Calls are the gateway's business; media is not. Pairing brings A2DP up as
     * well, and then every sound the phone makes is sent to the laptop. The
     * profile is put down whenever it appears for the gateway device, so media
     * stays on the phone and only calls use the link.
     */
    private final BroadcastReceiver mediaOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            final Context app = getApplicationContext();
            new Thread(new Runnable() {
                @Override public void run() { JawnIvrAudio.keepMediaLocal(app); }
            }, "jawn-media-off").start();
        }
    };

    private String token = "";

    /** UWB status and the one guarded ranging session, if the phone has the radio. */
    private JawnUwb uwb;

    /** Watches the message store another app (the default sms app) writes. */
    private ContentObserver smsStoreObserver;
    private ContentObserver mmsStoreObserver;
    private Handler smsStoreHandler;
    private Runnable smsStoreNotify;
    private Runnable mmsStoreNotify;
    private Runnable smsCatchup;
    private static final long SMS_STORE_DEBOUNCE_MS = 1200;
    private static final long SMS_CATCHUP_MS = 5 * 60 * 1000;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        uwb = new JawnUwb(getApplicationContext());
        createChannel();
        startForegroundCompat(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);

        token = ensureToken();
        if (token == null) {
            Log.e(LOG_TAG, "no device bridge token; refusing to listen");
            stopSelf();
            return;
        }
        clients = new JawnBridgeClients(MAX_CONNECTIONS);
        acceptor = new Thread(this::acceptLoop, "jawn-device-accept");
        acceptor.start();
        Log.i(LOG_TAG, "device bridge listening on 127.0.0.1:" + PORT);
        // Play Services keeps the activity registration, not this process. An
        // update or force-stop drops it while the pref still says registered;
        // re-ask here, where every process start passes.
        JawnActivityRecognition.ensure(this);
        armSmsStoreBridge();
        // A service that died mid-call can leave the route on the gateway; clear
        // it, and keep the phone's media off the gateway from now on.
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                JawnIvrAudio.recoverIfStuck(app);
                JawnIvrAudio.keepMediaLocal(app);
            }
        }, "jawn-audio-recover").start();
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            registerReceiver(mediaOff, filter);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "media-off receiver could not start", t);
        }
    }

    /** Start the bridge notification with one explicit foreground type.
     *
     *  targetSdk 34+ checks every type named at the moment the service turns
     *  foreground. The two-argument startForeground() claims EVERY type the
     *  manifest declares for this service, which includes microphone and
     *  camera; without those runtime grants Android 16 kills the process with
     *  "Starting FGS with type microphone ... requires permissions". The bridge
     *  only needs dataSync to exist, so it says so, and widens the type for the
     *  length of a capture.
     */
    private void startForegroundCompat(int type) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification(), type);
            }
            else {
                startForeground(NOTIFICATION_ID, notification());
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "startForeground(type=" + type + ") failed", t);
        }
    }

    /** Add camera or microphone for the duration of a capture, but only when
     *  the matching runtime grant is held. Returns true when it was applied. */
    private boolean escalateForeground(int type, String permission) {
        if (Build.VERSION.SDK_INT < 30) return false;
        try {
            if (permission != null && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            startForeground(NOTIFICATION_ID, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE | type);
            return true;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "foreground type escalation failed", t);
            return false;
        }
    }

    private void deescalateForeground() {
        startForegroundCompat(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // START_STICKY: a tree that outlives an app process restart still finds a
        // bridge to dial, and jawn already treats a missing bridge as a fallback.
        armSmsStoreBridge();
        return START_STICKY;
    }

    /**
     * The messages store seen from outside the default sms app. Android hands
     * the default app SMS_DELIVER and WAP_PUSH_DELIVER; every other app with
     * RECEIVE_SMS gets SMS_RECEIVED and can read the shared provider with
     * READ_SMS. A ContentObserver on both providers catches the row the default
     * app writes - a delivered text, or a picture message it downloaded - so
     * the house files it without a poll. Only active while this app is not the
     * default, because the default path already pushes on receipt.
     */
    public static void armSmsBridge(Context context) {
        if (context == null) return;
        try {
            if (instance != null) instance.armSmsStoreBridge();
            else JawnLauncher.startDeviceService(context);
        } catch (Throwable ignored) { }
    }

    private void armSmsStoreBridge() {
        if (smsStoreObserver != null) return;
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return;
        try {
            smsStoreHandler = new Handler(Looper.getMainLooper());
            smsStoreNotify = new Runnable() {
                @Override public void run() {
                    if (JawnSms.isDefaultSmsApp(getApplicationContext())) return;
                    JawnPhoneBridge.notifyHouse(getApplicationContext(), "sms");
                }
            };
            mmsStoreNotify = new Runnable() {
                @Override public void run() {
                    if (JawnSms.isDefaultSmsApp(getApplicationContext())) return;
                    JawnPhoneBridge.notifyHouse(getApplicationContext(), "mms");
                }
            };
            ContentResolver resolver = getContentResolver();
            smsStoreObserver = new ContentObserver(smsStoreHandler) {
                @Override public void onChange(boolean selfChange) { scheduleSmsStoreNotify("sms"); }
                @Override public void onChange(boolean selfChange, Uri uri) { scheduleSmsStoreNotify("sms"); }
            };
            mmsStoreObserver = new ContentObserver(smsStoreHandler) {
                @Override public void onChange(boolean selfChange) { scheduleSmsStoreNotify("mms"); }
                @Override public void onChange(boolean selfChange, Uri uri) { scheduleSmsStoreNotify("mms"); }
            };
            resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, smsStoreObserver);
            resolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, mmsStoreObserver);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "sms store observer could not start", t);
        }
        // A first catch-up on process start: messages that arrived while the
        // process was gone have no observer callback, and the cursor read
        // fetches what the last read left behind.
        scheduleSmsCatchUp(1500);
    }

    private void scheduleSmsStoreNotify(final String kind) {
        if (smsStoreHandler == null) return;
        final Runnable run = "mms".equals(kind) ? mmsStoreNotify : smsStoreNotify;
        if (run == null) return;
        smsStoreHandler.removeCallbacks(run);
        smsStoreHandler.postDelayed(run, SMS_STORE_DEBOUNCE_MS);
    }

    private void scheduleSmsCatchUp(long delay) {
        if (smsStoreHandler == null) return;
        if (smsCatchup == null) {
            smsCatchup = new Runnable() {
                @Override public void run() {
                    try {
                        if (!JawnSms.isDefaultSmsApp(getApplicationContext())
                                && checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
                            JawnPhoneBridge.notifyHouse(getApplicationContext(), "sms");
                            JawnPhoneBridge.notifyHouse(getApplicationContext(), "mms");
                        }
                    } catch (Throwable ignored) { }
                    if (running && smsStoreHandler != null) smsStoreHandler.postDelayed(this, SMS_CATCHUP_MS);
                }
            };
        }
        smsStoreHandler.removeCallbacks(smsCatchup);
        smsStoreHandler.postDelayed(smsCatchup, delay);
    }

    private void stopSmsStoreBridge() {
        try {
            if (smsStoreHandler != null) {
                if (smsStoreNotify != null) smsStoreHandler.removeCallbacks(smsStoreNotify);
                if (mmsStoreNotify != null) smsStoreHandler.removeCallbacks(mmsStoreNotify);
                if (smsCatchup != null) smsStoreHandler.removeCallbacks(smsCatchup);
            }
            if (smsStoreObserver != null) getContentResolver().unregisterContentObserver(smsStoreObserver);
            if (mmsStoreObserver != null) getContentResolver().unregisterContentObserver(mmsStoreObserver);
        } catch (Throwable ignored) { }
        smsStoreObserver = null; mmsStoreObserver = null;
        smsStoreHandler = null; smsStoreNotify = null; mmsStoreNotify = null; smsCatchup = null;
    }

    @Override
    public void onDestroy() {
        running = false;
        stopSmsStoreBridge();
        try { unregisterReceiver(mediaOff); } catch (Throwable ignored) { }
        try { if (serverSocket != null) serverSocket.close(); } catch (Throwable ignored) {}
        if (clients != null) clients.shutdown();
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Throwable ignored) {}
        // The bridge is what owns playback; a stopped jawn leaves no session
        // behind pretending the phone is still playing.
        JawnMedia.releaseAll();
        stopRecording();
        try { if (uwb != null) uwb.stop(); } catch (Throwable ignored) { }
        Log.i(LOG_TAG, "device bridge stopped");
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /**
     * Silence is king: stop the clip and speech players this service owns.
     * The system streams are already zeroed by {@link JawnSilence}.
     */
    public static void silenceNow() {
        DeviceService service = instance;
        if (service == null) return;
        service.releaseMedia();
        synchronized (service.ttsLock) {
            if (service.tts != null) {
                try { service.tts.stop(); } catch (Throwable ignored) { }
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // --- accept loop ------------------------------------------------------

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), BACKLOG);
            while (running) {
                final Socket client = serverSocket.accept();
                // At the connection limit the socket is closed now: a caller
                // learns the bridge is full at once instead of waiting for a
                // thread behind a client that is only holding its socket.
                try {
                    if (!clients.serve(() -> serve(client))) closeQuietly(client);
                } catch (Throwable t) {
                    closeQuietly(client);
                }
            }
        } catch (Throwable t) {
            if (running) Log.w(LOG_TAG, "accept loop ended", t);
        }
    }

    /** One connection carries many calls; the client keeps it open. */
    private void serve(Socket client) {
        try (Socket socket = client;
             BufferedReader in = new BufferedReader(
                 new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = socket.getOutputStream()) {
            socket.setSoTimeout(60000);
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                JSONObject reply = handle(line);
                out.write((reply.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Throwable ignored) {
            // a client that went away is not an error
        }
    }

    private JSONObject handle(String line) {
        long id = 0;
        try {
            JSONObject request = new JSONObject(line);
            id = request.optLong("id", 0);
            JSONObject reply = new JSONObject();
            reply.put("id", id);
            if (!JawnBridgeToken.matches(token, request.optString("token", ""))) {
                reply.put("ok", false);
                reply.put("error", "denied");
                return reply;
            }
            String method = request.optString("method", "");
            if ("ping".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("app", getPackageName());
                result.put("sdk", Build.VERSION.SDK_INT);
                result.put("pid", android.os.Process.myPid());
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("media.thumbnail".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                String want = args == null ? "" : args.optString("path", "");
                int max = args == null ? 256 : args.optInt("max", 256);
                long atMs = args == null ? -1 : args.optLong("at_ms", -1);
                JSONObject made = mediaThumbnail(want, max, atMs);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "no thumbnail for " + want);
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.resize".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageResize(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not resize the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.save".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageSave(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not save the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.edit".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageEdit(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not edit the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.cover".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageCover(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not cover-crop the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.identify".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageIdentify(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not identify the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.convert".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageConvert(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not convert the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.gray".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageGray(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not read the image as gray");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.normalize".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageNormalize(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not normalise the image");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.montage".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject made = imageMontage(args == null ? new JSONObject() : args);
                if (made == null) {
                    reply.put("ok", false);
                    reply.put("error", "could not make the montage");
                }
                else {
                    reply.put("ok", true);
                    reply.put("result", made);
                }
            }
            else if ("image.ocr".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                String path = args == null ? "" : args.optString("path", "");
                answerOcr(reply, JawnOcr.recognize(this, path));
            }
            else if ("image.ocr_base64".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                answerOcr(reply, imageOcrBase64(args == null ? new JSONObject() : args));
            }
            else if ("battery.status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", battery());
            }
            else if ("network.interfaces".equals(method)) {
                reply.put("ok", true);
                reply.put("result", networkInterfaces());
            }
            else if ("toast.show".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                String message = args == null ? "" : args.optString("message", "");
                boolean longToast = args != null && flag(args, "long", false);
                toast(message, longToast);
                reply.put("ok", true);
                reply.put("result", new JSONObject());
            }
            else if ("notification.post".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", notificationPost(args == null ? new JSONObject() : args));
            }
            else if ("notification.remove".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                notificationRemove(args == null ? "" : args.optString("id", ""));
                reply.put("ok", true);
                reply.put("result", new JSONObject());
            }

            // The notification assistant: the role is system API only (see
            // JawnNotificationPolicy), so these verbs answer supported:false
            // with a reason; the config is the usable half.
            else if ("notification.assistant_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnNotificationPolicy.status(this));
            }
            else if ("notification.assistant_request_role".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnNotificationPolicy.requestRole());
            }
            else if ("notification.assistant_get".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("config", JawnNotificationPolicy.getConfig(this));
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("notification.assistant_set".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                Object raw = args == null ? null : args.opt("config");
                JSONObject config;
                if (raw == null) {
                    config = new JSONObject();
                }
                else if (raw instanceof JSONObject) {
                    config = (JSONObject) raw;
                }
                else if (raw instanceof String) {
                    String text = ((String) raw).trim();
                    config = text.isEmpty() ? new JSONObject() : new JSONObject(text);
                }
                else {
                    throw new IllegalArgumentException("config must be a JSON object or JSON string");
                }
                JSONObject result = new JSONObject();
                result.put("config", JawnNotificationPolicy.setConfig(this, config));
                reply.put("ok", true);
                reply.put("result", result);
            }
            // Android 16 live updates: a progress-centric notice promoted above
            // ordinary ones while an appointment, a trip or a delivery runs.
            else if ("notification.progress_start".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnLiveUpdate.start(this, args == null ? new JSONObject() : args));
            }
            else if ("notification.progress_update".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnLiveUpdate.update(this, args == null ? new JSONObject() : args));
            }
            else if ("notification.progress_end".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnLiveUpdate.end(this, args == null ? 0 : args.optInt("id", 0)));

            }
            else if ("clipboard.get".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("text", clipboardGet());
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("clipboard.set".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                clipboardSet(args == null ? "" : args.optString("text", ""));
                reply.put("ok", true);
                reply.put("result", new JSONObject());
            }
            else if ("audio.volume".equals(method)) {
                reply.put("ok", true);
                reply.put("result", volume(request.optJSONObject("args")));
            }
            // The manager's alarm pass drives silence with no page open. This
            // is the off switch as much as the on switch: without it a phone
            // can keep its own copy of silence after the appointment has ended.
            else if ("silence.set".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                boolean on = args != null && flag(args, "on", false);
                JawnSilence.set(this, on);
                JSONObject result = new JSONObject();
                result.put("on", on);
                result.put("active", JawnSilence.active(this));
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("hardware.torch".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                boolean on = args != null && flag(args, "on", false);
                JSONObject result = new JSONObject();
                result.put("on", torch(on));
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("power.wake_lock".equals(method) || "power.wake_unlock".equals(method)) {
                boolean held = wakeLock("power.wake_lock".equals(method));
                JSONObject result = new JSONObject();
                result.put("held", held);
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("power.battery_saver".equals(method)) {
                reply.put("ok", true);
                reply.put("result", batterySaver(request.optJSONObject("args")));
            }
            else if ("device.settings".equals(method)) {
                reply.put("ok", true);
                reply.put("result", deviceSettings(request.optJSONObject("args")));
            }
            else if ("sms.send".equals(method)) {
                reply.put("ok", true);
                reply.put("result", smsSend(request.optJSONObject("args")));
            }
            else if ("sms.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", smsList(request.optJSONObject("args")));
            }
            else if ("mms.download".equals(method)) {
                reply.put("ok", true);
                reply.put("result", mmsDownload(request.optJSONObject("args")));
            }
            else if ("mms.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", mmsList(request.optJSONObject("args")));
            }
            else if ("telephony.numbers".equals(method)) {
                reply.put("ok", true);
                reply.put("result", telephonyNumbers());
            }
            else if ("telephony.call_log".equals(method)) {
                reply.put("ok", true);
                reply.put("result", callLog(request.optJSONObject("args")));
            }
            else if ("contact.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", contacts(request.optJSONObject("args")));
            }
            else if ("contact.save".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnContactWrite.save(this,
                    args == null ? "" : args.optString("name", ""),
                    args == null ? "" : args.optString("number", "")));
            }
            else if ("location.current".equals(method)) {
                reply.put("ok", true);
                reply.put("result", location(request.optJSONObject("args")));
            }
            else if ("speech.speak".equals(method)) {
                reply.put("ok", true);
                reply.put("result", speech(request.optJSONObject("args")));
            }
            else if ("speech.synth".equals(method)) {
                reply.put("ok", true);
                reply.put("result", speechSynth(request.optJSONObject("args")));
            }
            else if ("telephony.dial".equals(method)) {
                reply.put("ok", true);
                reply.put("result", dial(request.optJSONObject("args")));
            }
            else if ("telephony.deviceinfo".equals(method)) {
                reply.put("ok", true);
                reply.put("result", telephonyInfo());
            }
            else if ("telephony.ivr_state".equals(method)) {
                reply.put("ok", true);
                reply.put("result", ivrState());
            }
            else if ("telephony.ivr_answer".equals(method)) {
                JawnIvrAudio.routeToSco(this);
                JawnInCallService.answer();
                reply.put("ok", true);
                reply.put("result", ivrState());
            }
            else if ("telephony.hangup".equals(method)) {
                JawnInCallService.hangup();
                reply.put("ok", true);
                reply.put("result", ivrState());
            }

            // Self-managed house calls: a call the app carries itself, so the
            // dialer, Bluetooth, the car and the call log all see it. This is a
            // separate path from the default dialer's InCallService above, and
            // every verb answers with a sentence instead of throwing.
            else if ("voip.register".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnVoip.register(this));
            }
            else if ("voip.call".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject result = JawnVoip.call(this, args == null ? new JSONObject() : args);
                // A refused outgoing call must read as a refusal, not as a
                // placed call with a note attached. The sentence still rides
                // in result so the house always gets words.
                String refusal = result.optString("error", "");
                if (refusal.isEmpty()) {
                    reply.put("ok", true);
                }
                else {
                    reply.put("ok", false);
                    reply.put("error", refusal);
                }
                reply.put("result", result);
            }
            else if ("voip.answer".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnVoip.answer());
            }
            else if ("voip.end".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnVoip.end());
            }
            else if ("voip.status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnVoip.status(this));
            }
            else if ("media.player".equals(method)) {
                reply.put("ok", true);
                reply.put("result", media(request.optJSONObject("args")));
            }
            // The session's own view: what the lockscreen, a car or the
            // headset sees, and the transport those controls drive.
            else if ("media.nowplaying".equals(method)) {
                JawnMedia playing = JawnMedia.get(this);
                reply.put("ok", true);
                reply.put("result", playing == null ? new JSONObject() : playing.nowPlaying());
            }
            else if ("media.control".equals(method)) {
                JawnMedia playing = JawnMedia.get(this);
                reply.put("ok", true);
                reply.put("result", playing == null
                    ? new JSONObject()
                    : playing.control(request.optJSONObject("args")));
            }
            else if ("share.send".equals(method)) {
                reply.put("ok", true);
                reply.put("result", share(request.optJSONObject("args")));
            }
            else if ("open.url".equals(method)) {
                reply.put("ok", true);
                reply.put("result", open(request.optJSONObject("args")));
            }
            else if ("notification.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", notificationList());
            }
            else if ("media.record".equals(method)) {
                reply.put("ok", true);
                reply.put("result", record(request.optJSONObject("args")));
            }
            else if ("camera.photo".equals(method)) {
                boolean escalated = escalateForeground(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, Manifest.permission.CAMERA);
                try {
                    reply.put("ok", true);
                    reply.put("result", cameraPhoto(request.optJSONObject("args")));
                }
                finally {
                    if (escalated) deescalateForeground();
                }
            }
            else if ("auth.fingerprint".equals(method)) {
                reply.put("ok", true);
                reply.put("result", fingerprint(request.optJSONObject("args")));
            }
            // Passkeys: Android 14's Credential Manager, reached through a
            // translucent Activity. Every verb answers rather than crashes on an
            // older phone (passkey_available reports unsupported).
            else if ("auth.passkey_available".equals(method)) {
                reply.put("ok", true);
                reply.put("result", passkeyAvailable());
            }
            else if ("auth.passkey_create".equals(method) || "auth.passkey_get".equals(method)) {
                reply.put("ok", true);
                reply.put("result", passkeyRequest(request.optJSONObject("args"),
                    "auth.passkey_create".equals(method)
                        ? JawnPasskeys.MODE_CREATE : JawnPasskeys.MODE_GET));
            }
            else if ("auth.passkey_result".equals(method)) {
                reply.put("ok", true);
                reply.put("result", passkeyResult(request.optJSONObject("args")));
            }
            else if ("auth.strongbox_available".equals(method)) {
                reply.put("ok", true);
                reply.put("result", strongboxAvailable());
            }
            // Accessibility bridge: configure/probe/snapshot plus on-demand
            // context and actions; audit stays metadata-only.
            else if ("accessibility.get".equals(method) || "accessibility.status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", accessibilityState());
            }
            else if ("accessibility.set".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                Object raw = args == null ? null : args.opt("config");
                JSONObject config;
                if (raw == null) {
                    config = new JSONObject();
                }
                else if (raw instanceof JSONObject) {
                    config = (JSONObject) raw;
                }
                else if (raw instanceof String) {
                    String text = ((String) raw).trim();
                    config = text.isEmpty() ? new JSONObject() : new JSONObject(text);
                }
                else {
                    throw new IllegalArgumentException("config must be a JSON object or JSON string");
                }
                JawnAccessibilityService.setConfig(this, config);
                reply.put("ok", true);
                reply.put("result", accessibilityState());
            }
            else if ("accessibility.probe".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.probe(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("accessibility.snapshot".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.latestSnapshot(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("accessibility.snapshots".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.snapshots(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("accessibility.apps".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.installedApps(this));
            }
            else if ("accessibility.context".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.context(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("accessibility.action".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.performAction(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("pointer.move".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.pointerMove(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("pointer.click".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.pointerClick(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("pointer.drag".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.pointerDrag(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("pointer.hide".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnAccessibilityService.pointerHide(this));
            }
            else if ("accessibility.open_settings".equals(method)) {
                reply.put("ok", true);
                reply.put("result", accessibilitySettings());
            }
            // Sensor bridge: list/read/snapshot, plus wifi and device state.
            else if ("sensor.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", sensorList());
            }
            else if ("sensor.read".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", sensorRead(args == null ? new JSONObject() : args));
            }
            else if ("sensor.snapshot".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", sensorSnapshot(args == null ? new JSONObject() : args));
            }


            // Health Connect: the OS's own steps/heart/sleep/distance/calories,
            // instead of inferring them from raw sensors.
            else if ("health.status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnHealth.sdkStatus(this));
            }
            else if ("health.permissions".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnHealth.permissions(this));
            }
            else if ("health.read".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnHealth.read(this, args == null ? new JSONObject() : args));
            }
            else if ("health.request_permissions".equals(method)) {
                reply.put("ok", true);
                reply.put("result", requestHealthPermissions());
            }
            else if ("health.open_settings".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnHealth.openSettings(this));
            }
            // Low-power activity transitions (in-vehicle, walking, running,
            // cycling, still) through Play Services.
            else if ("activity.start".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnActivityRecognition.startNow(this));
            }
            else if ("activity.stop".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnActivityRecognition.stop(this));
            }
            else if ("activity.status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnActivityRecognition.status(this));
            }
            else if ("activity.probe".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnActivityRecognition.probe(this));
            }
            // Generic USB host bridge: enumerate, permission, open and
            // bulk/control transfers. JawnUsb keeps its own connections; the
            // audio paths (JawnUsbAudio/JawnUsbProbe) are untouched.
            else if ("usb.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnUsb.shared(this).list());
            }
            else if ("usb.request_permission".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnUsb.shared(this)
                    .requestPermission(usbInt(args, "device_id")));
            }
            else if ("usb.open".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                Integer index = args == null || !args.has("interface_index")
                    ? null : args.optInt("interface_index", 0);
                reply.put("ok", true);
                reply.put("result", JawnUsb.shared(this)
                    .open(usbInt(args, "device_id"), index));
            }
            else if ("usb.bulk".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnUsb.shared(this).bulk(
                    usbInt(args, "device_id"),
                    usbInt(args, "endpoint_address"),
                    args == null ? "" : args.optString("data_hex", ""),
                    args == null ? 0 : args.optInt("length", 0),
                    args == null ? 0 : args.optInt("timeout_ms", 0)));
            }
            else if ("usb.control".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnUsb.shared(this).control(
                    usbInt(args, "device_id"),
                    usbInt(args, "request_type"),
                    usbInt(args, "request"),
                    usbInt(args, "value"),
                    usbInt(args, "index"),
                    args == null ? "" : args.optString("data_hex", ""),
                    args == null ? 0 : args.optInt("length", 0),
                    args == null ? 0 : args.optInt("timeout_ms", 0)));
            }
            else if ("usb.close".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnUsb.shared(this)
                    .close(usbInt(args, "device_id")));
            }


            // UWB is optional hardware: all four verbs answer on a phone without it.
            else if ("uwb.status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", uwb.status());
            }
            else if ("uwb.range_start".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject result = uwb.start(args == null ? new JSONObject() : args);
                boolean started = result.optBoolean("started", false);
                reply.put("ok", started);
                if (!started) reply.put("error", result.optString("error", "unsupported"));
                reply.put("result", result);
            }
            else if ("uwb.range_stop".equals(method)) {
                reply.put("ok", true);
                reply.put("result", uwb.stop());
            }
            else if ("uwb.range_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", uwb.rangeStatus());

            }
            // Opens the app's own grant screen: ACTIVITY_RECOGNITION for the
            // step sensors, audio, camera and the special-access pages.
            else if ("permissions.open".equals(method) || "app.permissions".equals(method)) {
                reply.put("ok", true);
                reply.put("result", openPermissions());
            }
            else if ("wifi.info".equals(method)) {
                reply.put("ok", true);
                reply.put("result", wifiInfo());
            }
            else if ("wifi.scan".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", wifiScan(args == null ? new JSONObject() : args));
            }
            else if ("device.state".equals(method)) {
                reply.put("ok", true);
                reply.put("result", deviceState());
            }
            else if ("audio.level".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", audioLevel(args == null ? new JSONObject() : args));
            }



            // Room-level presence from BLE advertisements and the companion
            // pairing that makes a watch/band/headset's arrival explicit.
            else if ("ble.presence_start".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JSONObject result = blePresenceStart(args == null ? new JSONObject() : args);
                String error = result.optString("error", "");
                reply.put("ok", error.isEmpty());
                if (!error.isEmpty()) reply.put("error", error);
                reply.put("result", result);
            }
            else if ("ble.presence_stop".equals(method)) {
                JawnBlePresenceService.stop(this);
                JSONObject result = new JSONObject();
                result.put("scanning", false);
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("ble.presence_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnBlePresence.statusOf(this));
            }
            else if ("ble.associate".equals(method)) {
                JSONObject result = bleAssociate();
                String error = result.optString("error", "");
                reply.put("ok", error.isEmpty());
                if (!error.isEmpty()) reply.put("error", error);
                reply.put("result", result);
            }
            else if ("ble.associations".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("associations", JawnCompanionActivity.associations(this));
                reply.put("ok", true);
                reply.put("result", result);
            }
            // NFC: the house badge as a card (host card emulation) and one
            // native reader pass. Every verb answers {supported:false} on a
            // phone without NFC instead of throwing.
            else if ("nfc.hce_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", nfcHceStatus());
            }
            else if ("nfc.card_get".equals(method)) {
                reply.put("ok", true);
                reply.put("result", nfcCardGet());
            }
            else if ("nfc.card_set".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", nfcCardSet(args == null ? new JSONObject() : args));
            }
            else if ("nfc.card_clear".equals(method)) {
                JawnHceService.clearCard(this);
                JSONObject result = new JSONObject();
                result.put("supported", nfcAdapter() != null);
                result.put("card", JawnHceService.cardSummary(this));
                reply.put("ok", true);
                reply.put("result", result);
            }
            else if ("nfc.reader_start".equals(method)) {
                reply.put("ok", true);
                reply.put("result", nfcReaderStart());
            }
            else if ("nfc.reader_stop".equals(method)) {
                JawnNfcReaderActivity.stop();
                reply.put("ok", true);
                reply.put("result", nfcReaderStatus());
            }
            else if ("nfc.reader_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", nfcReaderStatus());
            }
            // Displays and the dock dream. All local: DisplayManager's list,
            // the house status on a chosen display, and whether the dream is
            // declared and selected in Settings. No network.
            else if ("display.metrics".equals(method)) {
                int[] size = JawnDisplayMetrics.fullSize(this);
                JSONObject m = new JSONObject();
                m.put("width", size[0]);
                m.put("height", size[1]);
                m.put("density", getResources().getDisplayMetrics().density);
                m.put("orientation", displayOrientation());
                reply.put("ok", true);
                reply.put("result", m);
            }
            else if ("display.list".equals(method)) {
                reply.put("ok", true);
                reply.put("result", displayList());
            }
            else if ("display.present".equals(method)) {
                reply.put("ok", true);
                reply.put("result", displayPresent(request.optJSONObject("args")));
            }
            else if ("display.dream_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnDreamService.status(this));
            }
            // Device owner appliance mode. status is read-only; every other
            // verb gates on isDeviceOwnerApp inside JawnDeviceOwner before it
            // touches a policy, and answers not_device_owner otherwise.
            else if ("device.owner_status".equals(method)) {
                JawnDeviceOwner.status(this, reply);
            }
            else if ("device.owner_lock_task".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JawnDeviceOwner.lockTask(this, args != null && args.optBoolean("enter", false), reply);
            }
            else if ("device.owner_grant".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JawnDeviceOwner.grant(this, args == null ? "" : args.optString("permission", ""), reply);
            }
            else if ("device.owner_revoke".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JawnDeviceOwner.revoke(this, args == null ? "" : args.optString("permission", ""), reply);
            }
            else if ("device.owner_install_ca".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JawnDeviceOwner.installCa(this, args == null ? "" : args.optString("pem", ""), reply);
            }
            else if ("device.owner_reboot".equals(method)) {
                JawnDeviceOwner.reboot(this, reply);
            }
            else if ("device.owner_remove".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                JawnDeviceOwner.remove(this, args != null && args.optBoolean("confirm", false), reply);
            }


            // The phone's own media/game mix, through the platform's
            // MediaProjection consent. The first call opens the consent
            // trampoline and answers consent_required; the next one records.
            else if ("audio.playback_capture".equals(method)) {
                JSONObject args = request.optJSONObject("args");
                reply.put("ok", true);
                reply.put("result", JawnPlaybackCapture.capture(
                    this, args == null ? new JSONObject() : args));
            }
            else if ("audio.playback_capture_status".equals(method)) {
                reply.put("ok", true);
                reply.put("result", JawnPlaybackCapture.status(this));

            }
            else {
                reply.put("ok", false);
                reply.put("error", "unknown method");
            }
            return reply;
        } catch (Throwable t) {
            JSONObject reply = new JSONObject();
            try {
                reply.put("id", id);
                reply.put("ok", false);
                reply.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
            return reply;
        }
    }

    // ---- NFC: the house badge and the native reader ----

    private NfcAdapter nfcAdapter() {
        try { return NfcAdapter.getDefaultAdapter(this); } catch (Throwable t) { return null; }
    }

    /** nfc.hce_status: NFC present, NFC on, and whether a badge card is stored. */
    private JSONObject nfcHceStatus() {
        JSONObject result = new JSONObject();
        try {
            NfcAdapter adapter = nfcAdapter();
            result.put("supported", adapter != null);
            result.put("enabled", adapter != null && adapter.isEnabled());
            result.put("hce", getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION));
            result.put("card", JawnHceService.cardSummary(this));
        } catch (Throwable t) {
            Log.w(LOG_TAG, "nfc status failed", t);
        }
        return result;
    }

    /** nfc.card_get: the stored card, token included (this socket is already
     *  authenticated; the token is what lets the house re-pair a badge). */
    private JSONObject nfcCardGet() {
        JSONObject result = new JSONObject();
        try {
            NfcAdapter adapter = nfcAdapter();
            result.put("supported", adapter != null);
            JSONObject card = JawnHceService.readCard(this);
            JSONObject out = new JSONObject();
            String token = card == null ? "" : card.optString("token", "");
            out.put("id", card == null ? "" : card.optString("id", ""));
            out.put("label", card == null ? "" : card.optString("label", ""));
            out.put("token", token);
            out.put("has_token", !token.isEmpty());
            result.put("card", out);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "nfc card read failed", t);
        }
        return result;
    }

    /** nfc.card_set {id,label,token}: an empty token stores an inactive card. */
    private JSONObject nfcCardSet(JSONObject args) {
        JSONObject result = new JSONObject();
        try {
            result.put("supported", nfcAdapter() != null);
            result.put("card", JawnHceService.writeCard(this,
                args.optString("id", ""),
                args.optString("label", ""),
                args.optString("token", "")));
        } catch (Throwable t) {
            Log.w(LOG_TAG, "nfc card write failed", t);
        }
        return result;
    }

    /** nfc.reader_start: open the translucent reader for one tag. */
    private JSONObject nfcReaderStart() {
        JSONObject result = new JSONObject();
        try {
            NfcAdapter adapter = nfcAdapter();
            boolean supported = adapter != null;
            boolean enabled = supported && adapter.isEnabled();
            result.put("supported", supported);
            result.put("enabled", enabled);
            boolean started = false;
            if (enabled) {
                Intent intent = new Intent(this, JawnNfcReaderActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(intent);
                started = true;
            }
            result.put("running", started);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "reader could not start", t);
        }
        return result;
    }

    /** nfc.reader_status: whether a read is open and the last compact tap. */
    private JSONObject nfcReaderStatus() {
        JSONObject result = new JSONObject();
        try {
            NfcAdapter adapter = nfcAdapter();
            result.put("supported", adapter != null);
            result.put("enabled", adapter != null && adapter.isEnabled());
            result.put("running", JawnNfcReaderActivity.isRunning());
            JSONObject last = JawnNfcBridge.lastReaderTap(this);
            result.put("last", last == null ? JSONObject.NULL : last);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "nfc reader status failed", t);
        }
        return result;
    }
    // --- displays and the dock dream --------------------------------------

    /** The logical displays DisplayManager lists, default first. */
    private JSONObject displayList() {
        JSONObject out = new JSONObject();
        try {
            JSONArray displays = JawnDisplays.list(this);
            out.put("supported", JawnDisplays.supported());
            out.put("default_id", Display.DEFAULT_DISPLAY);
            out.put("count", displays.length());
            out.put("displays", displays);
        } catch (Throwable t) {
            try { out.put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) { }
        }
        return out;
    }

    /**
     * Start JawnDisplayActivity on one display. A missing or unknown
     * display_id is the caller's error; a display that cannot take the launch
     * reports launched=false rather than showing the status on the phone.
     */
    private JSONObject displayPresent(JSONObject args) throws Exception {
        if (args == null || !args.has("display_id")) {
            throw new IllegalArgumentException("display_id is required");
        }
        int id = args.optInt("display_id", Display.INVALID_DISPLAY);
        JSONObject out = JawnDisplays.describe(this, id);
        if (out == null) throw new IllegalArgumentException("unknown display_id " + id);
        out.put("launched", JawnDisplays.present(this, id));
        return out;
    }

    /** Shared shape for accessibility.get / accessibility.set / accessibility.status. */
    private JSONObject accessibilityState() {
        JSONObject result = new JSONObject();
        try {
            result.put("service_connected", JawnAccessibilityService.isConnected());
            result.put("service_enabled", JawnAccessibilityService.isEnabled(this));
            result.put("config", JawnAccessibilityService.getConfig(this));
            result.put("status", JawnAccessibilityService.status(this));
            result.put("snapshots", JawnAccessibilityService.snapshotSummaries(this));
            result.put("audit", JawnAccessibilityService.auditSummaries(this));
        } catch (Throwable t) {
            Log.w(LOG_TAG, "accessibility state failed", t);
        }
        return result;
    }

    /** Start JawnPermissionsActivity from the service, for a grant the page asks for. */
    private JSONObject openPermissions() {
        JSONObject result = new JSONObject();
        try {
            Intent intent = new Intent(this, JawnPermissionsActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            result.put("opened", true);
        } catch (Throwable t) {
            try {
                result.put("opened", false);
                result.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return result;
    }

    /** Start JawnHealthActivity from the service, for the Health Connect grants. */
    private JSONObject requestHealthPermissions() {
        JSONObject result = new JSONObject();
        try {
            Intent intent = new Intent(this, JawnHealthActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            result.put("opened", true);
            result.put("available", JawnHealth.isAvailable(this));
            result.put("permissions", new JSONArray(JawnHealth.permissions()));
        } catch (Throwable t) {
            try {
                result.put("opened", false);
                result.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return result;
    }

    private JSONObject accessibilitySettings() {
        JSONObject result = new JSONObject();
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            result.put("opened", true);
        } catch (Throwable t) {
            try {
                result.put("opened", false);
                result.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return result;
    }

    // --- BLE presence and companion devices --------------------------------

    /**
     * Start the presence scan. The filters are validated here so a bad address
     * or UUID is a sentence in the reply, not a scan that silently matches
     * nothing; the foreground service then owns the scanner. The reply says
     * {@code scanning:true} once the start was handed over - the service
     * re-checks the radio and permissions and posts a sentence if it refuses.
     *
     * A request with no filter that names an address, a name or a service UUID
     * is refused with {@code error:"filters_required"}: an unfiltered
     * always-on scan would collect every advertiser in range (battery and
     * privacy), and no time-capped discovery mode is offered here.
     */
    private JSONObject blePresenceStart(JSONObject args) {
        JSONObject result = new JSONObject();
        try {
            JSONArray filters = JawnBlePresence.normalizeFilters(args.optJSONArray("filters"));
            boolean lowPower = args.optBoolean("low_power", true);
            result.put("scanning", JawnBlePresence.isScanning());
            result.put("filters", filters);
            if (!JawnBlePresence.hasUsableFilter(filters)) {
                result.put("error", JawnBlePresence.ERROR_FILTERS_REQUIRED);
                result.put("message", JawnBlePresence.describeError(
                        JawnBlePresence.ERROR_FILTERS_REQUIRED));
                return result;
            }
            String problem = JawnBlePresence.precheck(this);
            if (problem != null) {
                result.put("error", problem);
                return result;
            }
            if (!JawnBlePresenceService.start(this, filters.toString(), lowPower)) {
                String error = JawnBlePresence.lastError(this);
                result.put("error", error.isEmpty() ? "could_not_start" : error);
                result.put("scanning", JawnBlePresence.isScanning());
                return result;
            }
            JawnBlePresence.rememberFilters(this, filters);
            result.put("scanning", true);
            result.put("filters", filters);
        } catch (Throwable t) {
            try {
                result.put("scanning", JawnBlePresence.isScanning());
                result.put("filters", new JSONArray());
                result.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return result;
    }

    /** Open the CompanionDeviceManager chooser for a watch, band or headset. */
    private JSONObject bleAssociate() {
        JSONObject result = new JSONObject();
        try {
            Intent intent = new Intent(this, JawnCompanionActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            result.put("opened", true);
        } catch (Throwable t) {
            try {
                result.put("opened", false);
                result.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return result;
    }

    // --- sensor bridge / wifi / device state / audio level ----------------

    // The type ids, bridge names, permissions and snapshot keys live in
    // JawnSensorSpecs, where JawnSensorSpecsTest pins them.

    /** Reporting-mode names for sensor.list; the mode decides how a value arrives. */
    private static String sensorReportingModeName(int mode) {
        switch (mode) {
            case Sensor.REPORTING_MODE_CONTINUOUS: return "continuous";
            case Sensor.REPORTING_MODE_ON_CHANGE: return "on_change";
            case Sensor.REPORTING_MODE_ONE_SHOT: return "one_shot";
            case Sensor.REPORTING_MODE_SPECIAL_TRIGGER: return "special_trigger";
            default: return "mode_" + mode;
        }
    }

    private static int sensorReportingMode(Sensor sensor) {
        if (sensor == null) return -1;
        try { return sensor.getReportingMode(); } catch (Throwable ignored) { return -1; }
    }

    /**
     * A trigger sensor has no value stream: requestTriggerSensor() arms it and
     * the platform calls onTrigger() once, later, when the person moves the
     * phone. registerListener() on these either never fires or fires once, so
     * the bridge arms them and answers "waiting" instead of holding a latch
     * open for a value that cannot arrive. Step detector (18) is
     * special-trigger in sensorservice but does deliver a value per step, so it
     * stays a plain listener.
     */
    private static boolean sensorIsTrigger(Sensor sensor) {
        if (sensor == null) return false;
        int type = sensor.getType();
        if (type == Sensor.TYPE_STEP_DETECTOR) return false;
        switch (type) {
            case Sensor.TYPE_SIGNIFICANT_MOTION:  // 17
            case JawnSensorSpecs.JAWN_TYPE_TILT_DETECTOR:         // 22
            case JawnSensorSpecs.JAWN_TYPE_WAKE_GESTURE:          // 23
            case JawnSensorSpecs.JAWN_TYPE_GLANCE_GESTURE:        // 24
            case JawnSensorSpecs.JAWN_TYPE_PICK_UP_GESTURE:       // 25
            case JawnSensorSpecs.JAWN_TYPE_WRIST_TILT_GESTURE:    // 26
                return true;
            default:
                break;
        }
        int mode = sensorReportingMode(sensor);
        return mode == Sensor.REPORTING_MODE_ONE_SHOT
            || mode == Sensor.REPORTING_MODE_SPECIAL_TRIGGER;
    }

    /**
     * True when the sensor must be armed with requestTriggerSensor. A
     * special-trigger sensor (tilt detector) cannot be armed that way; it
     * delivers its one event through a normal listener, so it is read as a
     * stream that may time out. sensorIsTrigger above stays the wire flag that
     * says a reading only arrives on an event.
     */
    private static boolean sensorArmsTrigger(Sensor sensor) {
        if (sensor == null) return false;
        return JawnSensorSpecs.armsTrigger(sensorReportingMode(sensor), sensor.getType());
    }

    /** The list lookup first: getDefaultSensor can answer null for some types. */
    private static Sensor defaultSensor(SensorManager manager, int type) {
        if (manager == null || type == Sensor.TYPE_ALL) return null;
        try {
            List<Sensor> list = manager.getSensorList(type);
            if (list != null && !list.isEmpty()) return list.get(0);
        } catch (Throwable ignored) { }
        try { return manager.getDefaultSensor(type); } catch (Throwable ignored) { }
        return null;
    }

    private static boolean sensorPresent(SensorManager manager, int type) {
        return defaultSensor(manager, type) != null;
    }

    private JSONObject sensorList() {
        JSONObject result = new JSONObject();
        JSONArray sensors = new JSONArray();
        try {
            SensorManager manager = (SensorManager) getSystemService(SENSOR_SERVICE);
            List<Sensor> all = manager == null
                ? Collections.<Sensor>emptyList()
                : new ArrayList<Sensor>(manager.getSensorList(Sensor.TYPE_ALL));
            Collections.sort(all, new Comparator<Sensor>() {
                @Override public int compare(Sensor a, Sensor b) {
                    int byType = Integer.compare(a.getType(), b.getType());
                    if (byType != 0) return byType;
                    return String.valueOf(a.getName()).compareTo(String.valueOf(b.getName()));
                }
            });
            for (Sensor s : all) {
                if (s == null) continue;
                JSONObject o = new JSONObject();
                String permission = JawnSensorSpecs.requiredPermission(s.getType());
                o.put("type", s.getType());
                o.put("type_name", JawnSensorSpecs.typeName(s));
                o.put("name", String.valueOf(s.getName()));
                o.put("vendor", String.valueOf(s.getVendor()));
                o.put("version", s.getVersion());
                // getId() answers 0 for every row on this Samsung build, so the
                // handle is reported for reference only: rows are told apart by
                // type and name, never by handle.
                o.put("handle", s.getId());
                o.put("max_range", safeDouble(s.getMaximumRange()));
                o.put("resolution", safeDouble(s.getResolution()));
                o.put("power", safeDouble(s.getPower()));
                o.put("min_delay_us", s.getMinDelay());
                o.put("max_delay_us", s.getMaxDelay());
                o.put("permission", permission);
                o.put("permission_granted", sensorPermissionGranted(permission));
                o.put("reporting_mode", sensorReportingModeName(sensorReportingMode(s)));
                o.put("trigger", sensorIsTrigger(s));
                o.put("wakeup", s.isWakeUpSensor());
                sensors.put(o);
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "sensor.list failed", t);
        }
        try { result.put("sensors", sensors); } catch (Throwable ignored) { }
        return result;
    }

    private static double safeDouble(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return 0.0;
        return value;
    }

    private static double rounded(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return -120.0;
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static JSONArray sensorValues(float[] values) {
        JSONArray out = new JSONArray();
        if (values == null) return out;
        for (float v : values) {
            try { out.put(safeDouble(v)); } catch (Throwable ignored) { }
        }
        return out;
    }

    private static JSONObject readingJson(Sensor sensor, float[] values, int accuracy,
                                           long timestampNs, long wallMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("type", sensor.getType());
            out.put("type_name", JawnSensorSpecs.typeName(sensor));
            out.put("name", String.valueOf(sensor.getName()));
            out.put("values", sensorValues(values));
            out.put("accuracy", accuracy);
            out.put("timestamp_ns", timestampNs);
            long elapsed = Math.max(0, (SystemClock.elapsedRealtimeNanos() - timestampNs) / 1000000L);
            out.put("elapsed_ms", elapsed);
            out.put("wall_ms", wallMs > 0 ? wallMs : System.currentTimeMillis() - elapsed);
        } catch (Throwable ignored) { }
        return out;
    }

    private static JSONObject sensorError(String error, Integer type, String typeName, String name) {
        JSONObject out = new JSONObject();
        try {
            out.put("error", error);
            if (type != null) out.put("type", type);
            if (typeName != null) out.put("type_name", typeName);
            if (name != null) out.put("name", name);
        } catch (Throwable ignored) { }
        return out;
    }

    /** True when the runtime permission behind a sensor is granted (or not needed). */
    private boolean sensorPermissionGranted(String permission) {
        if (permission == null || permission.isEmpty()) return true;
        if (Manifest.permission.ACTIVITY_RECOGNITION.equals(permission)
                && Build.VERSION.SDK_INT < 29) {
            return true;
        }
        try {
            return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean sensorPermissionDenied(Sensor sensor) {
        if (sensor == null) return false;
        return !sensorPermissionGranted(JawnSensorSpecs.requiredPermission(sensor.getType()));
    }

    private static Sensor resolveSensor(SensorManager manager, JSONObject args) {
        if (manager == null) return null;
        List<Sensor> all = manager.getSensorList(Sensor.TYPE_ALL);
        if (all == null || all.isEmpty()) return null;

        Object rawType = args == null ? null : args.opt("type");
        String name = args == null ? "" : args.optString("name", "").trim().toLowerCase(Locale.ROOT);
        Integer wantedInt = null;
        String wantedType = null;
        if (rawType != null && rawType != JSONObject.NULL) {
            if (rawType instanceof Number) {
                wantedInt = ((Number) rawType).intValue();
            }
            else {
                String text = String.valueOf(rawType).trim();
                try {
                    wantedInt = Integer.parseInt(text);
                } catch (NumberFormatException e) {
                    wantedType = JawnSensorSpecs.normType(text);
                }
            }
        }

        for (Sensor s : all) {
            if (s == null) continue;
            if (wantedInt != null && s.getType() != wantedInt.intValue()) continue;
            if (wantedType != null && !wantedType.isEmpty()) {
                String st = JawnSensorSpecs.normType(JawnSensorSpecs.typeName(s));
                String friendly = JawnSensorSpecs.normType(JawnSensorSpecs.typeName(s.getType()));
                if (!wantedType.equals(st) && !wantedType.equals(friendly)) continue;
            }
            if (!name.isEmpty()
                    && !String.valueOf(s.getName()).toLowerCase(Locale.ROOT).contains(name)) continue;
            return s;
        }
        // A bare string that did not match a type name can still be a sensor name.
        if (wantedInt == null && wantedType != null && !wantedType.isEmpty()) {
            String needle = wantedType.replace('_', ' ');
            for (Sensor s : all) {
                if (s == null) continue;
                String n = String.valueOf(s.getName()).toLowerCase(Locale.ROOT);
                if (n.contains(wantedType) || n.contains(needle)) return s;
            }
        }
        if (wantedInt == null && wantedType == null && !name.isEmpty()) {
            for (Sensor s : all) {
                if (s == null) continue;
                if (String.valueOf(s.getName()).toLowerCase(Locale.ROOT).contains(name)) return s;
            }
        }
        return null;
    }

    private static int sensorRequestedType(JSONObject args) {
        Object raw = args == null ? null : args.opt("type");
        if (raw instanceof Number) return ((Number) raw).intValue();
        if (raw != null && raw != JSONObject.NULL) {
            try { return Integer.parseInt(String.valueOf(raw).trim()); } catch (Throwable ignored) { }
        }
        return Sensor.TYPE_ALL;
    }

    private static String sensorRequestedTypeName(JSONObject args) {
        Object raw = args == null ? null : args.opt("type");
        if (raw == null || raw == JSONObject.NULL) return "";
        if (raw instanceof Number) return JawnSensorSpecs.typeName(((Number) raw).intValue());
        String text = String.valueOf(raw).trim();
        try { return JawnSensorSpecs.typeName(Integer.parseInt(text)); } catch (Throwable ignored) { }
        return text;
    }

    private JSONObject sensorRead(JSONObject args) {
        int timeout = Math.max(300, Math.min(10000, args.optInt("timeout_ms", 1500)));
        SensorManager manager = (SensorManager) getSystemService(SENSOR_SERVICE);
        Sensor sensor = resolveSensor(manager, args);
        if (sensor == null) {
            JSONObject miss = sensorError("sensor_unavailable", sensorRequestedType(args),
                sensorRequestedTypeName(args), args.optString("name", ""));
            if (sensorRequestedType(args) == Sensor.TYPE_ALL) {
                try { miss.remove("type"); } catch (Throwable ignored) { }
            }
            return miss;
        }
        if (sensorPermissionDenied(sensor)) {
            JSONObject denied = sensorError("permission_denied", sensor.getType(),
                JawnSensorSpecs.typeName(sensor), String.valueOf(sensor.getName()));
            try {
                denied.put("permission", JawnSensorSpecs.requiredPermission(sensor.getType()));
                denied.put("permission_granted", false);
                denied.put("present", true);
            } catch (Throwable ignored) { }
            return denied;
        }
        if (sensorArmsTrigger(sensor)) return sensorTriggerRead(manager, sensor, timeout);

        final CountDownLatch latch = new CountDownLatch(1);
        final float[][] values = new float[1][];
        final int[] accuracy = new int[1];
        final long[] timestamp = new long[1];
        final long[] wall = new long[1];
        SensorEventListener listener = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent event) {
                synchronized (values) {
                    if (values[0] != null) return;
                    values[0] = event.values == null ? new float[0] : event.values.clone();
                    accuracy[0] = event.accuracy;
                    timestamp[0] = event.timestamp;
                    wall[0] = System.currentTimeMillis();
                }
                latch.countDown();
            }
            @Override public void onAccuracyChanged(Sensor s, int a) { }
        };
        Handler handler = new Handler(Looper.getMainLooper());
        try {
            int rateUs = 20000;
            manager.registerListener(listener, sensor, rateUs, handler);
            latch.await(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "sensor.read register failed", t);
        } finally {
            try { manager.unregisterListener(listener); } catch (Throwable ignored) { }
        }
        synchronized (values) {
            if (values[0] == null) {
                return sensorError("timeout", sensor.getType(), JawnSensorSpecs.typeName(sensor),
                    String.valueOf(sensor.getName()));
            }
            return readingJson(sensor, values[0], accuracy[0], timestamp[0], wall[0]);
        }
    }

    /**
     * One-shot / special-trigger sensors (significant motion, tilt detector,
     * pick-up gesture, ...) produce no value stream: requestTriggerSensor()
     * arms them and onTrigger() arrives later, when the person actually moves
     * the phone. The trigger is cancelled in finally, so a read never leaves it
     * armed, and "waiting" says the sensor is present and was armed rather than
     * missing. error stays "timeout" for callers that only know that value.
     */
    private JSONObject sensorTriggerRead(SensorManager manager, final Sensor sensor, int timeout) {
        final CountDownLatch latch = new CountDownLatch(1);
        final long[] firedAt = new long[1];
        TriggerEventListener listener = new TriggerEventListener() {
            @Override public void onTrigger(TriggerEvent event) {
                firedAt[0] = event == null || event.timestamp <= 0
                    ? SystemClock.elapsedRealtimeNanos()
                    : event.timestamp;
                latch.countDown();
            }
        };
        boolean armed = false;
        try {
            // One trigger listener per sensor, and the location service holds
            // the one-shot sensors at rest: let go of them first or the request
            // answers false. The finally below hands them back.
            JawnLocationService.releaseTriggers(getApplicationContext());
            armed = manager.requestTriggerSensor(listener, sensor);
            if (armed) latch.await(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "sensor.read trigger failed", t);
        } finally {
            try { manager.cancelTriggerSensor(listener, sensor); } catch (Throwable ignored) { }
            // Only one trigger listener per sensor: hand the wake-up triggers
            // back to the location service now instead of waiting for a restart.
            JawnLocationService.rearmTriggers(getApplicationContext());
        }
        if (!armed) {
            JSONObject out = sensorError("trigger_unavailable", sensor.getType(),
                JawnSensorSpecs.typeName(sensor), String.valueOf(sensor.getName()));
            try { out.put("trigger", true); out.put("present", true); }
            catch (Throwable ignored) { }
            return out;
        }
        if (firedAt[0] > 0) {
            JSONObject out = readingJson(sensor, new float[0], 0, firedAt[0],
                System.currentTimeMillis());
            try { out.put("trigger", true); out.put("fired", true); out.put("present", true); }
            catch (Throwable ignored) { }
            return out;
        }
        JSONObject out = sensorError("timeout", sensor.getType(), JawnSensorSpecs.typeName(sensor),
            String.valueOf(sensor.getName()));
        try { out.put("trigger", true); out.put("waiting", true); out.put("present", true); }
        catch (Throwable ignored) { }
        return out;
    }

    /**
     * One listener per key, with the key captured in a final local. Keying
     * events by event.sensor.getId() broke every reading on the Samsung build
     * where getId() answers 0 for all 35 sensors: every event landed on the
     * last registered key. The key now comes from the registration, never from
     * the event, so a shared id cannot collide two keys.
     */
    private static SensorEventListener snapshotListener(final String key,
                                                        final Map<String, JSONObject> captured,
                                                        final CountDownLatch latch) {
        return new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent event) {
                JSONObject reading = readingJson(event.sensor,
                    event.values == null ? new float[0] : event.values.clone(),
                    event.accuracy, event.timestamp, System.currentTimeMillis());
                boolean first = false;
                synchronized (captured) {
                    if (!captured.containsKey(key)) {
                        captured.put(key, reading);
                        first = true;
                    }
                }
                if (first && latch != null) latch.countDown();
            }
            @Override public void onAccuracyChanged(Sensor s, int a) { }
        };
    }

    /**
     * The JSON face of JawnSensorSpecs.snapshotTargets: a number stays an
     * Integer and a JSON null becomes a plain null, so the specs class needs
     * no JSON dependency.
     */
    private static void snapshotTargets(SensorManager manager, JSONObject args,
                                        List<String> keys, List<Integer> types) {
        JSONArray requested = args == null ? null : args.optJSONArray("keys");
        Object[] specs = null;
        if (requested != null && requested.length() > 0) {
            specs = new Object[requested.length()];
            for (int i = 0; i < requested.length(); i++) {
                Object spec = requested.opt(i);
                if (spec instanceof Number) specs[i] = Integer.valueOf(((Number) spec).intValue());
                else if (spec == null || spec == JSONObject.NULL) specs[i] = null;
                else specs[i] = String.valueOf(spec);
            }
        }
        JawnSensorSpecs.snapshotTargets(manager, specs, keys, types);
    }

    private JSONObject sensorSnapshot(JSONObject args) {
        int timeout = Math.max(500, Math.min(8000, args.optInt("timeout_ms", 2000)));
        SensorManager manager = (SensorManager) getSystemService(SENSOR_SERVICE);

        final List<String> keys = new ArrayList<String>();
        final List<Integer> types = new ArrayList<Integer>();
        snapshotTargets(manager, args, keys, types);

        JSONObject result = new JSONObject();
        JSONObject readings = new JSONObject();
        JSONArray missing = new JSONArray();
        final Map<String, Sensor> keySensor = new HashMap<String, Sensor>();
        final Map<String, JSONObject> captured = new HashMap<String, JSONObject>();
        final Map<String, SensorEventListener> listeners = new HashMap<String, SensorEventListener>();
        final Map<String, TriggerEventListener> triggers = new HashMap<String, TriggerEventListener>();
        // keySensor holds continuous sensors only, so an armed trigger keeps its
        // own Sensor: cancelling with a null Sensor throws and would leave the
        // trigger armed for good.
        final Map<String, Sensor> triggerSensors = new HashMap<String, Sensor>();
        int continuous = 0;

        Handler handler = new Handler(Looper.getMainLooper());
        try {
            if (manager != null) {
                boolean triggersReleased = false;
                for (int i = 0; i < keys.size(); i++) {
                    String key = keys.get(i);
                    int type = types.get(i);
                    Sensor sensor = defaultSensor(manager, type);
                    if (sensor == null) {
                        readings.put(key, sensorError("sensor_unavailable",
                            type == Sensor.TYPE_ALL ? null : Integer.valueOf(type),
                            type == Sensor.TYPE_ALL ? null : JawnSensorSpecs.typeName(type), ""));
                        missing.put(key);
                        continue;
                    }
                    if (sensorPermissionDenied(sensor)) {
                        String permission = JawnSensorSpecs.requiredPermission(sensor.getType());
                        JSONObject denied = sensorError("permission_denied", sensor.getType(),
                            JawnSensorSpecs.typeName(sensor), String.valueOf(sensor.getName()));
                        denied.put("permission", permission);
                        denied.put("permission_granted", false);
                        denied.put("reporting_mode",
                            sensorReportingModeName(sensorReportingMode(sensor)));
                        readings.put(key, denied);
                        missing.put(key);
                        continue;
                    }
                    if (sensorArmsTrigger(sensor)) {
                        // Event-driven: arm it and answer now. Waiting the full
                        // timeout could never produce a value from a one-shot.
                        if (!triggersReleased) {
                            // The location service owns these sensors at rest;
                            // the finally below re-arms it.
                            JawnLocationService.releaseTriggers(getApplicationContext());
                            triggersReleased = true;
                        }
                        JSONObject waiting = sensorError("waiting", sensor.getType(),
                            JawnSensorSpecs.typeName(sensor), String.valueOf(sensor.getName()));
                        waiting.put("trigger", true);
                        waiting.put("waiting", true);
                        waiting.put("reporting_mode",
                            sensorReportingModeName(sensorReportingMode(sensor)));
                        final TriggerEventListener trigger = new TriggerEventListener() {
                            @Override public void onTrigger(TriggerEvent event) { }
                        };
                        boolean armed = false;
                        try {
                            armed = manager.requestTriggerSensor(trigger, sensor);
                        } catch (Throwable t) {
                            Log.w(LOG_TAG, "sensor.snapshot trigger arm failed for " + key, t);
                        }
                        waiting.put("armed", armed);
                        if (armed) {
                            triggers.put(key, trigger);
                            triggerSensors.put(key, sensor);
                        }
                        readings.put(key, waiting);
                        continue;
                    }
                    keySensor.put(key, sensor);
                    continuous++;
                }

                CountDownLatch latch = new CountDownLatch(continuous);
                for (int i = 0; i < keys.size(); i++) {
                    String key = keys.get(i);
                    Sensor sensor = keySensor.get(key);
                    if (sensor == null || readings.has(key)) continue;
                    SensorEventListener listener = snapshotListener(key, captured, latch);
                    try {
                        if (!manager.registerListener(listener, sensor, 20000, handler)) {
                            throw new IllegalStateException("registerListener returned false");
                        }
                        listeners.put(key, listener);
                    } catch (Throwable t) {
                        Log.w(LOG_TAG, "sensor.snapshot register failed for " + key, t);
                        readings.put(key, sensorError("sensor_unavailable", sensor.getType(),
                            JawnSensorSpecs.typeName(sensor), String.valueOf(sensor.getName())));
                        missing.put(key);
                        latch.countDown();
                    }
                }
                try {
                    latch.await(timeout, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                synchronized (captured) {
                    for (int i = 0; i < keys.size(); i++) {
                        String key = keys.get(i);
                        if (readings.has(key)) continue;
                        JSONObject reading = captured.get(key);
                        if (reading != null) {
                            readings.put(key, reading);
                            continue;
                        }
                        Sensor sensor = keySensor.get(key);
                        int type = sensor == null ? Sensor.TYPE_ALL : sensor.getType();
                        readings.put(key, sensorError("timeout", type,
                            type == Sensor.TYPE_ALL ? "" : JawnSensorSpecs.typeName(type),
                            sensor == null ? "" : String.valueOf(sensor.getName())));
                        missing.put(key);
                    }
                }
            }
            else {
                for (int i = 0; i < keys.size(); i++) {
                    int type = types.get(i);
                    readings.put(keys.get(i), sensorError("sensor_unavailable",
                        type == Sensor.TYPE_ALL ? null : Integer.valueOf(type),
                        type == Sensor.TYPE_ALL ? null : JawnSensorSpecs.typeName(type), ""));
                    missing.put(keys.get(i));
                }
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "sensor.snapshot failed", t);
        } finally {
            if (manager != null) {
                for (Map.Entry<String, SensorEventListener> entry : listeners.entrySet()) {
                    Sensor sensor = keySensor.get(entry.getKey());
                    try {
                        if (sensor == null) manager.unregisterListener(entry.getValue());
                        else manager.unregisterListener(entry.getValue(), sensor);
                    } catch (Throwable ignored) { }
                }
                for (Map.Entry<String, TriggerEventListener> entry : triggers.entrySet()) {
                    Sensor sensor = triggerSensors.get(entry.getKey());
                    if (sensor == null) continue;
                    try { manager.cancelTriggerSensor(entry.getValue(), sensor); }
                    catch (Throwable ignored) { }
                }
            }
            // The snapshot can displace the location service's wake-up triggers
            // (one trigger listener per sensor); put them back before returning.
            JawnLocationService.rearmTriggers(getApplicationContext());
        }

        // Presence and permission are additive metadata on every key, including
        // the ones that answered with an error: a person can then tell "the
        // phone has no barometer" from "the step counter was never granted".
        JSONArray keyList = new JSONArray();
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            int type = types.get(i);
            JSONObject reading = readings.optJSONObject(key);
            if (reading == null) continue;
            try {
                keyList.put(key);
                if (!reading.has("present")) {
                    reading.put("present", type != Sensor.TYPE_ALL && sensorPresent(manager, type));
                }
                if (!reading.has("permission_granted")) {
                    String permission = JawnSensorSpecs.requiredPermission(type);
                    if (!permission.isEmpty()) {
                        reading.put("permission_granted", sensorPermissionGranted(permission));
                    }
                }
                if (!reading.has("trigger") && type != Sensor.TYPE_ALL) {
                    // A special-trigger sensor (tilt) is read as a listener now,
                    // but it is still event-driven, and the page says "Waiting
                    // for motion" from this flag.
                    Sensor sensor = defaultSensor(manager, type);
                    if (sensor != null && sensorIsTrigger(sensor)) reading.put("trigger", true);
                }
            } catch (Throwable ignored) { }
        }
        try {
            result.put("captured_at", System.currentTimeMillis());
            result.put("keys", keyList);
            result.put("readings", readings);
            result.put("missing", missing);
        } catch (Throwable ignored) { }
        return result;
    }

    private static String cleanWifiSsid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        if ("<unknown ssid>".equalsIgnoreCase(s) || "0x".equalsIgnoreCase(s)) return "";
        return s;
    }

    private JSONObject wifiInfo() {
        JSONObject out = new JSONObject();
        boolean available = false;
        String ssid = "";
        String bssid = "";
        int rssi = 0;
        int linkSpeed = 0;
        int frequency = 0;
        String ip = "";
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    available = true;
                    LinkProperties lp = cm.getLinkProperties(active);
                    if (lp != null) {
                        for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof Inet4Address) { ip = a.getHostAddress(); break; }
                        }
                    }
                }
            }
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi != null) {
                try {
                    if (wifi.isWifiEnabled()) {
                        WifiInfo info = wifi.getConnectionInfo();
                        if (info != null && info.getNetworkId() != -1) {
                            available = true;
                            ssid = cleanWifiSsid(info.getSSID());
                            String b = info.getBSSID();
                            if (b != null && !"02:00:00:00:00:00".equals(b)) bssid = b;
                            rssi = info.getRssi();
                            linkSpeed = info.getLinkSpeed();
                            frequency = info.getFrequency();
                        }
                    }
                } catch (SecurityException ignored) {
                    // permission missing: keep the available flag and empty details
                } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "wifi.info failed", t);
        }
        try {
            out.put("available", available);
            out.put("ssid", ssid);
            out.put("bssid", bssid);
            out.put("rssi", rssi);
            out.put("link_speed_mbps", linkSpeed);
            out.put("frequency_mhz", frequency);
            out.put("ip", ip);
        } catch (Throwable ignored) { }
        return out;
    }

    private JSONObject wifiScan(JSONObject args) {
        int max = Math.max(1, Math.min(128, args.optInt("limit", 32)));
        JSONObject out = new JSONObject();
        JSONArray networks = new JSONArray();
        String error = null;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES")
                        != PackageManager.PERMISSION_GRANTED) {
                    error = "permission_denied";
                }
            } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                error = "permission_denied";
            }
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (error == null && wifi == null) error = "wifi_unavailable";
            if (error == null) {
                try {
                    if (!wifi.isWifiEnabled()) error = "wifi_disabled";
                } catch (Throwable ignored) { }
            }
            if (error == null) {
                try { wifi.startScan(); } catch (Throwable ignored) { }
                List<ScanResult> results = null;
                try {
                    results = wifi.getScanResults();
                } catch (SecurityException se) {
                    error = "permission_denied";
                } catch (Throwable t) {
                    error = "scan_failed: " + t.getMessage();
                }
                if (error == null && results != null) {
                    List<ScanResult> sorted = new ArrayList<ScanResult>();
                    for (ScanResult r : results) if (r != null) sorted.add(r);
                    Collections.sort(sorted, new Comparator<ScanResult>() {
                        @Override public int compare(ScanResult a, ScanResult b) {
                            return Integer.compare(b.level, a.level);
                        }
                    });
                    for (int i = 0; i < sorted.size() && i < max; i++) {
                        ScanResult r = sorted.get(i);
                        JSONObject o = new JSONObject();
                        o.put("ssid", cleanWifiSsid(r.SSID));
                        o.put("bssid", r.BSSID == null ? "" : r.BSSID);
                        o.put("rssi", r.level);
                        o.put("capabilities", r.capabilities == null ? "" : r.capabilities);
                        o.put("frequency", r.frequency);
                        networks.put(o);
                    }
                }
            }
        } catch (Throwable t) {
            error = String.valueOf(t.getMessage());
        }
        try {
            out.put("networks", networks);
            if (error != null) out.put("error", error);
        } catch (Throwable ignored) { }
        return out;
    }

    private String displayOrientation() {
        try {
            Configuration config = getResources().getConfiguration();
            String base = config.orientation == Configuration.ORIENTATION_LANDSCAPE
                ? "landscape" : (config.orientation == Configuration.ORIENTATION_PORTRAIT
                    ? "portrait" : "undefined");
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            Display display = wm == null ? null : wm.getDefaultDisplay();
            int rotation = display == null ? Surface.ROTATION_0 : display.getRotation();
            if (rotation == Surface.ROTATION_180) return base + "_reverse";
            return base;
        } catch (Throwable ignored) {
            return "undefined";
        }
    }

    private static String audioDeviceTypeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "earpiece";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE: return "speaker_safe";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "wired_headset";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "wired_headphones";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "bluetooth_sco";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "bluetooth_a2dp";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "usb_device";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "usb_headset";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "ble_headset";
            case AudioDeviceInfo.TYPE_BLE_SPEAKER: return "ble_speaker";
            case AudioDeviceInfo.TYPE_HDMI: return "hdmi";
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "line_analog";
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "line_digital";
            case AudioDeviceInfo.TYPE_FM: return "fm";
            case AudioDeviceInfo.TYPE_AUX_LINE: return "aux_line";
            default: return "type_" + type;
        }
    }

    /** Android's Battery saver (Settings.Global.LOW_POWER). Only with WRITE_SECURE_SETTINGS. */
    private JSONObject batterySaver(JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            boolean current = pm != null && pm.isPowerSaveMode();
            out.put("supported", pm != null);
            out.put("battery_saver", current);
            if (args != null && args.has("enabled")) {
                boolean want = args.optBoolean("enabled", current);
                if (pm == null) {
                    out.put("ok", false);
                    out.put("error", "unavailable");
                    return out;
                }
                if (checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
                    out.put("ok", false);
                    out.put("error", "permission_denied");
                    return out;
                }
                boolean written = Settings.Global.putInt(getContentResolver(), "low_power", want ? 1 : 0);
                boolean now = pm.isPowerSaveMode();
                out.put("ok", written);
                out.put("changed", now != current);
                out.put("battery_saver", now);
                if (!written) out.put("error", "write_failed");
            } else {
                out.put("ok", true);
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", "failed: " + t.getClass().getSimpleName());
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /**
     * The whitelisted WRITE_SECURE_SETTINGS readings and writes (JawnSecureSettings).
     * No argument reads every row into `settings`; `name` plus `value` writes one.
     * Without the permission a read still answers from the settings provider, and
     * a write refuses with permission_denied.
     */
    private JSONObject deviceSettings(JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            boolean granted = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
            out.put("supported", true);
            out.put("granted", granted);
            String name = args == null ? "" : args.optString("name", "").trim();
            if (name.isEmpty()) {
                JSONObject all = new JSONObject();
                for (String each : new String[] { "refresh_rate", "brightness", "adaptive_brightness", "dark_mode",
                        "battery_saver", "private_dns_mode", "private_dns_hostname" }) {
                    Object value = readSecureSetting(each);
                    if (value != null) all.put(each, value);
                }
                out.put("settings", all);
                out.put("ok", true);
                return out;
            }
            if (JawnSecureSettings.entry(name) == null) {
                out.put("ok", false);
                out.put("error", "unsupported");
                return out;
            }
            if (args == null || !args.has("value")) {
                out.put("ok", true);
                out.put("name", name);
                out.put("value", readSecureSetting(name));
                return out;
            }
            if (!granted) {
                out.put("ok", false);
                out.put("error", "permission_denied");
                return out;
            }
            String error = writeSecureSetting(name, args.optString("value", ""));
            if (error != null) {
                out.put("ok", false);
                out.put("error", error);
                return out;
            }
            out.put("ok", true);
            out.put("name", name);
            out.put("value", readSecureSetting(name));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", "failed: " + t.getClass().getSimpleName());
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /** The screen's largest supported refresh rate in Hz, or 0 when unknown. */
    private float panelMaxRefreshRate() {
        try {
            android.view.Display display = getDisplay();
            if (display == null) {
                WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                display = wm == null ? null : wm.getDefaultDisplay();
            }
            if (display == null) return 0.0f;
            Display.Mode[] modes = display.getSupportedModes();
            float best = 0.0f;
            if (modes != null) {
                for (Display.Mode m : modes) {
                    if (m != null && m.getRefreshRate() > best) best = m.getRefreshRate();
                }
            }
            if (best <= 0.0f) best = display.getRefreshRate();
            return best;
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    private String secureString(String namespace, String key) {
        try {
            ContentResolver resolver = getContentResolver();
            if (JawnSecureSettings.NAMESPACE_SYSTEM.equals(namespace)) return Settings.System.getString(resolver, key);
            if (JawnSecureSettings.NAMESPACE_SECURE.equals(namespace)) return Settings.Secure.getString(resolver, key);
            return Settings.Global.getString(resolver, key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean secureWrite(String namespace, String key, String value) {
        try {
            ContentResolver resolver = getContentResolver();
            if (JawnSecureSettings.NAMESPACE_SYSTEM.equals(namespace)) return Settings.System.putString(resolver, key, value);
            if (JawnSecureSettings.NAMESPACE_SECURE.equals(namespace)) return Settings.Secure.putString(resolver, key, value);
            return Settings.Global.putString(resolver, key, value);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** One whitelisted setting as the profile layer sees it, or null. */
    private Object readSecureSetting(String name) {
        JawnSecureSettings.Entry entry = JawnSecureSettings.entry(name);
        if (entry == null) return null;
        String raw = secureString(entry.namespace, entry.key);
        if (name.equals("refresh_rate")) {
            float peak = 0.0f;
            try { peak = Float.parseFloat(raw == null ? "0" : raw.trim()); } catch (Throwable ignored) { }
            return JawnSecureSettings.refreshRateModeFor(peak, panelMaxRefreshRate());
        }
        if (name.equals("brightness")) {
            int rawInt = 0;
            try { rawInt = Integer.parseInt(raw == null ? "0" : raw.trim()); } catch (Throwable ignored) { }
            return JawnSecureSettings.brightnessPercent(rawInt);
        }
        if (name.equals("adaptive_brightness")) return JawnSecureSettings.adaptiveBrightnessValue(JawnSecureSettings.adaptiveBrightnessFrom(raw));
        if (name.equals("dark_mode")) return JawnSecureSettings.darkModeFrom(raw);
        if (name.equals("battery_saver")) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isPowerSaveMode();
        }
        if (name.equals("private_dns_mode")) return raw == null ? "opportunistic" : raw;
        return raw == null ? "" : raw;
    }

    /** Write one whitelisted setting; null on success, an error word otherwise. */
    private String writeSecureSetting(String name, String value) {
        JawnSecureSettings.Entry entry = JawnSecureSettings.entry(name);
        if (entry == null) return "unsupported";
        String clean = value == null ? "" : value.trim();
        boolean written;
        if (name.equals("refresh_rate")) {
            String mode = JawnSecureSettings.refreshRateMode(clean);
            if (mode.isEmpty()) return "bad_value";
            float peak = JawnSecureSettings.refreshRatePeak(mode, panelMaxRefreshRate());
            written = secureWrite(entry.namespace, entry.key, String.valueOf((int) peak));
            if (written) written = secureWrite(entry.namespace, "min_refresh_rate", String.valueOf((int) peak));
            // A pinned rate also has to hold against the panel's own switching.
            if (written) secureWrite(JawnSecureSettings.NAMESPACE_SYSTEM, "peak_refresh_rate", String.valueOf((int) peak));
            return written ? null : "write_failed";
        }
        if (name.equals("min_refresh_rate")) {
            int hz = -1;
            try { hz = Integer.parseInt(clean); } catch (Throwable ignored) { }
            if (hz < 0 || hz > 240) return "bad_value";
            return secureWrite(entry.namespace, entry.key, String.valueOf(hz)) ? null : "write_failed";
        }
        if (name.equals("brightness")) {
            int pct = -1;
            try { pct = Integer.parseInt(clean); } catch (Throwable ignored) { }
            if (pct < 0) return "bad_value";
            int raw = JawnSecureSettings.brightnessRaw(pct);
            written = secureWrite(entry.namespace, entry.key, String.valueOf(raw));
            // A brightness level write must not own screen_brightness_mode.
            // Forcing manual here races the profile's final adaptive_brightness
            // write on a mains/battery source switch and can leave automatic
            // brightness stopped even though the profile selected On. The
            // adaptive_brightness bridge owns mode; manual profiles still send
            // "no" immediately after this level.
            return written ? null : "write_failed";
        }
        if (name.equals("adaptive_brightness")) {
            String word = clean.toLowerCase(Locale.ROOT);
            boolean on = word.equals("yes") || word.equals("true") || word.equals("1") || word.equals("on");
            boolean off = word.equals("no") || word.equals("false") || word.equals("0") || word.equals("off");
            if (!on && !off) return "bad_value";
            return secureWrite(entry.namespace, entry.key, on ? "1" : "0") ? null : "write_failed";
        }
        if (name.equals("dark_mode")) {
            String word = clean.toLowerCase(Locale.ROOT);
            boolean on = word.equals("yes") || word.equals("true") || word.equals("1") || word.equals("on");
            boolean off = word.equals("no") || word.equals("false") || word.equals("0") || word.equals("off");
            if (!on && !off) return "bad_value";
            return secureWrite(entry.namespace, entry.key, JawnSecureSettings.darkModeValue(on)) ? null : "write_failed";
        }
        if (name.equals("battery_saver")) {
            JSONObject args = new JSONObject();
            try { args.put("enabled", clean.equals("1") || clean.equals("true") || clean.equals("on")); }
            catch (Throwable ignored) { }
            JSONObject answer = batterySaver(args);
            return answer.optBoolean("ok", false) ? null : answer.optString("error", "write_failed");
        }
        if (name.equals("private_dns_mode")) {
            String mode = JawnSecureSettings.privateDnsMode(clean);
            if (mode.isEmpty()) return "bad_value";
            return secureWrite(entry.namespace, entry.key, mode) ? null : "write_failed";
        }
        if (name.equals("private_dns_hostname")) {
            if (!JawnSecureSettings.privateDnsHostnameValid(clean)) return "bad_value";
            return secureWrite(entry.namespace, entry.key, clean) ? null : "write_failed";
        }
        written = secureWrite(entry.namespace, entry.key, clean);
        return written ? null : "write_failed";
    }

    private JSONObject deviceState() {
        JSONObject out = new JSONObject();
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            out.put("screen_on", pm != null && pm.isInteractive());
            out.put("locked", km != null && km.isKeyguardLocked());
            out.put("orientation", displayOrientation());
            out.put("battery_saver", pm != null && pm.isPowerSaveMode());
            int thermal = -1;
            if (Build.VERSION.SDK_INT >= 29 && pm != null) {
                try { thermal = pm.getCurrentThermalStatus(); } catch (Throwable ignored) { }
            }
            out.put("thermal_status", thermal);

            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            out.put("media_playing", am != null && am.isMusicActive());
            String ringer = "normal";
            if (am != null) {
                int mode = am.getRingerMode();
                if (mode == AudioManager.RINGER_MODE_SILENT) ringer = "silent";
                else if (mode == AudioManager.RINGER_MODE_VIBRATE) ringer = "vibrate";
            }
            out.put("ringer_mode", ringer);

            JSONArray route = new JSONArray();
            boolean headphones = false;
            boolean bluetooth = false;
            boolean usb = false;
            if (am != null) {
                AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (devices != null) {
                    for (AudioDeviceInfo d : devices) {
                        if (d == null) continue;
                        int type = d.getType();
                        String name = "";
                        try {
                            CharSequence product = d.getProductName();
                            if (product != null) name = product.toString();
                        } catch (Throwable ignored) { }
                        if (name.isEmpty()) name = audioDeviceTypeName(type);
                        JSONObject entry = new JSONObject();
                        entry.put("type", type);
                        entry.put("name", name);
                        entry.put("type_name", audioDeviceTypeName(type));
                        entry.put("connected", true);
                        route.put(entry);
                        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                                || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                            headphones = true;
                        }
                        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                            bluetooth = true;
                        }
                        if (type == AudioDeviceInfo.TYPE_USB_HEADSET
                                || type == AudioDeviceInfo.TYPE_USB_DEVICE) {
                            usb = true;
                        }
                    }
                }
            }
            out.put("audio_route", route);
            out.put("headphones", headphones);
            out.put("bluetooth_audio", bluetooth);
            out.put("usb_audio", usb);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "device.state failed", t);
        }
        return out;
    }

    private JSONObject audioLevel(JSONObject args) {
        JSONObject out = new JSONObject();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try {
                out.put("error", "permission_denied");
                out.put("permission", Manifest.permission.RECORD_AUDIO);
            } catch (Throwable ignored) { }
            return out;
        }
        int duration = Math.max(100, Math.min(1000, args.optInt("duration_ms", 250)));
        int sampleRate = 16000;
        AudioRecord recorder = null;
        try {
            int minBuffer = AudioRecord.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) {
                out.put("error", "audio_unavailable");
                return out;
            }
            int bufferBytes = Math.max(minBuffer, sampleRate * 2 * duration / 1000);
            recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                out.put("error", "audio_init_failed");
                return out;
            }
            recorder.startRecording();
            short[] buffer = new short[1024];
            long endAt = SystemClock.elapsedRealtime() + duration;
            double sumSquares = 0;
            long samples = 0;
            int peak = 0;
            while (SystemClock.elapsedRealtime() < endAt) {
                int n = recorder.read(buffer, 0, buffer.length);
                if (n <= 0) break;
                for (int i = 0; i < n; i++) {
                    int v = buffer[i];
                    sumSquares += (double) v * (double) v;
                    int abs = v < 0 ? -v : v;
                    if (abs > peak) peak = abs;
                }
                samples += n;
            }
            if (samples <= 0) {
                out.put("error", "no_audio");
                return out;
            }
            double rms = Math.sqrt(sumSquares / samples);
            double rmsDbfs = rms <= 1.0 ? -120.0 : 20.0 * Math.log10(rms / 32768.0);
            double peakDbfs = peak <= 0 ? -120.0 : 20.0 * Math.log10(peak / 32768.0);
            out.put("rms_dbfs", rounded(Math.max(-120.0, Math.min(0.0, rmsDbfs))));
            out.put("peak_dbfs", rounded(Math.max(-120.0, Math.min(0.0, peakDbfs))));
            out.put("duration_ms", duration);
            out.put("permission", Manifest.permission.RECORD_AUDIO);
        } catch (Throwable t) {
            try {
                out.put("error", "audio_error");
                out.put("message", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        } finally {
            if (recorder != null) {
                try { recorder.stop(); } catch (Throwable ignored) { }
                try { recorder.release(); } catch (Throwable ignored) { }
            }
        }
        return out;
    }

    /** The termux-battery-status shape, so a caller's parsing does not change. */
    private JSONObject battery() {
        JSONObject result = new JSONObject();
        try {
            Intent intent = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return result;

            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            result.put("present", intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true));
            if (level >= 0 && scale > 0) {
                result.put("percentage", Math.round(level * 100.0f / scale));
            }
            if (scale > 0) result.put("scale", scale);
            result.put("health", health(intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)));
            result.put("status", status(intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)));
            result.put("plugged", plugged(intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)));

            int temperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (temperature != Integer.MIN_VALUE) {
                result.put("temperature", temperature / 10.0);
            }
            int voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
            if (voltage >= 0) result.put("voltage", voltage);
            String technology = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
            if (technology != null) result.put("technology", technology);

            BatteryManager manager = (BatteryManager) getSystemService(BATTERY_SERVICE);
            if (manager != null) {
                long now = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                long average = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
                long charge = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                if (now != Long.MIN_VALUE) result.put("current", now);
                if (average != Long.MIN_VALUE) result.put("current_average", average);
                if (charge != Long.MIN_VALUE) result.put("charge_counter", charge);
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "battery read failed", t);
        }
        return result;
    }

    /** The interfaces and IPv4 addresses, read through the Java API.
     *
     *  The runtime has no ifconfig, and `ip addr` cannot bind a netlink socket
     *  as an app uid (SELinux), so the tree's network report was empty on the
     *  phone and tablet and nothing knew its own address. NetworkInterface uses
     *  the ordinary socket API and needs no permission; the default gateway
     *  comes from the active network's LinkProperties. The shape is the tree's
     *  NIC report: one object per interface name. */
    private JSONObject networkInterfaces() {
        JSONObject out = new JSONObject();
        JSONObject interfaces = new JSONObject();
        try {
            String gateway = defaultGateway();
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                String ip = null, netmask = null, broadcast = null;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    ip = a.getHostAddress();
                    netmask = netmaskFor(ia.getNetworkPrefixLength());
                    if (ia.getBroadcast() != null) broadcast = ia.getBroadcast().getHostAddress();
                    break;
                }
                if (ip == null) continue;
                JSONObject o = new JSONObject();
                o.put("nic", ni.getName());
                o.put("ip", ip);
                if (netmask != null) o.put("netmask", netmask);
                if (broadcast != null) o.put("broadcast", broadcast);
                if (gateway != null) o.put("gw", gateway);
                try {
                    byte[] mac = ni.getHardwareAddress();
                    if (mac != null && mac.length == 6) {
                        StringBuilder sb = new StringBuilder();
                        for (byte b : mac) {
                            if (sb.length() > 0) sb.append(':');
                            sb.append(String.format("%02x", b & 0xff));
                        }
                        o.put("mac", sb.toString());
                    }
                } catch (Exception ignored) { }
                interfaces.put(ni.getName(), o);
            }
            out.put("interfaces", interfaces);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "network.interfaces read failed", t);
            try { out.put("interfaces", interfaces); } catch (Exception ignored) { }
            try { out.put("error", String.valueOf(t.getMessage())); } catch (Exception ignored) { }
        }
        return out;
    }

    private String defaultGateway() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network n : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (RouteInfo r : lp.getRoutes()) {
                    if (!r.isDefaultRoute()) continue;
                    InetAddress gw = r.getGateway();
                    if (gw instanceof Inet4Address && !gw.isAnyLocalAddress()) {
                        return gw.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static String netmaskFor(int prefix) {
        if (prefix <= 0) return "0.0.0.0";
        if (prefix >= 32) return "255.255.255.255";
        int mask = 0xffffffff << (32 - prefix);
        return ((mask >>> 24) & 0xff) + "." + ((mask >>> 16) & 0xff) + "."
            + ((mask >>> 8) & 0xff) + "." + (mask & 0xff);
    }

    private static String status(int value) {
        switch (value) {
            case BatteryManager.BATTERY_STATUS_CHARGING: return "CHARGING";
            case BatteryManager.BATTERY_STATUS_DISCHARGING: return "DISCHARGING";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING: return "NOT_CHARGING";
            case BatteryManager.BATTERY_STATUS_FULL: return "FULL";
            default: return "UNKNOWN";
        }
    }

    private static String health(int value) {
        switch (value) {
            case BatteryManager.BATTERY_HEALTH_GOOD: return "GOOD";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT: return "OVERHEAT";
            case BatteryManager.BATTERY_HEALTH_DEAD: return "DEAD";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: return "OVER_VOLTAGE";
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: return "UNSPECIFIED_FAILURE";
            case BatteryManager.BATTERY_HEALTH_COLD: return "COLD";
            default: return "UNKNOWN";
        }
    }

    private static String plugged(int value) {
        switch (value) {
            case BatteryManager.BATTERY_PLUGGED_AC: return "PLUGGED_AC";
            case BatteryManager.BATTERY_PLUGGED_USB: return "PLUGGED_USB";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS: return "PLUGGED_WIRELESS";
            default:
                if (Build.VERSION.SDK_INT >= 33 && value == 8) {   // BATTERY_PLUGGED_DOCK, API 33
                    return "PLUGGED_DOCK";
                }
                return "UNPLUGGED";
        }
    }

    // --- native replacements ---------------------------------------------

    /** A native toast: no shell, no termux-toast, native duration. */
    private void toast(final String message, final boolean longToast) {
        if (message == null || message.isEmpty()) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                Toast.makeText(getApplicationContext(), message,
                    longToast ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            }
        });
    }

    /**
     * A native notification with the app's own control: two channels (normal and
     * quiet), a small-icon name (system or app drawable), a large icon from any
     * file, actions that open the WebView at a URL, a progress bar, grouping,
     * vibration and colour. When the caller names an app, the tap opens
     * JawnAppActivity - that app on its own, full screen, the same view the
     * Home row opens - at the notice's timestamp when one is given. A notice
     * with no app falls back to JawnWebViewActivity and the caller's url.
     */
    private JSONObject notificationPost(JSONObject args) throws Exception {
        ensureChannels();
        String tag = args.optString("id", "");
        if (tag.isEmpty()) tag = String.valueOf(System.currentTimeMillis());
        int id = Math.abs(tag.hashCode());
        String title = args.optString("title", "JawnOS");
        String text = args.optString("text", args.optString("message", ""));
        boolean silenced = JawnSilence.active(this);
        boolean silent = silenced || flag(args, "silent", false);
        boolean ongoing = flag(args, "ongoing", false);

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
            | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        String url = args.optString("url", "");
        String app = args.optString("app", "").trim();
        String stamp = args.optString("timestamp", "").trim();
        if (app.isEmpty() && !url.isEmpty()) {
            // Older callers name the app only in the url. Read it there too,
            // so a tap still opens the app itself rather than the manager desk
            // even before the manager sends the separate fields.
            try {
                Uri deep = Uri.parse(url);
                String named = deep.getQueryParameter("app");
                if (named != null) app = named.trim();
                if (stamp.isEmpty()) {
                    String at = deep.getQueryParameter("timestamp");
                    if (at != null) stamp = at.trim();
                }
            }
            catch (Throwable ignored) { }
        }
        String appKey = JawnNotify.appKey(app);
        String appLabel = JawnNotify.label(app, args.optString("app_name", ""));
        String channelId = JawnNotify.channel(this, appKey, appLabel, silent);
        int icon = JawnNotify.smallIcon(this, args.optString("small_icon", ""));
        Intent open;
        if (!app.isEmpty()) {
            open = new Intent(this, JawnAppActivity.class);
            open.putExtra(JawnAppActivity.EXTRA_APP, app);
            if (!stamp.isEmpty()) open.putExtra(JawnAppActivity.EXTRA_TIMESTAMP, stamp);
        }
        else {
            open = new Intent(this, JawnWebViewActivity.class);
            if (!url.isEmpty()) open.putExtra(JawnWebViewActivity.EXTRA_URL, url);
        }
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent contentIntent = PendingIntent.getActivity(this, id, open, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, channelId)
            : new Notification.Builder(this);
        builder.setContentTitle(title)
               .setContentText(text)
               .setSmallIcon(icon)
               .setContentIntent(contentIntent)
               .setAutoCancel(!ongoing && flag(args, "auto_cancel", true))
               .setShowWhen(true);
        if (ongoing || flag(args, "ongoing", false)) builder.setOngoing(true);
        if (silent || flag(args, "only_alert_once", false)) builder.setOnlyAlertOnce(true);

        String subText = args.optString("sub_text", "");
        if (!subText.isEmpty()) builder.setSubText(subText);
        String bigText = args.optString("big_text", "");
        if (!bigText.isEmpty()) builder.setStyle(new Notification.BigTextStyle().bigText(bigText));
        String group = args.optString("group", "");
        boolean ownGroup = false;
        if (group.isEmpty() && !appKey.isEmpty()) {
            group = JawnNotify.groupFor(appKey);
            ownGroup = true;
        }
        if (!group.isEmpty()) {
            builder.setGroup(group);
            if (ownGroup) builder.setDeleteIntent(JawnNotify.pruneIntent(this, group, tag));
        }
        int color = args.has("color") ? (int) args.optLong("color", 0) : 0;
        if (args.has("color")) builder.setColor(color);
        if (args.has("number")) builder.setNumber(args.optInt("number", 0));

        JSONObject progress = args.optJSONObject("progress");
        if (progress != null) {
            builder.setProgress(progress.optInt("max", 100),
                progress.optInt("current", 0), flag(progress, "indeterminate", false));
        }

        if (!silent && args.has("vibrate")) {
            long[] pattern = vibration(args.optString("vibrate", ""));
            if (pattern.length > 0) builder.setVibrate(pattern);
        }

        String large = args.optString("large_icon", "");
        String largeB64 = args.optString("large_icon_b64", "");
        boolean haveLarge = false;
        if (!largeB64.isEmpty()) {
            // The manager decrypts a sealed main image in memory and sends the
            // JPEG here; nothing plaintext was written on either machine.
            try {
                byte[] bytes = Base64.decode(largeB64, Base64.DEFAULT);
                Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bitmap != null) {
                    builder.setLargeIcon(bitmap);
                    haveLarge = true;
                }
            } catch (Throwable ignored) {
                // fall through to the file path
            }
        }
        if (!haveLarge && !large.isEmpty()) {
            Bitmap bitmap = BitmapFactory.decodeFile(large);
            if (bitmap != null) builder.setLargeIcon(bitmap);
        }

        JSONArray actions = args.optJSONArray("actions");
        if (actions != null) {
            for (int i = 0, added = 0; i < actions.length() && added < 3; i++) {
                JSONObject action = actions.optJSONObject(i);
                if (action == null) continue;
                String label = action.optString("label", "");
                if (label.isEmpty()) continue;
                Intent target = new Intent(this, JawnWebViewActivity.class);
                target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                String actionUrl = action.optString("url", "");
                if (!actionUrl.isEmpty()) target.putExtra(JawnWebViewActivity.EXTRA_URL, actionUrl);
                PendingIntent pi = PendingIntent.getActivity(this, id * 31 + added + 1, target, piFlags);
                builder.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_menu_send, label, pi).build());
                added++;
            }
        }

        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) throw new IllegalStateException("no notification manager");
        manager.notify(tag, id, builder.build());
        if (ownGroup) {
            JawnNotify.refreshSummary(this, app, appLabel, channelId, group, icon, color, tag);
        }

        JSONObject result = new JSONObject();
        result.put("id", tag);
        result.put("notification_id", id);
        return result;
    }

    private void notificationRemove(String tag) {
        if (tag == null || tag.isEmpty()) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(tag, Math.abs(tag.hashCode()));
        JawnNotify.pruneSummaries(this, null, tag);
    }

    /** "200,150,200" -> {200, 150, 200}; anything unparsable is ignored. */
    private static long[] vibration(String spec) {
        if (spec == null || spec.trim().isEmpty()) return new long[0];
        String[] parts = spec.split(",");
        long[] out = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Long.parseLong(parts[i].trim());
            } catch (NumberFormatException e) {
                return new long[0];
            }
        }
        return out;
    }

    /** The two channels the app already uses, so the person's own settings hold. */
    private void ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel normal = new NotificationChannel(
            CHANNEL_DEFAULT, "JawnOS", NotificationManager.IMPORTANCE_DEFAULT);
        normal.setShowBadge(true);
        manager.createNotificationChannel(normal);
        NotificationChannel quiet = new NotificationChannel(
            CHANNEL_SILENT, "JawnOS (quiet)", NotificationManager.IMPORTANCE_LOW);
        quiet.setShowBadge(true);
        quiet.setSound(null, null);
        quiet.enableVibration(false);
        manager.createNotificationChannel(quiet);
    }

    // --- camera, biometric -----------------------------------------------

    /**
     * One JPEG from the requested camera, headless: Camera2 + ImageReader, no
     * preview surface. The tree's `-c` index (0 back, 1 front) is matched
     * against the camera id list. Camera permission is already granted; the
     * service declares the camera foreground type.
     */
    private JSONObject cameraPhoto(JSONObject args) throws Exception {
        String path = args == null ? "" : args.optString("path", "");
        if (path.isEmpty()) throw new IllegalArgumentException("no path");
        String wanted = String.valueOf(args == null ? 0 : args.optInt("camera", 0));

        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        if (manager == null) throw new IllegalStateException("no camera manager");
        String[] ids = manager.getCameraIdList();
        if (ids == null || ids.length == 0) throw new IllegalStateException("no camera");
        String id = ids[0];
        for (String candidate : ids) {
            if (candidate.equals(wanted)) { id = candidate; break; }
        }

        HandlerThread thread = new HandlerThread("jawn-camera");
        thread.start();
        final Handler handler = new Handler(thread.getLooper());
        ImageReader reader = ImageReader.newInstance(1920, 1080, ImageFormat.JPEG, 1);
        final CountDownLatch opened = new CountDownLatch(1);
        final CountDownLatch captured = new CountDownLatch(1);
        final CameraDevice[] device = new CameraDevice[1];
        final boolean[] saved = new boolean[1];
        final String[] failure = new String[1];

        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader source) {
                Image image = source.acquireNextImage();
                if (image == null) { captured.countDown(); return; }
                try {
                    ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(path)) {
                        out.write(bytes);
                    }
                    saved[0] = true;
                } catch (Throwable t) {
                    failure[0] = String.valueOf(t.getMessage());
                } finally {
                    image.close();
                    captured.countDown();
                }
            }
        }, handler);

        try {
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    device[0] = camera;
                    opened.countDown();
                }
                @Override public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    opened.countDown();
                }
                @Override public void onError(CameraDevice camera, int error) {
                    camera.close();
                    failure[0] = "camera open error " + error;
                    opened.countDown();
                }
            }, handler);
            if (!opened.await(10, TimeUnit.SECONDS) || device[0] == null) {
                throw new IllegalStateException(failure[0] == null ? "camera open timed out" : failure[0]);
            }
            final CaptureRequest.Builder builder =
                device[0].createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(reader.getSurface());
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            device[0].createCaptureSession(Collections.singletonList(reader.getSurface()),
                new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession session) {
                        try {
                            session.capture(builder.build(), null, handler);
                        } catch (Throwable t) {
                            failure[0] = String.valueOf(t.getMessage());
                            captured.countDown();
                        }
                    }
                    @Override public void onConfigureFailed(CameraCaptureSession session) {
                        failure[0] = "capture session failed";
                        captured.countDown();
                    }
                }, handler);
            if (!captured.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("capture timed out");
            if (!saved[0]) throw new IllegalStateException(failure[0] == null ? "capture failed" : failure[0]);
        } finally {
            try { if (device[0] != null) device[0].close(); } catch (Throwable ignored) {}
            try { reader.close(); } catch (Throwable ignored) {}
            thread.quitSafely();
        }

        JSONObject result = new JSONObject();
        result.put("path", path);
        result.put("camera", id);
        java.io.File file = new java.io.File(path);
        result.put("bytes", file.exists() ? file.length() : 0);
        return result;
    }

    private static final Object authLock = new Object();
    private static JSONObject authResult;

    /** Startup of the prompt Activity; its answer arrives through deliverAuth. */
    private JSONObject fingerprint(JSONObject args) throws Exception {
        if (Build.VERSION.SDK_INT < 28) throw new IllegalStateException("biometric prompt needs API 28");
        String reason = args == null ? "Unlock JawnOS" : args.optString("reason", "Unlock JawnOS");
        synchronized (authLock) { authResult = null; }

        Intent intent = new Intent(this, JawnBridgeAuthActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("reason", reason);
        startActivity(intent);

        long deadline = System.currentTimeMillis() + 60000;
        synchronized (authLock) {
            while (authResult == null && System.currentTimeMillis() < deadline) {
                authLock.wait(500);
            }
            JSONObject result = authResult;
            authResult = null;
            if (result == null) throw new IllegalStateException("no answer from the prompt");
            return result;
        }
    }

    static void deliverAuth(JSONObject result) {
        synchronized (authLock) {
            authResult = result;
            authLock.notifyAll();
        }
    }

    /**
     * auth.passkey_available: whether this phone can run the platform
     * Credential Manager (API 34+) and whether it has a StrongBox keystore.
     */
    private JSONObject passkeyAvailable() throws Exception {
        JSONObject result = new JSONObject();
        boolean available = JawnPasskeys.available(this);
        result.put("available", available);
        result.put("strongbox", JawnPasskeys.strongboxAvailable(this));
        if (!available) { result.put("error", "unsupported"); }
        return result;
    }

    /**
     * auth.passkey_create / auth.passkey_get: start the system selector and
     * return the request id auth.passkey_result is polled with. The origin is
     * the caller's when it sends one; it is optional and never invented here.
     */
    private JSONObject passkeyRequest(JSONObject args, String mode) throws Exception {
        String json = args == null ? "" : args.optString("json", "");
        String origin = args == null ? "" : args.optString("origin", "");
        JSONObject result = new JSONObject();
        result.put("request_id", JawnPasskeys.request(this, mode, json, origin));
        return result;
    }

    /** auth.passkey_result: the stored WebAuthn response JSON for a request id. */
    private JSONObject passkeyResult(JSONObject args) {
        return JawnPasskeys.result(args == null ? null : args.optString("request_id", ""));
    }

    /** auth.strongbox_available: the secure element, reported on its own. */
    private JSONObject strongboxAvailable() throws Exception {
        JSONObject result = new JSONObject();
        result.put("strongbox", JawnPasskeys.strongboxAvailable(this));
        return result;
    }

    /** termux-notification-list's shape, from the listener's active set. */
    private JSONObject notificationList() throws Exception {
        StatusBarNotification[] active = JawnNotificationListener.active();
        if (active == null) throw new IllegalStateException("notification access not granted");
        JSONArray list = new JSONArray();
        for (StatusBarNotification sbn : active) {
            // Media/transport playback controls are not house notices: skip them
            // before serialization so a pull never records browser/social video
            // playback. Web push and chat are not media and still come through.
            if (JawnNotificationPolicy.isMediaNotification(sbn)) continue;
            Notification notification = sbn.getNotification();
            Bundle extras = notification == null ? null : notification.extras;
            CharSequence title = extras == null ? null : extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = extras == null ? null : extras.getCharSequence(Notification.EXTRA_TEXT);
            JSONObject item = new JSONObject();
            item.put("id", sbn.getId());
            item.put("tag", sbn.getTag() == null ? "" : sbn.getTag());
            item.put("package", sbn.getPackageName());
            item.put("title", title == null ? "" : title.toString());
            item.put("text", text == null ? "" : text.toString());
            item.put("content", text == null ? "" : text.toString());
            item.put("when", sbn.getPostTime());
            item.put("ongoing", sbn.isOngoing());
            list.put(item);
        }
        JSONObject result = new JSONObject();
        result.put("notifications", list);
        return result;
    }

    private MediaRecorder recorder;
    private String recordPath;

    /**
     * media.record: MediaRecorder to the caller's path (MPEG-4/AAC in what the
     * tree names .mp3 — the same container termux-microphone-record writes).
     * Start returns at once; stop reports the bytes written.
     */
    private synchronized JSONObject record(JSONObject args) throws Exception {
        String action = args == null ? "start" : args.optString("action", "start");
        JSONObject result = new JSONObject();
        if ("stop".equals(action)) {
            stopRecording();
            result.put("recording", false);
            if (recordPath != null) {
                java.io.File file = new java.io.File(recordPath);
                result.put("bytes", file.exists() ? file.length() : 0);
                recordPath = null;
            }
            return result;
        }
        if (!"start".equals(action)) throw new IllegalArgumentException("unknown action");

        String path = args.optString("path", "");
        if (path.isEmpty()) throw new IllegalArgumentException("no path");
        stopRecording();

        escalateForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, Manifest.permission.RECORD_AUDIO);
        MediaRecorder fresh = new MediaRecorder();
        fresh.setAudioSource(MediaRecorder.AudioSource.MIC);
        fresh.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        fresh.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        fresh.setAudioEncodingBitRate(64000);
        fresh.setAudioSamplingRate(44100);
        fresh.setOutputFile(path);
        fresh.prepare();
        fresh.start();
        recorder = fresh;
        recordPath = path;
        result.put("recording", true);
        return result;
    }

    private synchronized void stopRecording() {
        if (recorder == null) return;
        try { recorder.stop(); } catch (Throwable t) { Log.w(LOG_TAG, "recorder stop", t); }
        try { recorder.release(); } catch (Throwable ignored) {}
        recorder = null;
        deescalateForeground();
    }

    // --- media, share, open ------------------------------------------------

    /** One player for jawn's clips (Piper's WAV, notification sounds). It now
     *  belongs to JawnMedia, the process-wide owner that carries the media
     *  session behind the lockscreen, Bluetooth and media.control; the reply
     *  is unchanged, but playback is no longer private to this bridge. */
    private synchronized JSONObject media(JSONObject args) throws Exception {
        String action = args == null ? "play" : args.optString("action", "play");
        JSONObject result = new JSONObject();
        JawnMedia playing = JawnMedia.get(this);
        if (playing == null) throw new IllegalStateException("no media player");
        if ("stop".equals(action)) {
            playing.stop();
            result.put("playing", false);
            return result;
        }
        if (!"play".equals(action)) throw new IllegalArgumentException("unknown action");
        if (JawnSilence.active(this)) {
            JSONObject quiet = new JSONObject();
            quiet.put("playing", false);
            quiet.put("silent", true);
            return quiet;
        }

        String path = args.optString("path", "");
        if (path.isEmpty()) throw new IllegalArgumentException("no path");
        result.put("playing", true);
        result.put("duration_ms", playing.play(path));
        return result;
    }

    /** Silence is king: stop whatever the house's player has going, but keep
     *  the session (and its now-playing notice) for the next clip. */
    private synchronized void releaseMedia() {
        JawnMedia playing = JawnMedia.current();
        if (playing != null) playing.stop();
    }

    private static final String FILE_AUTHORITY_SUFFIX = ".jawnupdates";

    private Uri sharedUri(java.io.File file) {
        return FileProvider.getUriForFile(this, getPackageName() + FILE_AUTHORITY_SUFFIX, file);
    }

    /**
     * share.send: ACTION_SEND with a file (a FileProvider URI, so targetSdk-28
     * file:// exposure is never involved) and/or text. The old caller passed the
     * mime as termux-share's -a action, so accept either shape.
     */
    private JSONObject share(JSONObject args) throws Exception {
        Intent send = new Intent(Intent.ACTION_SEND);
        String type = args == null ? "" : args.optString("type", "");
        String path = args == null ? "" : args.optString("path", "");
        String text = args == null ? "" : args.optString("text", "");
        if (type.startsWith("android.intent.action.")) {
            send.setAction(type);
            type = "";
        }
        if (!path.isEmpty()) {
            java.io.File file = new java.io.File(path);
            if (!file.exists()) throw new IllegalArgumentException("no such file");
            Uri uri = sharedUri(file);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (type.isEmpty()) {
                String found = getContentResolver().getType(uri);
                if (found != null) type = found;
            }
        }
        if (!text.isEmpty()) {
            if (path.isEmpty()) send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, text);
        }
        send.setType(type.isEmpty() ? "*/*" : type);
        send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // A service is not an Activity: the flag belongs on the chooser too,
        // not only on the intent the chooser wraps.
        Intent chooser = Intent.createChooser(send, null);
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(chooser);
        JSONObject result = new JSONObject();
        result.put("shared", true);
        return result;
    }

    /** open.url: ACTION_VIEW for a URL, or a path through the FileProvider. */
    private JSONObject open(JSONObject args) throws Exception {
        String url = args == null ? "" : args.optString("url", "");
        String path = args == null ? "" : args.optString("path", "");
        Intent view;
        if (!url.isEmpty()) {
            view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        }
        else if (!path.isEmpty()) {
            java.io.File file = new java.io.File(path);
            if (!file.exists()) throw new IllegalArgumentException("no such file");
            Uri uri = sharedUri(file);
            String type = getContentResolver().getType(uri);
            view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, type == null ? "*/*" : type);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        else {
            throw new IllegalArgumentException("no url or path");
        }
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (view.resolveActivity(getPackageManager()) == null) {
            throw new IllegalStateException("no handler");
        }
        startActivity(view);
        JSONObject result = new JSONObject();
        result.put("opened", true);
        return result;
    }

    // --- location, speech, telephony ---------------------------------------

    /**
     * One GPS fix, bounded. The app's JawnLocationService is the primary source
     * (jawn reads its file); this is the fallback for a phone whose service has
     * not run yet, and the timeout keeps a cold GPS from holding the worker.
     */
    private JSONObject location(JSONObject args) throws Exception {
        String provider = args == null ? "gps" : args.optString("provider", "gps");
        if ("network".equals(provider)) provider = LocationManager.NETWORK_PROVIDER;
        else provider = LocationManager.GPS_PROVIDER;
        int timeout = args == null ? 15000 : Math.max(1000, Math.min(60000, args.optInt("timeout_ms", 15000)));

        LocationManager manager = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (manager == null) throw new IllegalStateException("no location manager");
        if (!manager.isProviderEnabled(provider)) {
            throw new IllegalStateException(provider + " disabled");
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final Location[] fix = new Location[1];
        LocationListener listener = new LocationListener() {
            @Override public void onLocationChanged(Location location) {
                synchronized (fix) { if (fix[0] == null) fix[0] = location; }
                latch.countDown();
            }
            @Override public void onProviderEnabled(String name) {}
            @Override public void onProviderDisabled(String name) { latch.countDown(); }
            @Override public void onStatusChanged(String name, int status, android.os.Bundle extras) {}
        };
        try {
            manager.requestSingleUpdate(provider, listener, Looper.getMainLooper());
            latch.await(timeout, TimeUnit.MILLISECONDS);
        } finally {
            manager.removeUpdates(listener);
        }

        Location found = fix[0];
        if (found == null) found = manager.getLastKnownLocation(provider);
        if (found == null) throw new IllegalStateException("no fix");

        JSONObject result = new JSONObject();
        result.put("provider", LocationManager.GPS_PROVIDER.equals(provider) ? "gps" : "network");
        result.put("latitude", found.getLatitude());
        result.put("longitude", found.getLongitude());
        result.put("accuracy", found.hasAccuracy() ? found.getAccuracy() : 0);
        result.put("has_altitude", found.hasAltitude());
        if (found.hasAltitude()) result.put("altitude", found.getAltitude());
        if (found.hasSpeed()) result.put("speed", found.getSpeed());
        if (found.hasBearing()) result.put("bearing", found.getBearing());
        if (found.hasVerticalAccuracy()) {
            result.put("vertical_accuracy", found.getVerticalAccuracyMeters());
        }
        result.put("time", found.getTime());
        result.put("elapsedMs", Math.max(0, System.currentTimeMillis() - found.getTime()));
        return result;
    }

    private TextToSpeech tts;
    private boolean ttsReady;
    private final Object ttsLock = new Object();

    /** TextToSpeech initialises asynchronously; wait once, then reuse it. */
    private boolean ensureTts() {
        synchronized (ttsLock) {
            if (ttsReady) return true;
            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] ok = new boolean[1];
            tts = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    ok[0] = status == TextToSpeech.SUCCESS;
                    latch.countDown();
                }
            });
            try { latch.await(6, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            ttsReady = ok[0];
            if (!ttsReady && tts != null) {
                try { tts.shutdown(); } catch (Throwable ignored) {}
                tts = null;
            }
            return ttsReady;
        }
    }

    /** Piper stays first in the tree; this is the Android fallback when it cannot run. */
    private JSONObject speech(JSONObject args) throws Exception {
        String text = args == null ? "" : args.optString("text", "");
        if (JawnSilence.active(this)) {
            JSONObject quiet = new JSONObject();
            quiet.put("spoken", false);
            quiet.put("silent", true);
            return quiet;
        }
        if (text.isEmpty()) throw new IllegalArgumentException("no text");
        if (!ensureTts()) throw new IllegalStateException("tts engine unavailable");

        synchronized (ttsLock) {
            if (args.has("rate")) tts.setSpeechRate((float) args.optDouble("rate", 1.0));
            if (args.has("pitch")) tts.setPitch((float) args.optDouble("pitch", 1.0));
            String language = args.optString("language", "");
            if (!language.isEmpty()) {
                tts.setLanguage(new Locale(language));
            }
            String voice = args.optString("voice", "");
            if (!voice.isEmpty() && tts.getVoices() != null) {
                for (Voice candidate : tts.getVoices()) {
                    if (candidate.getName().equals(voice)) { tts.setVoice(candidate); break; }
                }
            }

            int mode = flag(args, "flush", true) ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD;
            int rc = tts.speak(text, mode, null, "jawn-" + System.currentTimeMillis());
            if (rc != TextToSpeech.SUCCESS) throw new IllegalStateException("speak failed: " + rc);
        }

        JSONObject result = new JSONObject();
        result.put("spoken", true);
        result.put("engine", tts.getDefaultEngine() == null ? "" : tts.getDefaultEngine());
        return result;
    }

    /** Serialises file syntheses so two callers cannot fight over the engine's listener. */
    private final Object synthLock = new Object();

    /**
     * Native TTS to a WAV file, for callers that cannot run piper - the
     * watch's homebase is a phone, so its reply speech is synthesised here
     * and transcoded by the caller. The path is accepted only inside
     * getFilesDir() (canonicalised, so /data/data and /data/user/0 agree);
     * any other absolute path or a ".." traversal is refused, and parent
     * directories are created. Deliberately not gated on JawnSilence: it
     * writes a file rather than making a sound. ttsLock is held only to
     * mutate the engine and submit, never while waiting, so silenceNow()
     * cannot block behind a synthesis.
     */
    private JSONObject speechSynth(JSONObject args) throws Exception {
        String text = args == null ? "" : args.optString("text", "");
        if (text.isEmpty()) throw new IllegalArgumentException("no text");
        String rawPath = args == null ? "" : args.optString("path", "");
        if (rawPath.isEmpty()) throw new IllegalArgumentException("no path");

        String rootPath = getFilesDir().getCanonicalPath();
        File target = new File(rawPath);
        String targetPath = target.getCanonicalPath();
        if (!targetPath.startsWith(rootPath + File.separator)) {
            throw new SecurityException("path must be inside " + rootPath + ", got: " + rawPath);
        }
        if (!targetPath.toLowerCase(Locale.ROOT).endsWith(".wav")) {
            throw new IllegalArgumentException("path must end in .wav, got: " + rawPath);
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IllegalStateException("cannot create directory: " + parent.getPath());
        }

        synchronized (synthLock) {
            final CountDownLatch done = new CountDownLatch(1);
            final String[] failure = new String[1];
            final String utteranceId = "jawn-synth-" + System.currentTimeMillis() + "-" + System.nanoTime();
            synchronized (ttsLock) {
                if (!ensureTts()) throw new IllegalStateException("tts engine unavailable");
                if (args.has("rate")) tts.setSpeechRate((float) args.optDouble("rate", 1.0));
                if (args.has("pitch")) tts.setPitch((float) args.optDouble("pitch", 1.0));
                String language = args.optString("language", "");
                if (!language.isEmpty()) tts.setLanguage(new Locale(language));
                String voice = args.optString("voice", "");
                if (!voice.isEmpty() && tts.getVoices() != null) {
                    for (Voice candidate : tts.getVoices()) {
                        if (candidate.getName().equals(voice)) { tts.setVoice(candidate); break; }
                    }
                }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { }
                    @Override public void onDone(String id) {
                        if (utteranceId.equals(id)) done.countDown();
                    }
                    @Override public void onError(String id) {
                        onError(id, TextToSpeech.ERROR_SYNTHESIS);
                    }
                    @Override public void onError(String id, int errorCode) {
                        if (utteranceId.equals(id)) {
                            failure[0] = "tts synthesis failed, error " + errorCode;
                            done.countDown();
                        }
                    }
                    @Override public void onStop(String id, boolean interrupted) {
                        if (utteranceId.equals(id)) {
                            failure[0] = "tts stopped before the file was finished";
                            done.countDown();
                        }
                    }
                });
                int rc = tts.synthesizeToFile(text, null, target, utteranceId);
                if (rc != TextToSpeech.SUCCESS) {
                    throw new IllegalStateException("synthesizeToFile refused the request: " + rc);
                }
            }

            if (!done.await(15, TimeUnit.SECONDS)) {
                synchronized (ttsLock) {
                    if (tts != null) { try { tts.stop(); } catch (Throwable ignored) { } }
                }
                if (target.exists()) target.delete();
                throw new IllegalStateException("tts synth timed out after 15s");
            }
            if (failure[0] != null) {
                if (target.exists()) target.delete();
                throw new IllegalStateException(failure[0]);
            }
        }

        long bytes = target.length();
        if (bytes <= 0) {
            if (target.exists()) target.delete();
            throw new IllegalStateException("tts wrote no audio to " + targetPath);
        }
        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("path", targetPath);
        result.put("bytes", bytes);
        return result;
    }

    /** ACTION_CALL, the native form of termux-telephony-call (CALL_PHONE granted). */
    private JSONObject dial(JSONObject args) throws Exception {
        String number = args == null ? "" : args.optString("number", "").trim();
        if (number.isEmpty()) throw new IllegalArgumentException("no number");
        Intent call = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number)));
        call.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        JSONObject result = new JSONObject();
        if (flag(args, "dry_run", false)) {
            result.put("would_dial", call.resolveActivity(getPackageManager()) != null);
            result.put("dry_run", true);
            return result;
        }
        startActivity(call);
        result.put("dialed", true);
        return result;
    }

    /**
     * What the reception flow needs to know while a call is up: the telecom
     * state, the number ringing or talking, and whether a Bluetooth Hands-Free
     * device is there to hand the audio to.
     */
    private JSONObject ivrState() throws Exception {
        JSONObject out = new JSONObject();
        out.put("state", JawnInCallService.state);
        out.put("number", JawnPhoneState.freshNumber(120_000));
        String number = JawnPhoneState.freshNumber(120_000);
        out.put("sco", JawnIvrAudio.scoAvailable(this));
        out.put("enabled", JawnPhoneBridge.ivrEnabled(this));
        out.put("gateway", JawnPhoneBridge.ivrMachineAvailable(this));
        out.put("screen", JawnPhoneBridge.ivrFlowFor(this, number));
        out.put("answer", JawnPhoneBridge.ivrShouldScreen(this, number));
        return out;
    }

    /** The numbers this device answers on: one per inserted SIM, so a dual-SIM
     *  phone answers twice and a tablet with no radio answers none. A carrier
     *  that does not provision a number on its SIM leaves it empty - the house
     *  asks the person for it rather than guessing one. The house keeps these
     *  to tell its own line from the other people on a group message. */
    private JSONObject telephonyNumbers() throws Exception {
        JSONObject result = new JSONObject();
        JSONArray lines = new JSONArray();
        result.put("lines", lines);
        TelephonyManager manager = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        if (manager == null) return result;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                SubscriptionManager subs = (SubscriptionManager) getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                java.util.List<SubscriptionInfo> active = subs == null ? null : subs.getActiveSubscriptionInfoList();
                if (active != null) {
                    for (SubscriptionInfo info : active) {
                        JSONObject line = new JSONObject();
                        line.put("slot", info.getSimSlotIndex());
                        line.put("subscription", info.getSubscriptionId());
                        CharSequence carrier = info.getCarrierName();
                        line.put("carrier", carrier == null ? "" : carrier.toString());
                        String number = "";
                        try { number = info.getNumber(); } catch (Throwable ignored) { }
                        if (number == null || number.trim().isEmpty()) {
                            try {
                                TelephonyManager per = manager.createForSubscriptionId(info.getSubscriptionId());
                                number = per.getLine1Number();
                            } catch (Throwable ignored) { }
                        }
                        line.put("number", bareDigits(number));
                        lines.put(line);
                    }
                }
            }
        } catch (Throwable ignored) { }
        if (lines.length() == 0) {
            JSONObject line = new JSONObject();
            line.put("slot", 0);
            line.put("subscription", -1);
            line.put("carrier", manager.getNetworkOperatorName() == null ? "" : manager.getNetworkOperatorName());
            String number = "";
            try { number = manager.getLine1Number(); } catch (Throwable ignored) { }
            line.put("number", bareDigits(number));
            lines.put(line);
        }
        return result;
    }

    /** A number as the house keeps one: digits only, the leading country 1 of
     *  an eleven-digit North American number dropped. */
    private static String bareDigits(String number) {
        if (number == null) return "";
        String digits = number.replaceAll("[^0-9]", "");
        if (digits.length() == 11 && digits.startsWith("1")) digits = digits.substring(1);
        return digits;
    }

    /** TelephonyManager in termux-telephony-deviceinfo's shape. */
    private JSONObject telephonyInfo() throws Exception {
        JSONObject result = new JSONObject();
        TelephonyManager manager = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        if (manager == null) {
            result.put("phone_type", "none");
            result.put("sim_state", "");
            result.put("network_type", "");
            return result;
        }
        String phoneType = "none";
        try {
            switch (manager.getPhoneType()) {
                case TelephonyManager.PHONE_TYPE_GSM: phoneType = "gsm"; break;
                case TelephonyManager.PHONE_TYPE_CDMA: phoneType = "cdma"; break;
                case TelephonyManager.PHONE_TYPE_SIP: phoneType = "sip"; break;
                default: phoneType = "none";
            }
        } catch (Throwable ignored) {}
        result.put("phone_type", phoneType);
        result.put("sim_state", simState(manager.getSimState()));
        String network = "";
        try {
            network = Build.VERSION.SDK_INT >= 24
                ? networkType(manager.getDataNetworkType())
                : networkType(manager.getNetworkType());
        } catch (Throwable ignored) {}
        result.put("network_type", network);
        result.put("operator", manager.getNetworkOperatorName() == null ? "" : manager.getNetworkOperatorName());
        result.put("sim_operator", manager.getSimOperatorName() == null ? "" : manager.getSimOperatorName());
        return result;
    }

    private static String simState(int state) {
        switch (state) {
            case TelephonyManager.SIM_STATE_READY: return "ready";
            case TelephonyManager.SIM_STATE_ABSENT: return "absent";
            case TelephonyManager.SIM_STATE_PIN_REQUIRED: return "pin_required";
            case TelephonyManager.SIM_STATE_PUK_REQUIRED: return "puk_required";
            case TelephonyManager.SIM_STATE_NETWORK_LOCKED: return "network_locked";
            case TelephonyManager.SIM_STATE_NOT_READY: return "not_ready";
            case TelephonyManager.SIM_STATE_PERM_DISABLED: return "perm_disabled";
            case TelephonyManager.SIM_STATE_CARD_IO_ERROR: return "card_io_error";
            default: return "unknown";
        }
    }

    private static String networkType(int type) {
        switch (type) {
            case TelephonyManager.NETWORK_TYPE_GPRS: return "gprs";
            case TelephonyManager.NETWORK_TYPE_EDGE: return "edge";
            case TelephonyManager.NETWORK_TYPE_UMTS: return "umts";
            case TelephonyManager.NETWORK_TYPE_CDMA: return "cdma";
            case TelephonyManager.NETWORK_TYPE_EVDO_0: return "evdo_0";
            case TelephonyManager.NETWORK_TYPE_EVDO_A: return "evdo_a";
            case TelephonyManager.NETWORK_TYPE_1xRTT: return "1xrtt";
            case TelephonyManager.NETWORK_TYPE_HSDPA: return "hsdpa";
            case TelephonyManager.NETWORK_TYPE_HSUPA: return "hsupa";
            case TelephonyManager.NETWORK_TYPE_HSPA: return "hspa";
            case TelephonyManager.NETWORK_TYPE_IDEN: return "iden";
            case TelephonyManager.NETWORK_TYPE_EVDO_B: return "evdo_b";
            case TelephonyManager.NETWORK_TYPE_LTE: return "lte";
            case TelephonyManager.NETWORK_TYPE_EHRPD: return "ehrpd";
            case TelephonyManager.NETWORK_TYPE_HSPAP: return "hspap";
            case TelephonyManager.NETWORK_TYPE_GSM: return "gsm";
            case TelephonyManager.NETWORK_TYPE_TD_SCDMA: return "td_scdma";
            case TelephonyManager.NETWORK_TYPE_IWLAN: return "iwlan";
            default:
                if (Build.VERSION.SDK_INT >= 29 && type == TelephonyManager.NETWORK_TYPE_NR) return "nr";
                return "unknown";
        }
    }

    // --- SMS, call log, contacts ------------------------------------------

    /**
     * SmsManager sends multipart itself. A dry_run answers how many parts the
     * message would become without touching the radio, so a test (or a
     * preview) can prove the path without sending anything.
     */
    private JSONObject smsSend(JSONObject args) throws Exception {
        String number = args == null ? "" : args.optString("number", "").trim();
        String message = args == null ? "" : args.optString("message", "");
        boolean dryRun = args != null && flag(args, "dry_run", false);
        JSONObject result = new JSONObject();
        if (number.isEmpty()) throw new IllegalArgumentException("no number");
        SmsManager manager = Build.VERSION.SDK_INT >= 31
            ? getSystemService(SmsManager.class)
            : SmsManager.getDefault();
        if (manager == null) throw new IllegalStateException("no SmsManager");
        ArrayList<String> parts = manager.divideMessage(message);
        result.put("parts", parts == null ? 0 : parts.size());
        result.put("dry_run", dryRun);
        if (!dryRun) {
            manager.sendMultipartTextMessage(number, null, parts, null, null);
        }
        result.put("sent", !dryRun);
        return result;
    }

    /** The last N messages in the termux-sms-list shape ({type, number, body, received}).
     *  With since/after_id it returns only rows after that cursor, oldest first,
     *  so the house can file everything it missed instead of the newest ten. */
    private JSONObject smsList(JSONObject args) throws Exception {
        int limit = limit(args, 10);
        long since = args != null ? args.optLong("since", -1) : -1;
        long afterId = args != null ? args.optLong("after_id", 0) : 0;
        ContentResolver resolver = getContentResolver();
        String[] columns = {
            Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
            Telephony.Sms.DATE, Telephony.Sms.TYPE
        };
        String selection = null;
        String[] selectionArgs = null;
        String sortOrder = Telephony.Sms.DATE + " DESC";
        if (since >= 0) {
            selection = "(" + Telephony.Sms.DATE + " > ? OR ("
                    + Telephony.Sms.DATE + " = ? AND " + Telephony.Sms._ID + " > ?))";
            selectionArgs = new String[] {
                String.valueOf(since), String.valueOf(since), String.valueOf(afterId)
            };
            sortOrder = Telephony.Sms.DATE + " ASC, " + Telephony.Sms._ID + " ASC";
        }
        JSONArray messages = new JSONArray();
        try (Cursor cursor = resolver.query(Telephony.Sms.CONTENT_URI, columns, selection, selectionArgs,
                sortOrder)) {
            if (cursor != null) {
                while (cursor.moveToNext() && messages.length() < limit) {
                    JSONObject message = new JSONObject();
                    String address = cursor.getString(1);
                    String body = cursor.getString(2);
                    message.put("id", cursor.getLong(0));
                    message.put("number", address == null ? "" : address);
                    message.put("body", body == null ? "" : body);
                    message.put("received", cursor.getLong(3));
                    message.put("type", smsType(cursor.getInt(4)));
                    messages.put(message);
                }
            }
        }
        JSONObject result = new JSONObject();
        result.put("messages", messages);
        return result;
    }

    /** Pull the picture messages the phone holds only an envelope for. A
     *  carrier sends an MMS as a notification (m_type 130) that somebody must
     *  fetch from the MMSC: the stock app does it while it is the default, and
     *  this app does it from its push receiver - but a notification that arrived
     *  while another app held the role, or whose download failed, sits there
     *  unread and expires. This asks the system MMS service to fetch each one;
     *  the fetches run in the background, so the answer is only how many were
     *  asked for. */
    private JSONObject mmsDownload(JSONObject args) throws Exception {
        JSONObject result = new JSONObject();
        result.put("requested", MmsPull.pending(this));
        return result;
    }

    /** The last N MMS in a shape the house can file: the text part and each
     *  media part, base64, capped so a big photo cannot stall the bridge. Both
     *  the inbox and the sent box are read - a picture sent through another
     *  messaging app while JawnOS is not the default sits in the sent box.
     *  With since/after_id it returns only rows after that cursor, oldest first
     *  (the provider's DATE is whole seconds here, so the row id breaks a tie). */
    private JSONObject mmsList(JSONObject args) throws Exception {
        int limit = limit(args, 10);
        long since = args != null ? args.optLong("since", -1) : -1;
        long afterId = args != null ? args.optLong("after_id", 0) : 0;
        ContentResolver resolver = getContentResolver();
        JSONArray messages = new JSONArray();
        String[] columns = {
            Telephony.Mms._ID, Telephony.Mms.THREAD_ID, Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX
        };
        String selection = Telephony.Mms.MESSAGE_BOX + " IN (?, ?)";
        String[] selectionArgs = {
            String.valueOf(Telephony.Mms.MESSAGE_BOX_INBOX),
            String.valueOf(Telephony.Mms.MESSAGE_BOX_SENT)
        };
        String sortOrder = Telephony.Mms.DATE + " DESC";
        if (since >= 0) {
            long sinceSec = since / 1000L;
            selection = "(" + Telephony.Mms.MESSAGE_BOX + " IN (?, ?)) AND ("
                    + Telephony.Mms.DATE + " > ? OR ("
                    + Telephony.Mms.DATE + " = ? AND " + Telephony.Mms._ID + " > ?))";
            selectionArgs = new String[] {
                String.valueOf(Telephony.Mms.MESSAGE_BOX_INBOX),
                String.valueOf(Telephony.Mms.MESSAGE_BOX_SENT),
                String.valueOf(sinceSec), String.valueOf(sinceSec), String.valueOf(afterId)
            };
            sortOrder = Telephony.Mms.DATE + " ASC, " + Telephony.Mms._ID + " ASC";
        }
        try (Cursor cursor = resolver.query(Telephony.Mms.CONTENT_URI, columns, selection,
                selectionArgs, sortOrder)) {
            if (cursor != null) {
                while (cursor.moveToNext() && messages.length() < limit) {
                    long id = cursor.getLong(0);
                    long thread = cursor.getLong(1);
                    long date = cursor.getLong(2) * 1000L;
                    int box = cursor.getInt(3);
                    StringBuilder body = new StringBuilder();
                    JSONArray parts = mmsParts(resolver, id, body);
                    JSONObject message = new JSONObject();
                    // every address on the PDU: the sender names an inbound thread,
                    // the recipient names a sent one, and the rest are the group
                    JSONArray recipients = mmsAddresses(resolver, id);
                    message.put("id", id);
                    message.put("thread", thread);
                    message.put("received", date);
                    message.put("number", JawnMms.peerNumber(box, mmsFrom(recipients), mmsTo(recipients)));
                    message.put("type", JawnMms.direction(box));
                    message.put("recipients", recipients);
                    message.put("body", body.toString());
                    message.put("parts", parts);
                    messages.put(message);
                }
            }
        }
        JSONObject result = new JSONObject();
        result.put("messages", messages);
        return result;
    }

    /** Every address the MMS carries - FROM, TO, CC and BCC - in the addr
     *  table's own order, each with its type. The type is the table's MMS
     *  address token: 137 FROM, 151 TO, 130 CC, 129 BCC (the SDK does not
     *  expose all four as constants). This is what makes a group a group. */
    private JSONArray mmsAddresses(ContentResolver resolver, long id) {
        JSONArray addresses = new JSONArray();
        Uri addr = Uri.withAppendedPath(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id), "addr");
        try (Cursor cursor = resolver.query(addr,
                new String[] { Telephony.Mms.Addr.ADDRESS, Telephony.Mms.Addr.TYPE }, null, null, null)) {
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    String number = cursor.getString(0);
                    if (number == null || number.isEmpty()) continue;
                    JSONObject entry = new JSONObject();
                    entry.put("number", number);
                    entry.put("type", cursor.getInt(1));
                    addresses.put(entry);
                }
            }
        } catch (Throwable ignored) { }
        return addresses;
    }

    /** The MMS sender: the address the PDU typed FROM. Kept as the message's
     *  `number` so a one-to-one message reads exactly as it did before. */
    private String mmsFrom(JSONArray addresses) {
        for (int i = 0; i < addresses.length(); i++) {
            JSONObject entry = addresses.optJSONObject(i);
            if (entry != null && entry.optInt("type") == 137) return entry.optString("number", "");
        }
        return "";
    }

    /** The first MMS recipient: the peer a sent picture message names. */
    private String mmsTo(JSONArray addresses) {
        for (int i = 0; i < addresses.length(); i++) {
            JSONObject entry = addresses.optJSONObject(i);
            if (entry != null && entry.optInt("type") == 151) return entry.optString("number", "");
        }
        return "";
    }

    private JSONArray mmsParts(ContentResolver resolver, long id, StringBuilder body) {
        JSONArray parts = new JSONArray();
        Uri partUri = Uri.withAppendedPath(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id), "part");
        String[] columns = {
            Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE,
            Telephony.Mms.Part.TEXT, Telephony.Mms.Part._DATA, Telephony.Mms.Part.NAME
        };
        try (Cursor cursor = resolver.query(partUri, columns, null, null, null)) {
            if (cursor == null) return parts;
            while (cursor.moveToNext()) {
                long partId = cursor.getLong(0);
                String mime = cursor.getString(1);
                String text = cursor.getString(2);
                String dataPath = cursor.getString(3);
                String name = cursor.getString(4);
                if (mime == null) continue;
                if (mime.startsWith("text/plain")) {
                    if (text != null) body.append(text);
                    continue;
                }
                boolean media = mime.startsWith("image/") || mime.startsWith("audio/")
                        || mime.startsWith("video/") || mime.startsWith("application/");
                if (!media) continue;
                // SMIL is the slideshow layout, not a slide: it has no bytes a
                // bubble can draw, and asking for them is what made an earlier
                // group of images arrive with no attachments at all.
                if (mime.equalsIgnoreCase("application/smil")) continue;
                byte[] bytes = readPart(resolver, partId, dataPath);
                if (bytes == null || bytes.length == 0) continue;
                JSONObject part = new JSONObject();
                part.put("name", name == null || name.isEmpty() ? "part" : name);
                part.put("mime", mime);
                part.put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
                parts.put(part);
            }
        } catch (Throwable ignored) { }
        return parts;
    }

    /** One media part's bytes. The provider is the authority for a part:
     *  content://mms/part/<id> (Telephony.Mms.Part.CONTENT_URI). It is NOT
     *  content://mms/<id>/part/<id> - that URI does not resolve, which is why
     *  inbound images were silently dropped. The _data file stays a fast path
     *  where it is readable, but a release build cannot open the telephony
     *  provider's private app_parts directory, so the provider read is what
     *  actually works on a phone. */
    private byte[] readPart(ContentResolver resolver, long partId, String dataPath) {
        final int cap = 8 * 1024 * 1024;
        if (dataPath != null && !dataPath.isEmpty()) {
            File file = new File(dataPath);
            if (file.isFile() && file.length() > 0 && file.length() <= cap) {
                try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                    return readCapped(in, cap);
                } catch (Throwable ignored) { }
            }
        }
        Uri part = ContentUris.withAppendedId(Telephony.Mms.Part.CONTENT_URI, partId);
        try (java.io.InputStream in = resolver.openInputStream(part)) {
            return in == null ? null : readCapped(in, cap);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private byte[] readCapped(java.io.InputStream in, int cap) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > cap) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** The last N calls in the termux-call-log shape ({name, phone_number, date, duration}). */
    private JSONObject callLog(JSONObject args) throws Exception {
        int limit = limit(args, 30);
        ContentResolver resolver = getContentResolver();
        String[] columns = {
            CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
            CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE
        };
        JSONArray calls = new JSONArray();
        try (Cursor cursor = resolver.query(CallLog.Calls.CONTENT_URI, columns, null, null,
                CallLog.Calls.DATE + " DESC")) {
            if (cursor != null) {
                while (cursor.moveToNext() && calls.length() < limit) {
                    JSONObject call = new JSONObject();
                    String number = cursor.getString(0);
                    String name = cursor.getString(1);
                    call.put("phone_number", number == null ? "" : number);
                    call.put("name", name == null ? "" : name);
                    call.put("date", cursor.getLong(2));
                    call.put("duration", callDuration(cursor.getLong(3)));
                    call.put("type", callType(cursor.getInt(4)));
                    calls.put(call);
                }
            }
        }
        JSONObject result = new JSONObject();
        result.put("calls", calls);
        return result;
    }

    /** Every phone number in the contacts, capped, as [{name, number}]. */
    private JSONObject contacts(JSONObject args) throws Exception {
        int limit = limit(args, 2000);
        ContentResolver resolver = getContentResolver();
        String[] columns = {
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        };
        JSONArray list = new JSONArray();
        try (Cursor cursor = resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI, columns, null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (cursor != null) {
                while (cursor.moveToNext() && list.length() < limit) {
                    String name = cursor.getString(0);
                    String number = cursor.getString(1);
                    if (number == null || number.isEmpty()) continue;
                    JSONObject contact = new JSONObject();
                    contact.put("name", name == null ? "" : name);
                    contact.put("number", number);
                    list.put(contact);
                }
            }
        }
        JSONObject result = new JSONObject();
        result.put("contacts", list);
        return result;
    }

    /**
     * Perl sends a boolean as 1/0 (a JSON number), and callers may send true or
     * "true"; JSONObject.optBoolean reads only a real JSON boolean, so every
     * flag goes through here instead.
     */
    private static boolean flag(JSONObject args, String key, boolean fallback) {
        if (args == null || !args.has(key)) return fallback;
        Object value = args.opt(key);
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).doubleValue() != 0;
        if (value instanceof String) {
            String text = ((String) value).trim();
            return "1".equals(text) || "true".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text);
        }
        return fallback;
    }

    private static int limit(JSONObject args, int fallback) {
        int limit = args == null ? fallback : args.optInt("limit", fallback);
        return Math.max(1, Math.min(5000, limit));
    }

    /** A required USB arg: -1 when absent, so the verb can answer a sentence. */
    private static int usbInt(JSONObject args, String key) {
        return args == null || !args.has(key) ? -1 : args.optInt(key, -1);
    }

    private static String smsType(int type) {
        switch (type) {
            case Telephony.Sms.MESSAGE_TYPE_INBOX: return "inbox";
            case Telephony.Sms.MESSAGE_TYPE_SENT: return "sent";
            case Telephony.Sms.MESSAGE_TYPE_DRAFT: return "draft";
            case Telephony.Sms.MESSAGE_TYPE_OUTBOX: return "outbox";
            case Telephony.Sms.MESSAGE_TYPE_FAILED: return "failed";
            case Telephony.Sms.MESSAGE_TYPE_QUEUED: return "queued";
            default: return "unknown";
        }
    }

    private static String callType(int type) {
        switch (type) {
            case CallLog.Calls.INCOMING_TYPE: return "incoming";
            case CallLog.Calls.OUTGOING_TYPE: return "outgoing";
            case CallLog.Calls.MISSED_TYPE: return "missed";
            case CallLog.Calls.REJECTED_TYPE: return "rejected";
            case CallLog.Calls.BLOCKED_TYPE: return "blocked";
            case CallLog.Calls.VOICEMAIL_TYPE: return "voicemail";
            default: return "unknown";
        }
    }

    /** Seconds -> "H:MM:SS" or "M:SS", the shape the tree already splits on ':'. */
    private static String callDuration(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long secs = seconds % 60;
        if (hours > 0) return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, secs);
        return String.format(java.util.Locale.US, "%d:%02d", minutes, secs);
    }

    // --- clipboard, volume, torch, wake lock ------------------------------

    private String clipboardGet() {
        try {
            ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (manager == null || !manager.hasPrimaryClip()) return "";
            ClipData clip = manager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return "";
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            return text == null ? "" : text.toString();
        } catch (Throwable t) {
            Log.w(LOG_TAG, "clipboard read failed", t);
            return "";
        }
    }

    private void clipboardSet(String text) {
        try {
            ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("jawn", text == null ? "" : text));
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "clipboard write failed", t);
        }
    }

    /** The termux-volume shape: every stream as {stream, volume, max_volume, muted}. */
    private JSONObject volume(JSONObject args) throws Exception {
        JSONObject result = new JSONObject();
        JSONArray streams = new JSONArray();
        AudioManager manager = (AudioManager) getSystemService(AUDIO_SERVICE);
        result.put("streams", streams);
        if (manager == null) return result;

        boolean silenced = JawnSilence.active(this);
        if (args != null && args.has("stream") && args.has("volume")) {
            int id = streamId(args.optString("stream", ""));
            // Silence outranks the manager's volume directive. The call
            // stream is the one exception: the IVR needs it.
            if (id >= 0 && (!silenced || id == AudioManager.STREAM_VOICE_CALL)) {
                int max = manager.getStreamMaxVolume(id);
                int level = Math.max(0, Math.min(max, args.optInt("volume", 0)));
                manager.setStreamVolume(id, level, 0);
            }
        }

        int[] ids = {
            AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_RING, AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_ALARM, AudioManager.STREAM_NOTIFICATION
        };
        for (int id : ids) {
            JSONObject stream = new JSONObject();
            stream.put("stream", streamName(id));
            stream.put("volume", manager.getStreamVolume(id));
            stream.put("max_volume", manager.getStreamMaxVolume(id));
            stream.put("muted", Build.VERSION.SDK_INT >= 23 && manager.isStreamMute(id));
            streams.put(stream);
        }
        return result;
    }

    private static int streamId(String name) {
        String key = name == null ? "" : name.trim().toLowerCase(java.util.Locale.US);
        switch (key) {
            case "call": case "voice_call": case "in_call": return AudioManager.STREAM_VOICE_CALL;
            case "system": return AudioManager.STREAM_SYSTEM;
            case "ring": case "ringer": return AudioManager.STREAM_RING;
            case "music": case "media": return AudioManager.STREAM_MUSIC;
            case "alarm": return AudioManager.STREAM_ALARM;
            case "notification": case "notifications": return AudioManager.STREAM_NOTIFICATION;
            default: return -1;
        }
    }

    private static String streamName(int id) {
        switch (id) {
            case AudioManager.STREAM_VOICE_CALL: return "call";
            case AudioManager.STREAM_SYSTEM: return "system";
            case AudioManager.STREAM_RING: return "ring";
            case AudioManager.STREAM_MUSIC: return "music";
            case AudioManager.STREAM_ALARM: return "alarm";
            case AudioManager.STREAM_NOTIFICATION: return "notification";
            default: return String.valueOf(id);
        }
    }

    /** The first camera with a flash unit owns the torch; the id is cached. */
    private String torchCameraId;

    private boolean torch(boolean on) {
        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
            if (manager == null) return false;
            if (torchCameraId == null) {
                for (String id : manager.getCameraIdList()) {
                    Boolean flash = manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (flash != null && flash) {
                        torchCameraId = id;
                        break;
                    }
                }
            }
            if (torchCameraId == null) return false;
            manager.setTorchMode(torchCameraId, on);
            return on;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "torch failed", t);
            return false;
        }
    }

    private PowerManager.WakeLock wakeLock;

    /** One partial wake lock, named so it is attributable in dumpsys power. */
    private synchronized boolean wakeLock(boolean on) {
        try {
            PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
            if (manager == null) return false;
            if (on) {
                if (wakeLock == null) {
                    wakeLock = manager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "jawnos:device-bridge");
                    wakeLock.setReferenceCounted(false);
                }
                if (!wakeLock.isHeld()) wakeLock.acquire();
                return true;
            }
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            return false;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "wake lock failed", t);
            return false;
        }
    }

    // --- token and notification ------------------------------------------

    /** The token lives where Termux's HOME is: /data/data/<pkg>/files/home. */
    private String ensureToken() {
        try {
            File dir = new File(getFilesDir(), "home/.jawn");
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(LOG_TAG, "cannot create " + dir);
                return "";
            }
            File file = new File(dir, TOKEN_NAME);
            if (file.exists()) {
                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
                    String existing = in.readLine();
                    if (existing != null) {
                        existing = existing.trim();
                        if (JawnBridgeToken.valid(existing)) return existing;
                    }
                }
            }
            String fresh = JawnBridgeToken.randomHex(new SecureRandom());
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write((fresh + "\n").getBytes(StandardCharsets.UTF_8));
            }
            try { android.system.Os.chmod(file.getAbsolutePath(), 0600); } catch (Throwable ignored) {}
            return JawnBridgeToken.valid(fresh) ? fresh : null;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "token setup failed", t);
            return null;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID, "JawnOS device bridge", NotificationManager.IMPORTANCE_MIN);
        channel.setDescription("Serves device calls (battery and the rest) to jawn");
        manager.createNotificationChannel(channel);
    }

    private Notification notification() {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);
        return builder
            .setContentTitle("JawnOS device bridge")
            .setContentText("Serving device calls to jawn")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build();
    }

    private static void closeQuietly(Socket socket) {
        try { socket.close(); } catch (Throwable ignored) {}
    }
    /**
     * A PNG thumbnail of a picture, a film frame or a PDF page, as {data, width,
     * height, kind}. Null means "not something this can render", and the caller
     * falls back to the shell pipeline. The manager's thumbnail routes ask for
     * this first so a phone with no ImageMagick can still draw a gallery.
     */
    private JSONObject mediaThumbnail(String path, int max, long atMs) {
        Bitmap bitmap = null;
        String kind = null;
        java.io.File file = new java.io.File(path);
        if (!file.isFile()) return null;
        if (max <= 0) max = 256;

        if (atMs >= 0 || isVideo(file)) {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(path);
                bitmap = atMs >= 0
                        ? retriever.getFrameAtTime(atMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        : retriever.getFrameAtTime();
                if (bitmap == null) bitmap = retriever.getFrameAtTime(0);
                if (bitmap != null) kind = "video";
            } catch (Throwable ignored) {
                bitmap = null;
            } finally {
                try { retriever.release(); } catch (Throwable ignored) { }
            }
        }

        if (bitmap == null) {
            bitmap = decodePicture(file, max);
            if (bitmap != null) kind = "image";
        }
        if (bitmap == null) {
            bitmap = decodePdfPage(file, max);
            if (bitmap != null) kind = "pdf";
        }
        if (bitmap == null) return null;
        bitmap = fitWithin(bitmap, max);

        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        bitmap.recycle();
        try {
            JSONObject result = new JSONObject();
            result.put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
            result.put("width", width);
            result.put("height", height);
            result.put("kind", kind);
            return result;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final String[] VIDEO_EXTENSIONS = {
        ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".mpg", ".mpeg",
        ".ts", ".m2ts", ".3gp", ".ogv", ".flv", ".wmv",
    };

    /** A container the retriever understands: ask it for a frame, cheaply. */
    private static boolean isVideo(java.io.File file) {
        String name = file.getName().toLowerCase();
        for (String ext : VIDEO_EXTENSIONS) {
            if (name.endsWith(ext)) return true;
        }
        return false;
    }

    /** Decode a picture, honouring its EXIF orientation and sampling no finer
     *  than `max` in either axis; no fit-shrink, so a caller that needs to
     *  fill a square has pixels to spare. */
    private static Bitmap decodeOriented(java.io.File file, int max) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= max && bounds.outHeight / (sample * 2) >= max) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            if (bitmap == null) return null;

            return applyExifOrientation(bitmap, file);
        } catch (Throwable t) {
            return null;
        }
    }


    /** Apply the EXIF orientation to a decoded bitmap, all eight values.
     *  BitmapFactory does not rotate, and writeBitmap re-encodes without the
     *  metadata, so a phone photo came back sideways once it was resized. */
    private static Bitmap applyExifOrientation(Bitmap bitmap, java.io.File file) {
        if (bitmap == null || file == null) return bitmap;
        int orientation = exifOrientation(file);
        return applyExifOrientation(bitmap, orientation);
    }

    /** The EXIF orientation value, or NORMAL when there is none. */
    private static int exifOrientation(java.io.File file) {
        try {
            ExifInterface exif = new ExifInterface(file.getAbsolutePath());
            return exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable ignored) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /** Apply an already-read EXIF orientation value. */
    private static Bitmap applyExifOrientation(Bitmap bitmap, int orientation) {
        if (bitmap == null) return bitmap;
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.postRotate(180);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.postScale(1, -1);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.postRotate(90);
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.postRotate(90);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.postRotate(-90);
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.postRotate(-90);
                break;
            default:
                return bitmap;
        }
        try {
            Bitmap turned = Bitmap.createBitmap(bitmap, 0, 0,
                    bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            if (turned != bitmap) bitmap.recycle();
            return turned;
        } catch (Throwable t) {
            return bitmap;
        }
    }

    /** Decode a picture through its EXIF orientation, sampling so the decoded
     *  pixels still cover targetWidth × targetHeight (both axes). */
    private static Bitmap decodeOrientedSize(java.io.File file, int targetWidth, int targetHeight) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int orientation = exifOrientation(file);
            boolean swap = orientation == ExifInterface.ORIENTATION_TRANSPOSE
                    || orientation == ExifInterface.ORIENTATION_ROTATE_90
                    || orientation == ExifInterface.ORIENTATION_TRANSVERSE
                    || orientation == ExifInterface.ORIENTATION_ROTATE_270;
            int width = swap ? bounds.outHeight : bounds.outWidth;
            int height = swap ? bounds.outWidth : bounds.outHeight;
            int sample = sampleSize(width, height, Math.max(1, targetWidth), Math.max(1, targetHeight));
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            if (bitmap == null) return null;
            return applyExifOrientation(bitmap, orientation);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Decode a plain image, sampling no finer than `target` in either axis,
     *  with no EXIF rotation and no fit-shrink. The conversion paths do their
     *  own geometry and only need enough pixels to fill the output, so a 35 MP
     *  scan is not loaded whole. target <= 0 means 2048. */
    private static Bitmap decodeSampled(java.io.File file, int target) {
        try {
            if (target <= 0) target = 2048;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Decode a picture, honouring its EXIF orientation and never loading more
     *  pixels than the thumbnail needs. */
    private static Bitmap decodePicture(java.io.File file, int max) {
        Bitmap bitmap = decodeOriented(file, max);
        return bitmap == null ? null : fitWithin(bitmap, max);
    }

    /** The first page of a PDF, drawn at thumbnail size. */
    private static Bitmap decodePdfPage(java.io.File file, int max) {
        ParcelFileDescriptor fd = null;
        PdfRenderer renderer = null;
        try {
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(fd);
            if (renderer.getPageCount() < 1) return null;
            PdfRenderer.Page page = renderer.openPage(0);
            try {
                int pageWidth = page.getWidth();
                int pageHeight = page.getHeight();
                if (pageWidth <= 0 || pageHeight <= 0) return null;
                double scale = Math.min((double) max / pageWidth, (double) max / pageHeight);
                int width = Math.max(1, (int) Math.round(pageWidth * scale));
                int height = Math.max(1, (int) Math.round(pageHeight * scale));
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(android.graphics.Color.WHITE);
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bitmap;
            } finally {
                page.close();
            }
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (renderer != null) renderer.close(); } catch (Throwable ignored) { }
            try { if (fd != null) fd.close(); } catch (Throwable ignored) { }
        }
    }

    /** Scale down to fit a square of the given side; a smaller picture is kept. */
    private static Bitmap fitWithin(Bitmap bitmap, int max) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width <= max && height <= max) return bitmap;
        double scale = Math.min((double) max / width, (double) max / height);
        int newWidth = Math.max(1, (int) Math.round(width * scale));
        int newHeight = Math.max(1, (int) Math.round(height * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true);
        if (scaled != bitmap) bitmap.recycle();
        return scaled;
    }


    /** Raw width, height and kind of a picture, a video or a PDF's first page.
     *
     *  Dimensions are the ones the file stores: EXIF rotation is not applied,
     *  which is what `magick identify` reports.
     */
    private JSONObject imageIdentify(JSONObject args) {
        try {
            String path = args.optString("path", "");
            File file = new File(path);
            if (!file.isFile()) return null;

            JSONObject result = new JSONObject();
            if (isVideo(file)) {
                int[] size = videoFrameSize(file);
                if (size == null) return null;
                result.put("width", size[0]);
                result.put("height", size[1]);
                result.put("kind", "video");
                return result;
            }
            if (!"pdf".equals(extensionOf(path))) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, bounds);
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    result.put("width", bounds.outWidth);
                    result.put("height", bounds.outHeight);
                    result.put("kind", "image");
                    return result;
                }
            }
            int[] size = pdfPageSize(file);
            if (size == null) return null;
            result.put("width", size[0]);
            result.put("height", size[1]);
            result.put("kind", "pdf");
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.identify failed", t);
            return null;
        }
    }

    /** Decode a picture, a video frame or a PDF page, scale it down to the
     *  requested bounds and write it at args.format/args.quality.
     *
     *  `magick convert` does not honour EXIF unless asked, so auto_orient is
     *  off by default and only decodeOriented is used when it is set.
     */
    private JSONObject imageConvert(JSONObject args) {
        Bitmap bitmap = null;
        Bitmap scaled = null;
        try {
            String path = args.optString("path", "");
            String out = args.optString("out", "");
            if (out.isEmpty()) return null;
            File source = new File(path);
            if (!source.isFile()) return null;

            int maxWidth = args.optInt("max_width", 0);
            int maxHeight = args.optInt("max_height", 0);
            int quality = args.optInt("quality", 90);
            String format = args.optString("format", "");
            if (format.isEmpty()) format = extensionOf(out);
            int target = Math.max(1024, Math.max(maxWidth, maxHeight));

            if (isVideo(source)) {
                bitmap = videoFrame(source);
            }
            else if ("pdf".equals(extensionOf(path))) {
                bitmap = decodePdfNatural(source);
            }
            else if (truthy(args, "auto_orient")) {
                bitmap = decodeOriented(source, target);
            }
            else {
                bitmap = decodeSampled(source, target);
            }
            if (bitmap == null) return null;

            double scale = 1.0;
            if (maxWidth > 0) scale = Math.min(scale, (double) maxWidth / bitmap.getWidth());
            if (maxHeight > 0) scale = Math.min(scale, (double) maxHeight / bitmap.getHeight());
            int width = Math.max(1, (int) Math.round(bitmap.getWidth() * scale));
            int height = Math.max(1, (int) Math.round(bitmap.getHeight() * scale));

            scaled = bitmap;
            if (width != bitmap.getWidth() || height != bitmap.getHeight()) {
                scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
                if (scaled != bitmap) {
                    bitmap.recycle();
                    bitmap = null;
                }
            }

            boolean written = writeBitmap(scaled, new File(out), format, quality);
            scaled.recycle();
            scaled = null;
            bitmap = null;
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", width);
            result.put("height", height);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.convert failed", t);
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
            if (scaled != null) scaled.recycle();
        }
    }

    /** The picture as exactly width × height bytes of 8-bit luminance.
     *
     *  This replaces `magick <file> -resize WxH! -colorspace Gray -depth 8
     *  gray:-`. Transparent pixels are flattened onto white first; the scale
     *  is exact, ignoring the aspect ratio; alpha is not part of the result.
     */
    private JSONObject imageGray(JSONObject args) {
        Bitmap bitmap = null;
        Bitmap flat = null;
        Bitmap scaled = null;
        try {
            String path = args.optString("path", "");
            int width = args.optInt("width", 0);
            int height = args.optInt("height", 0);
            if (width <= 0 || height <= 0) return null;
            File source = new File(path);
            if (!source.isFile()) return null;

            bitmap = decodeUnoriented(source);
            if (bitmap == null) return null;

            int sourceWidth = bitmap.getWidth();
            int sourceHeight = bitmap.getHeight();
            int pixelCount = sourceWidth * sourceHeight;
            int[] pixels = new int[pixelCount];
            bitmap.getPixels(pixels, 0, sourceWidth, 0, 0, sourceWidth, sourceHeight);
            bitmap.recycle();
            bitmap = null;

            for (int i = 0; i < pixelCount; i++) {
                int colour = pixels[i];
                int alpha = (colour >>> 24) & 0xFF;
                int red = (colour >> 16) & 0xFF;
                int green = (colour >> 8) & 0xFF;
                int blue = colour & 0xFF;
                if (alpha != 255) {
                    red = (red * alpha + 255 * (255 - alpha)) / 255;
                    green = (green * alpha + 255 * (255 - alpha)) / 255;
                    blue = (blue * alpha + 255 * (255 - alpha)) / 255;
                }
                pixels[i] = 0xFF000000 | (red << 16) | (green << 8) | blue;
            }
            flat = Bitmap.createBitmap(pixels, sourceWidth, sourceHeight, Bitmap.Config.ARGB_8888);
            pixels = null;

            scaled = flat;
            if (sourceWidth != width || sourceHeight != height) {
                scaled = Bitmap.createScaledBitmap(flat, width, height, true);
                if (scaled != flat) {
                    flat.recycle();
                    flat = null;
                }
            }

            int[] outPixels = new int[width * height];
            scaled.getPixels(outPixels, 0, width, 0, 0, width, height);
            byte[] gray = new byte[width * height];
            for (int i = 0; i < outPixels.length; i++) {
                int colour = outPixels[i];
                int red = (colour >> 16) & 0xFF;
                int green = (colour >> 8) & 0xFF;
                int blue = colour & 0xFF;
                gray[i] = (byte) ((red * 299 + green * 587 + blue * 114) / 1000);
            }

            JSONObject result = new JSONObject();
            result.put("data", Base64.encodeToString(gray, Base64.NO_WRAP));
            result.put("width", width);
            result.put("height", height);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.gray failed", t);
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
            if (flat != null) flat.recycle();
            if (scaled != null) scaled.recycle();
        }
    }

    /** Greyscale, stretch the levels, trim the corner-coloured border and fit
     *  within `max`, writing a PNG.
     *
     *  The tree's fallback runs `magick <src> -colorspace Gray -normalize -trim
     *  +repage -resize 1024x1024> <dst>` with no deskew; this is the same
     *  pipeline in pixels. The trim compares each pixel with the TOP-LEFT one.
     */
    private JSONObject imageNormalize(JSONObject args) {
        Bitmap cropped = null;
        Bitmap scaled = null;
        try {
            String path = args.optString("path", "");
            String out = args.optString("out", "");
            int max = args.optInt("max", 1024);
            if (out.isEmpty()) return null;
            if (max <= 0) max = 1024;
            File source = new File(path);
            if (!source.isFile()) return null;

            Bitmap bitmap = decodeSampled(source, Math.max(1024, max));
            if (bitmap == null) return null;

            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int pixelCount = width * height;
            int[] pixels = new int[pixelCount];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            bitmap.recycle();

            byte[] gray = new byte[pixelCount];
            int minimum = 255;
            int maximum = 0;
            for (int i = 0; i < pixelCount; i++) {
                int colour = pixels[i];
                int value = (((colour >> 16) & 0xFF) * 299
                        + ((colour >> 8) & 0xFF) * 587
                        + (colour & 0xFF) * 114) / 1000;
                gray[i] = (byte) value;
                if (value < minimum) minimum = value;
                if (value > maximum) maximum = value;
            }
            pixels = null;

            if (maximum > minimum) {
                int span = maximum - minimum;
                for (int i = 0; i < pixelCount; i++) {
                    gray[i] = (byte) (((gray[i] & 0xFF) - minimum) * 255 / span);
                }
            }
            int corner = gray[0] & 0xFF;

            int left = 0;
            int top = 0;
            int right = width - 1;
            int bottom = height - 1;
            int boxLeft = width;
            int boxTop = height;
            int boxRight = -1;
            int boxBottom = -1;
            for (int y = 0; y < height; y++) {
                int row = y * width;
                for (int x = 0; x < width; x++) {
                    if ((gray[row + x] & 0xFF) != corner) {
                        if (x < boxLeft) boxLeft = x;
                        if (x > boxRight) boxRight = x;
                        if (y < boxTop) boxTop = y;
                        if (y > boxBottom) boxBottom = y;
                    }
                }
            }
            if (boxRight >= boxLeft && boxBottom >= boxTop) {
                left = boxLeft;
                top = boxTop;
                right = boxRight;
                bottom = boxBottom;
            }
            int cropWidth = right - left + 1;
            int cropHeight = bottom - top + 1;

            int[] croppedPixels = new int[cropWidth * cropHeight];
            for (int y = 0; y < cropHeight; y++) {
                int from = (top + y) * width + left;
                int to = y * cropWidth;
                for (int x = 0; x < cropWidth; x++) {
                    int value = gray[from + x] & 0xFF;
                    croppedPixels[to + x] = 0xFF000000 | (value << 16) | (value << 8) | value;
                }
            }
            cropped = Bitmap.createBitmap(croppedPixels, cropWidth, cropHeight, Bitmap.Config.ARGB_8888);
            croppedPixels = null;

            double scale = Math.min(1.0, Math.min((double) max / cropWidth, (double) max / cropHeight));
            int outWidth = Math.max(1, (int) Math.round(cropWidth * scale));
            int outHeight = Math.max(1, (int) Math.round(cropHeight * scale));
            scaled = cropped;
            if (outWidth != cropWidth || outHeight != cropHeight) {
                scaled = Bitmap.createScaledBitmap(cropped, outWidth, outHeight, true);
                if (scaled != cropped) {
                    cropped.recycle();
                    cropped = null;
                }
            }

            boolean written = writeBitmap(scaled, new File(out), "png", 100);
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", scaled.getWidth());
            result.put("height", scaled.getHeight());
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.normalize failed", t);
            return null;
        } finally {
            if (cropped != null) cropped.recycle();
            if (scaled != null) scaled.recycle();
        }
    }

    /** Place pictures left to right, top aligned and with no gaps, on a
     *  transparent canvas, and write the PNG.
     */
    private JSONObject imageMontage(JSONObject args) {
        ArrayList<Bitmap> pictures = new ArrayList<Bitmap>();
        Bitmap canvasBitmap = null;
        try {
            String out = args.optString("out", "");
            JSONArray paths = args.optJSONArray("paths");
            if (out.isEmpty() || paths == null) return null;

            int totalWidth = 0;
            int tallest = 0;
            for (int i = 0; i < paths.length(); i++) {
                String path = paths.optString(i, "");
                if (path.isEmpty()) continue;
                File file = new File(path);
                if (!file.isFile()) continue;
                Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
                if (bitmap == null) continue;
                pictures.add(bitmap);
                totalWidth += bitmap.getWidth();
                if (bitmap.getHeight() > tallest) tallest = bitmap.getHeight();
            }
            if (pictures.isEmpty() || totalWidth <= 0 || tallest <= 0) return null;

            canvasBitmap = Bitmap.createBitmap(totalWidth, tallest, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(canvasBitmap);
            int x = 0;
            for (Bitmap picture : pictures) {
                canvas.drawBitmap(picture, x, 0, null);
                x += picture.getWidth();
            }

            boolean written = writeBitmap(canvasBitmap, new File(out), "png", 100);
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", totalWidth);
            result.put("height", tallest);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.montage failed", t);
            return null;
        } finally {
            for (Bitmap picture : pictures) picture.recycle();
            if (canvasBitmap != null) canvasBitmap.recycle();
        }
    }

    /** Answer an OCR call: the detail rides in `result`, and a failure in
     *  `error` too, so the caller can branch without opening the object. */
    private static void answerOcr(JSONObject reply, JSONObject made) throws org.json.JSONException {
        boolean ok = made.optBoolean("ok", false);
        reply.put("ok", ok);
        if (!ok) reply.put("error", made.optString("error", "ocr failed"));
        reply.put("result", made);
    }

    /** `image.ocr_base64`: decode in memory to a temp file, read it, delete it.
     *  The bytes and the recognised text are never logged, and the file lives
     *  only for the length of the call. */
    private JSONObject imageOcrBase64(JSONObject args) {
        File temp = null;
        try {
            String data = args.optString("data", "");
            if (data.isEmpty()) return JawnOcr.failure("no_data");
            String mime = args.optString("mime", "image/jpeg");
            temp = File.createTempFile("jawn-ocr-", "." + ocrExtension(mime), getCacheDir());
            byte[] bytes = Base64.decode(data, Base64.DEFAULT);
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
            }
            return JawnOcr.recognize(this, temp.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.ocr_base64 failed: " + t.getClass().getSimpleName());
            return JawnOcr.failure("could_not_read_image");
        } finally {
            if (temp != null) temp.delete();
        }
    }

    /** A temp-file suffix from the caller's mime; the decoder sniffs content. */
    private static String ocrExtension(String mime) {
        String lower = mime == null ? "" : mime.toLowerCase(Locale.US);
        if (lower.contains("png")) return "png";
        if (lower.contains("webp")) return "webp";
        if (lower.contains("bmp")) return "bmp";
        if (lower.contains("gif")) return "gif";
        return "jpg";
    }

    /** Raw dimensions of a video's picture, as the retriever reports them. */
    private static int[] videoFrameSize(java.io.File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            int width = 0;
            int height = 0;
            try {
                width = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            } catch (Throwable ignored) { }
            try {
                height = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            } catch (Throwable ignored) { }
            if (width <= 0 || height <= 0) return null;
            return new int[] { width, height };
        } catch (Throwable t) {
            return null;
        } finally {
            try { retriever.release(); } catch (Throwable ignored) { }
        }
    }

    /** Raw width and height of a PDF's first page, in points. */
    private static int[] pdfPageSize(java.io.File file) {
        ParcelFileDescriptor fd = null;
        PdfRenderer renderer = null;
        try {
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(fd);
            if (renderer.getPageCount() < 1) return null;
            PdfRenderer.Page page = renderer.openPage(0);
            try {
                int width = page.getWidth();
                int height = page.getHeight();
                if (width <= 0 || height <= 0) return null;
                return new int[] { width, height };
            } finally {
                page.close();
            }
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (renderer != null) renderer.close(); } catch (Throwable ignored) { }
            try { if (fd != null) fd.close(); } catch (Throwable ignored) { }
        }
    }

    /** The first frame of a video, at the size the file stores. */
    private static Bitmap videoFrame(java.io.File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            Bitmap bitmap = retriever.getFrameAtTime();
            if (bitmap == null) bitmap = retriever.getFrameAtTime(0);
            return bitmap;
        } catch (Throwable t) {
            return null;
        } finally {
            try { retriever.release(); } catch (Throwable ignored) { }
        }
    }

    /** A PDF page at its natural size: decodePdfPage fits a square, so it is
     *  given the page's own longest side and does not scale. */
    private static Bitmap decodePdfNatural(java.io.File file) {
        int[] size = pdfPageSize(file);
        if (size == null) return null;
        return decodePdfPage(file, Math.max(size[0], size[1]));
    }

    /** An image, a video's first frame or a PDF's first page with no EXIF
     *  rotation — the raw pixels a colour-space conversion wants. */
    private static Bitmap decodeUnoriented(java.io.File file) {
        if (isVideo(file)) return videoFrame(file);
        if ("pdf".equals(extensionOf(file.getName()))) return decodePdfNatural(file);
        return BitmapFactory.decodeFile(file.getAbsolutePath());
    }

    /** A JS-style truthy argument: true, a non-zero number or "true"/"1"/... */
    private static boolean truthy(JSONObject args, String key) {
        Object value = args == null ? null : args.opt(key);
        if (value == null || value == JSONObject.NULL) return false;
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).doubleValue() != 0;
        String text = String.valueOf(value).trim().toLowerCase();
        return text.equals("true") || text.equals("1") || text.equals("yes") || text.equals("on");
    }

    /** Fill a square of `size` from the centre of the picture, then write it.
     *
     *  The avatars and covers used `magick <file> -resize NxN^ -gravity center
     *  -extent NxN -quality Q`; this scales until both sides reach `size` and
     *  crops the middle, which is what that command did.
     */
    private JSONObject imageCover(JSONObject args) {
        Bitmap bitmap = null;
        Bitmap scaled = null;
        Bitmap cropped = null;
        try {
            String path = args.optString("path", "");
            String out = args.optString("out", "");
            int size = args.optInt("size", 160);
            int quality = args.optInt("quality", 82);
            if (out.isEmpty() || size < 1) return null;
            File source = new File(path);
            if (!source.isFile()) return null;

            bitmap = decodeOriented(source, size);
            if (bitmap == null) return null;

            double scale = Math.max((double) size / bitmap.getWidth(), (double) size / bitmap.getHeight());
            int width = Math.max(size, (int) Math.round(bitmap.getWidth() * scale));
            int height = Math.max(size, (int) Math.round(bitmap.getHeight() * scale));
            scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
            if (scaled != bitmap) bitmap.recycle();
            bitmap = null;

            int left = Math.max(0, (width - size) / 2);
            int top = Math.max(0, (height - size) / 2);
            cropped = Bitmap.createBitmap(scaled, left, top, size, size);
            if (cropped != scaled) scaled.recycle();
            scaled = null;

            boolean written = writeBitmap(cropped, new File(out), extensionOf(out), quality);
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", size);
            result.put("height", size);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.cover failed", t);
            return null;
        } finally {
            if (cropped != null) cropped.recycle();
            if (scaled != null) scaled.recycle();
            if (bitmap != null) bitmap.recycle();
        }
    }

    /** Resize an image to fit width × height without upscaling.
     *
     *  The tree's camera and upload paths used `magick <file> -resize WxH
     *  <file>`; this decodes with an inSampleSize and scales once, then writes
     *  the same format (JPEG/PNG/WebP) through a temp file. */
    private JSONObject imageResize(JSONObject args) {
        try {
            String path = args.optString("path", "");
            String out = args.optString("out", path);
            int width = args.optInt("width", 0);
            int height = args.optInt("height", 0);
            int max = args.optInt("max", 0);
            File source = new File(path);
            if (!source.isFile()) return null;

            // Decode through the EXIF orientation, so both the pixels and the
            // dimensions the target is computed from are the ones a person sees.
            // The sampler is told both target axes, so a very large photo is not
            // decoded whole for a 4K target.
            Bitmap bitmap;
            if (width > 0 && height > 0) {
                bitmap = decodeOrientedSize(source, width, height);
            }
            else {
                bitmap = decodeOriented(source, Math.max(1024, max));
            }
            if (bitmap == null) return null;

            int sourceWidth = bitmap.getWidth();
            int sourceHeight = bitmap.getHeight();
            if (sourceWidth <= 0 || sourceHeight <= 0) {
                bitmap.recycle();
                return null;
            }

            if (width <= 0 && height <= 0 && max > 0) {
                width = max;
                height = max;
            }
            if (width <= 0 && height <= 0) {
                width = sourceWidth;
                height = sourceHeight;
            }

            double scale = Math.min((double) width / sourceWidth, (double) height / sourceHeight);
            if (scale > 1) scale = 1;
            int targetWidth = Math.max(1, (int) Math.round(sourceWidth * scale));
            int targetHeight = Math.max(1, (int) Math.round(sourceHeight * scale));

            Bitmap scaled = bitmap;
            if (bitmap.getWidth() != targetWidth || bitmap.getHeight() != targetHeight) {
                scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true);
                if (scaled != bitmap) bitmap.recycle();
            }
            boolean written = writeBitmap(scaled, new File(out), extensionOf(out), 90);
            scaled.recycle();
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", targetWidth);
            result.put("height", targetHeight);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.resize failed", t);
            return null;
        }
    }

    /** Decode an image and write it as args.out, at args.format/args.quality. */
    private JSONObject imageSave(JSONObject args) {
        try {
            String path = args.optString("path", "");
            String out = args.optString("out", "");
            if (out.isEmpty()) return null;
            Bitmap bitmap = decodeOriented(new File(path), 4096);
            if (bitmap == null) return null;
            String format = args.optString("format", extensionOf(out));
            int quality = args.optInt("quality", 90);
            boolean written = writeBitmap(bitmap, new File(out), format, quality);
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            bitmap.recycle();
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", width);
            result.put("height", height);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.save failed", t);
            return null;
        }
    }

    /** Apply the palette's edit steps to a picture, natively.
     *
     *  `/manager/palette` used to shell out once per step:
     *  `magick <file> -<duty> <value> <file>`. These are the same steps in
     *  Bitmap and Canvas terms, so the palette keeps working on a phone where
     *  magick is not installed. `fill` is accepted and left alone: under magick
     *  the bare `-fill` only set a setting and changed no pixel. An unknown
     *  duty is named in `skipped` instead of failing the whole list.
     */
    private JSONObject imageEdit(JSONObject args) {
        Bitmap bitmap = null;
        try {
            String path = args.optString("path", "");
            String out = args.optString("out", path);
            JSONArray steps = args.optJSONArray("duties");
            bitmap = decodeOriented(new File(path), 4096);
            if (bitmap == null) return null;

            JSONArray skipped = new JSONArray();
            int applied = 0;
            if (steps != null) {
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject step = steps.optJSONObject(i);
                    if (step == null) continue;
                    String duty = step.optString("duty", "");
                    String value = step.optString("value", "");
                    Bitmap next;
                    try {
                        next = applyImageDuty(bitmap, duty, value);
                    } catch (Throwable t) {
                        next = null;
                    }
                    if (next == null) {
                        skipped.put(duty);
                        continue;
                    }
                    if (next != bitmap) bitmap.recycle();
                    bitmap = next;
                    applied++;
                }
            }

            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            boolean written = writeBitmap(bitmap, new File(out), extensionOf(out), 92);
            if (!written) return null;

            JSONObject result = new JSONObject();
            result.put("path", out);
            result.put("width", width);
            result.put("height", height);
            result.put("applied", applied);
            result.put("skipped", skipped);
            return result;
        } catch (Throwable t) {
            Log.w(LOG_TAG, "image.edit failed", t);
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    /** One palette step; null means the duty is unknown and the picture is left alone. */
    private static Bitmap applyImageDuty(Bitmap bitmap, String duty, String value) {
        switch (duty) {
            case "rotate":
                return rotateBitmap(bitmap, dutyNumber(value, 90));
            case "crop":
                return cropBitmap(bitmap, value);
            case "modulate":
                return colorizedBitmap(bitmap, brightnessMatrix(dutyNumber(value, 100)));
            case "level":
                return colorizedBitmap(bitmap, levelMatrix(dutyNumber(value, 0)));
            case "black-threshold":
                return thresholdBitmap(bitmap, dutyNumber(value, 50));
            case "gaussian-blur":
                return blurBitmap(bitmap, dutyNumber(value, 3));
            case "sharpen":
                return sharpenBitmap(bitmap, dutyNumber(value, 2));
            case "fill":
                // magick's bare -fill changed no pixel, so neither does this
                return bitmap;
            default:
                return null;
        }
    }

    /** The first number in a step value, so "25%", "3" and " 90 " all read. */
    private static double dutyNumber(String value, double fallback) {
        if (value == null) return fallback;
        java.util.regex.Matcher match = java.util.regex.Pattern
            .compile("[-+]?[0-9]*\\.?[0-9]+")
            .matcher(value.trim());
        if (!match.find()) return fallback;
        try {
            return Double.parseDouble(match.group());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static Bitmap rotateBitmap(Bitmap bitmap, double degrees) {
        double turn = degrees % 360;
        if (turn == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate((float) turn);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        return rotated == null ? bitmap : rotated;
    }

    /** magick's crop geometry: WxH+X+Y, with a negative offset allowed. */
    private static Bitmap cropBitmap(Bitmap bitmap, String geometry) {
        java.util.regex.Matcher match = java.util.regex.Pattern
            .compile("^\\s*([0-9]+)x([0-9]+)([+-][0-9]+)([+-][0-9]+)\\s*$")
            .matcher(geometry == null ? "" : geometry);
        if (!match.find()) return null;
        int width = Integer.parseInt(match.group(1));
        int height = Integer.parseInt(match.group(2));
        int x = Integer.parseInt(match.group(3));
        int y = Integer.parseInt(match.group(4));
        if (width < 1 || height < 1) return null;
        int left = Math.max(0, x);
        int top = Math.max(0, y);
        int right = Math.min(bitmap.getWidth(), x + width);
        int bottom = Math.min(bitmap.getHeight(), y + height);
        if (right - left < 1 || bottom - top < 1) return null;
        if (left == 0 && top == 0 && right == bitmap.getWidth() && bottom == bitmap.getHeight()) {
            return bitmap;
        }
        return Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top);
    }

    private static Bitmap colorizedBitmap(Bitmap bitmap, ColorMatrix matrix) {
        Bitmap out = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
        if (out == null) return null;
        Canvas canvas = new Canvas(out);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        paint.setColorFilter(new ColorMatrixColorFilter(matrix));
        canvas.drawBitmap(bitmap, 0, 0, paint);
        return out;
    }

    /** magick -modulate <percent>: brightness about the black point. */
    private static ColorMatrix brightnessMatrix(double percent) {
        float scale = (float) Math.max(0.0, percent / 100.0);
        return new ColorMatrix(new float[] {
            scale, 0, 0, 0, 0,
            0, scale, 0, 0, 0,
            0, 0, scale, 0, 0,
            0, 0, 0, 1, 0,
        });
    }

    /** magick -level <percent>%: raise the black point, keep white at white. */
    private static ColorMatrix levelMatrix(double percent) {
        double black = Math.min(0.95, Math.max(0.0, percent / 100.0));
        float scale = (float) (1.0 / (1.0 - black));
        float offset = (float) (-black * 255.0 / (1.0 - black));
        return new ColorMatrix(new float[] {
            scale, 0, 0, 0, offset,
            0, scale, 0, 0, offset,
            0, 0, scale, 0, offset,
            0, 0, 0, 1, 0,
        });
    }

    /** magick -black-threshold: pixels at or below the luma limit become black. */
    private static Bitmap thresholdBitmap(Bitmap bitmap, double percent) {
        int limit = (int) Math.round(Math.min(100.0, Math.max(0.0, percent)) * 255 / 100.0);
        Bitmap out = bitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (out == null) return null;
        int width = out.getWidth();
        int height = out.getHeight();
        int[] pixels = new int[width];
        for (int y = 0; y < height; y++) {
            out.getPixels(pixels, 0, width, 0, y, width, 1);
            boolean touched = false;
            for (int x = 0; x < width; x++) {
                int p = pixels[x];
                int luma = (((p >> 16) & 0xff) * 299 + ((p >> 8) & 0xff) * 587 + (p & 0xff) * 114) / 1000;
                if (luma <= limit) {
                    pixels[x] = (p >>> 24) << 24;
                    touched = true;
                }
            }
            if (touched) out.setPixels(pixels, 0, width, 0, y, width, 1);
        }
        return out;
    }

    /** magick -gaussian-blur <sigma>: three box passes stand in for the Gaussian. */
    private static Bitmap blurBitmap(Bitmap bitmap, double sigma) {
        int radius = (int) Math.max(1, Math.round(sigma));
        Bitmap out = bitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (out == null) return null;
        int width = out.getWidth();
        int height = out.getHeight();
        int[] pixels = new int[width * height];
        int[] scratch = new int[pixels.length];
        out.getPixels(pixels, 0, width, 0, 0, width, height);
        for (int pass = 0; pass < 3; pass++) {
            boxBlurPass(pixels, scratch, width, height, radius, true);
            boxBlurPass(scratch, pixels, width, height, radius, false);
        }
        out.setPixels(pixels, 0, width, 0, 0, width, height);
        return out;
    }

    /** A running-sum box blur along one axis; runs in O(pixels), not O(pixels * radius). */
    private static void boxBlurPass(int[] src, int[] dst, int width, int height, int radius, boolean horizontal) {
        int span = radius * 2 + 1;
        int lines = horizontal ? height : width;
        int length = horizontal ? width : height;
        for (int line = 0; line < lines; line++) {
            long a = 0;
            long r = 0;
            long g = 0;
            long b = 0;
            for (int k = -radius; k <= radius; k++) {
                int index = horizontal
                    ? line * width + clampIndex(k, width)
                    : clampIndex(k, height) * width + line;
                int p = src[index];
                a += (p >>> 24);
                r += (p >> 16) & 0xff;
                g += (p >> 8) & 0xff;
                b += p & 0xff;
            }
            for (int i = 0; i < length; i++) {
                int index = horizontal ? line * width + i : i * width + line;
                dst[index] = ((int) (a / span) << 24)
                    | ((int) (r / span) << 16)
                    | ((int) (g / span) << 8)
                    | (int) (b / span);
                int leaving = horizontal
                    ? src[line * width + clampIndex(i - radius, width)]
                    : src[clampIndex(i - radius, height) * width + line];
                int entering = horizontal
                    ? src[line * width + clampIndex(i + radius + 1, width)]
                    : src[clampIndex(i + radius + 1, height) * width + line];
                a += (entering >>> 24) - (leaving >>> 24);
                r += ((entering >> 16) & 0xff) - ((leaving >> 16) & 0xff);
                g += ((entering >> 8) & 0xff) - ((leaving >> 8) & 0xff);
                b += (entering & 0xff) - (leaving & 0xff);
            }
        }
    }

    private static int clampIndex(int index, int size) {
        if (index < 0) return 0;
        if (index >= size) return size - 1;
        return index;
    }

    /** magick -sharpen <sigma>: a 3x3 kernel whose strength follows sigma. */
    private static Bitmap sharpenBitmap(Bitmap bitmap, double sigma) {
        double amount = Math.min(0.25, Math.max(0.05, sigma / 16.0));
        float center = (float) (1.0 + 8.0 * amount);
        float edge = (float) -amount;
        float[] kernel = {
            edge, edge, edge,
            edge, center, edge,
            edge, edge, edge,
        };
        Bitmap out = bitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (out == null) return null;
        int width = out.getWidth();
        int height = out.getHeight();
        int[] src = new int[width * height];
        int[] dst = new int[src.length];
        out.getPixels(src, 0, width, 0, 0, width, height);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float a = 0;
                float r = 0;
                float g = 0;
                float b = 0;
                int k = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int row = clampIndex(y + dy, height) * width;
                    for (int dx = -1; dx <= 1; dx++, k++) {
                        int p = src[row + clampIndex(x + dx, width)];
                        float w = kernel[k];
                        a += (p >>> 24) * w;
                        r += ((p >> 16) & 0xff) * w;
                        g += ((p >> 8) & 0xff) * w;
                        b += (p & 0xff) * w;
                    }
                }
                dst[y * width + x] = (clampChannel(a) << 24) | (clampChannel(r) << 16)
                    | (clampChannel(g) << 8) | clampChannel(b);
            }
        }
        out.setPixels(dst, 0, width, 0, 0, width, height);
        return out;
    }

    private static int clampChannel(float value) {
        if (value <= 0) return 0;
        if (value >= 255) return 255;
        return Math.round(value);
    }

    private static int sampleSize(int sourceWidth, int sourceHeight, int targetWidth, int targetHeight) {
        int sample = 1;
        while (sourceWidth / (sample * 2) >= targetWidth
            && sourceHeight / (sample * 2) >= targetHeight) {
            sample *= 2;
        }
        return sample;
    }

    private static String extensionOf(String path) {
        int dot = path.lastIndexOf('.');
        return dot < 0 ? "" : path.substring(dot + 1).toLowerCase();
    }

    private static boolean writeBitmap(Bitmap bitmap, File out, String format, int quality) {
        File parent = out.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        File temp = new File(out.getPath() + ".part");
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            String kind = format == null ? "" : format.toLowerCase();
            Bitmap.CompressFormat compress = kind.equals("png") ? Bitmap.CompressFormat.PNG
                : kind.equals("webp") ? Bitmap.CompressFormat.WEBP
                : Bitmap.CompressFormat.JPEG;
            int useQuality = compress == Bitmap.CompressFormat.PNG ? 100 : Math.max(1, Math.min(100, quality));
            if (!bitmap.compress(compress, useQuality, stream)) {
                temp.delete();
                return false;
            }
        } catch (Throwable t) {
            temp.delete();
            return false;
        }
        if (!temp.renameTo(out)) {
            out.delete();
            if (!temp.renameTo(out)) {
                temp.delete();
                return false;
            }
        }
        return true;
    }

}
