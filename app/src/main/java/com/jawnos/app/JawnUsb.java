package com.jawnos.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The generic USB host bridge: enumerate, ask permission, open, and move bytes
 * over bulk or control endpoints.
 *
 * It is deliberately separate from {@link JawnUsbAudio} and
 * {@link JawnUsbProbe}, which drive audio devices on their own terms. This path
 * makes no assumption about the device class, so a serial adapter, a LoRa
 * dongle or a thermal printer is reached by the endpoints its descriptors
 * describe.
 *
 * Connections are held in a bounded map ({@link #MAX_OPEN}); opening one more
 * closes the oldest, releasing its interface and its connection. Every answer
 * is JSON and every failure is a sentence, so a device that is gone, a missing
 * grant or a build with no USB host never crashes the device service. Serial
 * numbers are never read into a report or a log - {@code serial_present} is the
 * only trace of them.
 */
public class JawnUsb {

    private static final String TAG = "JawnUsb";

    /** The dynamic permission action; the PendingIntent is package-scoped. */
    static final String ACTION_PERMISSION = "com.jawnos.app.USB_HOST_PERMISSION";

    /** A person could plug in more; beyond this the oldest connection closes. */
    private static final int MAX_OPEN = 4;

    /** The payload cap for one bulk/control transfer. */
    static final int MAX_PAYLOAD = 64 * 1024;
    static final int MAX_TIMEOUT_MS = 5000;
    static final int DEFAULT_TIMEOUT_MS = 1000;

    /** The process-wide holder; one connection per device, not per caller. */
    private static volatile JawnUsb shared;

    /**
     * The last permission answer for a device, kept only so a later verb can
     * say "denied" instead of asking again. The real grant is the system's,
     * and {@link UsbManager#hasPermission} is always the authority.
     */
    private static final Map<Integer, Boolean> GRANTS = new ConcurrentHashMap<>();

    private final Context context;

    /** Guards {@link #open}. Transfers lock their own {@link Session}. */
    private final Object lock = new Object();
    private final LinkedHashMap<Integer, Session> open =
            new LinkedHashMap<>(MAX_OPEN, 0.75f, true);

    public static JawnUsb shared(Context context) {
        JawnUsb holder = shared;
        if (holder == null) {
            synchronized (JawnUsb.class) {
                holder = shared;
                if (holder == null) {
                    holder = new JawnUsb(context.getApplicationContext());
                    shared = holder;
                }
            }
        }
        return holder;
    }

    private JawnUsb(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Called by {@link JawnUsbReceiver}; never stores anything about the device. */
    static void notePermission(int deviceId, boolean granted) {
        if (deviceId >= 0) GRANTS.put(deviceId, granted);
    }

    // ------------------------------------------------------------------- list

    /**
     * An empty answer with {@code supported:false} when this build/device has
     * no USB host, so every verb can be refused without guessing.
     */
    private JSONObject unsupported() {
        JSONObject out = new JSONObject();
        put(out, "supported", false);
        put(out, "ok", false);
        put(out, "error", manager() == null
                ? "this build has no USB manager"
                : "this device does not support USB host mode");
        return out;
    }

    private UsbManager manager() {
        try {
            return (UsbManager) context.getSystemService(Context.USB_SERVICE);
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean hostFeature() {
        try {
            PackageManager pm = context.getPackageManager();
            return pm != null && pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Every attached device and its interfaces. The host feature is optional in
     * the manifest, so a phone without OTG answers {@code supported:false}
     * rather than an empty list that looks like "nothing plugged in".
     */
    public JSONObject list() {
        UsbManager manager = manager();
        if (manager == null || !hostFeature()) return unsupported();
        JSONObject out = new JSONObject();
        put(out, "supported", true);
        put(out, "ok", true);
        JSONArray devices = new JSONArray();
        try {
            HashMap<String, UsbDevice> attached = manager.getDeviceList();
            if (attached != null) {
                List<UsbDevice> sorted = new ArrayList<>(attached.values());
                sorted.sort((a, b) -> Integer.compare(a.getDeviceId(), b.getDeviceId()));
                for (UsbDevice device : sorted) {
                    devices.put(deviceJson(manager, device));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not list USB devices", t);
            put(out, "ok", false);
            put(out, "error", "could not list USB devices: " + t);
        }
        put(out, "devices", devices);
        return out;
    }

    private JSONObject deviceJson(UsbManager manager, UsbDevice device) {
        JSONObject out = new JSONObject();
        put(out, "device_id", device.getDeviceId());
        put(out, "vendor_id", device.getVendorId());
        put(out, "product_id", device.getProductId());
        put(out, "manufacturer", safeName(device, true));
        put(out, "product", safeName(device, false));
        // The serial itself is never copied anywhere; only whether one is
        // visible (which needs the grant).
        put(out, "serial_present", serialPresent(device));
        put(out, "permission", hasPermission(manager, device));
        synchronized (lock) {
            put(out, "open", open.containsKey(device.getDeviceId()));
        }
        JSONArray interfaces = new JSONArray();
        try {
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                interfaces.put(interfaceJson(i, device.getInterface(i)));
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not read the interfaces of USB device " + device.getDeviceId(), t);
        }
        put(out, "interfaces", interfaces);
        return out;
    }

    private static String safeName(UsbDevice device, boolean manufacturer) {
        try {
            String name = manufacturer ? device.getManufacturerName() : device.getProductName();
            return name == null ? "" : name;
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean serialPresent(UsbDevice device) {
        try {
            String serial = device.getSerialNumber();
            return serial != null && !serial.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasPermission(UsbManager manager, UsbDevice device) {
        try {
            return manager.hasPermission(device);
        } catch (Throwable t) {
            return false;
        }
    }

    private static JSONObject interfaceJson(int index, UsbInterface iface) {
        JSONObject out = new JSONObject();
        put(out, "index", index);
        put(out, "id", iface.getId());
        put(out, "alternate_setting", iface.getAlternateSetting());
        put(out, "class", iface.getInterfaceClass());
        put(out, "subclass", iface.getInterfaceSubclass());
        put(out, "protocol", iface.getInterfaceProtocol());
        JSONArray endpoints = new JSONArray();
        try {
            for (int e = 0; e < iface.getEndpointCount(); e++) {
                endpoints.put(endpointJson(iface.getEndpoint(e)));
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not read the endpoints of interface " + iface.getId(), t);
        }
        put(out, "endpoints", endpoints);
        return out;
    }

    private static JSONObject endpointJson(UsbEndpoint ep) {
        JSONObject out = new JSONObject();
        put(out, "address", ep.getAddress());
        put(out, "direction", ep.getDirection() == UsbConstants.USB_DIR_IN ? "in" : "out");
        put(out, "type", endpointType(ep.getType()));
        put(out, "max_packet", ep.getMaxPacketSize());
        return out;
    }

    private static String endpointType(int type) {
        switch (type) {
            case UsbConstants.USB_ENDPOINT_XFER_CONTROL: return "control";
            case UsbConstants.USB_ENDPOINT_XFER_ISOC: return "isochronous";
            case UsbConstants.USB_ENDPOINT_XFER_BULK: return "bulk";
            case UsbConstants.USB_ENDPOINT_XFER_INT: return "interrupt";
            default: return "type_" + type;
        }
    }

    // -------------------------------------------------------------- permission

    /**
     * Ask the system for access to one device. The answer arrives at
     * {@link JawnUsbReceiver}; Android 12+ needs a mutable PendingIntent
     * because the system fills in the grant and the device it belongs to.
     */
    public JSONObject requestPermission(int deviceId) {
        UsbManager manager = manager();
        if (manager == null || !hostFeature()) return unsupported();
        JSONObject out = new JSONObject();
        put(out, "supported", true);
        put(out, "device_id", deviceId);
        UsbDevice device = find(manager, deviceId);
        if (device == null) {
            put(out, "ok", false);
            put(out, "error", "no USB device with id " + deviceId + " is attached");
            return out;
        }
        if (hasPermission(manager, device)) {
            GRANTS.put(deviceId, true);
            put(out, "ok", true);
            put(out, "granted", true);
            put(out, "requested", false);
            return out;
        }
        // Explicit component: a mutable PendingIntent must not be implicit
        // (API 31+); the system still stamps the grant and device extras on it.
        Intent intent = new Intent(context, JawnUsbReceiver.class)
                .setAction(ACTION_PERMISSION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        try {
            PendingIntent pending = PendingIntent.getBroadcast(context, deviceId, intent, flags);
            manager.requestPermission(device, pending);
        } catch (Throwable t) {
            Log.w(TAG, "could not request USB permission for device " + deviceId, t);
            put(out, "ok", false);
            put(out, "error", "could not request USB permission: " + t);
            return out;
        }
        put(out, "ok", true);
        put(out, "granted", false);
        put(out, "requested", true);
        put(out, "message", "tap Allow on the USB permission dialog");
        return out;
    }

    // ------------------------------------------------------------------- open

    /**
     * Open a device and claim one interface. Without an index the first
     * interface that carries a bulk or interrupt endpoint is claimed, which is
     * the data interface on a serial adapter, a printer or most dongles.
     */
    public JSONObject open(int deviceId, Integer interfaceIndex) {
        UsbManager manager = manager();
        if (manager == null || !hostFeature()) return unsupported();
        UsbDevice device = find(manager, deviceId);
        if (device == null) return sentence("no USB device with id " + deviceId + " is attached");
        if (!hasPermission(manager, device)) {
            return sentence(Boolean.FALSE.equals(GRANTS.get(deviceId))
                    ? "USB permission was denied for this device; call usb.request_permission again"
                    : "USB permission is not granted; call usb.request_permission first");
        }
        int count = device.getInterfaceCount();
        if (count <= 0) return sentence("this USB device exposes no interfaces");
        int index = interfaceIndex == null ? defaultInterfaceIndex(device) : interfaceIndex;
        if (index < 0 || index >= count) {
            return sentence("interface_index " + index + " is outside 0.." + (count - 1));
        }
        synchronized (lock) {
            Session existing = open.get(deviceId);
            if (existing != null && existing.interfaceIndex == index && !existing.closed) {
                return sessionJson(existing, true);
            }
            if (existing != null) closeLocked(existing);
            UsbInterface iface = device.getInterface(index);
            UsbDeviceConnection connection = null;
            boolean claimed = false;
            try {
                connection = manager.openDevice(device);
                if (connection != null) claimed = connection.claimInterface(iface, true);
            } catch (Throwable t) {
                Log.w(TAG, "could not open USB device " + deviceId, t);
            }
            if (connection == null) {
                return sentence("could not open USB device " + deviceId
                        + " (permission refused or the device was removed)");
            }
            if (!claimed) {
                closeQuietly(connection, null, deviceId);
                return sentence("interface " + index + " of USB device " + deviceId
                        + " is busy; another driver or app holds it");
            }
            Session session = new Session(deviceId, index, iface, connection);
            open.put(deviceId, session);
            evictLocked();
            return sessionJson(session, false);
        }
    }

    /** Close one device: release every claim, then the connection, in finally. */
    public JSONObject close(int deviceId) {
        synchronized (lock) {
            Session session = open.remove(deviceId);
            if (session == null) {
                JSONObject out = new JSONObject();
                put(out, "supported", manager() != null && hostFeature());
                put(out, "ok", false);
                put(out, "closed", false);
                put(out, "device_id", deviceId);
                put(out, "error", "USB device " + deviceId + " is not open");
                return out;
            }
            closeLocked(session);
        }
        JSONObject out = new JSONObject();
        put(out, "supported", true);
        put(out, "ok", true);
        put(out, "closed", true);
        put(out, "device_id", deviceId);
        return out;
    }

    // ------------------------------------------------------------------- bulk

    /**
     * One bulk transfer on the claimed interface. {@code dataHex} is the OUT
     * payload; on an IN endpoint it only sets the read size (with
     * {@code length} taking precedence), and the bytes read come back as hex.
     */
    public JSONObject bulk(int deviceId, int endpointAddress, String dataHex,
                           int length, int timeoutMs) {
        UsbManager manager = manager();
        if (manager == null || !hostFeature()) return unsupported();
        if (deviceId < 0) return sentence("device_id is required");
        if (endpointAddress < 0 || endpointAddress > 0xFF) {
            return sentence("endpoint_address must be 0..255");
        }
        Session session;
        synchronized (lock) {
            session = open.get(deviceId);
        }
        if (session == null) return sentence("USB device " + deviceId + " is not open; call usb.open first");
        byte[] payload;
        try {
            payload = decodeHex(dataHex);
        } catch (IllegalArgumentException e) {
            return sentence(e.getMessage());
        }
        synchronized (session) {
            if (session.closed) return sentence("USB device " + deviceId + " is closed");
            UsbEndpoint endpoint = endpoint(session.iface, endpointAddress);
            if (endpoint == null) {
                return sentence("endpoint 0x" + Integer.toHexString(endpointAddress)
                        + " is not on interface " + session.interfaceIndex
                        + "; reopen with interface_index to claim it");
            }
            if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                return sentence("endpoint 0x" + Integer.toHexString(endpointAddress)
                        + " is " + endpointType(endpoint.getType()) + ", not bulk");
            }
            boolean in = endpoint.getDirection() == UsbConstants.USB_DIR_IN;
            int timeout = clampTimeout(timeoutMs);
            byte[] buffer;
            if (in) {
                int size = length > 0 ? length : (payload.length > 0 ? payload.length : 512);
                buffer = new byte[clampPayload(size)];
            } else {
                if (payload.length == 0) return sentence("an OUT bulk transfer needs data_hex");
                if (payload.length > MAX_PAYLOAD) {
                    return sentence("data_hex is larger than " + MAX_PAYLOAD + " bytes");
                }
                buffer = payload;
            }
            int moved;
            try {
                moved = session.connection.bulkTransfer(endpoint, buffer, buffer.length, timeout);
            } catch (Throwable t) {
                Log.w(TAG, "bulk transfer failed on USB device " + deviceId, t);
                return sentence("bulk transfer failed: " + t);
            }
            if (moved < 0) {
                return sentence(in
                        ? "the bulk read failed or timed out"
                        : "the bulk write failed or timed out");
            }
            JSONObject out = new JSONObject();
            put(out, "supported", true);
            put(out, "ok", true);
            put(out, "device_id", deviceId);
            put(out, "endpoint_address", endpointAddress);
            put(out, "direction", in ? "in" : "out");
            put(out, "transferred", moved);
            if (in) put(out, "data_hex", encodeHex(buffer, moved));
            return out;
        }
    }

    // ---------------------------------------------------------------- control

    /**
     * One control transfer on endpoint 0. On an IN request the buffer size is
     * {@code length} (or the hex payload's size, or 64) and the answer comes
     * back as hex; on an OUT request the hex payload is what is sent.
     */
    public JSONObject control(int deviceId, int requestType, int request, int value,
                              int index, String dataHex, int length, int timeoutMs) {
        UsbManager manager = manager();
        if (manager == null || !hostFeature()) return unsupported();
        if (deviceId < 0) return sentence("device_id is required");
        if (requestType < 0 || requestType > 0xFF) return sentence("request_type must be 0..255");
        if (request < 0 || request > 0xFF) return sentence("request must be 0..255");
        if (value < 0 || value > 0xFFFF) return sentence("value must be 0..65535");
        if (index < 0 || index > 0xFFFF) return sentence("index must be 0..65535");
        Session session;
        synchronized (lock) {
            session = open.get(deviceId);
        }
        if (session == null) return sentence("USB device " + deviceId + " is not open; call usb.open first");
        byte[] payload;
        try {
            payload = decodeHex(dataHex);
        } catch (IllegalArgumentException e) {
            return sentence(e.getMessage());
        }
        synchronized (session) {
            if (session.closed) return sentence("USB device " + deviceId + " is closed");
            boolean in = (requestType & 0x80) != 0;
            int timeout = clampTimeout(timeoutMs);
            byte[] buffer;
            if (in) {
                int size = length > 0 ? length : (payload.length > 0 ? payload.length : 64);
                buffer = new byte[clampPayload(size)];
            } else {
                if (payload.length > MAX_PAYLOAD) {
                    return sentence("data_hex is larger than " + MAX_PAYLOAD + " bytes");
                }
                buffer = payload;
            }
            int moved;
            try {
                moved = session.connection.controlTransfer(
                        requestType, request, value, index, buffer, buffer.length, timeout);
            } catch (Throwable t) {
                Log.w(TAG, "control transfer failed on USB device " + deviceId, t);
                return sentence("control transfer failed: " + t);
            }
            if (moved < 0) {
                return sentence(in
                        ? "the control read failed or timed out"
                        : "the control write failed or timed out");
            }
            JSONObject out = new JSONObject();
            put(out, "supported", true);
            put(out, "ok", true);
            put(out, "device_id", deviceId);
            put(out, "request_type", requestType);
            put(out, "request", request);
            put(out, "direction", in ? "in" : "out");
            put(out, "transferred", moved);
            if (in) put(out, "data_hex", encodeHex(buffer, moved));
            return out;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static UsbDevice find(UsbManager manager, int deviceId) {
        try {
            HashMap<String, UsbDevice> attached = manager.getDeviceList();
            if (attached == null) return null;
            for (UsbDevice device : attached.values()) {
                if (device.getDeviceId() == deviceId) return device;
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not look up USB device " + deviceId, t);
        }
        return null;
    }

    private static int defaultInterfaceIndex(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface iface = device.getInterface(i);
            for (int e = 0; e < iface.getEndpointCount(); e++) {
                int type = iface.getEndpoint(e).getType();
                if (type == UsbConstants.USB_ENDPOINT_XFER_BULK
                        || type == UsbConstants.USB_ENDPOINT_XFER_INT) return i;
            }
        }
        return 0;
    }

    private static UsbEndpoint endpoint(UsbInterface iface, int address) {
        for (int e = 0; e < iface.getEndpointCount(); e++) {
            UsbEndpoint ep = iface.getEndpoint(e);
            if (ep.getAddress() == address) return ep;
        }
        return null;
    }

    private static int clampTimeout(int timeoutMs) {
        if (timeoutMs <= 0) return DEFAULT_TIMEOUT_MS;
        return Math.min(timeoutMs, MAX_TIMEOUT_MS);
    }

    private static int clampPayload(int length) {
        return Math.max(1, Math.min(length, MAX_PAYLOAD));
    }

    private JSONObject sessionJson(Session session, boolean alreadyOpen) {
        JSONObject out = new JSONObject();
        put(out, "supported", true);
        put(out, "ok", true);
        put(out, "open", true);
        put(out, "already_open", alreadyOpen);
        put(out, "device_id", session.deviceId);
        put(out, "interface_index", session.interfaceIndex);
        put(out, "interface_id", session.iface.getId());
        put(out, "class", session.iface.getInterfaceClass());
        put(out, "subclass", session.iface.getInterfaceSubclass());
        put(out, "protocol", session.iface.getInterfaceProtocol());
        JSONArray endpoints = new JSONArray();
        try {
            for (int e = 0; e < session.iface.getEndpointCount(); e++) {
                endpoints.put(endpointJson(session.iface.getEndpoint(e)));
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not read the endpoints of interface "
                    + session.iface.getId(), t);
        }
        put(out, "endpoints", endpoints);
        return out;
    }

    /** Close the oldest connection when the map is over its bound. Under lock. */
    private void evictLocked() {
        while (open.size() > MAX_OPEN) {
            Map.Entry<Integer, Session> eldest = open.entrySet().iterator().next();
            Session session = eldest.getValue();
            Log.i(TAG, "closing USB device " + session.deviceId + " to keep the map bounded");
            open.remove(eldest.getKey());
            closeLocked(session);
        }
    }

    /** Mark the session closed and release it. The caller holds {@link #lock}. */
    private void closeLocked(Session session) {
        synchronized (session) {
            session.closed = true;
            closeQuietly(session.connection, session.iface, session.deviceId);
        }
    }

    /**
     * Release the claim first, close the connection in finally, and never let
     * a release failure keep the connection open.
     */
    private static void closeQuietly(UsbDeviceConnection connection, UsbInterface iface,
                                     int deviceId) {
        try {
            if (connection != null && iface != null) connection.releaseInterface(iface);
        } catch (Throwable t) {
            Log.w(TAG, "could not release the interface of USB device " + deviceId, t);
        } finally {
            try {
                if (connection != null) connection.close();
            } catch (Throwable t) {
                Log.w(TAG, "could not close USB device " + deviceId, t);
            }
        }
    }

    private JSONObject sentence(String message) {
        JSONObject out = new JSONObject();
        put(out, "supported", true);
        put(out, "ok", false);
        put(out, "error", message);
        return out;
    }

    /**
     * Strict hex: an even number of digits, surrounding whitespace and a 0x
     * prefix allowed, nothing else. The cap is checked before allocating.
     */
    static byte[] decodeHex(String text) {
        if (text == null) return new byte[0];
        String hex = text.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2);
        if (hex.isEmpty()) return new byte[0];
        if ((hex.length() & 1) != 0) {
            throw new IllegalArgumentException("data_hex must have an even number of hex digits");
        }
        int size = hex.length() / 2;
        if (size > MAX_PAYLOAD) {
            throw new IllegalArgumentException("data_hex is larger than " + MAX_PAYLOAD + " bytes");
        }
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            int high = hexDigit(hex.charAt(i * 2));
            int low = hexDigit(hex.charAt(i * 2 + 1));
            if (high < 0 || low < 0) throw new IllegalArgumentException("data_hex is not hex");
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    static String encodeHex(byte[] data, int length) {
        int size = Math.max(0, Math.min(length, data.length));
        StringBuilder out = new StringBuilder(size * 2);
        for (int i = 0; i < size; i++) {
            int value = data[i] & 0xFF;
            out.append(Character.forDigit(value >>> 4, 16));
            out.append(Character.forDigit(value & 0x0F, 16));
        }
        return out.toString();
    }

    private static void put(JSONObject out, String key, Object value) {
        try {
            out.put(key, value == null ? JSONObject.NULL : value);
        } catch (JSONException ignored) {
            // A JSONObject cannot refuse a String key; nothing to do.
        }
    }

    /** One held device: its claim and connection, closed under its own lock. */
    private static final class Session {
        final int deviceId;
        final int interfaceIndex;
        final UsbInterface iface;
        final UsbDeviceConnection connection;
        boolean closed = false;

        Session(int deviceId, int interfaceIndex, UsbInterface iface,
                UsbDeviceConnection connection) {
            this.deviceId = deviceId;
            this.interfaceIndex = interfaceIndex;
            this.iface = iface;
            this.connection = connection;
        }
    }
}
