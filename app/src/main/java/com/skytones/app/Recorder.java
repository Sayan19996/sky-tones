package com.skytones.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Overnight recording for the sky picture. Every 30 seconds it writes where each satellite is and how
 * strong its signal is, including silent ones: those are the blocked parts of the sky.
 * Your position is not recorded.
 */
final class Recorder {

    static final long EVERY = 30_000, LONGEST = 10 * 3_600_000L;

    private static Writer out;
    private static long startedAt, startedClock, lastClock;

    private Recorder() { }

    private static File folder(Context c) {
        return new File(c.getFilesDir(), "pictures");
    }

    static synchronized boolean live() {
        return out != null;
    }

    static synchronized void start(Context c, long clock) {
        if (out != null) return;
        startedAt = System.currentTimeMillis();
        startedClock = clock;
        lastClock = clock - EVERY;
        try {
            Files.createDirectories(folder(c).toPath());
            out = new FileWriter(new File(folder(c), startedAt + ".csv"));
            out.write("seconds,system,id,compass,height,strength\n");
            out.flush();
        } catch (IOException e) {
            Log.e("SkyTones", "Could not start recording", e);
            out = null;
        }
    }

    /** Returns true when the recording has reached its longest time. */
    static synchronized boolean add(long clock, List<Watcher.Sat> sats) {
        if (out == null || clock - lastClock < EVERY) return false;
        lastClock = clock;
        try {
            for (Watcher.Sat s : sats) {
                if (s.azimuth == 0 && s.elevation == 0 || s.elevation < 0) continue;     // position unknown or below the horizon
                out.write(String.format(Locale.ROOT, "%d,%d,%d,%.0f,%.0f,%.0f\n",
                        (clock - startedClock) / 1000, s.system, s.id, s.azimuth, s.elevation, s.strength));
            }
            out.flush();    // nothing is lost if the phone stops the app
        } catch (IOException e) {
            Log.e("SkyTones", "Could not write the recording", e);
        }
        return clock - startedClock >= LONGEST;
    }

    /** Ends the recording and puts a copy of the readings in Download/Sky Tones. */
    static synchronized void finish(Context c) {
        if (out == null) return;
        try {
            out.close();
            AlertStore.toDownloads(c, "sky-picture-" + new SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.ROOT).format(new Date(startedAt)) + ".csv",
                    "text/csv", Files.readAllBytes(new File(folder(c), startedAt + ".csv").toPath()));
        } catch (IOException e) {
            Log.e("SkyTones", "Could not finish the recording", e);
        }
        out = null;
    }

    /** All recordings, newest first: [{"at": start time, "live": still recording}]. */
    static synchronized String list(Context c) {
        String[] names = folder(c).list();
        if (names == null) return "[]";
        Arrays.sort(names);
        StringBuilder b = new StringBuilder("[");
        for (int i = names.length - 1; i >= 0; i--) {
            String at = names[i].replace(".csv", "");
            if (!at.matches("\\d+")) continue;
            if (b.length() > 1) b.append(',');
            b.append("{\"at\":").append(at).append(",\"live\":").append(out != null && at.equals("" + startedAt)).append('}');
        }
        return b.append(']').toString();
    }

    static synchronized String data(Context c, String at) {
        if (!at.matches("\\d+")) return "";
        try {
            return new String(Files.readAllBytes(new File(folder(c), at + ".csv").toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static synchronized void delete(Context c, String at) {
        if (at.matches("\\d+") && !(out != null && at.equals("" + startedAt)) && !new File(folder(c), at + ".csv").delete())
            Log.i("SkyTones", "Nothing to delete");
    }
}
