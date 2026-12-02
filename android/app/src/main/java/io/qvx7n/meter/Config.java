package io.qvx7n.meter;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 内置配置：表计、默认查询计划、抓取参数。
 *
 * 与 PC 版 config.json 内容一致，但打包进 APK（安装目录只读）。
 * 用户可改的东西一律走 data/ 下的 JSON，不放这里。
 */
public final class Config {

    public static final String ALIPAY_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Mobile/15E148 Ariver/1.1.0 AliApp(AP/10.5.0) Nebula "
                    + "AlipayClient/10.5.0";

    public static final int REQUEST_TIMEOUT_MS = 20000;
    public static final int HISTORY_LIMIT = 3000;

    /** 历史保留天数：只留近两周。每日用量柱状图也只展示这个范围。 */
    public static final int RETENTION_DAYS = 14;

    /** 生效计划的骨架：workdays + workday/offday 两份规则 */
    public static JSONObject defaultSchedule() {
        try {
            JSONObject s = new JSONObject();
            JSONArray wds = new JSONArray();
            for (int d : new int[]{1, 2, 3, 4, 5}) {
                wds.put(d);
            }
            s.put("workdays", wds);

            JSONObject workday = new JSONObject();
            JSONArray wev = new JSONArray();
            wev.put(window("07:00", "09:30", 30));
            wev.put(window("19:00", "24:00", 60));
            workday.put("everyMinutes", wev);
            JSONArray wat = new JSONArray();
            wat.put("12:00");
            wat.put("13:00");
            wat.put("18:30");
            workday.put("at", wat);
            s.put("workday", workday);

            JSONObject offday = new JSONObject();
            JSONArray oev = new JSONArray();
            oev.put(window("00:00", "23:00", 60));
            offday.put("everyMinutes", oev);
            offday.put("at", new JSONArray());
            s.put("offday", offday);
            return s;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject window(String from, String to, int step) throws Exception {
        JSONObject w = new JSONObject();
        w.put("from", from);
        w.put("to", to);
        w.put("step", step);
        return w;
    }

    /** 两块表的定义，字段与 PC 版 config.json 的 meters 一一对应 */
    public static JSONArray meters() {
        try {
            JSONArray a = new JSONArray();
            // 提醒档位按用户的定义：
            //   电费看「剩余电量」，10 / 5 / 3 / 1 度
            //   水费看「剩余金额」，10 / 5 / 3 / 1 元
            a.put(meter("power", "电费", "electricity",
                    "http://www.wap.cnyiot.com/nat/nat.aspx?id=CzyPCoIUDGHGfzcBFU29VA%3D%3D&by=ali",
                    "qr-power.jpg", "qty", "度", new double[]{10, 5, 3, 1}));
            a.put(meter("water", "水费", "water",
                    "http://www.wap.cnyiot.com/nat/nat.aspx?id=JRNop%2F9PW94pjZPniuaq8g%3D%3D&by=ali",
                    "qr-water.jpg", "amount", "元", new double[]{10, 5, 3, 1}));
            return a;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * @param alertMetric 提醒依据：qty = 剩余量，amount = 剩余金额
     * @param alertUnit   提醒里显示的单位（度 / 元）
     * @param alertLevels 提醒档位，从高到低；跌破某一档时提醒一次
     */
    private static JSONObject meter(String key, String label, String kind, String url, String qr,
                                    String alertMetric, String alertUnit, double[] alertLevels)
            throws Exception {
        JSONObject m = new JSONObject();
        m.put("key", key);
        m.put("label", label);
        m.put("kind", kind);
        m.put("account", "缪家宅53-104");
        m.put("qrImage", qr);
        m.put("url", url);
        m.put("warnAmount", 30);
        m.put("dangerAmount", 10);
        m.put("alertMetric", alertMetric);
        m.put("alertUnit", alertUnit);
        JSONArray lv = new JSONArray();
        for (int i = 0; i < alertLevels.length; i++) {
            lv.put(alertLevels[i]);
        }
        m.put("alertLevels", lv);
        return m;
    }

    private Config() {
    }
}