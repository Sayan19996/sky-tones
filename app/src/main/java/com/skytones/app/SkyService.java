package com.skytones.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.GnssAutomaticGainControl;
import android.location.GnssClock;
import android.location.GnssMeasurement;
import android.location.GnssMeasurementRequest;
import android.location.GnssMeasurementsEvent;
import android.location.GnssNavigationMessage;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Listens to the satellite receiver from Start until Stop, also when the app is closed.
 * Feeds the open screen, checks every reading with Watcher, saves strange signals and notifies.
 */
public class SkyService extends Service implements LocationListener {

    /** The open screen, or null. Everything here runs on the main thread. */
    interface Screen {
        void call(String js);
    }

    static final String STOP = "stop", RECORD = "record", OPEN_ALERTS = "alerts", OPEN_PICTURE = "picture";
    private static final String CH_WATCH = "watch", CH_ALERTS = "alerts";

    static Screen screen;
    static boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Watcher watcher = new Watcher();
    private LocationManager location;
    private boolean listening;
    private PowerManager.WakeLock awake;    // held only while recording a sky picture

    /** Newest raw readings: satellite key -> {distance change in m/s, signal strength}. */
    private final Map<Integer, double[]> rates = new HashMap<>();
    private double drift = Double.NaN, gain = Double.NaN;
    private long ratesMs;
    private Location lastFix;

    private final Deque<String> history = new ArrayDeque<>();   // one line per 5 seconds, 2 minutes in all
    private long historyMs;

    // ---- life cycle ----

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        location = (LocationManager) getSystemService(LOCATION_SERVICE);
        channels(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) {
            tell("onState('stopped')");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && RECORD.equals(intent.getAction())) {
            Recorder.start(this, SystemClock.elapsedRealtime());
            if (awake == null) {
                awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SkyTones:picture");
                awake.acquire(Recorder.LONGEST + 60_000);
            }
        }
        boolean picture = Recorder.live();
        Notification n = new Notification.Builder(this, CH_WATCH)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(picture ? "Drawing your sky picture" : "Watching satellite signals")
                .setContentText(picture ? "Leave the phone where it is. Press Stop when you're done." : "You'll be told if something looks strange.")
                .setContentIntent(open(this, picture ? OPEN_PICTURE : null))
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", PendingIntent.getService(this, 1,
                        new Intent(this, SkyService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build())
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, n);
        }
        running = true;
        listen();
        return START_NOT_STICKY;
    }

    @SuppressLint("MissingPermission")  // MainActivity checks before starting this service
    private void listen() {
        if (listening) return;
        listening = true;
        location.registerGnssStatusCallback(statusCallback, main);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Full tracking stops the chip from napping between fixes, so readings stay steady.
            location.registerGnssMeasurementsCallback(
                    new GnssMeasurementRequest.Builder().setFullTracking(true).build(),
                    getMainExecutor(), measurementCallback);
        } else {
            location.registerGnssMeasurementsCallback(measurementCallback, main);
        }
        location.registerGnssNavigationMessageCallback(messageCallback, main);
        location.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
    }

    @Override
    public void onDestroy() {
        running = false;
        Recorder.finish(this);
        if (awake != null && awake.isHeld()) awake.release();
        if (listening) {
            listening = false;
            location.removeUpdates(this);
            location.unregisterGnssStatusCallback(statusCallback);
            location.unregisterGnssMeasurementsCallback(measurementCallback);
            location.unregisterGnssNavigationMessageCallback(messageCallback);
        }
        super.onDestroy();
    }

    private static void tell(String js) {
        if (screen != null) screen.call(js);
    }

    // ---- satellite readings ----

    private static int key(int system, int id) {
        return system * 1000 + id;
    }

    /** Raw measurements: how fast the distance to each satellite is changing, and the receiver's gain. */
    private final GnssMeasurementsEvent.Callback measurementCallback = new GnssMeasurementsEvent.Callback() {
        @Override
        public void onGnssMeasurementsReceived(GnssMeasurementsEvent event) {
            rates.clear();
            double gainSum = 0;
            int gains = 0;
            for (GnssMeasurement m : event.getMeasurements()) {
                if (m.getConstellationType() == GnssStatus.CONSTELLATION_GPS && m.hasAutomaticGainControlLevelDb()
                        && (!m.hasCarrierFrequencyHz() || m.getCarrierFrequencyHz() > 1.5e9f)) {
                    gainSum += m.getAutomaticGainControlLevelDb();
                    gains++;
                }
                double rate = m.getPseudorangeRateMetersPerSecond();
                if (Double.isNaN(rate) || m.getPseudorangeRateUncertaintyMetersPerSecond() > 20) continue;
                int k = key(m.getConstellationType(), m.getSvid());
                double[] old = rates.get(k);    // one satellite can send on two frequencies: keep the stronger
                if (old == null || m.getCn0DbHz() > old[1]) rates.put(k, new double[]{rate, m.getCn0DbHz()});
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                for (GnssAutomaticGainControl g : event.getGnssAutomaticGainControls()) {
                    if (g.getConstellationType() != GnssStatus.CONSTELLATION_GPS || g.getCarrierFrequencyHz() < 1_500_000_000L) continue;
                    gainSum = g.getLevelDb();
                    gains = 1;
                    break;
                }
            }
            gain = gains == 0 ? Double.NaN : gainSum / gains;
            GnssClock clock = event.getClock();
            drift = clock.hasDriftNanosPerSecond() ? clock.getDriftNanosPerSecond() * 0.299792458 : Double.NaN;
            ratesMs = SystemClock.elapsedRealtime();
        }
    };

    /** The data a satellite is broadcasting, bit for bit. Many phones never deliver these. */
    private final GnssNavigationMessage.Callback messageCallback = new GnssNavigationMessage.Callback() {
        @Override
        public void onGnssNavigationMessageReceived(GnssNavigationMessage m) {
            if (screen == null) return;
            StringBuilder hex = new StringBuilder();
            for (byte b : m.getData()) hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            tell("onMsg({\"type\":" + m.getType() + ",\"id\":" + m.getSvid() + ",\"sub\":" + m.getSubmessageId()
                    + ",\"msg\":" + m.getMessageId() + ",\"st\":" + m.getStatus() + ",\"data\":\"" + hex + "\"})");
        }
    };

    /** About once a second: where each satellite is and how strong its signal is. */
    private final GnssStatus.Callback statusCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus s) {
            long now = SystemClock.elapsedRealtime();
            boolean fresh = now - ratesMs < 5000;
            Map<Integer, Watcher.Sat> best = new HashMap<>();
            for (int i = 0; i < s.getSatelliteCount(); i++) {
                int k = key(s.getConstellationType(i), s.getSvid(i));
                Watcher.Sat old = best.get(k);
                if (old != null && old.strength >= s.getCn0DbHz(i)) continue;
                Watcher.Sat x = new Watcher.Sat();
                x.system = s.getConstellationType(i);
                x.id = s.getSvid(i);
                x.azimuth = s.getAzimuthDegrees(i);
                x.elevation = s.getElevationDegrees(i);
                x.strength = s.getCn0DbHz(i);
                x.used = s.usedInFix(i);
                double[] r = fresh ? rates.get(k) : null;
                if (r != null) x.rate = r[0];
                best.put(k, x);
            }
            List<Watcher.Sat> sats = new ArrayList<>(best.values());
            double d = fresh ? drift : Double.NaN, g = fresh ? gain : Double.NaN;
            if (screen != null) tell("onSky(" + json(sats, d) + ")");
            remember(now, sats, g);
            for (Watcher.Alert a : watcher.check(now, sats, d, g)) report(a);
            if (Recorder.add(now, sats)) {
                tell("onState('stopped')");
                alert(SkyService.this, "Your sky picture is ready", "Ten hours recorded. Tap to see it.", OPEN_PICTURE);
                stopSelf();
            }
        }
    };

    private static String json(List<Watcher.Sat> sats, double drift) {
        StringBuilder out = new StringBuilder("{\"drift\":").append(number(drift)).append(",\"sats\":[");
        String comma = "";
        for (Watcher.Sat s : sats) {
            out.append(comma).append("{\"c\":").append(s.system).append(",\"id\":").append(s.id)
                    .append(",\"az\":").append(number(s.azimuth)).append(",\"el\":").append(number(s.elevation))
                    .append(",\"cn\":").append(number(s.strength)).append(",\"fix\":").append(s.used)
                    .append(",\"rr\":").append(number(s.rate)).append('}');
            comma = ",";
        }
        return out.append("]}").toString();
    }

    private static String number(double d) {
        return Double.isNaN(d) || Double.isInfinite(d) ? "null" : String.format(Locale.ROOT, "%.2f", d);
    }

    // ---- strange signals ----

    private void remember(long now, List<Watcher.Sat> sats, double gain) {
        if (now - historyMs < 5000) return;
        historyMs = now;
        StringBuilder b = new StringBuilder(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()))
                .append(Double.isNaN(gain) ? "" : "  gain " + number(gain) + " dB").append('\n');
        for (Watcher.Sat s : sats) {
            if (s.strength <= 0) continue;
            b.append(String.format(Locale.ROOT, "  %-12s %5.1f dB-Hz  up %3.0f  compass %3.0f%s%s%n",
                    Watcher.name(s), s.strength, s.elevation, s.azimuth, Double.isNaN(s.rate) ? "" : "  change " + number(s.rate) + " m/s", s.used ? "  used" : ""));
        }
        history.addLast(b.toString());
        if (history.size() > 24) history.removeFirst();
    }

    private void report(Watcher.Alert a) {
        AlertStore.save(this, a, String.join("", history));
        alert(this, a.title, a.text, OPEN_ALERTS);
        tell("onAlert()");
    }

    /** Position is only used here, to spot impossible jumps. It is never saved. */
    @Override
    public void onLocationChanged(Location l) {
        if (l.getAccuracy() > 50) return;
        if (lastFix != null) {
            Watcher.Alert a = watcher.moved(SystemClock.elapsedRealtime(), l.distanceTo(lastFix),
                    (l.getElapsedRealtimeNanos() - lastFix.getElapsedRealtimeNanos()) / 1e9);
            if (a != null) report(a);
        }
        lastFix = l;
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) { }

    @Override
    public void onProviderEnabled(String provider) { }

    @Override
    public void onProviderDisabled(String provider) {
        if (screen != null) tell("onState('off')");
        else alert(this, "Sky Tones stopped watching", "Location was turned off. Open the app to start again.", null);
        stopSelf();
    }

    // ---- notifications ----

    static void channels(Context c) {
        NotificationManager m = c.getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel(CH_WATCH, "Watching in the background", NotificationManager.IMPORTANCE_LOW));
        m.createNotificationChannel(new NotificationChannel(CH_ALERTS, "Strange signals", NotificationManager.IMPORTANCE_HIGH));
    }

    static void alert(Context c, String title, String text, String view) {
        channels(c);
        c.getSystemService(NotificationManager.class).notify((int) (System.currentTimeMillis() / 100 % 1_000_000) + 10,
                new Notification.Builder(c, CH_ALERTS)
                        .setSmallIcon(R.drawable.ic_stat)
                        .setContentTitle(title)
                        .setContentText(text)
                        .setStyle(new Notification.BigTextStyle().bigText(text))
                        .setContentIntent(open(c, view))
                        .setAutoCancel(true)
                        .build());
    }

    private static PendingIntent open(Context c, String view) {
        Intent i = new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (view != null) i.setAction(view);
        return PendingIntent.getActivity(c, view == null ? 2 : view.equals(OPEN_ALERTS) ? 3 : 4, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
