package io.qvx7n.meter;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * 只有一件事：把本地面板装进 WebView。
 *
 * 界面的全部逻辑仍在 assets/public 里的 HTML+JS 中，这个 Activity 不做业务。
 */
public class MainActivity extends Activity {

    private static final String TAG = "QVX7N";
    private static final int REQ_NOTIF = 101;

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 先把本地服务拉起来，再加载页面，避免 WebView 先看到连接失败
        Core core = Core.get(this);
        core.ensureServer();

        // 前台服务必须在 Activity 可见时拉起（Android 8+ 后台启动受限）
        Intent svc = new Intent(this, MonitorService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        askNotificationPermission();
        askIgnoreBatteryOptimizations();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(false);
        WebView.setWebContentsDebuggingEnabled(true);

        // 本地服务偶发没就绪时，WebView 会显示 Android 默认错误页并停在那里。
        // 拦截主帧加载错误：重试几次，仍失败就换系统浏览器兜底，别把用户关在错误页里。
        web.setWebViewClient(new WebViewClient() {
            private int retries = 0;

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                         WebResourceError error) {
                if (!request.isForMainFrame()) {
                    return; // 子资源（图片等）失败不触发整页重试
                }
                if (retries < 3) {
                    retries++;
                    android.util.Log.w(TAG, "面板加载失败，第 " + retries + " 次重试: "
                            + error.getDescription());
                    web.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            web.loadUrl(core.panelUrl());
                        }
                    }, 800L);
                    return;
                }
                try {
                    // WebViewClient 不是 Activity，startActivity 必须显式指定外层实例
                    MainActivity.this.startActivity(
                            new Intent(Intent.ACTION_VIEW, Uri.parse(core.panelUrl())));
                } catch (Exception ignored) {
                }
            }
        });

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web.loadUrl(core.panelUrl());
        Log.i(TAG, "加载面板 " + core.panelUrl());
    }

    /** Android 13 起通知必须动态授权，否则前台服务的常驻通知不显示 */
    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }
    }

    /**
     * 引导用户把本 App 加入电池优化白名单。
     * 这一步没有 API 能替用户点，只能跳到系统页面。
     */
    private void askIgnoreBatteryOptimizations() {
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "无法直接请求电池白名单，请手动在系统设置中允许后台运行: " + e.getMessage());
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    @SuppressWarnings("deprecation") // onBackPressed 在 API 33+ 被标记过时，但各版本行为一致，
                                     // 且 WebView 返回键需要它；改用 OnBackInvokedCallback 会让
                                     // 最低版本分支变复杂，收益不值。
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        // 返回键不停止服务，只是把界面退到后台
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}