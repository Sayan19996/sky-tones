package com.skytones.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The screen. Shows assets/index.html, which draws the sky and makes the sound, and connects it to
 * SkyService, which does the listening. The app has no internet permission.
 */
public class MainActivity extends Activity implements SensorEventListener {

    private static final int ASK = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private SensorManager sensors;
    private boolean pageReady, asking, recordNext;
    private String openView;    // set when a notification opened the app
    private long lastHeadingMs;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (state == null) openView = getIntent().getAction();

        web = new WebView(this);
        web.setBackgroundColor(Color.TRANSPARENT);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        web.getSettings().setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;    // only the bundled page is ever shown
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                connect();
            }
        });
        web.addJavascriptInterface(new Bridge(), "Native");

        FrameLayout root = new FrameLayout(this);
        root.setFitsSystemWindows(true);    // keeps the page clear of the status and navigation bars
        root.addView(web);
        setContentView(root);
        web.loadUrl("file:///android_asset/index.html");
    }

    /** Methods the page can call. They arrive on a background thread. */
    private class Bridge {
        @JavascriptInterface
        public void start() {
            main.post(() -> {
                recordNext = false;
                begin(true);
            });
        }

        /** Starts the overnight recording. stop() ends it. */
        @JavascriptInterface
        public void record() {
            main.post(() -> {
                recordNext = true;
                begin(true);
            });
        }

        @JavascriptInterface
        public String pictures() {
            return Recorder.list(MainActivity.this);
        }

        @JavascriptInterface
        public String pictureData(String at) {
            return Recorder.data(MainActivity.this, at);
        }

        @JavascriptInterface
        public void deletePicture(String at) {
            Recorder.delete(MainActivity.this, at);
        }

        /** @param png a data: address from the page's canvas */
        @JavascriptInterface
        public boolean savePicture(String png) {
            return AlertStore.toDownloads(MainActivity.this, "sky-picture-" + System.currentTimeMillis() + ".png", "image/png",
                    Base64.decode(png.substring(png.indexOf(',') + 1), Base64.DEFAULT));
        }

        @JavascriptInterface
        public void stop() {
            main.post(() -> {
                stopService(new Intent(MainActivity.this, SkyService.class));
                keepAwake(false);
            });
        }

        @JavascriptInterface
        public String alerts() {
            return AlertStore.all(MainActivity.this);
        }

        @JavascriptInterface
        public void clearAlerts() {
            AlertStore.clear(MainActivity.this);
        }

        /** Saves and notifies exactly like a real alert, so the user can see it works. */
        @JavascriptInterface
        public void testAlert() {
            main.post(() -> {
                Watcher.Alert a = new Watcher.Alert("test", "Test alert",
                        "This is only a test. A real strange signal is saved and shown the same way.");
                AlertStore.save(MainActivity.this, a, "(none: this is a test)\n");
                SkyService.alert(MainActivity.this, a.title, a.text, SkyService.OPEN_ALERTS);
                js("onAlert()");
            });
        }

        @JavascriptInterface
        public void share(String text) {
            main.post(() -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)));
        }

        @JavascriptInterface
        public void openSettings(String why) {
            main.post(() -> startActivity("off".equals(why)
                    ? new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                    : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", getPackageName(), null))));
        }
    }

    // ---- starting ----

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void begin(boolean mayAsk) {
        if (asking) return;
        List<String> need = new ArrayList<>();
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);   // Android stops showing this after two refusals
        }
        if (mayAsk && !need.isEmpty()) {
            asking = true;
            requestPermissions(need.toArray(new String[0]), ASK);
            return;
        }
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            js("onState('denied')");
            return;
        }
        LocationManager location = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (!location.getAllProviders().contains(LocationManager.GPS_PROVIDER)
                || !location.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            js("onState('off')");
            return;
        }
        startForegroundService(new Intent(this, SkyService.class).setAction(recordNext ? SkyService.RECORD : null));
        keepAwake(!recordNext);     // the screen may sleep while a picture is recorded
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code != ASK) return;
        main.post(() -> {                   // after the screen is back in front
            asking = false;
            begin(false);
        });
    }

    private void keepAwake(boolean on) {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ---- connecting the page to the service while the screen is visible ----

    private void connect() {
        if (!pageReady) return;
        if (SkyService.running) {
            js("onAttach()");
            keepAwake(!Recorder.live());
        } else if (!asking) {
            js("onDetach()");       // stopped from the notification
            keepAwake(false);
        }
        js("onSilent(" + (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) + ")");
        if (SkyService.OPEN_ALERTS.equals(openView)) js("showView('alerts')");
        if (SkyService.OPEN_PICTURE.equals(openView)) js("showView('picture')");
        openView = null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openView = intent.getAction();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        SkyService.screen = this::js;
        js("onState('resumed')");
        Sensor compass = sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (compass != null) sensors.registerListener(this, compass, SensorManager.SENSOR_DELAY_UI);
        connect();
    }

    @Override
    protected void onPause() {
        SkyService.screen = null;       // the service keeps watching without the screen
        sensors.unregisterListener(this);
        js("onState('paused')");
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }

    private void js(String call) {
        if (pageReady) web.evaluateJavascript(call, null);
    }

    // ---- compass ----

    @Override
    public void onSensorChanged(SensorEvent event) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastHeadingMs < 80) return;
        lastHeadingMs = now;
        float[] r = new float[9];
        SensorManager.getRotationMatrixFromVector(r, event.values);
        // Direction of the phone's top edge plus direction of its back: works held flat or upright.
        double east = r[1] - r[2], north = r[4] - r[5];
        js(String.format(Locale.ROOT, "onHeading(%.1f)", (Math.toDegrees(Math.atan2(east, north)) + 360) % 360));
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}
