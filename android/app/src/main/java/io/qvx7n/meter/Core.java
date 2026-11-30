package io.qvx7n.meter;

import android.content.Context;
import android.util.Log;

/**
 * 全局状态的唯一持有者。
 *
 * Service 和本地 HTTP 服务都从这里拿数据，避免互相持有引用。
 * 第 1 步只有「本地 HTTP 服务 + 占位状态」；抓取/排期/存储在后续步骤填进来。
 */
public final class Core {

    private static final String TAG = "QVX7N";
    private static Core instance;

    public static synchronized Core get(Context ctx) {
        if (instance == null) {
            instance = new Core(ctx.getApplicationContext());
        }
        return instance;
    }

    private final Context app;
    private LocalServer server;

    private Core(Context app) {
        this.app = app;
    }

    /** 幂等启动本地 HTTP 服务（只监听 127.0.0.1，局域网访问不到） */
    public synchronized void ensureServer() {
        if (server != null) {
            return;
        }
        server = new LocalServer(app, this);
        try {
            server.start();
            Log.i(TAG, "本地面板已监听 http://127.0.0.1:" + LocalServer.PORT + "/");
        } catch (Exception e) {
            Log.e(TAG, "本地面板启动失败: " + e.getMessage(), e);
        }
    }

    /** 面板地址，供 Activity 加载 */
    public String panelUrl() {
        return "http://127.0.0.1:" + LocalServer.PORT + "/";
    }
}