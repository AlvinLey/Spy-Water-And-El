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
                                pendingBreak = false;
                                recorded = true;
                            }
                        }
                    }
                    jumps.put(jump);
                    if (!recorded) {
                        pendingBreak = true;
                    }
                    continue;
                }

                JSONObject u = usagePoint(a, b, round4(delta), hours, pendingBreak, false, Double.NaN);
                usage.put(u);
                pendingBreak = false;
            }
            s.put("usage", usage);
            s.put("jumps", jumps);

            /* ---- 当前连续下降段 ---- */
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

            if (baseIdx != trend.length() - 1 && now - base.getLong("ts") >= 15 * 60 * 1000L) {
                double hrs = (now - base.getLong("ts")) / 3600000.0;
                double drop = base.getDouble("amount") - latest.getDouble("amount");
                if (drop > 0 && hrs > 0) {
                    s.put("costPerHour", drop / hrs);
                    double daily = (drop / hrs) * 24;
                    s.put("daysLeft", daily > 0 ? latest.getDouble("amount") / daily : JSONObject.NULL);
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