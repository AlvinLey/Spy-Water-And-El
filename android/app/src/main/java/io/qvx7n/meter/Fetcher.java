package io.qvx7n.meter;

import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抓取 + 解析，逐条对齐 PC 版 server.js 的实现。
 *
 * 关键点（PC 版验证过的事实）：
 *   · 页面带环境判断脚本，UA 必须含 AlipayClient 且 URL 已带 &by=ali，
 *     否则只返回「本浏览器暂不支持」的空壳页 —— 服务端等价替代了扫码。
 *   · 「剩余金额」的正则要求 元 后紧跟 </span>，否则会误吃到 元/kWh 那一行。
 *   · 空壳页里的 $.alert('…') 要尽力挖出来当失败原因，不然界面上只有没信息量的
 *     「页面未包含余额信息」。
 */
public final class Fetcher {

    private static final String TAG = "QVX7N";

    // 与 PC 版完全一致的正则锚点
    private static final Pattern RE_NAME =
            Pattern.compile("font-weight:\\s*bold;\\s*color:\\s*#0063F7;[^>]*>([^<]+)<",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_METID =
            Pattern.compile("id=\"metid\"[^>]*>([^<]+)<", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_QTY_POWER =
            Pattern.compile("剩余电量:[\\s\\S]{0,600}?<label[^>]*>(-?[\\d.]+)</label>\\s*<span>\\s*kWh",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_QTY_WATER =
            Pattern.compile("剩余水量:[\\s\\S]{0,600}?<label[^>]*>(-?[\\d.]+)</label>\\s*<span>\\s*m(?:³|3)",
                    Pattern.CASE_INSENSITIVE);
    // 注意 元\s*</i —— 必须以 </ 收尾，防止匹配到「元/kWh」
    private static final Pattern RE_AMOUNT =
            Pattern.compile("剩余金额:[\\s\\S]{0,600}?<label[^>]*>(-?[\\d.]+)</label>\\s*<span>\\s*元\\s*</",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PRICE_POWER =
            Pattern.compile("综合费用:[\\s\\S]{0,600}?<label[^>]*>([\\d.]+)</label>\\s*<span>\\s*元/kWh",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_PRICE_WATER =
            Pattern.compile("综合费用:[\\s\\S]{0,600}?<label[^>]*>([\\d.]+)</label>\\s*<span>\\s*元/m(?:³|3)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_ALERT =
            Pattern.compile("\\$\\.alert\\(\\s*'([^']+)'");
    private static final Pattern RE_ALERT_D =
            Pattern.compile("\\$\\.alert\\(\\s*\"([^\"]+)\"");

    /** 一次读数的结果 JSON；失败时 ok=false + error */
    public static JSONObject readOnce(JSONObject meter) {
        long ts = System.currentTimeMillis();
        JSONObject base = new JSONObject();
        try {
            base.put("ts", ts);
            base.put("key", meter.getString("key"));
            base.put("label", meter.getString("label"));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        try {
            String html = fetchHtml(meter.getString("url"));
            if (html == null) {
                base.put("ok", false);
                base.put("error", "HTTP -1");
                return base;
            }
            JSONObject parsed = parseMeterPage(meter.optString("kind", "electricity"), html);
            // 注意：安卓的 org.json 没有 keySet()，只有 keys()（Iterator<String>）和 names()
            java.util.Iterator<String> it = parsed.keys();
            while (it.hasNext()) {
                String k = it.next();
                base.put(k, parsed.get(k));
            }
            return base;
        } catch (Exception err) {
            try {
                base.put("ok", false);
                base.put("error", err.getMessage() == null ? String.valueOf(err) : err.getMessage());
            } catch (Exception ignored) {
            }
            return base;
        }
    }

    /** GET 页面，跟随重定向（最多 5 跳），UTF-8 解码 */
    private static String fetchHtml(String url) throws Exception {
        String target = url;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(Config.REQUEST_TIMEOUT_MS);
            conn.setReadTimeout(Config.REQUEST_TIMEOUT_MS);
            // 必须自己处理跳转：页面会 302 到同址 + &by=ali，而 Java 自动跟随后不会重发自定义 UA，
            // 落地请求一旦丢了 AlipayClient，服务端只回「本浏览器暂不支持」的空壳页。
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", Config.ALIPAY_UA);
            conn.setRequestProperty("Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");

            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    return null;
                }
                target = new URL(new URL(target), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                Log.w(TAG, "HTTP " + code + " @ " + target);
                return null;
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
            conn.disconnect();
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
        return null;
    }

    private static Double num(Pattern re, String html) {
        Matcher m = re.matcher(html);
        if (!m.find()) {
            return null;
        }
        try {
            double v = Double.parseDouble(m.group(1));
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String str(Pattern re, String html) {
        Matcher m = re.matcher(html);
        return m.find() ? m.group(1).trim() : null;
    }

    /** 从空壳页里挖 $.alert('…') / 已知文案 */
    private static String detectShellError(String html) {
        StringBuilder msgs = new StringBuilder();
        for (Pattern p : new Pattern[]{RE_ALERT, RE_ALERT_D}) {
            Matcher m = p.matcher(html);
            while (m.find()) {
                if (msgs.length() > 0) {
                    msgs.append(" / ");
                }
                msgs.append(m.group(1));
            }
        }
        if (msgs.length() > 0) {
            return msgs.toString();
        }
        if (html.contains("本浏览器暂不支持")) {
            return "服务端判定为非支付宝环境";
        }
        if (html.contains("二维码过旧")) {
            return "二维码已过期";
        }
        return null;
    }

    public static JSONObject parseMeterPage(String kind, String html) {
        JSONObject r = new JSONObject();
        try {
            boolean water = "water".equals(kind);
            Double amount = num(RE_AMOUNT, html);
            if (amount == null) {
                String reason = detectShellError(html);
                r.put("ok", false);
                r.put("error", reason != null ? reason
                        : "页面未包含余额信息（长度 " + html.length() + "）");
                return r;
            }
            Double qty = num(water ? RE_QTY_WATER : RE_QTY_POWER, html);
            Double price = num(water ? RE_PRICE_WATER : RE_PRICE_POWER, html);
            r.put("ok", true);
            r.put("account", nullable(str(RE_NAME, html)));
            r.put("meterNo", nullable(str(RE_METID, html)));
            r.put("amount", amount);
            r.put("qty", nullable(qty));
            r.put("qtyUnit", water ? "m³" : "kWh");
            r.put("unitPrice", nullable(price));
            r.put("priceUnit", water ? "元/m³" : "元/kWh");
            return r;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** org.json 的 NULL 哨兵：JSONObject.put(key, null) 会删除键，显式保留 null 要用它 */
    private static Object nullable(Object v) {
        return v == null ? JSONObject.NULL : v;
    }

    private Fetcher() {
    }
}