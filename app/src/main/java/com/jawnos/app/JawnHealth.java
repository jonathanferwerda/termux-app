package com.jawnos.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.permission.HealthPermission;
import androidx.health.connect.client.records.DistanceRecord;
import androidx.health.connect.client.records.HeartRateRecord;
import androidx.health.connect.client.records.Record;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord;
import androidx.health.connect.client.request.ReadRecordsRequest;
import androidx.health.connect.client.response.ReadRecordsResponse;
import androidx.health.connect.client.time.TimeRangeFilter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The OS's own health ledger, through Health Connect.
 *
 * Steps, heart rate, sleep, distance and total calories are things the phone
 * (or a watch) already counts; inferring them from raw sensors guesses at what
 * the platform knows. This class only reads, and only the five record types
 * the house asks for. Health Connect is built into Android 14+; an older
 * device needs the Health Connect app, so every entry point answers
 * {@code available:false} rather than assuming it.
 *
 * Health values are never logged: a failure is reported as a status string,
 * and a reply carries only the rows the caller asked for.
 */
public final class JawnHealth {

    public static final String PREFS = "jawn_health";
    public static final String KEY_GRANTED = "granted_permissions";

    private static final int DEFAULT_DAYS = 7;
    private static final int DEFAULT_LIMIT = 500;
    private static final int MAX_DAYS = 30;
    private static final int MAX_LIMIT = 5000;

    private JawnHealth() {}

    /** available / update_required / unavailable, with the raw SDK status code. */
    public static JSONObject sdkStatus(Context context) {
        JSONObject out = new JSONObject();
        int status = statusCode(context);
        try {
            out.put("available", status == HealthConnectClient.SDK_AVAILABLE);
            out.put("status", statusName(status));
            out.put("status_code", status);
        } catch (Throwable ignored) {}
        return out;
    }

    public static boolean isAvailable(Context context) {
        return statusCode(context) == HealthConnectClient.SDK_AVAILABLE;
    }

    private static int statusCode(Context context) {
        try {
            return HealthConnectClient.getSdkStatus(context.getApplicationContext());
        } catch (Throwable ignored) {
            return HealthConnectClient.SDK_UNAVAILABLE;
        }
    }

    private static String statusName(int status) {
        if (status == HealthConnectClient.SDK_AVAILABLE) return "available";
        if (status == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED) return "update_required";
        return "unavailable";
    }

    /** The read grants behind the five records this bridge reads. */
    public static Set<String> permissions() {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        out.add(HealthPermission.getReadPermission(kclass(StepsRecord.class)));
        out.add(HealthPermission.getReadPermission(kclass(HeartRateRecord.class)));
        out.add(HealthPermission.getReadPermission(kclass(SleepSessionRecord.class)));
        out.add(HealthPermission.getReadPermission(kclass(DistanceRecord.class)));
        out.add(HealthPermission.getReadPermission(kclass(TotalCaloriesBurnedRecord.class)));
        return out;
    }

    /** The required grants plus the ones currently held (empty when unavailable). */
    public static JSONObject permissions(Context context) {
        JSONObject out = new JSONObject();
        boolean available = isAvailable(context);
        try {
            out.put("available", available);
            out.put("permissions", strings(permissions()));
            out.put("granted", available ? strings(granted(context)) : new JSONArray());
        } catch (Throwable ignored) {}
        return out;
    }

    /** Ask Health Connect for the read grants already held. */
    static Set<String> granted(Context context) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (!isAvailable(context)) return out;
        try {
            HealthConnectClient client = HealthConnectClient.getOrCreate(context.getApplicationContext());
            Set<String> held = grantedBlocking(client);
            if (held != null) out.addAll(held);
        } catch (Throwable ignored) {}
        return out;
    }

    private static Set<String> grantedBlocking(HealthConnectClient client) throws InterruptedException {
        return kotlinx.coroutines.BuildersKt.runBlocking(
            kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
            (scope, cont) -> client.getPermissionController().getGrantedPermissions(cont));
    }

    /**
     * Read one record type for the last {@code days} days.
     * args: {@code {type:"steps|heart_rate|sleep|distance|calories", days?:7, limit?:500}}.
     * Rows are compact arrays: {@code [start_ms, end_ms, value]}; a heart-rate
     * row's third element is its own {@code [[time_ms, bpm], ...]} array.
     */
    public static JSONObject read(Context context, JSONObject args) {
        JSONObject out = new JSONObject();
        String type = args == null ? "steps" : args.optString("type", "steps").trim().toLowerCase(Locale.ROOT);
        try {
            int status = statusCode(context);
            if (status != HealthConnectClient.SDK_AVAILABLE) {
                out.put("available", false);
                out.put("status", statusName(status));
                out.put("error", status == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
                    ? "update_required" : "unavailable");
                out.put("type", type);
                return out;
            }
            out.put("available", true);
            if (recordClass(type) == null) {
                out.put("error", "unknown_type");
                out.put("types", new JSONArray(new String[] {"steps", "heart_rate", "sleep", "distance", "calories"}));
                return out;
            }
            out.put("type", type);

            String required = HealthPermission.getReadPermission(recordKClass(type));
            Set<String> held = granted(context);
            if (!held.contains(required)) {
                out.put("error", "permission_denied");
                out.put("permissions", strings(permissions()));
                out.put("missing", new JSONArray(new String[] {required}));
                return out;
            }

            int days = clamp(args == null ? DEFAULT_DAYS : args.optInt("days", DEFAULT_DAYS), 1, MAX_DAYS);
            int limit = clamp(args == null ? DEFAULT_LIMIT : args.optInt("limit", DEFAULT_LIMIT), 1, MAX_LIMIT);
            out.put("days", days);
            out.put("limit", limit);

            HealthConnectClient client = HealthConnectClient.getOrCreate(context.getApplicationContext());
            Instant end = Instant.now();
            Instant start = end.minus(days, ChronoUnit.DAYS);
            TimeRangeFilter range = TimeRangeFilter.between(start, end);
            ReadRecordsResponse response = readBlocking(client, buildRequest(type, range, limit));
            JSONArray rows = compact(type, response);
            out.put("from", start.toEpochMilli());
            out.put("to", end.toEpochMilli());
            out.put("count", rows.length());
            out.put("records", rows);
        } catch (SecurityException denied) {
            try {
                out.put("available", true);
                out.put("type", type);
                out.put("error", "permission_denied");
                out.put("permissions", strings(permissions()));
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try {
                out.put("error", "read_failed");
                // A status only: never a record value or a data origin.
                out.put("message", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Open Health Connect's settings (permissions, connected apps). */
    public static JSONObject openSettings(Context context) {
        JSONObject out = new JSONObject();
        try {
            Intent intent = new Intent(HealthConnectClient.Companion.getHealthConnectSettingsAction());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            out.put("opened", true);
        } catch (Throwable t) {
            try {
                out.put("opened", false);
                out.put("error", isAvailable(context) ? "not_found" : "unavailable");
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Keep what the permission screen just granted, for health.permissions. */
    public static void recordGrant(Context context, Set<String> granted) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.edit().putString(KEY_GRANTED, strings(granted).toString()).apply();
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ReadRecordsResponse readBlocking(HealthConnectClient client, ReadRecordsRequest request)
            throws InterruptedException {
        return kotlinx.coroutines.BuildersKt.runBlocking(
            kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
            (scope, cont) -> client.readRecords(request, cont));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static ReadRecordsRequest buildRequest(String type, TimeRangeFilter range, int limit) {
        return new ReadRecordsRequest(
            recordKClass(type),
            range,
            Collections.emptySet(),
            true,
            limit,
            null,
            ReadRecordsRequest.DEDUPLICATION_STRATEGY_ENABLED_DEFAULT);
    }

    private static Class<? extends Record> recordClass(String type) {
        switch (type) {
            case "steps": return StepsRecord.class;
            case "heart_rate": return HeartRateRecord.class;
            case "sleep": return SleepSessionRecord.class;
            case "distance": return DistanceRecord.class;
            case "calories": return TotalCaloriesBurnedRecord.class;
            default: return null;
        }
    }

    private static kotlin.reflect.KClass<? extends Record> recordKClass(String type) {
        return kclass(recordClass(type));
    }

    private static kotlin.reflect.KClass<? extends Record> kclass(Class<? extends Record> type) {
        return kotlin.jvm.JvmClassMappingKt.getKotlinClass(type);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static JSONArray compact(String type, ReadRecordsResponse response) {
        JSONArray out = new JSONArray();
        if (response == null) return out;
        List<?> records = response.getRecords();
        if (records == null) return out;
        for (Object raw : records) {
            if (raw == null) continue;
            JSONArray row = new JSONArray();
            try {
                if ("steps".equals(type)) {
                    StepsRecord r = (StepsRecord) raw;
                    row.put(r.getStartTime().toEpochMilli());
                    row.put(r.getEndTime().toEpochMilli());
                    row.put(r.getCount());
                }
                else if ("heart_rate".equals(type)) {
                    HeartRateRecord r = (HeartRateRecord) raw;
                    row.put(r.getStartTime().toEpochMilli());
                    row.put(r.getEndTime().toEpochMilli());
                    JSONArray samples = new JSONArray();
                    for (HeartRateRecord.Sample sample : r.getSamples()) {
                        JSONArray one = new JSONArray();
                        one.put(sample.getTime().toEpochMilli());
                        one.put(sample.getBeatsPerMinute());
                        samples.put(one);
                    }
                    row.put(samples);
                }
                else if ("sleep".equals(type)) {
                    SleepSessionRecord r = (SleepSessionRecord) raw;
                    row.put(r.getStartTime().toEpochMilli());
                    row.put(r.getEndTime().toEpochMilli());
                    long minutes = Duration.between(r.getStartTime(), r.getEndTime()).toMinutes();
                    row.put(minutes < 0L ? 0L : minutes);
                }
                else if ("distance".equals(type)) {
                    DistanceRecord r = (DistanceRecord) raw;
                    row.put(r.getStartTime().toEpochMilli());
                    row.put(r.getEndTime().toEpochMilli());
                    row.put(round(r.getDistance().getMeters()));
                }
                else if ("calories".equals(type)) {
                    TotalCaloriesBurnedRecord r = (TotalCaloriesBurnedRecord) raw;
                    row.put(r.getStartTime().toEpochMilli());
                    row.put(r.getEndTime().toEpochMilli());
                    row.put(round(r.getEnergy().getKilocalories()));
                }
                else {
                    continue;
                }
                out.put(row);
            } catch (Throwable ignored) {
                // A malformed row is skipped; it never becomes a crash.
            }
        }
        return out;
    }

    private static double round(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return 0.0;
        return Math.round(value * 100.0) / 100.0;
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    private static JSONArray strings(Set<String> values) {
        JSONArray out = new JSONArray();
        if (values == null) return out;
        for (String value : values) {
            if (value != null) out.put(value);
        }
        return out;
    }
}
