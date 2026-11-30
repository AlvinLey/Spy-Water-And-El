package io.qvx7n.meter;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * 前台服务：唯一能让抓取在息屏后活下去的机制。
 *
 * 第 1 步只做三件事：
 *   1) 拉起本地 HTTP 服务（面板可访问）
 *   2) 常驻通知，显示存活状态
 *   3) 每 60 秒刷新一次通知上的「上次心跳」
 * 后续步骤在这里挂排期循环、抓取任务、余额告警。
 */
public class MonitorService extends Service {

    private static final String TAG = "QVX7N";
    public static final String CHANNEL_ID = "qvx7n-monitor";
    private static final int NOTIFICATION_ID = 7;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable ticker;
    private long startedAt;

    @Override
    public void onCreate() {
        super.onCreate();
        startedAt = System.currentTimeMillis();

        Core.get(this).ensureServer();

        NotificationManager nm = getSystemService(NotificationManager.class);
        // IMPORTANCE_LOW：常驻通知不弹横幅、不发声，但一直可见
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "监控运行状态", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        channel.setDescription("显示抓取是否还在运行");
        nm.createNotificationChannel(channel);

        startForeground(NOTIFICATION_ID, buildNotification("已启动，等待首次抓取"));
        Log.i(TAG, "前台服务已启动");

        ticker = new Runnable() {
            @Override
            public void run() {
                updateNotification();
                handler.postDelayed(this, 60_000L);
            }
        };
        handler.postDelayed(ticker, 60_000L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统杀掉后 START_STICKY 会尽量重启，这是长时间无人值守的关键
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (ticker != null) {
            handler.removeCallbacks(ticker);
        }
        super.onDestroy();
    }

    private void updateNotification() {
        long mins = (System.currentTimeMillis() - startedAt) / 60_000L;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIFICATION_ID, buildNotification("已运行 " + mins + " 分钟"));
    }

    private Notification buildNotification(String line) {
        // 用系统自带图标，避免为了一个通知图标再引资源文件
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("QVX-7N")
                .setContentText(line)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }
}