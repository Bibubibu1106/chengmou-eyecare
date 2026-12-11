package com.chengmou.eyecare;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class EyeCareService extends Service {
    public static final String CHANNEL_ID = "chengmou_eyecare_daemon";
    public static final String ALERT_CHANNEL_ID = "chengmou_eyecare_alert";
    public static final int NOTIF_ID = 2026;
    public static final String PREFS_NAME = "chengmou_native_prefs";
    public static final String GIST_FILENAME = "chengmou_eyecare_sync_v1.json";
    public static final int SLICE_SECONDS = 30;

    private static EyeCareService instance;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();

    private WindowManager windowManager;
    private View overlayView;
    private TextView countdownView;
    private TextView detailTextView;
    private boolean isOverlayShowing = false;
    private int breakRemainingSec = 0;
    private long lastCloudSyncMs = 0;
    private boolean warnNotifiedThisCycle = false;

    public static EyeCareService getInstance() {
        return instance;
    }

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                onPeriodicTick();
            } catch (Exception ignored) {
            }
            handler.postDelayed(this, 15000);
        }
    };

    private final Runnable overlayCountdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isOverlayShowing) return;
            breakRemainingSec -= 1;
            if (countdownView != null) {
                countdownView.setText(Math.max(0, breakRemainingSec) + "s");
            }
            if (breakRemainingSec <= 0) {
                completeBreakAndReset();
            } else {
                handler.postDelayed(this, 1000);
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(act) || Intent.ACTION_USER_PRESENT.equals(act)) {
                handler.post(() -> {
                    onPeriodicTick();
                    triggerCloudSyncAsync();
                });
            } else if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                triggerCloudSyncAsync();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        createNotificationChannels();
        startForeground(NOTIF_ID, buildOngoingNotification("跨端护眼守护中 · 亮屏自动累计"));

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, filter);

        handler.post(tickRunnable);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "ACTION_RESET_CYCLE".equals(intent.getAction())) {
            completeBreakAndReset();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        instance = null;
        handler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {
        }
        hideGlobalOverlay();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private boolean isScreenActiveAndUnlocked() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean interactive = pm != null && pm.isInteractive();
        if (!interactive) return false;
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return km == null || !km.isKeyguardLocked();
    }

    private void onPeriodicTick() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        long now = System.currentTimeMillis();
        int workLimitMin = prefs.getInt("workLimitMinutes", 30);
        int breakSec = prefs.getInt("breakDurationSeconds", 60);
        int naturalRestMin = prefs.getInt("naturalRestMinutes", 5);
        int snoozeMin = prefs.getInt("snoozeMinutes", 5);

        if (isScreenActiveAndUnlocked() && !isOverlayShowing) {
            recordLocalSlice(prefs, now);
        }

        int usedSec = computeDeduplicatedActiveSeconds(prefs, now, naturalRestMin);
        int limitSec = Math.max(60, workLimitMin * 60);
        int remainMin = Math.max(0, (limitSec - usedSec + 59) / 60);

        updateOngoingNotification("本轮已累计 " + (usedSec / 60) + " / " + workLimitMin + " 分钟 · 剩余 " + remainMin + " 分钟远眺");

        // 提前 60 秒温和提醒
        if (!warnNotifiedThisCycle && (limitSec - usedSec) <= 60 && (limitSec - usedSec) > 0) {
            warnNotifiedThisCycle = true;
            sendHeadsUpWarning("还有不到 1 分钟将进入澄眸黑屏远眺，请准备保存手头工作");
        }

        long snoozeUntil = prefs.getLong("snoozeUntil", 0L);
        if (!isOverlayShowing && isScreenActiveAndUnlocked() && usedSec >= limitSec && now >= snoozeUntil) {
            showGlobalOverlay(breakSec, snoozeMin, "多端累计观看屏幕已满 " + workLimitMin + " 分钟，请看向 6 米外远处放松双眸。");
        }

        if (now - lastCloudSyncMs >= 55000) {
            triggerCloudSyncAsync();
        }

        if (MainActivity.getInstance() != null) {
            MainActivity.getInstance().notifyWebTick();
        }
    }

    private void recordLocalSlice(SharedPreferences prefs, long nowMs) {
        try {
            String devId = prefs.getString("deviceId", "android_dev");
            String devName = prefs.getString("deviceName", "Android 设备");
            long slot = (nowMs / 1000L) / SLICE_SECONDS;
            long cutoff = slot - 360L;

            String rawDevs = prefs.getString("devicesJson", "{}");
            JSONObject devsObj = new JSONObject(rawDevs);
            JSONObject selfObj = devsObj.optJSONObject(devId);
            if (selfObj == null) {
                selfObj = new JSONObject();
            }
            selfObj.put("name", devName);
            selfObj.put("lastSeen", nowMs);

            JSONArray arr = selfObj.optJSONArray("slices");
            Set<Long> sliceSet = new HashSet<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    long s = arr.optLong(i, -1L);
                    if (s >= cutoff) sliceSet.add(s);
                }
            }
            sliceSet.add(slot);
            List<Long> sorted = new ArrayList<>(sliceSet);
            Collections.sort(sorted);
            JSONArray newArr = new JSONArray();
            for (Long s : sorted) newArr.put(s);
            selfObj.put("slices", newArr);
            devsObj.put(devId, selfObj);

            prefs.edit().putString("devicesJson", devsObj.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private int computeDeduplicatedActiveSeconds(SharedPreferences prefs, long nowMs, int naturalRestMin) {
        try {
            long lastResetAt = prefs.getLong("lastResetAt", 0L);
            long resetSlot = (lastResetAt / 1000L) / SLICE_SECONDS;
            long naturalGapSlots = Math.max(2L, (naturalRestMin * 60L) / SLICE_SECONDS);
            long currentSlot = (nowMs / 1000L) / SLICE_SECONDS;

            JSONObject devsObj = new JSONObject(prefs.getString("devicesJson", "{}"));
            Set<Long> unionSlots = new HashSet<>();
            Iterator<String> keys = devsObj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject d = devsObj.optJSONObject(k);
                if (d == null) continue;
                JSONArray arr = d.optJSONArray("slices");
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    long s = arr.optLong(i, -1L);
                    if (s >= resetSlot) unionSlots.add(s);
                }
            }

            if (unionSlots.isEmpty()) return 0;
            List<Long> sorted = new ArrayList<>(unionSlots);
            Collections.sort(sorted);

            if (currentSlot - sorted.get(sorted.size() - 1) >= naturalGapSlots) {
                prefs.edit().putLong("lastResetAt", nowMs).apply();
                warnNotifiedThisCycle = false;
                return 0;
            }

            int startIdx = 0;
            for (int i = sorted.size() - 1; i > 0; i--) {
                if (sorted.get(i) - sorted.get(i - 1) >= naturalGapSlots) {
                    startIdx = i;
                    break;
                }
            }
            return (sorted.size() - startIdx) * SLICE_SECONDS;
        } catch (Exception e) {
            return 0;
        }
    }

    public void showGlobalOverlay(int durationSeconds, int snoozeMinutes, String subtitle) {
        handler.post(() -> {
            if (isOverlayShowing) return;
            breakRemainingSec = Math.max(5, durationSeconds);

            // 轻柔震动提醒
            try {
                Vibrator vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (vib != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE));
                    } else {
                        vib.vibrate(180);
                    }
                }
            } catch (Exception ignored) {
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                sendHeadsUpWarning("已满用眼时长！请点击进入澄眸远眺休息（建议开启悬浮窗权限以支持全局黑屏）");
                Intent actIntent = new Intent(this, MainActivity.class);
                actIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(actIntent);
                return;
            }

            try {
                LinearLayout root = new LinearLayout(this);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setGravity(Gravity.CENTER);
                root.setBackgroundColor(Color.parseColor("#050807"));
                int pad = dp(28);
                root.setPadding(pad, pad, pad, pad);

                // 呼吸光环与倒计时
                TextView timerTv = new TextView(this);
                timerTv.setText(breakRemainingSec + "s");
                timerTv.setTextColor(Color.parseColor("#7CE0C6"));
                timerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 46);
                timerTv.setTypeface(Typeface.DEFAULT_BOLD);
                timerTv.setGravity(Gravity.CENTER);
                GradientDrawable orbBg = new GradientDrawable();
                orbBg.setShape(GradientDrawable.OVAL);
                orbBg.setColor(Color.parseColor("#143830"));
                orbBg.setStroke(dp(2), Color.parseColor("#44B89C"));
                timerTv.setBackground(orbBg);
                LinearLayout.LayoutParams orbLp = new LinearLayout.LayoutParams(dp(136), dp(136));
                orbLp.bottomMargin = dp(24);
                root.addView(timerTv, orbLp);
                countdownView = timerTv;

                // 标题
                TextView titleTv = new TextView(this);
                titleTv.setText("澄眸 · 请看向 6 米外远处");
                titleTv.setTextColor(Color.parseColor("#E8F5F1"));
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
                titleTv.setTypeface(Typeface.DEFAULT_BOLD);
                titleTv.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                titleLp.bottomMargin = dp(10);
                root.addView(titleTv, titleLp);

                // 副标题说明
                TextView subTv = new TextView(this);
                subTv.setText(subtitle != null ? subtitle : "跨端累计观看屏幕已达设定阈值，请放松眼部睫状肌。");
                subTv.setTextColor(Color.parseColor("#84A59D"));
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                subTv.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                        dp(320), LinearLayout.LayoutParams.WRAP_CONTENT);
                subLp.bottomMargin = dp(32);
                root.addView(subTv, subLp);
                detailTextView = subTv;

                // 按钮行
                LinearLayout btnRow = new LinearLayout(this);
                btnRow.setOrientation(LinearLayout.HORIZONTAL);
                btnRow.setGravity(Gravity.CENTER);

                Button snoozeBtn = createPillButton("延后 " + snoozeMinutes + " 分钟", "#1A2E29", "#B8D4CD");
                snoozeBtn.setOnClickListener(v -> snoozeFromOverlay(snoozeMinutes));

                Button skipBtn = createPillButton("长按跳过本次", "#261C1C", "#E0A0A0");
                skipBtn.setOnLongClickListener(v -> {
                    completeBreakAndReset();
                    return true;
                });
                skipBtn.setOnClickListener(v -> {
                    subTv.setText("提示：为防误触，请『长按』右侧按钮跳过本次黑屏，或点击左侧延后");
                });

                LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                b1Lp.rightMargin = dp(14);
                btnRow.addView(snoozeBtn, b1Lp);
                btnRow.addView(skipBtn);

                root.addView(btnRow);

                int layoutFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;

                WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        layoutFlag,
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                        PixelFormat.TRANSLUCENT
                );
                params.gravity = Gravity.CENTER;

                windowManager.addView(root, params);
                overlayView = root;
                isOverlayShowing = true;

                handler.removeCallbacks(overlayCountdownRunnable);
                handler.postDelayed(overlayCountdownRunnable, 1000);
            } catch (Exception ignored) {
            }
        });
    }

    private Button createPillButton(String text, String bgHex, String fgHex) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.parseColor(fgHex));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(Color.parseColor(bgHex));
        bg.setStroke(dp(1), Color.parseColor("#33FFFFFF"));
        btn.setBackground(bg);
        btn.setPadding(dp(20), dp(10), dp(20), dp(10));
        return btn;
    }

    public void hideGlobalOverlay() {
        handler.post(() -> {
            handler.removeCallbacks(overlayCountdownRunnable);
            if (overlayView != null && windowManager != null) {
                try {
                    windowManager.removeView(overlayView);
                } catch (Exception ignored) {
                }
                overlayView = null;
            }
            isOverlayShowing = false;
        });
    }

    private void snoozeFromOverlay(int snoozeMin) {
        hideGlobalOverlay();
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        long until = System.currentTimeMillis() + snoozeMin * 60L * 1000L;
        prefs.edit().putLong("snoozeUntil", until).apply();
        triggerCloudSyncAsync();
        if (MainActivity.getInstance() != null) {
            MainActivity.getInstance().notifyWebTick();
        }
    }

    private void completeBreakAndReset() {
        hideGlobalOverlay();
        warnNotifiedThisCycle = false;
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        long now = System.currentTimeMillis();
        prefs.edit()
                .putLong("lastResetAt", now)
                .putLong("snoozeUntil", 0L)
                .apply();
        triggerCloudSyncAsync();
        if (MainActivity.getInstance() != null) {
            MainActivity.getInstance().notifyWebTick();
        }
    }

    public void triggerCloudSyncAsync() {
        lastCloudSyncMs = System.currentTimeMillis();
        ioPool.execute(() -> {
            try {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                String token = prefs.getString("token", "").trim();
                String gistId = prefs.getString("gistId", "").trim();
                String provider = prefs.getString("provider", "github").trim();
                if (token.isEmpty() || gistId.isEmpty()) return;

                boolean isGitee = "gitee".equalsIgnoreCase(provider);
                String getUrlStr = isGitee
                        ? "https://gitee.com/api/v5/gists/" + URLEncoder.encode(gistId, "UTF-8") + "?access_token=" + URLEncoder.encode(token, "UTF-8")
                        : "https://api.github.com/gists/" + URLEncoder.encode(gistId, "UTF-8");

                HttpURLConnection conn = (HttpURLConnection) new URL(getUrlStr).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Accept", "application/json");
                if (!isGitee) {
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                }

                if (conn.getResponseCode() == 200) {
                    String resp = readStream(conn.getInputStream());
                    JSONObject gistJson = new JSONObject(resp);
                    JSONObject files = gistJson.optJSONObject("files");
                    if (files != null && files.has(GIST_FILENAME)) {
                        String content = files.getJSONObject(GIST_FILENAME).optString("content", "{}");
                        mergeCloudPayload(prefs, new JSONObject(content));
                    }
                }
                conn.disconnect();

                // 回写合并后的多端时间片账本
                JSONObject payload = new JSONObject();
                payload.put("schemaVersion", 1);
                payload.put("updatedAt", System.currentTimeMillis());

                JSONObject cfg = new JSONObject();
                cfg.put("workLimitMinutes", prefs.getInt("workLimitMinutes", 30));
                cfg.put("breakDurationSeconds", prefs.getInt("breakDurationSeconds", 60));
                cfg.put("naturalRestMinutes", prefs.getInt("naturalRestMinutes", 5));
                cfg.put("snoozeMinutes", prefs.getInt("snoozeMinutes", 5));
                cfg.put("updatedAt", prefs.getLong("configUpdatedAt", System.currentTimeMillis()));
                payload.put("config", cfg);

                payload.put("lastResetAt", prefs.getLong("lastResetAt", 0L));
                payload.put("snoozeUntil", prefs.getLong("snoozeUntil", 0L));
                payload.put("devices", new JSONObject(prefs.getString("devicesJson", "{}")));
                payload.put("deletedDeviceIds", new JSONObject(prefs.getString("deletedDeviceIdsJson", "{}")));

                JSONObject fileEntry = new JSONObject();
                fileEntry.put("content", payload.toString());
                JSONObject filesBody = new JSONObject();
                filesBody.put(GIST_FILENAME, fileEntry);
                JSONObject patchBody = new JSONObject();
                if (isGitee) patchBody.put("access_token", token);
                patchBody.put("files", filesBody);

                String patchUrlStr = isGitee
                        ? "https://gitee.com/api/v5/gists/" + URLEncoder.encode(gistId, "UTF-8")
                        : "https://api.github.com/gists/" + URLEncoder.encode(gistId, "UTF-8");

                HttpURLConnection pConn = (HttpURLConnection) new URL(patchUrlStr).openConnection();
                pConn.setRequestMethod("PATCH");
                pConn.setConnectTimeout(8000);
                pConn.setReadTimeout(8000);
                pConn.setDoOutput(true);
                pConn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
                if (!isGitee) {
                    pConn.setRequestProperty("Authorization", "Bearer " + token);
                }
                try (OutputStream os = pConn.getOutputStream()) {
                    os.write(patchBody.toString().getBytes(StandardCharsets.UTF_8));
                }
                pConn.getResponseCode();
                pConn.disconnect();
                if (MainActivity.getInstance() != null) {
                    MainActivity.getInstance().notifyWebTick();
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void mergeCloudPayload(SharedPreferences prefs, JSONObject remote) {
        try {
            SharedPreferences.Editor ed = prefs.edit();
            long localReset = prefs.getLong("lastResetAt", 0L);
            long remoteReset = remote.optLong("lastResetAt", 0L);
            if (remoteReset > localReset) {
                ed.putLong("lastResetAt", remoteReset);
                if (isOverlayShowing) hideGlobalOverlay();
            }

            long localSnooze = prefs.getLong("snoozeUntil", 0L);
            long remoteSnooze = remote.optLong("snoozeUntil", 0L);
            if (remoteSnooze > localSnooze) {
                ed.putLong("snoozeUntil", remoteSnooze);
                if (isOverlayShowing && remoteSnooze > System.currentTimeMillis()) {
                    hideGlobalOverlay();
                }
            }

            JSONObject rCfg = remote.optJSONObject("config");
            if (rCfg != null) {
                long rCfgTime = rCfg.optLong("updatedAt", 0L);
                long lCfgTime = prefs.getLong("configUpdatedAt", 0L);
                if (rCfgTime > lCfgTime) {
                    ed.putInt("workLimitMinutes", rCfg.optInt("workLimitMinutes", 30));
                    ed.putInt("breakDurationSeconds", rCfg.optInt("breakDurationSeconds", 60));
                    ed.putInt("naturalRestMinutes", rCfg.optInt("naturalRestMinutes", 5));
                    ed.putInt("snoozeMinutes", rCfg.optInt("snoozeMinutes", 5));
                    ed.putLong("configUpdatedAt", rCfgTime);
                }
            }

            JSONObject localDevs = new JSONObject(prefs.getString("devicesJson", "{}"));
            JSONObject remoteDevs = remote.optJSONObject("devices");
            long cutoff = (System.currentTimeMillis() / 1000L) / SLICE_SECONDS - 360L;

            if (remoteDevs != null) {
                Iterator<String> keys = remoteDevs.keys();
                while (keys.hasNext()) {
                    String id = keys.next();
                    JSONObject rd = remoteDevs.optJSONObject(id);
                    if (rd == null) continue;
                    JSONObject ld = localDevs.optJSONObject(id);
                    Set<Long> mergedSlices = new HashSet<>();
                    if (ld != null && ld.optJSONArray("slices") != null) {
                        JSONArray la = ld.optJSONArray("slices");
                        for (int i = 0; i < la.length(); i++) {
                            long s = la.optLong(i, -1L);
                            if (s >= cutoff) mergedSlices.add(s);
                        }
                    }
                    if (rd.optJSONArray("slices") != null) {
                        JSONArray ra = rd.optJSONArray("slices");
                        for (int i = 0; i < ra.length(); i++) {
                            long s = ra.optLong(i, -1L);
                            if (s >= cutoff) mergedSlices.add(s);
                        }
                    }
                    List<Long> sorted = new ArrayList<>(mergedSlices);
                    Collections.sort(sorted);
                    JSONArray outArr = new JSONArray();
                    for (Long s : sorted) outArr.put(s);

                    JSONObject mergedDev = new JSONObject();
                    boolean rNewer = rd.optLong("metaUpdatedAt", 0L) > (ld != null ? ld.optLong("metaUpdatedAt", 0L) : 0L);
                    String mName = rNewer
                            ? rd.optString("name", ld != null ? ld.optString("name", "设备") : "设备")
                            : (ld != null ? ld.optString("name", rd.optString("name", "设备")) : rd.optString("name", "设备"));
                    String mType = rNewer
                            ? rd.optString("type", ld != null ? ld.optString("type", "phone") : "phone")
                            : (ld != null ? ld.optString("type", rd.optString("type", "phone")) : rd.optString("type", "phone"));
                    mergedDev.put("name", mName);
                    mergedDev.put("type", mType);
                    mergedDev.put("lastSeen", Math.max(rd.optLong("lastSeen", 0L), ld != null ? ld.optLong("lastSeen", 0L) : 0L));
                    mergedDev.put("metaUpdatedAt", Math.max(rd.optLong("metaUpdatedAt", 0L), ld != null ? ld.optLong("metaUpdatedAt", 0L) : 0L));
                    mergedDev.put("slices", outArr);
                    localDevs.put(id, mergedDev);
                }
                ed.putString("devicesJson", localDevs.toString());
            }
            ed.apply();
        } catch (Exception ignored) {
        }
    }

    private String readStream(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel daemonCh = new NotificationChannel(
                    CHANNEL_ID, "澄眸常驻护眼监测", NotificationManager.IMPORTANCE_LOW);
            daemonCh.setDescription("监测亮屏时长并与电脑/平板跨端同步护眼额度");
            nm.createNotificationChannel(daemonCh);

            NotificationChannel alertCh = new NotificationChannel(
                    ALERT_CHANNEL_ID, "澄眸远眺提醒", NotificationManager.IMPORTANCE_HIGH);
            alertCh.setDescription("到达用眼阈值前后的远眺护眼提醒");
            nm.createNotificationChannel(alertCh);
        }
    }

    private Notification buildOngoingNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setContentTitle("澄眸 · 跨端护眼守护")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher_chengmou)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateOngoingNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildOngoingNotification(text));
        }
    }

    private void sendHeadsUpWarning(String msg) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 1, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, ALERT_CHANNEL_ID)
                : new Notification.Builder(this);

        builder.setContentTitle("澄眸 · 护眼远眺提醒")
                .setContentText(msg)
                .setSmallIcon(R.drawable.ic_launcher_chengmou)
                .setContentIntent(pi)
                .setAutoCancel(true);

        nm.notify(NOTIF_ID + 1, builder.build());
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
