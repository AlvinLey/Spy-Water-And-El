package io.qvx7n.meter;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 开机（以及升级安装后）自动拉起前台服务。
 *
 * 注意：国产 ROM 还要求系统设置里打开「自启动」白名单，这个没有 API 能替用户开。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "QVX7N";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        Intent svc = new Intent(context, MonitorService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
            // 开机后补采一次：排期循环依赖 lastSlotTs，但重启期间错过的时刻只会在
            // 下一次 tick 判定「落后」而补一次；这里显式触发，让面板开机就有数据。
            Core.get(context).ensureServer();
            Core.get(context).refreshAll("boot");
            Log.i(TAG, "开机自启: 已请求启动前台服务并补采 (" + action + ")");
        } catch (Exception e) {
            // Android 14+ 对部分前台服务类型在后台启动有限制，这里不能崩
            Log.w(TAG, "开机自启失败: " + e.getMessage());
        }
    }
}