package com.jawnos.app;

import android.app.Activity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The app's existing Java bridge objects, built once for an Activity that is
 * not the WebView's own (the native web engine pilot). Keys are the page's
 * window.Jawn* names, which is what JawnWebBridgeHost maps the engine's JNI
 * class name to.
 */
final class JawnWebBridges {

    private JawnWebBridges() {
    }

    static Map<String, Object> build(Activity activity, Consumer<String> js) {
        Map<String, Object> bridges = new LinkedHashMap<>();
        JawnSms.Poster smsPoster = js::accept;
        JawnCamera.Poster cameraPoster = js::accept;
        JawnContactsBridge.Poster contactsPoster = js::accept;
        JawnNfcBridge.Poster nfcPoster = js::accept;
        JawnScan.Poster scanPoster = js::accept;

        bridges.put("JawnNFC", new JawnNfcBridge(activity, nfcPoster));
        bridges.put("JawnCamera", new JawnCamera(activity, cameraPoster));
        bridges.put("JawnContacts", new JawnContactsBridge(activity, contactsPoster));
        bridges.put("JawnSms", new JawnSms(activity, smsPoster));
        bridges.put("JawnScan", new JawnScan(activity, scanPoster));
        bridges.put("JawnPhone", new JawnPhoneBridge(activity));
        bridges.put("JawnVPN", new JawnVpnBridge(activity));
        bridges.put("JawnBiometric", new JawnBiometric(activity, js));
        bridges.put("JawnBiometricKey", new JawnBiometricKey(activity, js));
        bridges.put("JawnSpeech", new JawnSpeech(activity, js));
        bridges.put("JawnRecorder", new JawnRecorder(activity, js));
        bridges.put("JawnAppStorage", new JawnAppStorage(activity));
        bridges.put("JawnLocation", new JawnLocationBridge(activity, () -> { }));
        bridges.put("JawnSensors", new JawnSensors(activity));
        bridges.put("JawnBrowse", new JawnBrowseBridge(activity));
        bridges.put("JawnNetwork", new JawnNetwork(activity, () -> true));
        bridges.put("JawnAudioEngine", new JawnAudioEngineBridge(activity));
        return bridges;
    }
}
