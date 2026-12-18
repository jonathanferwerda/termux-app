package com.jawnos.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The ultrasonic chirp codec and frame, on a plain JVM.
 *
 * <p>This mirrors {@code lib/JawnOS/Domain/ChirpTransport.pm} and
 * {@code lib/JawnOS/Domain/Chirp.pm} so the phone can hear a House member's
 * beacon and keep its own neighbour table: four tones two bits at a time after
 * a fixed preamble and a one-byte length, then a 13-byte big-endian header, the
 * payload, and a four-byte origin tag (HMAC-SHA256, first four bytes).
 *
 * <p>Nothing here touches an Android API, so {@code JawnChirpFrameTest} runs on
 * a plain JVM: synthesize PCM from known frame bytes, scan it, verify the MAC
 * with a test key, and see a relayed frame as membership only, never proximity.
 */
final class JawnChirpFrame {

    // ---- the ultrasonic transport profile --------------------------------
    static final int RATE = 48000;
    static final int[] TONES = { 18500, 19000, 19500, 20000 };
    static final int SYMBOL_MS = 12;
    static final int GAP_MS = 8;
    static final int[] PREAMBLE = { 0, 3, 0, 1 };
    static final int AMP = 9000;
    static final int SYMBOL_SAMPLES = RATE * SYMBOL_MS / 1000;   // 576
    static final int GAP_SAMPLES = RATE * GAP_MS / 1000;         // 384
    static final int STRIDE = SYMBOL_SAMPLES + GAP_SAMPLES;      // 960
    static final int EDGE = RATE * 2 / 1000;                     // 2 ms fade

    // ---- the frame -------------------------------------------------------
    static final int VERSION = 1;
    static final int HDR = 13;
    static final int MAC = 4;
    static final int LINK_MAC = 4;
    static final int MAX_PAYLOAD = 16;
    static final int FLAG_RELAYED = 0x8;
    static final int TYPE_PRESENCE = 1;
    static final int TYPE_HELLO = 6;
    static final long SLOT_MS = 2000L;
    static final long NEIGHBOUR_MS = 15000L;
    static final int DIRECT_WINDOW = 2;   // slots either side of the rendezvous

    // Role bit ids, so the neighbour row can report what a sender can do.
    static final int ROLE_HOMEBASE = 0x0001;
    static final int ROLE_IVR = 0x0002;
    static final int ROLE_RELAY = 0x0004;
    static final int ROLE_SPEAKER = 0x0008;
    static final int ROLE_MICROPHONE = 0x0010;
    static final int ROLE_DISPLAY = 0x0020;
    static final int ROLE_WATCH = 0x0040;
    static final int ROLE_PHONE = 0x0080;
    static final int ROLE_COMPUTER = 0x0100;
    static final int ROLE_SERVER = 0x0200;
    static final int ROLE_CONTROLLER = 0x0400;

    private JawnChirpFrame() { }

    // ---- transport -------------------------------------------------------

    /** The symbols for a transport body: preamble, length, then the data nibbles. */
    static int[] symbols(byte[] bytes) {
        if (bytes == null || bytes.length > 255) return new int[0];
        int len = bytes.length;
        int[] out = new int[PREAMBLE.length + 4 * (1 + len)];
        int at = 0;
        for (int p : PREAMBLE) out[at++] = p;
        out[at++] = (len >> 6) & 3;
        out[at++] = (len >> 4) & 3;
        out[at++] = (len >> 2) & 3;
        out[at++] = len & 3;
        for (byte b : bytes) {
            int v = b & 0xFF;
            out[at++] = (v >> 6) & 3;
            out[at++] = (v >> 4) & 3;
            out[at++] = (v >> 2) & 3;
            out[at++] = v & 3;
        }
        return out;
    }

    /** Synthesize the 48 kHz PCM for these symbols, gaps included. */
    static short[] synth(int[] symbols) {
        if (symbols == null) return new short[0];
        short[] pcm = new short[symbols.length * STRIDE];
        int at = 0;
        for (int symbol : symbols) {
            int freq = (symbol >= 0 && symbol < TONES.length) ? TONES[symbol] : 0;
            for (int i = 0; i < SYMBOL_SAMPLES; i++) {
                double env = 1.0;
                if (EDGE > 0 && i < EDGE) env = (double) i / EDGE;
                if (EDGE > 0 && SYMBOL_SAMPLES - 1 - i < EDGE) {
                    env = (double) (SYMBOL_SAMPLES - 1 - i) / EDGE;
                }
                pcm[at++] = (short) (int) (AMP * env * Math.sin(2 * Math.PI * freq * i / RATE));
            }
            at += GAP_SAMPLES;   // the array is already zero here
        }
        return pcm;
    }

    /** Synthesize a transport body (the encoded frame bytes). */
    static short[] synth(byte[] bytes) {
        return synth(symbols(bytes));
    }

    /** Little-endian signed 16-bit PCM bytes to samples. */
    static short[] pcmFromBytes(byte[] data) {
        if (data == null || data.length < 2) return new short[0];
        short[] pcm = new short[data.length / 2];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) ((data[2 * i] & 0xFF) | (data[2 * i + 1] << 8));
        }
        return pcm;
    }

    /** Hann-windowed Goertzel power of one tone over {@code n} samples at {@code at}. */
    static double tonePower(short[] samples, int at, int n, int rate, int freq) {
        if (samples == null || n <= 1 || rate <= 0 || at < 0 || at + n > samples.length) return 0;
        int k = (int) (0.5 + (double) n * freq / rate);
        double w = 2 * Math.PI * k / n;
        double c = 2 * Math.cos(w);
        double s1 = 0, s2 = 0;
        for (int i = 0; i < n; i++) {
            double hann = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1));
            double s0 = samples[at + i] * hann + c * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        return s1 * s1 + s2 * s2 - c * s1 * s2;
    }

    /** The four tone powers of one symbol window, or null when it runs past the PCM. */
    static double[] symbolPowers(short[] pcm, int offset) {
        if (pcm == null || offset < 0 || pcm.length < offset + SYMBOL_SAMPLES) return null;
        double[] power = new double[TONES.length];
        for (int i = 0; i < TONES.length; i++) {
            power[i] = tonePower(pcm, offset, SYMBOL_SAMPLES, RATE, TONES[i]);
        }
        return power;
    }

    /**
     * One symbol from a window, searching {@code searchMs} either side for the
     * cleanest contrast. With {@code ratio} greater than one the winner must
     * also beat the runner-up by that factor; a window straddling two tones is
     * then refused rather than decoded a symbol early.
     *
     * @return the tone index, or -1 when nothing clears the test
     */
    static int symbolAt(short[] pcm, int offset, int ratio, int searchMs) {
        int search = searchMs > 0 ? (int) ((long) RATE * searchMs / 1000) : 0;
        int step = search > 0 ? RATE / 1000 : 1;
        int pick = -1;
        double pickContrast = -2, pickBest = 0, pickSecond = 0;
        for (int d = -search; d <= search; d += step) {
            double[] power = symbolPowers(pcm, offset + d);
            if (power == null) continue;
            double best = -1, second = 0;
            int bestIndex = 0;
            for (int i = 0; i < power.length; i++) {
                if (power[i] > best) {
                    second = best;
                    best = power[i];
                    bestIndex = i;
                } else if (power[i] > second) {
                    second = power[i];
                }
            }
            double contrast = (best - second) / (best + second + 1);
            if (contrast > pickContrast) {
                pickContrast = contrast;
                pick = bestIndex;
                pickBest = best;
                pickSecond = second;
            }
        }
        if (pick < 0) return -1;
        if (ratio > 1 && pickBest < pickSecond * ratio) return -1;
        return pick;
    }

    /** A decoded transport body, or the reason it did not decode. */
    static final class Decoded {
        boolean ok;
        String error;
        byte[] bytes;
        int length;
        int symbols;
        int offsetMs;
        double quality;
    }

    private static int readByte(short[] pcm, int at, int searchMs) {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int symbol = symbolAt(pcm, at + i * STRIDE, 0, searchMs);
            if (symbol < 0) return -1;
            value = (value << 2) | symbol;
        }
        return value;
    }

    private static int defaultSearch(int searchMs) {
        return searchMs > 0 ? searchMs : GAP_MS / 2;
    }

    /** Decode one frame starting at {@code start} samples. */
    static Decoded decode(short[] pcm, int start, int searchMs) {
        Decoded out = new Decoded();
        if (pcm == null || pcm.length < 1) {
            out.error = "short";
            return out;
        }
        int search = defaultSearch(searchMs);
        if (start < 0) start = 0;
        for (int i = 0; i < PREAMBLE.length; i++) {
            int symbol = symbolAt(pcm, start + i * STRIDE, 0, search);
            if (symbol < 0 || symbol != PREAMBLE[i]) {
                out.error = "preamble";
                return out;
            }
        }
        int pos = start + PREAMBLE.length * STRIDE;
        int len = readByte(pcm, pos, search);
        if (len < 0 || len > 64) {
            out.error = "length";
            return out;
        }
        pos += 4 * STRIDE;
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            int value = readByte(pcm, pos + i * 4 * STRIDE, search);
            if (value < 0) {
                out.error = "short";
                return out;
            }
            bytes[i] = (byte) value;
        }
        out.ok = true;
        out.bytes = bytes;
        out.length = len;
        out.symbols = PREAMBLE.length + 4 * (1 + len);
        return out;
    }

    /** How cleanly every symbol of a frame wins its tone; the scan keeps the best. */
    static double frameQuality(short[] pcm, int offset, int length) {
        if (pcm == null || length <= 0) return 0;
        double worst = -1;
        for (int i = 0; i < 4 * (1 + length); i++) {
            double[] power = symbolPowers(pcm, offset + i * STRIDE);
            if (power == null) continue;
            double best = 0, second = 0;
            for (double p : power) {
                if (p > best) {
                    second = best;
                    best = p;
                } else if (p > second) {
                    second = p;
                }
            }
            double ratio = best / (second + 1);
            if (worst < 0 || ratio < worst) worst = ratio;
        }
        return worst < 0 ? 0 : worst;
    }

    /**
     * Find a burst inside a capture. The recorder starts a little either side of
     * the slot, so walk the first part of the capture at a coarse step, match a
     * preamble whose tones each dominate, decode from there, and keep the frame
     * whose weakest symbol has the cleanest winner.
     */
    static Decoded scan(short[] pcm, int fromMs, int toMs, int stepMs, int ratio, int searchMs) {
        Decoded out = new Decoded();
        if (pcm == null || pcm.length < 1) {
            out.error = "short";
            return out;
        }
        if (fromMs < 0) fromMs = 0;
        if (toMs < fromMs) toMs = fromMs;
        if (stepMs <= 0) stepMs = 1;
        int search = defaultSearch(searchMs);
        int last = pcm.length - STRIDE * PREAMBLE.length;
        if (last < 0) {
            out.error = "short";
            return out;
        }
        Decoded best = null;
        double bestQuality = 0;
        boolean haveBest = false;
        for (int ms = fromMs; ms <= toMs; ms += stepMs) {
            int offset = (int) ((long) RATE * ms / 1000);
            if (offset > last) break;
            boolean match = true;
            for (int i = 0; i < PREAMBLE.length; i++) {
                int symbol = symbolAt(pcm, offset + i * STRIDE, ratio, search);
                if (symbol < 0 || symbol != PREAMBLE[i]) {
                    match = false;
                    break;
                }
            }
            if (!match) continue;
            Decoded decoded = decode(pcm, offset, search);
            if (!decoded.ok) continue;
            double quality = frameQuality(pcm, offset, decoded.length);
            if (!haveBest || quality > bestQuality) {
                decoded.offsetMs = ms;
                decoded.quality = quality;
                best = decoded;
                bestQuality = quality;
                haveBest = true;
            }
        }
        if (best != null) return best;
        out.error = "not found";
        return out;
    }

    // ---- frame -----------------------------------------------------------

    static final class Frame {
        int version = VERSION;
        int flags;
        int type;
        int origin;
        int destination;
        int seq;
        int slot;
        int ttl;
        int replyDelta;
        byte[] payload = new byte[0];
        byte[] originMac = new byte[0];
        byte[] linkMac = new byte[0];
    }

    private static void put16(byte[] out, int at, int value) {
        out[at] = (byte) ((value >> 8) & 0xFF);
        out[at + 1] = (byte) (value & 0xFF);
    }

    private static int u16(byte[] in, int at) {
        return ((in[at] & 0xFF) << 8) | (in[at + 1] & 0xFF);
    }

    /** The header and payload as they travel: the actual ttl and flags. */
    static byte[] wire(Frame f) {
        byte[] payload = f.payload == null ? new byte[0] : f.payload;
        byte[] out = new byte[HDR + payload.length];
        out[0] = (byte) ((VERSION << 4) | (f.flags & 0x0F));
        out[1] = (byte) f.type;
        put16(out, 2, f.origin);
        put16(out, 4, f.destination);
        put16(out, 6, f.seq);
        put16(out, 8, f.slot);
        out[10] = (byte) f.ttl;
        out[11] = (byte) f.replyDelta;
        out[12] = (byte) payload.length;
        System.arraycopy(payload, 0, out, HDR, payload.length);
        return out;
    }

    /** The header the origin signs: ttl zeroed, the RELAYED bit masked off. */
    static byte[] canonical(Frame f) {
        byte[] payload = f.payload == null ? new byte[0] : f.payload;
        int flags = (f.flags & 0x0F) & ~FLAG_RELAYED;
        byte[] out = new byte[HDR + payload.length];
        out[0] = (byte) ((VERSION << 4) | (flags & 0x0F));
        out[1] = (byte) f.type;
        put16(out, 2, f.origin);
        put16(out, 4, f.destination);
        put16(out, 6, f.seq);
        put16(out, 8, f.slot);
        out[10] = 0;
        out[11] = (byte) f.replyDelta;
        out[12] = (byte) payload.length;
        System.arraycopy(payload, 0, out, HDR, payload.length);
        return out;
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        if (key == null || key.length == 0) return new byte[0];
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data == null ? new byte[0] : data);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private static byte[] first(byte[] bytes, int n) {
        if (bytes == null || bytes.length < n) return new byte[0];
        return Arrays.copyOf(bytes, n);
    }

    /** The origin tag: HMAC-SHA256 over the canonical frame, first four bytes. */
    static byte[] frameTag(byte[] key, Frame f) {
        return first(hmac(key, canonical(f)), MAC);
    }

    /** A relay's link tag covers this hop's wire header and the origin tag. */
    static byte[] linkTag(byte[] key, Frame f) {
        byte[] origin = f.originMac == null ? new byte[0] : f.originMac;
        byte[] data = new byte[wire(f).length + origin.length];
        System.arraycopy(wire(f), 0, data, 0, wire(f).length);
        System.arraycopy(origin, 0, data, wire(f).length, origin.length);
        return first(hmac(key, data), LINK_MAC);
    }

    /** The bytes on the wire: header, payload, origin tag, and a link tag if relayed. */
    static byte[] encode(Frame f) {
        if (f == null) return null;
        byte[] payload = f.payload == null ? new byte[0] : f.payload;
        if (payload.length > MAX_PAYLOAD) return null;
        if (f.originMac == null || f.originMac.length != MAC) return null;
        byte[] wire = wire(f);
        byte[] out;
        if ((f.flags & FLAG_RELAYED) != 0) {
            if (f.linkMac == null || f.linkMac.length != LINK_MAC) return null;
            out = new byte[wire.length + MAC + LINK_MAC];
            System.arraycopy(wire, 0, out, 0, wire.length);
            System.arraycopy(f.originMac, 0, out, wire.length, MAC);
            System.arraycopy(f.linkMac, 0, out, wire.length + MAC, LINK_MAC);
        } else {
            out = new byte[wire.length + MAC];
            System.arraycopy(wire, 0, out, 0, wire.length);
            System.arraycopy(f.originMac, 0, out, wire.length, MAC);
        }
        return out;
    }

    /** Parse frame bytes, or null for a short, wrong-version or over-long frame. */
    static Frame decodeFrame(byte[] bytes) {
        if (bytes == null || bytes.length < HDR + MAC) return null;
        int vf = bytes[0] & 0xFF;
        int version = (vf >> 4) & 0x0F;
        int flags = vf & 0x0F;
        if (version != VERSION) return null;
        int len = bytes[12] & 0xFF;
        if (len > MAX_PAYLOAD) return null;
        int need = HDR + len + MAC + (((flags & FLAG_RELAYED) != 0) ? LINK_MAC : 0);
        if (bytes.length < need) return null;
        Frame f = new Frame();
        f.version = version;
        f.flags = flags;
        f.type = bytes[1] & 0xFF;
        f.origin = u16(bytes, 2);
        f.destination = u16(bytes, 4);
        f.seq = u16(bytes, 6);
        f.slot = u16(bytes, 8);
        f.ttl = bytes[10] & 0xFF;
        f.replyDelta = bytes[11] & 0xFF;
        f.payload = Arrays.copyOfRange(bytes, HDR, HDR + len);
        f.originMac = Arrays.copyOfRange(bytes, HDR + len, HDR + len + MAC);
        f.linkMac = ((flags & FLAG_RELAYED) != 0)
                ? Arrays.copyOfRange(bytes, HDR + len + MAC, HDR + len + MAC + LINK_MAC)
                : new byte[0];
        return f;
    }

    /** Verify the origin tag, and the link tag too when the RELAYED bit is set. */
    static boolean verify(byte[] key, Frame f) {
        if (key == null || key.length == 0 || f == null) return false;
        byte[] origin = frameTag(key, f);
        if (origin.length != MAC || f.originMac == null || f.originMac.length != MAC) return false;
        if (!MessageDigest.isEqual(origin, f.originMac)) return false;
        if ((f.flags & FLAG_RELAYED) != 0) {
            byte[] link = linkTag(key, f);
            if (link.length != LINK_MAC || f.linkMac == null || f.linkMac.length != LINK_MAC) return false;
            if (!MessageDigest.isEqual(link, f.linkMac)) return false;
        }
        return true;
    }

    /** Turn a frame into the same message one hop on; the origin tag is untouched. */
    static Frame relay(byte[] key, Frame f) {
        if (key == null || key.length == 0 || f == null) return null;
        if ((f.flags & 0x02) == 0 || f.ttl <= 1) return null;
        Frame next = new Frame();
        next.version = f.version;
        next.flags = f.flags | FLAG_RELAYED;
        next.type = f.type;
        next.origin = f.origin;
        next.destination = f.destination;
        next.seq = f.seq;
        next.slot = f.slot;
        next.ttl = f.ttl - 1;
        next.replyDelta = f.replyDelta;
        next.payload = f.payload;
        next.originMac = f.originMac;
        next.linkMac = linkTag(key, next);
        return next;
    }

    /**
     * Derive the house chirp key the way the host does: HMAC-SHA256 of
     * {@code jawnos/chirp/v1} keyed by the house secret, all 32 bytes.
     */
    static byte[] deriveKey(byte[] houseSecret) {
        if (houseSecret == null || houseSecret.length == 0) return new byte[0];
        return hmac(houseSecret, "jawnos/chirp/v1".getBytes(StandardCharsets.UTF_8));
    }

    // ---- payload and neighbour ------------------------------------------

    /** Absolved distance from the current slot to {@code slot} on the 16-bit ring. */
    static long slotDistance(int slot, long nowMs) {
        long nowSlot = (nowMs / SLOT_MS) & 0xFFFF;
        return Math.abs(((slot - nowSlot + 32768) & 0xFFFF) - 32768);
    }

    static final class Presence {
        int rating;
        int confidence;
        int roles;
        int state;
        boolean hasHello;
    }

    /** Parse a presence payload: rating, confidence, then an optional hello. */
    static Presence presence(byte[] payload) {
        if (payload == null || payload.length < 2) return null;
        Presence p = new Presence();
        p.rating = payload[0] & 0xFF;
        p.confidence = payload[1] & 0xFF;
        if (payload.length >= 5) {
            p.roles = ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
            p.state = payload[4] & 0xFF;
            p.hasHello = true;
        }
        return p;
    }

    static final class Neighbour {
        int origin;
        int roles;
        int state;
        int slot;
        long heardAt;
        long until;
        long directUntil;
        boolean relayed;
        double quality;
    }

    private static int helloRoles(byte[] payload) {
        return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
    }

    /**
     * The row a verified frame would write. A direct frame refreshes the
     * proximity lease; a relayed frame proves membership but not distance, so
     * it refreshes only the heard lease and never makes a sender look near.
     */
    static Neighbour neighbour(Frame f, byte[] key, long nowMs, long leaseMs, double quality) {
        if (f == null || !verify(key, f)) return null;
        int roles = 0;
        int state = 0;
        if (f.type == TYPE_PRESENCE) {
            Presence p = presence(f.payload);
            if (p != null && p.hasHello) {
                roles = p.roles;
                state = p.state;
            }
        } else if (f.type == TYPE_HELLO) {
            if (f.payload != null && f.payload.length >= 3) {
                roles = helloRoles(f.payload);
                state = f.payload[2] & 0xFF;
            }
        }
        boolean relayed = (f.flags & FLAG_RELAYED) != 0;
        // The slot is the rendezvous, not the wall clock: only a direct frame
        // within the direct window is evidence the sender is here now. A stale
        // direct frame is still a member, like a relayed one, but never near.
        boolean fresh = slotDistance(f.slot, nowMs) <= DIRECT_WINDOW;
        Neighbour n = new Neighbour();
        n.origin = f.origin;
        n.roles = roles;
        n.state = state;
        n.slot = f.slot;
        n.heardAt = nowMs;
        n.until = nowMs + leaseMs;
        n.directUntil = (!relayed && fresh) ? nowMs + leaseMs : 0;
        n.relayed = relayed;
        n.quality = quality;
        return n;
    }
}
