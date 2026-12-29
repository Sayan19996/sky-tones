package com.skytones.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Keeps every strange signal: a list inside the app, plus a readable file each in Download/Sky Tones. */
final class AlertStore {

    private AlertStore() { }

    private static File list(Context c) {
        return new File(c.getFilesDir(), "alerts.jsonl");
    }

    /** @param readings what the receiver saw in the last two minutes */
    static synchronized void save(Context c, Watcher.Alert a, String readings) {
        Date now = new Date();
        String line = "{\"at\":" + now.getTime() + ",\"kind\":" + quote(a.kind) + ",\"title\":" + quote(a.title)
                + ",\"text\":" + quote(a.text) + "}\n";
        try {
            Files.write(list(c).toPath(), line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            Log.e("SkyTones", "Could not save the alert", e);
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;     // older phones keep the in-app list only
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                "signal-" + new SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.ROOT).format(now) + "-" + a.kind + ".txt");
        v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Sky Tones");
        try {
            Uri file = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (file == null) return;
            try (OutputStream out = c.getContentResolver().openOutputStream(file)) {
                if (out != null) out.write((a.title + "\n" + now + "\n\n" + a.text
                        + "\n\nReadings from the two minutes before\n" + readings).getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException e) {
            Log.e("SkyTones", "Could not write to Downloads", e);
        }
    }

    /** All saved alerts as a JSON array, newest first. */
    static synchronized String all(Context c) {
        try {
            if (!list(c).exists()) return "[]";
            List<String> lines = Files.readAllLines(list(c).toPath(), StandardCharsets.UTF_8);
            Collections.reverse(lines);
            return "[" + String.join(",", lines.subList(0, Math.min(500, lines.size()))) + "]";
        } catch (IOException e) {
            Log.e("SkyTones", "Could not read alerts", e);
            return "[]";
        }
    }

    /** Clears the in-app list. Files in Downloads stay. */
    static synchronized void clear(Context c) {
        if (!list(c).delete()) Log.i("SkyTones", "No alerts to clear");
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 32) b.append(String.format("\\u%04x", (int) ch));
            else b.append(ch);
        }
        return b.append('"').toString();
    }
}
