package com.deepseekharness.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONException;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 任务完成通知器：订阅 DSH 公开的 Host 生命周期流。
 * 只有同一 Session 明确从 running 变为 idle 才会通知；连接恢复时用
 * session.list 建立当前运行基线，不读取或猜测 Session Log 文件活动。
 * App 在前台（用户正在看预览）时不打扰。
 */
public class TaskNotifier {

    public static final String CHANNEL_ID = "dsh_task_channel";
    private static final int NOTIF_ID = 2002;
    private static final long RECONNECT_DELAY_MS = 2000;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final String TAG = "DSHA.TaskNotifier";

    /** App 是否在前台（MainActivity 维护）；前台时不发通知 */
    public static volatile boolean appInForeground = false;

    private final Context ctx;
    private final HarnessController c;
    private final TaskLifecycleTracker tracker = new TaskLifecycleTracker();
    private ExecutorService executor;
    private volatile HttpURLConnection activeStream;

    public TaskNotifier(Context ctx, HarnessController c) {
        this.ctx = ctx;
        this.c = c;
    }

    public synchronized void start() {
        if (executor != null) return;
        createChannel();
        executor = Executors.newSingleThreadExecutor();
        ExecutorService owner = executor;
        owner.execute(() -> listen(owner));
    }

    public synchronized void stop() {
        ExecutorService owner = executor;
        executor = null;
        HttpURLConnection stream = activeStream;
        activeStream = null;
        if (stream != null) stream.disconnect();
        if (owner != null) owner.shutdownNow();
        tracker.clear();
    }

    private synchronized boolean owns(ExecutorService owner) {
        return executor == owner;
    }

    private synchronized boolean activateStream(ExecutorService owner,
                                                HttpURLConnection connection) {
        if (executor != owner) return false;
        activeStream = connection;
        return true;
    }

    private void listen(ExecutorService owner) {
        while (owns(owner) && !Thread.currentThread().isInterrupted()) {
            if (!c.isWebRunning()) {
                tracker.clear();
                if (!waitBeforeReconnect(owner)) return;
                continue;
            }
            try {
                listenOnce(owner);
            } catch (IOException e) {
                if (owns(owner)) Log.w(TAG, "DSH lifecycle stream disconnected", e);
            } finally {
                tracker.clear();
            }
            if (!waitBeforeReconnect(owner)) return;
        }
    }

    private boolean waitBeforeReconnect(ExecutorService owner) {
        if (!owns(owner)) return false;
        try {
            Thread.sleep(RECONNECT_DELAY_MS);
            return owns(owner);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void listenOnce(ExecutorService owner) throws IOException {
        HttpURLConnection connection = open("/api/events.host", "GET");
        connection.setRequestProperty("Accept", "text/event-stream");
        connection.setReadTimeout(0);
        if (!activateStream(owner, connection)) {
            connection.disconnect();
            return;
        }
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("events.host returned " + connection.getResponseCode());
            }
            if (!owns(owner)) return;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                try {
                    tracker.replaceRunning(fetchRunningSessions());
                } catch (IOException | JSONException e) {
                    tracker.clear();
                    Log.w(TAG, "Could not establish session.list lifecycle baseline", e);
                }
                readEvents(owner, reader);
            }
        } finally {
            if (activeStream == connection) activeStream = null;
            connection.disconnect();
        }
    }

    private void readEvents(ExecutorService owner, BufferedReader reader) throws IOException {
        StringBuilder data = new StringBuilder();
        String line;
        while (owns(owner) && (line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                dispatchData(owner, data);
                data.setLength(0);
                continue;
            }
            if (!line.startsWith("data:")) continue;
            String value = line.substring(5);
            if (value.startsWith(" ")) value = value.substring(1);
            if (data.length() > 0) data.append('\n');
            data.append(value);
        }
        dispatchData(owner, data);
    }

    private void dispatchData(ExecutorService owner, StringBuilder data) {
        if (!owns(owner) || data.length() == 0) return;
        try {
            TaskLifecycleProtocol.SessionStatus status =
                    TaskLifecycleProtocol.parseStatusFrame(data.toString());
            if (status != null && tracker.accept(status) && !appInForeground) notifyDone();
        } catch (JSONException e) {
            Log.w(TAG, "Ignoring malformed DSH lifecycle frame", e);
        }
    }

    private Set<String> fetchRunningSessions() throws IOException, JSONException {
        HttpURLConnection connection = open("/api/session.list", "POST");
        connection.setDoOutput(true);
        connection.setReadTimeout(CONNECT_TIMEOUT_MS);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "application/json");
        byte[] body = ("{\"type\":\"client-request\",\"rpcId\":\"android-task-notifier-"
                + UUID.randomUUID() + "\",\"method\":\"session.list\",\"payload\":{}}")
                .getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            InputStream input = status >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            String json = readUtf8(input);
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("session.list returned " + status);
            }
            return TaskLifecycleProtocol.parseRunningSessions(json);
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open(String path, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + c.getPort() + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        return connection;
    }

    private static String readUtf8(InputStream input) throws IOException {
        if (input == null) return "";
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private void notifyDone() {
        Intent intent = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launch)
                .setContentTitle("Agent RP · 本轮已结束")
                .setContentText("点击返回对话查看结果")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build();
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, n);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Agent 运行完成提醒",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Agent 从运行中明确回到空闲状态时通知");
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }
}
