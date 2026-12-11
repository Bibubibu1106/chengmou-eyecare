package com.chengmou.eyecare;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {
    private static MainActivity instance;
    private WebView webView;

    public static MainActivity getInstance() {
        return instance;
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;

        Window window = getWindow();
        if (window != null) {
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }

        requestNotificationPermissionIfNeeded();
        startEyeCareDaemon();

        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        notifyWebTick();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (instance == this) instance = null;
    }

    private void startEyeCareDaemon() {
        Intent svc = new Intent(this, EyeCareService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }
    }

    public void notifyWebTick() {
        runOnUiThread(() -> {
            if (webView == null) return;
            try {
                SharedPreferences prefs = getSharedPreferences(EyeCareService.PREFS_NAME, MODE_PRIVATE);
                JSONObject obj = new JSONObject();
                obj.put("lastResetAt", prefs.getLong("lastResetAt", 0L));
                obj.put("snoozeUntil", prefs.getLong("snoozeUntil", 0L));
                obj.put("devices", new JSONObject(prefs.getString("devicesJson", "{}")));
                String js = "if(window.onNativeEyeCareTick) window.onNativeEyeCareTick(" + JSONObject.quote(obj.toString()) + ");";
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    public class AndroidBridge {
        @JavascriptInterface
        public boolean canDrawOverlays() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return Settings.canDrawOverlays(MainActivity.this);
            }
            return true;
        }

        @JavascriptInterface
        public void requestOverlayPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            }
        }

        @JavascriptInterface
        public void requestIgnoreBatteryOptimizations() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        intent.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    }
                } catch (Exception ignored) {
                }
            }
        }

        @JavascriptInterface
        public void showGlobalBlackout(int durationSeconds, int snoozeMinutes) {
            EyeCareService svc = EyeCareService.getInstance();
            if (svc != null && canDrawOverlays()) {
                svc.showGlobalOverlay(durationSeconds, snoozeMinutes, null);
            }
        }

        @JavascriptInterface
        public void hideGlobalBlackout() {
            EyeCareService svc = EyeCareService.getInstance();
            if (svc != null) {
                svc.hideGlobalOverlay();
            }
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void updateConfigFromWeb(String jsonStr) {
            try {
                JSONObject obj = new JSONObject(jsonStr);
                SharedPreferences prefs = getSharedPreferences(EyeCareService.PREFS_NAME, MODE_PRIVATE);
                SharedPreferences.Editor ed = prefs.edit();
                if (obj.has("deviceId")) ed.putString("deviceId", obj.optString("deviceId"));
                if (obj.has("deviceName")) ed.putString("deviceName", obj.optString("deviceName"));
                if (obj.has("provider")) ed.putString("provider", obj.optString("provider", "github"));
                if (obj.has("token")) ed.putString("token", obj.optString("token", ""));
                if (obj.has("gistId")) ed.putString("gistId", obj.optString("gistId", ""));
                if (obj.has("workLimitMinutes")) ed.putInt("workLimitMinutes", obj.optInt("workLimitMinutes", 30));
                if (obj.has("breakDurationSeconds")) ed.putInt("breakDurationSeconds", obj.optInt("breakDurationSeconds", 60));
                if (obj.has("naturalRestMinutes")) ed.putInt("naturalRestMinutes", obj.optInt("naturalRestMinutes", 5));
                if (obj.has("snoozeMinutes")) ed.putInt("snoozeMinutes", obj.optInt("snoozeMinutes", 5));
                if (obj.has("lastResetAt")) {
                    long wReset = obj.optLong("lastResetAt", 0L);
                    if (wReset > prefs.getLong("lastResetAt", 0L)) {
                        ed.putLong("lastResetAt", wReset);
                    }
                }
                if (obj.has("snoozeUntil")) {
                    long wSnooze = obj.optLong("snoozeUntil", 0L);
                    if (wSnooze > prefs.getLong("snoozeUntil", 0L)) {
                        ed.putLong("snoozeUntil", wSnooze);
                    }
                }
                if (obj.has("devices")) {
                    JSONObject webDevs = obj.optJSONObject("devices");
                    JSONObject nativeDevs = new JSONObject(prefs.getString("devicesJson", "{}"));
                    long cutoff = (System.currentTimeMillis() / 1000L) / EyeCareService.SLICE_SECONDS - 360L;
                    if (webDevs != null) {
                        Iterator<String> keys = webDevs.keys();
                        while (keys.hasNext()) {
                            String id = keys.next();
                            JSONObject wd = webDevs.optJSONObject(id);
                            if (wd == null) continue;
                            JSONObject nd = nativeDevs.optJSONObject(id);
                            Set<Long> merged = new HashSet<>();
                            if (nd != null && nd.optJSONArray("slices") != null) {
                                JSONArray na = nd.optJSONArray("slices");
                                for (int i = 0; i < na.length(); i++) {
                                    long s = na.optLong(i, -1L);
                                    if (s >= cutoff) merged.add(s);
                                }
                            }
                            if (wd.optJSONArray("slices") != null) {
                                JSONArray wa = wd.optJSONArray("slices");
                                for (int i = 0; i < wa.length(); i++) {
                                    long s = wa.optLong(i, -1L);
                                    if (s >= cutoff) merged.add(s);
                                }
                            }
                            List<Long> sorted = new ArrayList<>(merged);
                            Collections.sort(sorted);
                            JSONArray outArr = new JSONArray();
                            for (Long s : sorted) outArr.put(s);
                            JSONObject mDev = new JSONObject();
                            mDev.put("name", wd.optString("name", nd != null ? nd.optString("name", "设备") : "设备"));
                            mDev.put("type", wd.optString("type", nd != null ? nd.optString("type", "phone") : "phone"));
                            mDev.put("lastSeen", Math.max(wd.optLong("lastSeen", 0L), nd != null ? nd.optLong("lastSeen", 0L) : 0L));
                            mDev.put("metaUpdatedAt", Math.max(wd.optLong("metaUpdatedAt", 0L), nd != null ? nd.optLong("metaUpdatedAt", 0L) : 0L));
                            mDev.put("slices", outArr);
                            nativeDevs.put(id, mDev);
                        }
                        if (obj.has("deletedDeviceIds")) {
                            JSONObject delObj = obj.optJSONObject("deletedDeviceIds");
                            if (delObj != null) {
                                Iterator<String> dKeys = delObj.keys();
                                while (dKeys.hasNext()) {
                                    String dId = dKeys.next();
                                    nativeDevs.remove(dId);
                                }
                                ed.putString("deletedDeviceIdsJson", delObj.toString());
                            }
                        }
                        ed.putString("devicesJson", nativeDevs.toString());
                    }
                }
                ed.putLong("configUpdatedAt", System.currentTimeMillis());
                ed.apply();

                EyeCareService svc = EyeCareService.getInstance();
                if (svc != null) {
                    svc.triggerCloudSyncAsync();
                }
            } catch (Exception ignored) {
            }
        }
    }
}
