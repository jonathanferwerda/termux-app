package com.jawnos.app;

import java.util.List;

/**
 * The transitions in one ActivityTransitionResult broadcast, encoded for the
 * house.
 *
 * Play Services may deliver several events together: a walk ending and still
 * beginning, for example, arrive in one result. The receiver keeps the whole
 * burst in the order it was delivered, so the house can apply every transition
 * instead of losing all but the last. The encoding is plain Java on purpose:
 * scripts/t/sensors.t compiles and tests this class on a JVM, with no device.
 */
final class JawnActivityBurst {

    private JawnActivityBurst() {}

    /** One transition, free of Play Services types so a JVM test can build it. */
    static final class Event {
        final String type;
        final String transition;
        final long at;
        final long elapsedNs;

        Event(String type, String transition, long at, long elapsedNs) {
            this.type = type == null ? "" : type;
            this.transition = transition == null ? "" : transition;
            this.at = at;
            this.elapsedNs = elapsedNs;
        }
    }

    /** The burst as a JSON array string; the order is the order to apply. */
    static String encode(List<Event> events) {
        if (events == null || events.isEmpty()) return "[]";
        StringBuilder out = new StringBuilder(events.size() * 96 + 2);
        out.append('[');
        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            if (event == null) continue;
            if (out.length() > 1) out.append(',');
            out.append('{')
                .append("\"type\":\"").append(escape(event.type)).append("\",")
                .append("\"transition\":\"").append(escape(event.transition)).append("\",")
                .append("\"at\":").append(event.at).append(',')
                .append("\"elapsed_ns\":").append(event.elapsedNs)
                .append('}');
        }
        out.append(']');
        return out.toString();
    }

    /**
     * A stable identity for one broadcast. The receive time is the same for
     * every event in the burst, so the size and the first/last elapsed stamps
     * tell one broadcast from the next; the house applies it exactly once.
     */
    static String id(List<Event> events) {
        if (events == null || events.isEmpty()) return "";
        Event first = events.get(0);
        Event last = events.get(events.size() - 1);
        return (first == null ? 0 : first.at) + ":"
            + (first == null ? 0 : first.elapsedNs) + ":"
            + (last == null ? 0 : last.elapsedNs) + ":"
            + events.size();
    }

    private static String escape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        return out.toString();
    }
}
