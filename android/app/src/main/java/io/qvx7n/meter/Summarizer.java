package io.qvx7n.meter;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 统计口径 —— PC 版 server.js summarize() 的移植。
 *
 * 三条必须保住的语义（都是踩出来的）：
 *   · 用量用「剩余量差」而不是金额差，单价变了不影响用量；
 *   · 余量上升 = 充值/换表，程序不猜充入额：未补录 → pending 并从曲线剔除该段，
 *     已补录 → 消耗 = 上次余量 + 金额/单价 − 本次余量 反推，反推出负 → invalid 不落库；
 *   · 速率只在「最近一次断点之后的连续下降段」里算，否则充值后基准变负，
 *     「预计可用」会空转一整天。
 */
public final class Summarizer {

    public static JSONObject summarize(JSONObject meter, JSONArray okReadings, JSONArray allReadings,
                                       JSONObject recharges) {
        try {
            JSONObject s = new JSONObject();
            s.put("key", meter.getString("key"));
            s.put("label", meter.getString("label"));
            s.put("kind", meter.getString("kind"));
            s.put("account", nullable(meter.optString("account", null)));
            if (meter.has("qrImage")) {
                s.put("qrImage", meter.get("qrImage"));
            }
            s.put("warnAmount", meter.opt("warnAmount"));
            s.put("dangerAmount", meter.opt("dangerAmount"));

            JSONObject latest = okReadings.length() > 0
                    ? okReadings.getJSONObject(okReadings.length() - 1) : null;
            s.put("latest", nullable(latest));
            s.put("samples", okReadings.length());
            s.put("costPerHour", JSONObject.NULL);
            s.put("daysLeft", JSONObject.NULL);
            s.put("trend", new JSONArray());
            s.put("usage", new JSONArray());
            s.put("jumps", new JSONArray());
            s.put("stretchHours", 0);
            s.put("status", "unknown");
            s.put("statusText", "暂无数据");
            s.put("error", JSONObject.NULL);

            if (latest == null) {
                // 没有成功读数时，把最后一条失败原因带出去（形状同 PC 版）：
                // raw 取「全部读数」的最后一条（含失败项），所以这里用 allReadings。
                JSONObject raw = allReadings.length() > 0
                        ? allReadings.getJSONObject(allReadings.length() - 1) : null;
                if (raw != null) {
                    s.put("error", raw.has("error") && !raw.isNull("error")
                            ? raw.get("error") : JSONObject.NULL);
                    String acct = raw.optString("account", null);
                    if (acct != null) {
                        s.put("account", acct);
                    }
                }
                return s;
            }

            String latestAccount = latest.optString("account", null);
            if (latestAccount != null) {
                s.put("account", latestAccount);
            }
            s.put("meterNo", nullable(latest.opt("meterNo")));
            s.put("qty", nullable(latest.opt("qty")));
            s.put("qtyUnit", nullable(latest.opt("qtyUnit")));
            s.put("unitPrice", nullable(latest.opt("unitPrice")));
            s.put("priceUnit", nullable(latest.opt("priceUnit")));

            long now = latest.getLong("ts");

            // trend：最近 200 条成功读数
            JSONArray trend = new JSONArray();
            int fromIdx = Math.max(0, okReadings.length() - 200);
            for (int i = fromIdx; i < okReadings.length(); i++) {
                JSONObject r = okReadings.getJSONObject(i);
                JSONObject t = new JSONObject();
                t.put("ts", r.get("ts"));
                t.put("amount", r.get("amount"));
                t.put("qty", nullable(r.opt("qty")));
                trend.put(t);
            }
            s.put("trend", trend);

            Double price = latest.isNull("unitPrice") ? null : latest.optDouble("unitPrice", Double.NaN);
            if (price != null && !Double.isFinite(price)) {
                price = null;
            }

            JSONArray usage = new JSONArray();
            JSONArray jumps = new JSONArray();
            boolean pendingBreak = false;

            // 按本地日期聚合，供「每日用量」表和日消耗使用
            java.text.SimpleDateFormat dayFmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault());
            java.util.LinkedHashMap<String, double[]> dayUsage = new java.util.LinkedHashMap<>();
            java.util.LinkedHashMap<String, int[]> dayJumps = new java.util.LinkedHashMap<>();

            for (int i = 1; i < trend.length(); i++) {
                JSONObject a = trend.getJSONObject(i - 1);
                JSONObject b = trend.getJSONObject(i);
                if (a.isNull("qty") || b.isNull("qty")) {
                    continue;
                }
                double qa = a.getDouble("qty");
                double qb = b.getDouble("qty");
                double delta = qa - qb;
                long dtMs = b.getLong("ts") - a.getLong("ts");
                double hours = round2(dtMs / 3600000.0);

                if (delta < 0) {
                    double gained = round4(-delta);
                    String id = Core.rechargeId(meter.getString("key"), b.getLong("ts"));
                    JSONObject rec = recharges.isNull(id) ? null : recharges.optJSONObject(id);

                    JSONObject jump = new JSONObject();
                    jump.put("ts", b.get("ts"));
                    jump.put("from", a.get("ts"));
                    jump.put("hours", hours);
                    jump.put("qtyFrom", qa);
                    jump.put("qtyTo", qb);
                    jump.put("amountFrom", a.get("amount"));
                    jump.put("amountTo", b.get("amount"));
                    jump.put("gained", gained);
                    jump.put("unitPrice", nullable(price));
                    jump.put("status", "pending");
                    jump.put("rechargeYuan", JSONObject.NULL);
                    jump.put("recoveredUsage", JSONObject.NULL);
                    jump.put("error", JSONObject.NULL);

                    boolean recorded = false;
                    if (rec != null && rec.has("amountYuan") && !rec.isNull("amountYuan")) {
                        double yuan = rec.getDouble("amountYuan");
                        jump.put("rechargeYuan", yuan);
                        if (price == null || price <= 0) {
                            jump.put("status", "invalid");
                            jump.put("error", "该表单价未知，无法把金额换算成余量");
                        } else {
                            double rechargeQty = yuan / price;
                            double consumed = round4(qa + rechargeQty - qb);
                            if (consumed < -1e-6) {
                                jump.put("status", "invalid");
                                jump.put("error", "按 " + yuan + " 元反推该段消耗为 " + consumed + " "
                                        + latest.optString("qtyUnit", "") + "，不可能为负，请核对金额");
                            } else {
                                jump.put("status", "recorded");
                                jump.put("recoveredUsage", consumed);
                                JSONObject u = usagePoint(a, b, consumed, hours, pendingBreak, true, yuan);
                                usage.put(u);
                                accumulateDay(dayUsage, dayFmt, b.getLong("ts"), consumed, hours);
                                bumpJump(dayJumps, dayFmt, b.getLong("ts"), false);
                                pendingBreak = false;
                                recorded = true;
                            }
                        }
                    }
                    jumps.put(jump);
                    if (!recorded) {
                        // 未补录的断点：那一段没有可测用量，表格里必须标注「偏小」
                        bumpJump(dayJumps, dayFmt, b.getLong("ts"), true);
                        pendingBreak = true;
                    }
                    continue;
                }

                JSONObject u = usagePoint(a, b, round4(delta), hours, pendingBreak, false, Double.NaN);
                usage.put(u);
                accumulateDay(dayUsage, dayFmt, b.getLong("ts"), round4(delta), hours);
                pendingBreak = false;
            }
            s.put("usage", usage);
            s.put("jumps", jumps);
            s.put("daily", buildDaily(dayUsage, dayJumps, dayFmt));

            /* ---- 日消耗：用「可测区间的用量速率」，不拿余额下降斜率外推 ----
             * 旧做法是「充值后余额降了多少 / 那段时间」，只要窗口有 15 分钟就会乘 24，
             * 充值后窗口很短，数字乱跳；余额跳变扣费时又长时间没有值。
             * 而且它算的是钱，和面板上「今日累计 0.00 kWh」是两种口径，同时出现会自相矛盾。
             * 现在改成：近 24 小时所有可测区间的 用量之和 / 覆盖小时之和。
             */
            long cutoff = now - 24L * 3600 * 1000;
            double sumUsage = 0;
            double sumHours = 0;
            int segCount = 0;
            for (int i = 0; i < usage.length(); i++) {
                JSONObject u = usage.optJSONObject(i);
                if (u == null || u.optLong("ts", 0) < cutoff) {
                    continue;
                }
                sumUsage += u.optDouble("usage", 0);
                sumHours += u.optDouble("hours", 0);
                segCount++;
            }
            Double qtyPerHour = null;
            // 至少 2 段、累计覆盖 ≥1 小时才给速率；样本太少时的数没有参考价值
            if (segCount >= 2 && sumHours >= 1.0) {
                qtyPerHour = round4(sumUsage / sumHours);
                s.put("qtyPerHour", qtyPerHour);
            }

            // 窗口内若有未补录断点，速率和日消耗都会偏小，前端要标出来
            boolean ratePartial = false;
            for (int i = 0; i < jumps.length(); i++) {
                JSONObject jp = jumps.optJSONObject(i);
                if (jp != null && "pending".equals(jp.optString("status", ""))
                        && jp.optLong("ts", 0) >= cutoff) {
                    ratePartial = true;
                    break;
                }
            }
            s.put("ratePartial", ratePartial);

            if (qtyPerHour != null && price != null && price > 0) {
                double moneyPerHour = qtyPerHour * price;
                s.put("costPerHour", moneyPerHour);
                if (moneyPerHour > 0) {
                    s.put("daysLeft", latest.getDouble("amount") / (moneyPerHour * 24));
                }
            } else {
                /* ---- 兜底：用量速率算不出来（数据太少）时，才退回余额下降斜率 ----
                 * 窗口门槛从 15 分钟抬到 60 分钟：15 分钟外推到一天噪声太大。
                 */
                int baseIdx = trend.length() - 1;
                for (int i = trend.length() - 2; i >= 0; i--) {
                    JSONObject cur = trend.getJSONObject(i);
                    JSONObject later = trend.getJSONObject(i + 1);
                    if (!cur.isNull("qty") && !later.isNull("qty")
                            && later.getDouble("qty") > cur.getDouble("qty")) {
                        break; // 中间发生过充值
                    }
                    if (now - cur.getLong("ts") > 24L * 3600 * 1000) {
                        break;
                    }
                    baseIdx = i;
                }
                JSONObject base = trend.getJSONObject(baseIdx);
                s.put("stretchHours", round2((now - base.getLong("ts")) / 3600000.0));

                if (baseIdx != trend.length() - 1 && now - base.getLong("ts") >= 60 * 60 * 1000L) {
                    double hrs = (now - base.getLong("ts")) / 3600000.0;
                    double drop = base.getDouble("amount") - latest.getDouble("amount");
                    if (drop > 0 && hrs > 0) {
                        s.put("costPerHour", drop / hrs);
                        double daily = (drop / hrs) * 24;
                        s.put("daysLeft", daily > 0 ? latest.getDouble("amount") / daily : JSONObject.NULL);
                    }
                }
            }

            // 状态：绝对阈值 + 可用天数取更严格的一档
            int level = 0;
            double amount = latest.getDouble("amount");
            double danger = meter.optDouble("dangerAmount", Double.POSITIVE_INFINITY);
            double warn = meter.optDouble("warnAmount", Double.POSITIVE_INFINITY);
            if (amount <= danger) {
                level = 2;
            } else if (amount <= warn) {
                level = 1;
            }
            if (!s.isNull("daysLeft")) {
                double dl = s.getDouble("daysLeft");
                if (dl < 3) {
                    level = Math.max(level, 2);
                } else if (dl < 7) {
                    level = Math.max(level, 1);
                }
            }
            s.put("status", new String[]{"ok", "warn", "danger"}[level]);
            s.put("statusText", new String[]{"余额充足", "余额偏低", "余额告急"}[level]);
            return s;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject usagePoint(JSONObject a, JSONObject b, double used, double hours,
                                         boolean breakBefore, boolean recovered, double rechargeYuan)
            throws Exception {
        JSONObject u = new JSONObject();
        u.put("ts", b.get("ts"));
        u.put("from", a.get("ts"));
        u.put("hours", hours);
        u.put("usage", used);
        long span = b.getLong("ts") - a.getLong("ts");
        u.put("rate", span > 0 ? round4(used / (span / 3600000.0)) : JSONObject.NULL);
        u.put("breakBefore", breakBefore);
        u.put("recovered", recovered);
        if (recovered) {
            u.put("rechargeYuan", rechargeYuan);
        }
        return u;
    }

    private static void accumulateDay(java.util.LinkedHashMap<String, double[]> map,
                                      java.text.SimpleDateFormat fmt, long ts,
                                      double usage, double hours) {
        String day = fmt.format(new java.util.Date(ts));
        double[] acc = map.get(day);
        if (acc == null) {
            acc = new double[]{0, 0, 0};
            map.put(day, acc);
        }
        acc[0] += usage;
        acc[1] += hours;
        acc[2] += 1;
    }

    /** pending=true 未补录（该段用量测不到）；false 表示已补录并成功反推 */
    private static void bumpJump(java.util.LinkedHashMap<String, int[]> map,
                                 java.text.SimpleDateFormat fmt, long ts, boolean pending) {
        String day = fmt.format(new java.util.Date(ts));
        int[] acc = map.get(day);
        if (acc == null) {
            acc = new int[]{0, 0};
            map.put(day, acc);
        }
        if (pending) {
            acc[0]++;
        } else {
            acc[1]++;
        }
    }

    /** 每日聚合 → 连续 RETENTION_DAYS 天、按日期升序（柱状图从左到右就是时间顺序）
     *  缺失的天要补 0 而不是跳过，否则柱子会被"挤到一起"，看不出哪天没采到。 */
    private static JSONArray buildDaily(java.util.LinkedHashMap<String, double[]> dayUsage,
                                        java.util.LinkedHashMap<String, int[]> dayJumps,
                                        java.text.SimpleDateFormat fmt)
            throws Exception {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        cal.add(java.util.Calendar.DAY_OF_MONTH, -(Config.RETENTION_DAYS - 1));

        JSONArray arr = new JSONArray();
        for (int i = 0; i < Config.RETENTION_DAYS; i++) {
            String d = fmt.format(cal.getTime());
            double[] u = dayUsage.get(d);
            int[] j = dayJumps.get(d);
            JSONObject o = new JSONObject();
            o.put("date", d);
            o.put("usage", u == null ? 0.0 : round4(u[0]));
            o.put("hours", u == null ? 0.0 : round2(u[1]));
            o.put("segments", u == null ? 0 : (int) u[2]);
            o.put("pendingJumps", j == null ? 0 : j[0]);
            o.put("recoveredJumps", j == null ? 0 : j[1]);
            arr.put(o);
            cal.add(java.util.Calendar.DAY_OF_MONTH, 1);
        }
        return arr;
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private static Object nullable(Object v) {
        return v == null ? JSONObject.NULL : v;
    }

    private Summarizer() {
    }
}