package com.skytones.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides what counts as a strange signal. Plain Java, called about once a second.
 *
 * A phone's receiver only recognises known navigation codes, so "strange" means a navigation signal
 * that real satellites could not produce, or signs that something nearby is drowning them out.
 */
final class Watcher {

    static final class Sat {
        int system, id;         // Android's GnssStatus constellation number and satellite number
        double azimuth, elevation, strength;
        double rate = Double.NaN;   // raw distance change in m/s, NaN if unknown
        boolean used;
    }

    static final class Alert {
        final String kind, title, text;

        Alert(String kind, String title, String text) {
            this.kind = kind;
            this.title = title;
            this.text = text;
        }
    }

    static final String[] SYSTEMS = {"Unknown", "GPS", "SBAS", "GLONASS", "QZSS", "BeiDou", "Galileo", "NavIC"};

    // Limits. Loosen or tighten here.
    static final double TOO_STRONG = 58;        // dB-Hz; open-sky signals normally stay under about 55
    static final double TOO_FAST = 1300;        // m/s along the line of sight; real ones stay under about 950
    static final double BELOW_HORIZON = -3;     // degrees
    static final double SAME_SPREAD = 1.0;      // dB; a real sky varies far more than this
    static final double GAIN_DROP = 6, STRENGTH_DROP = 6;   // dB
    static final long REPEAT_AFTER = 30 * 60_000L;          // same alert at most every 30 minutes

    private final Map<String, Long> since = new HashMap<>();    // condition -> when it began
    private final Map<String, Long> lastSent = new HashMap<>();
    private final Set<String> active = new HashSet<>();
    private double usualGain = Double.NaN, usualStrength = Double.NaN;
    private int learned;

    /** @param drift the phone's clock drift in m/s, gain the receiver's automatic gain in dB; NaN if not reported */
    List<Alert> check(long now, List<Sat> sats, double drift, double gain) {
        List<Alert> out = new ArrayList<>();
        active.clear();

        List<Sat> heard = new ArrayList<>();
        for (Sat s : sats) if (s.strength > 0) heard.add(s);

        // Some phones report clock drift badly. Trust speeds only if they balance out around zero, as a real sky does.
        double[] speeds = heard.stream().filter(s -> !Double.isNaN(s.rate)).mapToDouble(s -> s.rate - drift).toArray();
        boolean speedsOk = !Double.isNaN(drift) && speeds.length >= 6 && Math.abs(median(speeds)) < 250;

        for (Sat s : heard) {
            String who = name(s), key = s.system + "-" + s.id;
            if (s.strength >= TOO_STRONG && held("strong" + key, now, 5))
                send(out, now, "strong" + key, "strong", "Signal far too strong: " + who, String.format(
                        "%s measured %.0f dB-Hz. Real satellites normally stay under about 55, so the source may be a transmitter on the ground nearby.", who, s.strength));
            if (s.strength >= 25 && !known(s) && held("unknown" + key, now, 20))
                send(out, now, "unknown" + key, "unknown", "Unlisted satellite: " + who,
                        who + " isn't a satellite number this app knows. It could be newly launched, a test signal, or a fake.");
            if (s.strength >= 30 && s.elevation < BELOW_HORIZON && held("below" + key, now, 20))
                send(out, now, "below" + key, "below", "Signal from below the horizon: " + who, String.format(
                        "%s should be %.0f° below the horizon, but its signal is clear (%.0f dB-Hz). It may be a fake or a long-distance reflection.", who, -s.elevation, s.strength));
            if (speedsOk && !Double.isNaN(s.rate) && Math.abs(s.rate - drift) > TOO_FAST && held("fast" + key, now, 10))
                send(out, now, "fast" + key, "fast", "Impossible speed: " + who, String.format(
                        "%s appears to move at %.0f m/s towards or away from you. Real ones stay under about 950.", who, Math.abs(s.rate - drift)));
        }

        // Fake signals from one transmitter tend to arrive equally strong; real ones differ with height in the sky.
        Map<Integer, double[]> perSystem = new HashMap<>();     // system -> {count, sum, sum of squares}
        for (Sat s : heard) if (s.used) {
            double[] a = perSystem.computeIfAbsent(s.system, k -> new double[3]);
            a[0]++; a[1] += s.strength; a[2] += s.strength * s.strength;
        }
        for (Map.Entry<Integer, double[]> e : perSystem.entrySet()) {
            double n = e.getValue()[0], mean = e.getValue()[1] / n, spread = Math.sqrt(Math.max(0, e.getValue()[2] / n - mean * mean));
            if (n >= 6 && mean > 30 && spread < SAME_SPREAD && held("same" + e.getKey(), now, 30))
                send(out, now, "same" + e.getKey(), "same", "Signals suspiciously alike: " + SYSTEMS[e.getKey()], String.format(
                        "%.0f %s satellites all measure close to %.0f dB-Hz. In a real sky they differ, so one transmitter may be faking them.", n, SYSTEMS[e.getKey()], mean));
        }

        // Jamming: signals weaken while the receiver turns its gain down because of extra radio power.
        // Walking indoors also weakens signals, but does not push the gain down, so both are required.
        if (!Double.isNaN(gain) && heard.size() >= 4) {
            double strength = median(heard.stream().mapToDouble(s -> s.strength).toArray());
            boolean jam = learned >= 60 && usualGain - gain >= GAIN_DROP && usualStrength - strength >= STRENGTH_DROP;
            if (jam) {
                if (held("jam", now, 10))
                    send(out, now, "jam", "jam", "Possible radio interference", String.format(
                            "Satellite signals dropped by %.0f dB while background radio noise rose. Something nearby may be jamming them.", usualStrength - strength));
            } else {
                double k = learned < 60 ? 1.0 / (learned + 1) : 0.01;       // slow average of what is normal here
                usualGain = learned == 0 ? gain : usualGain + k * (gain - usualGain);
                usualStrength = learned == 0 ? strength : usualStrength + k * (strength - usualStrength);
                learned++;
            }
        }

        since.keySet().retainAll(active);
        return out;
    }

    /** Two good fixes in a row that no vehicle could connect. Returns null if the move is ordinary. */
    Alert moved(long now, double metres, double seconds) {
        if (seconds <= 0 || seconds > 30 || metres < 2000 || metres / seconds < 400) return null;
        List<Alert> out = new ArrayList<>();
        send(out, now, "jump", "jump", "Your position jumped", String.format(
                "Your phone's position moved %.0f km in %.0f seconds. False satellite signals can cause this.", metres / 1000, seconds));
        return out.isEmpty() ? null : out.get(0);
    }

    static String name(Sat s) {
        return SYSTEMS[s.system >= 0 && s.system < SYSTEMS.length ? s.system : 0] + " " + s.id;
    }

    private static boolean known(Sat s) {
        int n = s.id;
        switch (s.system) {
            case 1: return n >= 1 && n <= 32;
            case 2: return n >= 120 && n <= 158 || n >= 183 && n <= 192;
            case 3: return n >= 1 && n <= 30 || n >= 93 && n <= 106;
            case 4: return n >= 183 && n <= 212;
            case 5: return n >= 1 && n <= 63;
            case 6: return n >= 1 && n <= 36;
            case 7: return n >= 1 && n <= 14;
            default: return false;
        }
    }

    private boolean held(String key, long now, int seconds) {
        active.add(key);
        Long t = since.putIfAbsent(key, now);
        return t != null && now - t >= seconds * 1000L;
    }

    private void send(List<Alert> out, long now, String key, String kind, String title, String text) {
        Long last = lastSent.get(key);
        if (last != null && now - last < REPEAT_AFTER) return;
        lastSent.put(key, now);
        out.add(new Alert(kind, title, text));
    }

    private static double median(double[] a) {
        if (a.length == 0) return Double.NaN;
        Arrays.sort(a);
        return (a[(a.length - 1) / 2] + a[a.length / 2]) / 2;
    }
}
