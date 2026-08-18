package com.deepseekharness.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

/**
 * 前台服务：强后台保活 Web UI。
 *  - startForeground 常驻通知，降低被系统回收概率；
 *  - START_STICKY 被杀后由系统重启；
 *  - 建议引导用户加入电池优化白名单。
 */
public class HarnessService extends Service {

    public static final String ACTION_START = "com.deepseekharness.app.START";
    public static final String ACTION_STOP = "com.deepseekharness.app.STOP";

    private static final String CHANNEL_ID = "dsh_harness_channel";
    private static final int NOTIF_ID = 1001;

    private HarnessController c;
    private TaskNotifier taskNotifier;
    private final HarnessController.StateListener stateListener = this::refreshNotification;

    // ================= WebUI 监听保活 =================
    private Thread keepAliveThread;
    private volatile boolean keepAliveRunning;
    private final java.util.concurrent.atomic.AtomicBoolean restarting = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong lastRestartAt = new java.util.concurrent.atomic.AtomicLong(0);
    private static final long KEEPALIVE_INTERVAL_MS = 15000L;  // 探测间隔
    private static final long RESTART_COOLDOWN_MS = 120000L;   // 重启冷却：2 分钟内不重复拉起
    private static final int KEEPALIVE_MAX_FAIL = 3;           // 连续失败次数阈值

    @Override
    public void onCreate() {
        super.onCreate();
        c = HarnessController.get(this);
        createChannel();
        c.addStateListener(stateListener);
        startForeground(NOTIF_ID, buildNotification("Agent RP 正在启动", "正在准备 DSH 与原生能力"));
        // 任务完成通知：agent 干活结束后提醒
        if (!BuildConfig.MOCK_RUNTIME) {
            taskNotifier = new TaskNotifier(this, c);
            taskNotifier.start();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            c.stopWeb();
            stopKeepAlive();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        startWeb();
        startKeepAlive();
        return START_STICKY;
    }

    private void startWeb() {
        c.startWeb();
    }

    /** 启动保活监听：TCP 探测 WebUI 端口，连续失联自动重启（带冷却防风暴） */
    private void startKeepAlive() {
        stopKeepAlive();
        keepAliveRunning = true;
        keepAliveThread = new Thread(() -> {
            int fail = 0;
            boolean reachedHttpReady = false;
            while (keepAliveRunning) {
                try {
                    Thread.sleep(KEEPALIVE_INTERVAL_MS);
                } catch (InterruptedException e) {
                    break;
                }
                if (!keepAliveRunning) break;
                StartupReadiness readiness = c.captureStartupReadiness();
                updateReadinessNotification(readiness);
                if (readiness.isProcessAlive() && readiness.isHttpReady()) {
                    reachedHttpReady = true;
                    fail = 0;
                    continue;
                }
                // Slow first boot remains visible for diagnostics; restarting before the first
                // successful HTTP response destroys the evidence and can create a restart loop.
                if ((readiness.isProcessAlive() && !reachedHttpReady)
                        || (!readiness.isProcessAlive() && c.isBusy())) {
                    fail = 0;
                    continue;
                }
                fail++;
                if (fail < KEEPALIVE_MAX_FAIL) continue;
                fail = 0;
                long now = System.currentTimeMillis();
                if (now - lastRestartAt.get() < RESTART_COOLDOWN_MS) continue; // 冷却期，等它自己缓过来
                lastRestartAt.set(now);
                if (restarting.compareAndSet(false, true)) {
                    try {
                        android.util.Log.w("DSHA", "[保活] WebUI 连续失联，自动重启");
                        reachedHttpReady = false;
                        c.restartWeb();
                    } catch (Throwable ignored) {
                    } finally {
                        restarting.set(false);
                    }
                }
            }
        }, "dsha-keepalive");
        keepAliveThread.setDaemon(true);
        keepAliveThread.start();
    }

    private void stopKeepAlive() {
        keepAliveRunning = false;
        if (keepAliveThread != null) {
            keepAliveThread.interrupt();
            keepAliveThread = null;
        }
    }

    private void refreshNotification() {
        if (c.getError() != null && !c.getError().isEmpty()) {
            updateNotification("DSHA启动失败", c.getError());
        } else if (c.isBusy()) {
            updateNotification("Agent RP 正在启动", c.getStage());
        } else if (c.getMessage() != null && !c.getMessage().isEmpty()) {
            updateNotification("DSHA", c.getMessage());
        }
    }

    private void updateReadinessNotification(StartupReadiness readiness) {
        if (readiness.isReady()) {
            updateNotification("Agent RP 已就绪", "进程、Web UI、原生能力均通过");
        } else {
            updateNotification("Agent RP 正在启动", readiness.describe());
        }
    }

    public void onDestroy() {
        c.removeStateListener(stateListener);
        stopKeepAlive();
        if (taskNotifier != null) taskNotifier.stop();
        c.stopWeb();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ================= 通知 =================
    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "DSHA后台服务",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持 DeepSeek Harness Web UI 后台运行");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String text) {
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, HarnessService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launch)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(0, "停止", stopPi)
                .build();
    }

    private void updateNotification(String title, String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, text));
    }

}
