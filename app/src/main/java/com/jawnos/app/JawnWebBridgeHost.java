package com.jawnos.app;

import java.util.List;
import java.util.Map;

/**
 * The Java host that receives the engine's validated jawnos.android.call
 * (engine/crates/jawn-web-android/src/bridge.rs). The engine already checked
 * the capability, method name and argument count against its contract; this
 * class maps the Java bridge class and method onto the app's own existing
 * bridge objects (the same objects JawnWebViewActivity exposes to the WebView
 * as window.Jawn*) so a first-party engine page reaches SMS, contacts, camera,
 * location, audio, phone, storage, network, sensors, NFC, speech, scan, VPN
 * and biometrics without a second implementation.
 *
 * The mapping is built from the Java class name the engine sends
 * (com/jawnos/app/JawnSms), never from a caller-supplied object name. A
 * method the bridge does not expose answers "" and logs it.
 */
final class JawnWebBridgeHost implements JawnWebEngine.BridgeHost {

    private final Map<String, Object> bridges;

    JawnWebBridgeHost(Map<String, Object> bridges) {
        this.bridges = bridges;
    }

    /** The object name (window.Jawn*) for the engine's JNI class name. */
    static String objectName(String javaClass) {
        if (javaClass == null) return "";
        int slash = javaClass.lastIndexOf('/');
        String simple = slash >= 0 ? javaClass.substring(slash + 1) : javaClass;
        switch (simple) {
            case "JawnSms": return "JawnSms";
            case "JawnContactsBridge": return "JawnContacts";
            case "JawnCamera": return "JawnCamera";
            case "JawnLocationBridge": return "JawnLocation";
            case "JawnAudioEngineBridge": return "JawnAudioEngine";
            case "JawnPhoneBridge": return "JawnPhone";
            case "JawnAppStorage": return "JawnAppStorage";
            case "JawnNetwork": return "JawnNetwork";
            case "JawnSensors": return "JawnSensors";
            case "JawnNfcBridge": return "JawnNFC";
            case "JawnSpeech": return "JawnSpeech";
            case "JawnScan": return "JawnScan";
            case "JawnVpnBridge": return "JawnVPN";
            case "JawnBiometric": return "JawnBiometric";
            default: return "";
        }
    }

    /** The Java method name for the engine's declared method. The bridge
     *  classes already use the same lowerCamel names as the contract. */
    static String methodName(String method) {
        return method == null ? "" : method;
    }

    @Override
    public String call(String javaClass, String method, String argsJoined) {
        String object = objectName(javaClass);
        String name = methodName(method);
        if (object.isEmpty() || name.isEmpty()) return "";
        Object bridge = bridges.get(object);
        if (bridge == null) return "";
        List<String> args = JawnWebIntent.splitArgs(argsJoined);
        // The bridge classes are @JavascriptInterface objects: reflect is how a
        // native page reaches the same methods the WebView's JS can.
        Class<?>[] types = new Class<?>[args.size()];
        Object[] values = new Object[args.size()];
        for (int i = 0; i < args.size(); i++) {
            types[i] = String.class;
            values[i] = args.get(i);
        }
        try {
            java.lang.reflect.Method target = bridge.getClass().getMethod(name, types);
            Object result = target.invoke(bridge, values);
            if (result == null) return "";
            return String.valueOf(result);
        } catch (Throwable t) {
            JawnLog.append("web engine bridge " + object + "." + name + " failed: " + t);
            return "";
        }
    }
}
