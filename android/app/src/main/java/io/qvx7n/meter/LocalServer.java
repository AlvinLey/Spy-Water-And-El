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
 * 存在的意义：让现有 Web 面板（public/index.html + app.js + style.css）**一行不改**就能在
 * WebView 里跑起来 —— 它调用的 /api/xxx 接口由这里按同样的形状应答。
 * 没有用任何第三方 HTTP 库，纯 ServerSocket。
 */
public final class LocalServer {

    private static final String TAG = "QVX7N";
    public static final int PORT = 8770;

    private final Context app;
    private final Core core;
    private ServerSocket socket;
    private Thread acceptThread;

    LocalServer(Context app, Core core) {
        this.app = app;
        this.core = core;
    }

    public void start() throws IOException {
        // 只绑回环地址：手机浏览器能看，同一个 WiFi 下的别人看不到
        socket = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "qvx7n-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (!socket.isClosed()) {
            try {
                final Socket conn = socket.accept();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(conn);
                    }
                }, "qvx7n-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    Log.w(TAG, "accept 失败: " + e.getMessage());
                }
            }
        }
    }

    // ------------------------------------------------------------------ 请求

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

    /** 读到空行（\r\n\r\n）为止，返回请求头全文 */
    private String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        int state = 0;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            // 匹配 \r\n\r\n
            if (b == '\r') {
                if (state == 0 || state == 2) {
                    state++;
                } else {
                    state = 0;
                }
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

    private void handleApi(Socket conn, String method, String path, String query, String body)
            throws IOException {
        String json;
        switch (path) {
            case "/api/state":
                json = stateJson();
                break;
            case "/api/history":
                json = "[]";
                break;
            case "/api/series":
                json = "[]";
                break;
            case "/api/refresh":
            case "/api/auto":
            case "/api/schedule":
            case "/api/recharge":
                // 第 1 步：写接口先回 echo，确认 POST + body 通路打通
                json = "{\"scaffold\":true,\"echo\":\"" + escape(body) + "\"}";
                break;
            default:
                writeResponse(conn, "404 Not Found", "application/json; charset=utf-8",
                        "{\"error\":\"no such api\"}".getBytes(StandardCharsets.UTF_8));
                return;
        }
        writeResponse(conn, "200 OK", "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 面板要的状态。第 1 步只给最小但形状正确的骨架，保证前端不报错、能渲染空态。
     * 后续步骤把 meters / usage / jumps / schedule 真实内容填进来。
     */
    private String stateJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("now", System.currentTimeMillis());
            root.put("lastRefreshAt", JSONObject.NULL);
            root.put("lastRefreshError", JSONObject.NULL);
            root.put("meters", new JSONArray());

            JSONObject counts = new JSONObject();
            counts.put("workday", 0);
            counts.put("offday", 0);

            JSONObject auto = new JSONObject();
            auto.put("enabled", false);
            auto.put("nextRunAt", JSONObject.NULL);
            auto.put("todayIsWorkday", true);
            auto.put("todaySlots", new JSONArray());
            auto.put("counts", counts);
            root.put("auto", auto);

            JSONObject overridden = new JSONObject();
            overridden.put("workday", false);
            overridden.put("offday", false);

            JSONObject defaults = new JSONObject();
            defaults.put("workday", new JSONArray());
            defaults.put("offday", new JSONArray());

            JSONObject schedule = new JSONObject();
            schedule.put("workdaySlots", new JSONArray());
            schedule.put("offdaySlots", new JSONArray());
            schedule.put("counts", counts);
            schedule.put("todayIsWorkday", true);
            schedule.put("todaySlots", new JSONArray());
            schedule.put("overridden", overridden);
            schedule.put("defaults", defaults);
            root.put("schedule", schedule);

            return root.toString();
        } catch (Exception e) {
            Log.e(TAG, "组装状态失败", e);
            return "{}";
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    // -------------------------------------------------------------- 静态资源

    private void serveAsset(Socket conn, String path) throws IOException {
        String name = path.equals("/") ? "index.html" : path.substring(1);
        // 防目录穿越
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