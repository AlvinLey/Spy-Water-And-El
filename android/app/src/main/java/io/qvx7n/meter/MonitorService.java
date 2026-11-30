package io.qvx7n.meter;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * 前台服务：息屏后继续按计划抓取的唯一官方机制。
 *
 * 第 2 步职责：
 *   · 拉起本地 HTTP + Core 的 20 秒排期循环（到点自动采集）
 *   · 常驻通知显示「下次查询时间 + 今日采集次数」，停了能一眼看出
 *   · 余额告急时发一条高优先级通知（AlertSink）
 */
public class MonitorService extends Service {

    private static final String TAG = "QVX7N";
    public static final String CHANNEL_STATUS = "spywe-status";
    public static final String CHANNEL_ALERT = "spywe-alert";
    private static final int NOTIFICATION_ID = 7;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable ticker;
    private long startedAt;
    private Core core;

    @Override
    public void onCreate() {
        super.onCreate();
        startedAt = System.currentTimeMillis();
        core = Core.get(this);
        core.ensureServer();
        core.startLoop();

        NotificationManager nm = getSystemService(NotificationManager.class);
        // IMPORTANCE_LOW：常驻通知不弹横幅、不发声，但一直可见
        NotificationChannel statusCh = new NotificationChannel(
                CHANNEL_STATUS, "监控运行状态", NotificationManager.IMPORTANCE_LOW);
        statusCh.setShowBadge(false);
        statusCh.setDescription("显示抓取是否还在运行");
        nm.createNotificationChannel(statusCh);

        NotificationChannel alertCh = new NotificationChannel(
                CHANNEL_ALERT, "余额提醒", NotificationManager.IMPORTANCE_HIGH);
        alertCh.setDescription("余额告急时提醒充值");
        nm.createNotificationChannel(alertCh);

        core.setAlertSink(new Core.AlertSink() {
            @Override
            public void onAlert(String title, String text) {
                sendAlert(title, text);
            }
        });

        startForeground(NOTIFICATION_ID, buildStatusNotification("启动中…"));
        Log.i(TAG, "前台服务已启动");

        ticker = new Runnable() {
            @Override
            public void run() {
                refreshStatus();
                handler.postDelayed(this, 30_000L);
            }
        };
        handler.postDelayed(ticker, 5_000L);

        // 今天一次都还没采过就先采一次：用户点开 App 应该直接看到余额，
        // 而不是一个空面板。这与「自动查询」开关无关——开关管的是按计划定时抓，
        // 这里只是把「当前状态」拉回来一次。
        if (core.samplesToday() == 0) {
            Log.i(TAG, "今日尚无读数，先做一次初始采集");
            core.refreshAll("startup");
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (core != null) {
            core.stopLoop();
            core.setAlertSink(null);
        }
        if (ticker != null) {
            handler.removeCallbacks(ticker);
        }
        super.onDestroy();
    }

    /** 状态行：明确写出「下次几点 + 今天真的采到几次」，停了能一眼看出 */
    private void refreshStatus() {
        try {
            String line;
            if (!core.autoEnabled) {
                line = "自动查询未开启（仅手动刷新）";
            } else if (core.nextRunAt == null) {
                line = "已开启，但没有可用的计划时刻";
            } else {
                long mins = Math.max(0, (core.nextRunAt - System.currentTimeMillis()) / 60_000L);
                String when = mins < 60 ? mins + " 分钟后" : fmtHourMin(core.nextRunAt);
                line = "下次 " + when;
            }
            // 真实采集次数：拿它判断是否还在工作，比计划进度可靠
            line += " · 今日已采集 " + core.samplesToday() + " 次";
            long alive = (System.currentTimeMillis() - startedAt) / 60_000L;
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.notify(NOTIFICATION_ID, buildStatusNotification(line + " · 已运行 " + alive + " 分钟"));
        } catch (Exception e) {
            Log.w(TAG, "刷新状态通知失败: " + e.getMessage());
        }
    }

    private static String fmtHourMin(long ts) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        return String.format("%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY),
                c.get(java.util.Calendar.MINUTE));
    }

    private Notification buildStatusNotification(String line) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_STATUS)
                .setContentTitle("SpyWE")
                .setContentText(line)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void sendAlert(String title, String text) {
        try {
            Intent open = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, CHANNEL_ALERT)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            getSystemService(NotificationManager.class).notify(8, n);
            Log.i(TAG, "余额告警已发送: " + title);
        } catch (Exception e) {
            Log.w(TAG, "发送告警失败: " + e.getMessage());
        }
    }
}
