package io.qvx7n.meter;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 只监听 127.0.0.1 的迷你 HTTP 服务。
 *
 * 存在的意义：让现有 Web 面板（assets/public）一行不改地在 WebView 里跑 ——
 * app.js 调用的 /api/* 全部由这里按 PC 版同样的形状应答。
 *
 * 线程模型：HTTP 线程只做「解析请求 → 投递到主线程 → 等结果 → 写响应」。
 * Core 的状态只在主线程改，避免两边并发读写 JSON。
 */
public final class LocalServer {

    private static final String TAG = "QVX7N";
    public static final int PORT = 8770;

    private final Context app;
    private final Core core;
    private ServerSocket socket;

    LocalServer(Context app, Core core) {
        this.app = app;
        this.core = core;
    }

    public void start() throws IOException {
        socket = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "qvx7n-http");
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        while (!socket.isClosed()) {
            try {
                final Socket conn = socket.accept();
                Thread h = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(conn);
                    }
                }, "qvx7n-conn");
                h.setDaemon(true);
                h.start();
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    Log.w(TAG, "accept 失败: " + e.getMessage());
                }
            }
        }
    }

    // ------------------------------------------------------------------ 处理

    private void handle(Socket conn) {
        try {
            InputStream in = conn.getInputStream();
            String head = readHead(in);
            if (head == null) {
                return;
            }
            String[] lines = head.split("\r\n");
            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) {
                return;
            }
            String method = reqLine[0];
            String target = reqLine[1];

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(c + 1).trim());
                }
            }

            int len = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    len = Integer.parseInt(cl.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            String body = "";
            if (len > 0) {
                byte[] buf = new byte[len];
                int read = 0;
                while (read < len) {
                    int n = in.read(buf, read, len - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }

            if (path.startsWith("/api/")) {
                handleApi(conn, method, path, query, body);
            } else {
                serveAsset(conn, path);
            }
        } catch (Exception e) {
            Log.w(TAG, "请求处理异常: " + e);
        } finally {
            try {
                conn.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 读到 \r\n\r\n 为止 */
    private String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        int state = 0;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (b == '\r') {
                state = (state == 0 || state == 2) ? state + 1 : 0;
            } else if (b == '\n') {
                if (state == 1) {
                    state = 2;
                } else if (state == 3) {
                    return buf.toString("UTF-8");
                } else {
                    state = 0;
                }
            } else {
                state = 0;
            }
            if (buf.size() > 64 * 1024) {
                return null;
            }
        }
        return buf.size() > 0 ? buf.toString("UTF-8") : null;
    }

    // -------------------------------------------------------------------- API

    /** 在主线程执行 work，把返回的 JSON 文本写回；超时保护 30 秒 */
    private void onMain(Socket conn, MainWork work) {
        final Object lock = new Object();
        final String[] holder = new String[1];
        core.runOnMain(new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    holder[0] = work.run();
                    lock.notifyAll();
                }
            }
        });
        synchronized (lock) {
            long deadline = System.currentTimeMillis() + 30_000L;
            while (holder[0] == null && System.currentTimeMillis() < deadline) {
                try {
                    lock.wait(Math.max(1, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        try {
            writeResponse(conn, "200 OK", "application/json; charset=utf-8",
                    (holder[0] == null ? "{}" : holder[0]).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private interface MainWork {
        String run();
    }

    private void handleApi(Socket conn, String method, String path, String query, String body)
            throws IOException {
        if (path.equals("/api/state")) {
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    return core.buildState().toString();
                }
            });
            return;
        }
        if (path.equals("/api/history")) {
            final int hours = parseHours(query, 72);
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    return core.history(hours, 300).toString();
                }
            });
            return;
        }
        if (path.equals("/api/series")) {
            final String key = param(query, "key");
            final int hours = parseHours(query, 168);
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    JSONArray a = core.seriesOf(key, hours);
                    return a == null ? "{\"error\":\"未知表计\"}" : a.toString();
                }
            });
            return;
        }
        if (path.equals("/api/refresh") && method.equals("POST")) {
            // 采集是异步的：触发后等 refreshing 落回 false，再回最新状态。
            // 不能在 HTTP 线程上直接轮询 Core 以外的共享可变对象——refreshing 是 volatile，安全。
            core.refreshAll("manual");
            long deadline = System.currentTimeMillis() + 45_000L;
            while (core.refreshing && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    break;
                }
            }
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    return core.buildState().toString();
                }
            });
            return;
        }
        if (path.equals("/api/auto") && method.equals("POST")) {
            final JSONObject b = parse(body);
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    // getBoolean 抛受检的 JSONException，MainWork.run() 不声明抛出，必须自己兜住
                    try {
                        if (b == null || !b.has("enabled") || !(b.opt("enabled") instanceof Boolean)) {
                            return "{\"error\":\"enabled 必须是布尔值\"}";
                        }
                        core.setAutoEnabled(b.getBoolean("enabled"));
                        return core.buildState().toString();
                    } catch (Exception e) {
                        return "{\"error\":\"" + safe(e.getMessage()) + "\"}";
                    }
                }
            });
            return;
        }
        if (path.equals("/api/schedule") && method.equals("POST")) {
            final JSONObject b = parse(body);
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    return applySchedule(b);
                }
            });
            return;
        }
        if (path.equals("/api/recharge") && method.equals("POST")) {
            final JSONObject b = parse(body);
            onMain(conn, new MainWork() {
                @Override
                public String run() {
                    return applyRecharge(b);
                }
            });
            return;
        }
        writeResponse(conn, "404 Not Found", "application/json; charset=utf-8",
                "{\"error\":\"no such api\"}".getBytes(StandardCharsets.UTF_8));
    }

    private String applySchedule(JSONObject b) {
        try {
            if (b == null) {
                return "{\"error\":\"请求体不是合法 JSON\"}";
            }
            if ("reset".equals(b.optString("action"))) {
                core.setScheduleOverride("workday", null);
                core.setScheduleOverride("offday", null);
                Log.i(TAG, "查询计划已恢复默认");
                return core.buildState().toString();
            }
            for (String kind : new String[]{"workday", "offday"}) {
                if (!b.has(kind)) {
                    continue;
                }
                Object raw = b.get(kind);
                if (!(raw instanceof JSONArray)) {
                    return "{\"error\":\"" + kind + " 必须是分钟数数组\"}";
                }
                JSONArray src = (JSONArray) raw;
                JSONArray list = new JSONArray();
                java.util.Set<Integer> seen = new java.util.HashSet<>();
                for (int i = 0; i < src.length(); i++) {
                    double d = src.optDouble(i, Double.NaN);
                    if (Double.isNaN(d)) {
                        return "{\"error\":\"" + kind + " 含非法时刻\"}";
                    }
                    int v = (int) Math.round(d);
                    if (v < 0 || v > 1439) {
                        return "{\"error\":\"" + kind + " 含非法时刻: " + v + "\"}";
                    }
                    if (seen.add(v)) {
                        list.put(v);
                    }
                }
                java.util.List<Integer> sorted = new java.util.ArrayList<>(seen);
                java.util.Collections.sort(sorted);
                JSONArray clean = new JSONArray();
                for (int v : sorted) {
                    clean.put(v);
                }
                core.setScheduleOverride(kind, clean);
            }
            return core.buildState().toString();
        } catch (Exception e) {
            return "{\"error\":\"" + safe(e.getMessage()) + "\"}";
        }
    }

    private String applyRecharge(JSONObject b) {
        try {
            if (b == null) {
                return "{\"error\":\"请求体不是合法 JSON\"}";
            }
            String key = b.optString("key", null);
            long ts = (long) b.optDouble("ts", 0);
            if (key == null || !core.hasMeterKey(key)) {
                return "{\"error\":\"未知表计: " + safe(key) + "\"}";
            }
            if (ts <= 0) {
                return "{\"error\":\"缺少断点时间 ts\"}";
            }
            if (core.findJump(key, ts) == null) {
                return "{\"error\":\"该时间点不是余量上升断点，拒绝写入\"}";
            }
            String id = Core.rechargeId(key, ts);
            Object amt = b.opt("amountYuan");
            double amount = amt instanceof Number ? ((Number) amt).doubleValue() : Double.NaN;
            if (amt == null || amt == JSONObject.NULL || !(amount > 0)) {
                core.clearRecharge(id);
                return core.buildState().toString();
            }
            core.recordRecharge(id, amount);
            Log.i(TAG, "补录充值: " + id + " = " + amount + " 元");
            return core.buildState().toString();
        } catch (Exception e) {
            return "{\"error\":\"" + safe(e.getMessage()) + "\"}";
        }
    }

    private static JSONObject parse(String body) {
        if (body == null || body.trim().isEmpty()) {
            return new JSONObject();
        }
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static String safe(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\':
                    out.append("\\\\");
                    break;
                case '"':
                    out.append("\\\"");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    // 控制字符必须转义，否则整个响应体不是合法 JSON
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    private static String param(String query, String name) {
        for (String kv : query.split("&")) {
            int e = kv.indexOf('=');
            if (e > 0 && kv.substring(0, e).equals(name)) {
                try {
                    return java.net.URLDecoder.decode(kv.substring(e + 1), "UTF-8");
                } catch (Exception ex) {
                    return kv.substring(e + 1);
                }
            }
        }
        return null;
    }

    private static int parseHours(String query, int fallback) {
        String v = param(query, "hours");
        if (v == null) {
            return fallback;
        }
        try {
            int n = Integer.parseInt(v);
            return n > 0 ? n : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // -------------------------------------------------------------- 静态资源

    private void serveAsset(Socket conn, String path) throws IOException {
        String name = path.equals("/") ? "index.html" : decode(path.substring(1));
        if (name.contains("..")) {
            writeResponse(conn, "403 Forbidden", "text/plain; charset=utf-8",
                    "forbidden".getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] data;
        try {
            InputStream is = app.getAssets().open("public/" + name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            is.close();
            data = out.toByteArray();
        } catch (IOException e) {
            writeResponse(conn, "404 Not Found", "text/plain; charset=utf-8",
                    ("not found: " + name).getBytes(StandardCharsets.UTF_8));
            return;
        }
        writeResponse(conn, "200 OK", contentType(name), data);
    }

    private static String decode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String contentType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (n.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (n.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (n.endsWith(".png")) {
            return "image/png";
        }
        if (n.endsWith(".svg")) {
            return "image/svg+xml";
        }
        return "application/octet-stream";
    }

    private void writeResponse(Socket conn, String status, String type, byte[] data)
            throws IOException {
        OutputStream os = new BufferedOutputStream(conn.getOutputStream());
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        os.write(head.getBytes(StandardCharsets.UTF_8));
        os.write(data);
        os.flush();
    }
}