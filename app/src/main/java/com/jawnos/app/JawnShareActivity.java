package com.jawnos.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.provider.OpenableColumns;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Android share target for Budget: a shared statement (PDF, CSV, plain text,
 * or recording) is copied into the manager-visible
 * getFilesDir()/home/.jawn/share_inbox and the Budget app is opened. The
 * translucent theme keeps the hand-off from flashing a window.
 */
public class JawnShareActivity extends Activity {

    private static final String STAGE_DIR = "home/.jawn/share_inbox";
    private static final long MAX_FILE_BYTES = 200L * 1024L * 1024L;
    private static final int MAX_TEXT_BYTES = 1024 * 1024;
    private static final int MAX_FILES = 5;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                String error = importShare(intent, app);
                final String message = error;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (message != null) {
                            Toast.makeText(JawnShareActivity.this, message,
                                    Toast.LENGTH_SHORT).show();
                            finish();
                            return;
                        }
                        Intent next = new Intent(JawnShareActivity.this,
                                JawnAppActivity.class);
                        next.putExtra(JawnAppActivity.EXTRA_APP, "budget");
                        startActivity(next);
                        finish();
                    }
                });
            }
        }, "jawn-share").start();
    }

    /** Returns null on success or a short sentence for the toast. */
    private String importShare(Intent intent, Context app) {
        try {
            List<Uri> uris = streamUris(intent);
            File dir = new File(app.getFilesDir(), STAGE_DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                JawnLog.append("share: could not create " + dir);
                return "Could not stage the shared file";
            }
            long now = System.currentTimeMillis();
            int saved = 0;
            int limit = Math.min(uris.size(), MAX_FILES);
            String lastError = null;
            for (int i = 0; i < limit; i++) {
                Uri uri = uris.get(i);
                if (uri == null) continue;
                try {
                    String name = safeName(displayName(uri, intent.getType()), intent.getType());
                    String prefix = now + (i == 0 ? "" : "-" + i) + "-";
                    File outFile = new File(dir, prefix + name);
                    copyUri(app.getContentResolver(), uri, outFile);
                    saved++;
                } catch (Throwable t) {
                    lastError = "Could not import " + (uris.size() > 1 ? "all files" : "the file");
                    JawnLog.append("share: " + uri + " failed: " + t);
                }
            }
            if (!uris.isEmpty()) {
                if (saved == 0) return lastError == null
                        ? "Could not read the shared file" : lastError;
                return null;
            }
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null && !text.trim().isEmpty()) {
                File outFile = new File(dir, now + "-share.txt");
                writeText(outFile, text);
                return null;
            }
            return "Nothing to import";
        } catch (Throwable t) {
            JawnLog.append("share: import failed: " + t);
            return "Could not import the shared file";
        }
    }

    /** Collect EXTRA_STREAM (single or multiple), then ClipData as a fallback. */
    private static List<Uri> streamUris(Intent intent) {
        List<Uri> out = new ArrayList<>();
        String action = intent.getAction();
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Parcelable> list =
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) {
                for (Parcelable item : list) {
                    if (item instanceof Uri) out.add((Uri) item);
                }
            }
        } else {
            Parcelable extra = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (extra instanceof Uri) out.add((Uri) extra);
        }
        if (out.isEmpty()) {
            ClipData clip = intent.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount() && out.size() < MAX_FILES; i++) {
                    Uri uri = clip.getItemAt(i).getUri();
                    if (uri != null) out.add(uri);
                }
            }
        }
        return out;
    }

    private String displayName(Uri uri, String mime) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = c.getString(idx);
                    if (name != null && !name.trim().isEmpty()) return name;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) { try { c.close(); } catch (Throwable ignored) { } }
        }
        try {
            String last = uri.getLastPathSegment();
            if (last != null && !last.trim().isEmpty()) return last;
        } catch (Throwable ignored) { }
        String ext = ".bin";
        if (mime != null) {
            if (mime.contains("pdf")) ext = ".pdf";
            else if (mime.contains("csv") || mime.contains("comma-separated")) ext = ".csv";
            else if (mime.contains("text/plain")) ext = ".txt";
            else if (mime.startsWith("video/")) ext = ".mp4";
        }
        return "share" + ext;
    }

    private static String safeName(String raw, String mime) {
        String safe = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || ".".equals(safe) || "..".equals(safe)) {
            safe = "share";
            if (mime != null && mime.contains("pdf")) safe += ".pdf";
            else if (mime != null && mime.contains("csv")) safe += ".csv";
            else safe += ".bin";
        }
        if (safe.length() > 100) safe = safe.substring(safe.length() - 100);
        return safe;
    }

    private static void copyUri(ContentResolver resolver, Uri uri, File dest)
            throws IOException {
        InputStream in = null;
        OutputStream out = null;
        boolean done = false;
        try {
            in = resolver.openInputStream(uri);
            if (in == null) throw new IOException("cannot open " + uri);
            out = new FileOutputStream(dest);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_FILE_BYTES) {
                    throw new IOException("file larger than 200 MB");
                }
                out.write(buf, 0, n);
            }
            out.flush();
            done = true;
        } finally {
            if (out != null) { try { out.close(); } catch (Throwable ignored) { } }
            if (in != null) { try { in.close(); } catch (Throwable ignored) { } }
            if (!done) { try { dest.delete(); } catch (Throwable ignored) { } }
        }
    }

    private static void writeText(File dest, String text) throws IOException {
        StringBuilder kept = new StringBuilder();
        int used = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0) continue;
            int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (used + size > MAX_TEXT_BYTES) break;
            kept.appendCodePoint(cp);
            used += size;
        }
        byte[] bytes = kept.toString().getBytes("UTF-8");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(dest);
            out.write(bytes);
            out.flush();
        } finally {
            if (out != null) { try { out.close(); } catch (Throwable ignored) { } }
        }
    }
}
