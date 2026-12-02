package io.qvx7n.meter;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 全局状态 + 采集编排 + 排期循环。Core 只在主线程被调用（HTTP 线程通过 runOnMain 投递），
 * 因此内部状态不需要加锁；唯一的并发点是 refreshAll 用子线程跑网络、完成后回主线程落库。
 */
public final class Core {

    private static final String TAG = "QVX7N";
    private static final long TICK_MS = 20_000L;

    private static Core instance;

    public static synchronized Core get(Context ctx) {
        if (instance == null) {
            instance = new Core(ctx.getApplicationContext());
        }
        return instance;
    }

    private final Context app;
    private final Store store;
    private final Handler main = new Handler(Looper.getMainLooper());

    // ---- 状态（形状对齐 PC 版 state/settings/scheduleOverrides）----
    final JSONObject readings = new JSONObject();   // { lastRefreshAt, series: {key:[...]} }
    final JSONObject recharges = new JSONObject();  // records: { "key|ts": {...} }
    boolean autoEnabled = false;
    final JSONObject overrides = new JSONObject();  // { workday: [..]|null, offday: [..]|null }
    /** 每块表「已经提醒到哪一档」：{ power: 5, water: 10 }；充值回升后清空，允许重新逐档提醒 */
    final JSONObject alertState = new JSONObject();
    long lastSlotTs = System.currentTimeMillis();
    volatile boolean refreshing = false;
    Long nextRunAt = null;
    Boolean nextRunIsWorkday = null;
    Integer nextRunSlot = null;
    String lastRefreshError = null;
    String lastRefreshBy = null;

    private Runnable tickTask;
    private LocalServer server;
    private AlertSink alertSink;

    /** 余额告警回调，由 MonitorService 注册 */
    public interface AlertSink {
        void onAlert(String title, String text);
    }

    private Core(Context app) {
        this.app = app;
        this.store = new Store(app);
        loadAll();
    }

    // ------------------------------------------------------------------ 装载

    private void loadAll() {
        try {
            JSONObject r = store.readJson("readings.json");
            if (r != null) {
                JSONArray names = r.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        readings.put(names.getString(i), r.get(names.getString(i)));
                    }
                }
            }
            ensureSeries();

            JSONObject st = store.readJson("settings.json");
            autoEnabled = st != null && st.optBoolean("autoEnabled", false);

            JSONObject sc = store.readJson("schedule.json");
            overrides.put("workday", JSONObject.NULL);
            overrides.put("offday", JSONObject.NULL);
            if (sc != null) {
                for (String kind : new String[]{"workday", "offday"}) {
                    JSONArray list = sc.optJSONArray(kind);
                    if (list != null) {
                        JSONArray clean = new JSONArray();
                        for (int i = 0; i < list.length(); i++) {
                            double d = list.optDouble(i, Double.NaN);
                            if (!Double.isNaN(d) && d >= 0 && d < Schedule.DAY_MIN) {
                                clean.put((int) Math.round(d));
                            }
                        }
                        overrides.put(kind, clean);
                    }
                }
            }

            JSONObject rc = store.readJson("recharges.json");
            if (rc != null && rc.optJSONObject("records") != null) {
                JSONObject recs = rc.getJSONObject("records");
                JSONArray names = recs.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        recharges.put(names.getString(i), recs.get(names.getString(i)));
                    }
                }
            }

            // 提醒档位状态：重启后不能重新从最高档炸一遍
            JSONObject as = store.readJson("alertState.json");
            if (as != null) {
                JSONArray an = as.names();
                if (an != null) {
                    for (int i = 0; i < an.length(); i++) {
                        alertState.put(an.getString(i), as.get(an.getString(i)));
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "装载数据失败（按空状态继续）: " + e.getMessage(), e);
        }
    }

    private void ensureSeries() throws Exception {
        JSONObject series = readings.optJSONObject("series");
        if (series == null) {
            series = new JSONObject();
            readings.put("series", series);
        }
        JSONArray meters = Config.meters();
        for (int i = 0; i < meters.length(); i++) {
            String key = meters.getJSONObject(i).getString("key");
            if (!series.has(key)) {
                series.put(key, new JSONArray());
            }
        }
    }

    private void saveReadings() {
        store.writeJson("readings.json", readings);
    }

    private void saveSettings() {
        try {
            JSONObject o = new JSONObject();
            o.put("autoEnabled", autoEnabled);
            store.writeJson("settings.json", o);
        } catch (Exception e) {
            Log.e(TAG, "保存设置失败", e);
        }
    }

    /** 「文件存在 = 有手工覆盖」不变式：两天型都默认时删文件 */
    private void saveScheduleOverrides() {
        try {
            boolean anyOverride = !overrides.isNull("workday") || !overrides.isNull("offday");
            if (anyOverride) {
                store.writeJson("schedule.json", overrides);
            } else {
                store.delete("schedule.json");
            }
        } catch (Exception e) {
            Log.e(TAG, "保存计划覆盖失败", e);
        }
    }

    private void saveRecharges() {
        try {
            JSONObject o = new JSONObject();
            o.put("records", recharges);
            store.writeJson("recharges.json", o);
        } catch (Exception e) {
            Log.e(TAG, "保存补录失败", e);
        }
    }

    // ------------------------------------------------------------------ 计划

    /** 生效中的计划：config 规则 + 手工覆盖（覆盖后该天型变显式时刻表） */
    public JSONObject effectiveSchedule() {
        try {
            JSONObject def = Config.defaultSchedule();
            JSONObject eff = new JSONObject();
            eff.put("workdays", def.get("workdays"));
            for (String kind : new String[]{"workday", "offday"}) {
                JSONArray ov = overrides.isNull(kind) ? null : overrides.optJSONArray(kind);
                if (ov != null) {
                    JSONObject p = new JSONObject();
                    p.put("slots", ov);
                    eff.put(kind, p);
                } else {
                    eff.put(kind, def.get(kind));
                }
            }
            return eff;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public void recomputeNext() {
        try {
            if (!autoEnabled) {
                nextRunAt = null;
                nextRunIsWorkday = null;
                nextRunSlot = null;
                return;
            }
            Schedule.SlotHit n = Schedule.nextSlotAtOrAfter(effectiveSchedule(), lastSlotTs, true);
            nextRunAt = n == null ? null : n.ts;
            nextRunIsWorkday = n == null ? null : n.isWorkday;
            nextRunSlot = n == null ? null : n.slot;
        } catch (Exception e) {
            Log.e(TAG, "计算下次时刻失败", e);
        }
    }

    /** 每 20 秒核对一次：到点采一次。落后多个时刻只补一次（休眠唤醒友好） */
    private void tick() {
        try {
            recomputeNext();
            if (autoEnabled && !refreshing) {
                long now = System.currentTimeMillis();
                Schedule.SlotHit n = Schedule.nextSlotAtOrAfter(effectiveSchedule(), lastSlotTs, true);
                if (n != null && now >= n.ts) {
                    lastSlotTs = now;
                    refreshAll("scheduled");
                }
            }
        } finally {
            main.postDelayed(tickTask, TICK_MS);
        }
    }

    public synchronized void startLoop() {
        if (tickTask != null) {
            return;
        }
        tickTask = new Runnable() {
            @Override
            public void run() {
                tick();
            }
        };
        main.postDelayed(tickTask, 1000L);
        recomputeNext();
    }

    public synchronized void stopLoop() {
        if (tickTask != null) {
            main.removeCallbacks(tickTask);
            tickTask = null;
        }
    }

    public void setAutoEnabled(boolean enabled) {
        autoEnabled = enabled;
        saveSettings();
        if (enabled) {
            // 开启后从当前时刻起排，不回补今天已过去的时刻
            lastSlotTs = System.currentTimeMillis();
        }
        recomputeNext();
        Log.i(TAG, "自动查询已" + (enabled ? "开启" : "关闭"));
    }

    // ------------------------------------------------------------------ 采集

    public void refreshAll(final String reason) {
        if (refreshing) {
            return;
        }
        refreshing = true;
        // 抓取线程只产出结果，不碰任何共享状态；落库统一在主线程 applyResults 里做
        final JSONArray meters = Config.meters();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final JSONArray results = new JSONArray();
                // org.json 的 getJSONObject 抛受检的 JSONException；这里必须自己吞掉，
                // 否则编译期就不过（本机校验因为没有 android.jar 看不到这类错误）。
                try {
                    for (int i = 0; i < meters.length(); i++) {
                        results.put(Fetcher.readOnce(meters.getJSONObject(i)));
                    }
                } catch (Exception e) {
                    Log.e(TAG, "抓取阶段异常: " + e.getMessage(), e);
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            applyResults(results, reason);
                        } finally {
                            refreshing = false;
                        }
                    }
                });
            }
        }, "qvx7n-fetch");
        t.setDaemon(true);
        t.start();
    }

    /** 回主线程落库 + 检测余量上升 + 触发告警 */
    private void applyResults(JSONArray results, String reason) {
        try {
            // 每次采集开始时清空上一轮的全局错误；全失败分支会重新设置它
            lastRefreshError = null;
            JSONObject series = readings.getJSONObject("series");
            List<String> rises = new ArrayList<>();
            for (int i = 0; i < results.length(); i++) {
                JSONObject reading = results.getJSONObject(i);
                String key = reading.getString("key");
                JSONArray list = series.optJSONArray(key);
                if (list == null) {
                    list = new JSONArray();
                    series.put(key, list);
                }
                JSONObject prev = list.length() > 0 ? list.getJSONObject(list.length() - 1) : null;
                // 1 分钟内数值完全相同不重复落库
                if (prev != null && prev.optBoolean("ok") == reading.optBoolean("ok")
                        && reading.getLong("ts") - prev.getLong("ts") < 60_000L
                        && eq(prev.opt("amount"), reading.opt("amount"))) {
                    continue;
                }
                list.put(reading);
                // 保留策略：只留近两周。先按时间砍，再按条数兜底（防止有人在几小时内刷出巨量数据）。
                long keepFrom = System.currentTimeMillis()
                        - Config.RETENTION_DAYS * 24L * 3600 * 1000;
                while (list.length() > 0 && list.getJSONObject(0).optLong("ts", 0) < keepFrom) {
                    list.remove(0);
                }
                while (list.length() > Config.HISTORY_LIMIT) {
                    list.remove(0);
                }
                if (prev != null && prev.optBoolean("ok") && reading.optBoolean("ok")
                        && !prev.isNull("qty") && !reading.isNull("qty")
                        && reading.getDouble("qty") > prev.getDouble("qty") + 1e-9) {
                    rises.add(reading.getString("label") + " +"
                            + (Math.round((reading.getDouble("qty") - prev.getDouble("qty")) * 10000) / 10000.0)
                            + reading.optString("qtyUnit", ""));
                }
            }
            readings.put("lastRefreshAt", System.currentTimeMillis());
            lastRefreshError = null;
            lastRefreshBy = reason;
            saveReadings();

            int okCount = 0;
            StringBuilder detail = new StringBuilder();
            for (int i = 0; i < results.length(); i++) {
                JSONObject r = results.getJSONObject(i);
                if (r.optBoolean("ok")) {
                    okCount++;
                    detail.append(' ').append(r.getString("label")).append('=').append(r.get("amount")).append("元");
                } else {
                    detail.append(' ').append(r.getString("label")).append("=失败(").append(r.optString("error", "")).append(')');
                }
            }
            Log.i(TAG, "采集完成(" + reason + "): " + okCount + "/" + results.length() + detail);
            if (okCount < results.length()) {
                // 全部失败时把最后一条错误顶到全局，界面 meta 行要显示它（同 PC 版）
                for (int i = results.length() - 1; i >= 0; i--) {
                    JSONObject r = results.getJSONObject(i);
                    if (!r.optBoolean("ok")) {
                        lastRefreshError = r.optString("error", "采集失败");
                        break;
                    }
                }
            }
            if (!rises.isEmpty()) {
                Log.i(TAG, "检测到余量上升: " + String.join("、", rises) + " → 请在界面上补录充值金额");
            }
            checkBalanceAlerts();
        } catch (Exception e) {
            lastRefreshError = e.getMessage();
            Log.e(TAG, "采集异常", e);
        }
    }

    private static boolean eq(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    /**
     * 多档位充值提醒。
     *
     * 规则：电费看剩余电量（10/5/3/1 度），水费看剩余金额（10/5/3/1 元）。
     * 「跌破一档」= 当前值 ≤ 该档，且取所有满足条件里**最小的那一档**（即最深的一档）。
     * 这样即使一次采集就从 12 掉到 0.5，也只提醒一次「≤1」，不会 10/5/3/1 连炸四条。
     * 已经提醒过的档位记在 alertState 里并落盘，重启不会重炸。
     * 充值后数值回到最高档之上，记录清空 → 下次正常逐档提醒。
     */
    private void checkBalanceAlerts() {
        try {
            JSONArray meters = Config.meters();
            boolean changed = false;
            for (int i = 0; i < meters.length(); i++) {
                JSONObject m = meters.getJSONObject(i);
                JSONObject sum = summarizeOne(m);
                JSONObject latest = sum.optJSONObject("latest");
                if (latest == null) {
                    continue;   // 还没有读数，不判断
                }
                String key = m.getString("key");
                boolean byQty = "qty".equals(m.optString("alertMetric", "amount"));
                if (byQty && latest.isNull("qty")) {
                    continue;
                }
                double value = byQty ? latest.optDouble("qty", 0) : latest.optDouble("amount", 0);

                JSONArray levels = m.optJSONArray("alertLevels");
                if (levels == null || levels.length() == 0) {
                    continue;
                }
                double[] lv = new double[levels.length()];
                for (int j = 0; j < levels.length(); j++) {
                    lv[j] = levels.optDouble(j, 0);
                }

                // 判定规则在 AlertRule 里（纯函数，本机可测）
                double crossed = AlertRule.crossed(lv, value);
                double last = (alertState.has(key) && !alertState.isNull(key))
                        ? alertState.optDouble(key, Double.NaN) : Double.NaN;

                if (Double.isNaN(crossed)) {
                    // 回到最高提醒线之上（充值 / 换表），清空记录以便下次重新逐档提醒
                    if (!Double.isNaN(last)) {
                        alertState.put(key, JSONObject.NULL);
                        changed = true;
                    }
                    continue;
                }

                if (AlertRule.shouldAlert(crossed, last)) {
                    alertState.put(key, crossed);
                    changed = true;
                    if (alertSink != null) {
                        alertSink.onAlert(m.optString("label", key) + "需要充值",
                                alertText(m, value, crossed, byQty));
                    }
                }
            }
            if (changed) {
                store.writeJson("alertState.json", alertState);
            }
        } catch (Exception e) {
            Log.w(TAG, "告警检查失败: " + e.getMessage());
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    // ------------------------------------------------------------------ 视图

    public JSONArray okSeries(String key) {
        try {
            JSONArray out = new JSONArray();
            JSONArray list = readings.getJSONObject("series").optJSONArray(key);
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject r = list.getJSONObject(i);
                    if (r.optBoolean("ok") && !r.isNull("amount")) {
                        out.put(r);
                    }
                }
            }
            return out;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public JSONObject summarizeOne(JSONObject meter) {
        String key = meter.optString("key");
        return Summarizer.summarize(meter, okSeries(key), allSeries(key), recharges);
    }

    /** 失败原因用的「全部读数」最后一条（含失败项），与 PC 版 rawSeries 口径一致 */
    public JSONArray allSeries(String key) {
        try {
            JSONArray list = readings.getJSONObject("series").optJSONArray(key);
            return list == null ? new JSONArray() : list;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static String rechargeId(String key, long ts) {
        return key + "|" + ts;
    }

    /** 供 /api/recharge 校验：该 ts 是否真是断点 */
    public JSONObject findJump(String key, long ts) {
        try {
            JSONArray meters = Config.meters();
            for (int i = 0; i < meters.length(); i++) {
                JSONObject m = meters.getJSONObject(i);
                if (!m.getString("key").equals(key)) {
                    continue;
                }
                JSONArray jumps = summarizeOne(m).getJSONArray("jumps");
                for (int j = 0; j < jumps.length(); j++) {
                    JSONObject jp = jumps.getJSONObject(j);
                    if (jp.getLong("ts") == ts) {
                        return jp;
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    public JSONObject buildState() {
        try {
            long now = System.currentTimeMillis();
            JSONObject eff = effectiveSchedule();
            boolean isWd = Schedule.todayIsWorkday(eff, now);
            JSONArray todaySlots = Schedule.todaySlots(eff, now);
            JSONObject counts = Schedule.counts(eff);

            JSONObject s = new JSONObject();
            s.put("now", now);

            JSONObject auto = new JSONObject();
            auto.put("enabled", autoEnabled);
            auto.put("nextRunAt", nextRunAt == null ? JSONObject.NULL : nextRunAt.longValue());
            auto.put("nextRunIsWorkday", nextRunIsWorkday == null ? JSONObject.NULL : nextRunIsWorkday);
            auto.put("nextRunSlot", nextRunSlot == null ? JSONObject.NULL : nextRunSlot.intValue());
            auto.put("todayIsWorkday", isWd);
            auto.put("todaySlots", todaySlots);
            auto.put("counts", counts);
            auto.put("tickMs", TICK_MS);
            s.put("auto", auto);

            JSONObject schedule = new JSONObject();
            schedule.put("workdaySlots", slotList(Schedule.slotsOf(eff, "workday")));
            schedule.put("offdaySlots", slotList(Schedule.slotsOf(eff, "offday")));
            schedule.put("counts", counts);
            schedule.put("todayIsWorkday", isWd);
            schedule.put("todaySlots", todaySlots);
            JSONObject overridden = new JSONObject();
            overridden.put("workday", !overrides.isNull("workday"));
            overridden.put("offday", !overrides.isNull("offday"));
            schedule.put("overridden", overridden);
            JSONObject defSched = Config.defaultSchedule();
            JSONObject defaults = new JSONObject();
            defaults.put("workday", slotList(Schedule.slotsOf(defSched, "workday")));
            defaults.put("offday", slotList(Schedule.slotsOf(defSched, "offday")));
            schedule.put("defaults", defaults);
            s.put("schedule", schedule);

            s.put("lastRefreshAt", readings.isNull("lastRefreshAt") ? JSONObject.NULL : readings.get("lastRefreshAt"));
            s.put("lastRefreshBy", lastRefreshBy == null ? JSONObject.NULL : lastRefreshBy);
            s.put("refreshing", refreshing);
            s.put("lastRefreshError", lastRefreshError == null ? JSONObject.NULL : lastRefreshError);

            JSONArray metersView = new JSONArray();
            JSONArray meters = Config.meters();
            for (int i = 0; i < meters.length(); i++) {
                metersView.put(summarizeOne(meters.getJSONObject(i)));
            }
            s.put("meters", metersView);
            return s;
        } catch (Exception e) {
            Log.e(TAG, "组装状态失败", e);
            return new JSONObject();
        }
    }

    private static JSONArray slotList(List<Integer> slots) {
        JSONArray a = new JSONArray();
        try {
            for (int m : slots) {
                JSONObject o = new JSONObject();
                o.put("min", m);
                o.put("label", Schedule.fmtMin(m));
                a.put(o);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return a;
    }

    // ------------------------------------------------------------------ API 支撑

    public void setScheduleOverride(String kind, JSONArray minutes) {
        try {
            overrides.put(kind, minutes == null ? JSONObject.NULL : minutes);
            saveScheduleOverrides();
            lastSlotTs = System.currentTimeMillis(); // 计划变了从现在起排，不回补
            recomputeNext();
        } catch (Exception e) {
            Log.e(TAG, "保存计划失败", e);
        }
    }

    public void recordRecharge(String id, double amountYuan) {
        try {
            String[] parts = id.split("\\|");
            JSONObject rec = new JSONObject();
            rec.put("key", parts[0]);
            rec.put("ts", Long.parseLong(parts[1]));
            rec.put("amountYuan", Math.round(amountYuan * 100) / 100.0);
            rec.put("createdAt", System.currentTimeMillis());
            recharges.put(id, rec);
            saveRecharges();
        } catch (Exception e) {
            Log.e(TAG, "补录失败", e);
        }
    }

    public void clearRecharge(String id) {
        recharges.remove(id);
        saveRecharges();
    }

    public JSONArray history(int hours, int limit) {
        try {
            long since = System.currentTimeMillis() - hours * 3600_000L;
            List<JSONObject> merged = new ArrayList<>();
            JSONObject series = readings.getJSONObject("series");
            JSONArray names = series.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    JSONArray list = series.getJSONArray(names.getString(i));
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject r = list.getJSONObject(j);
                        if (r.getLong("ts") >= since) {
                            merged.add(r);
                        }
                    }
                }
            }
            merged.sort((a, b) -> Long.compare(b.optLong("ts"), a.optLong("ts")));
            JSONArray out = new JSONArray();
            for (int i = 0; i < Math.min(merged.size(), limit); i++) {
                out.put(merged.get(i));
            }
            return out;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public JSONArray seriesOf(String key, int hours) {
        try {
            long since = System.currentTimeMillis() - hours * 3600_000L;
            JSONArray list = readings.getJSONObject("series").optJSONArray(key);
            JSONArray out = new JSONArray();
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject r = list.getJSONObject(i);
                    if (r.getLong("ts") >= since) {
                        out.put(r);
                    }
                }
            }
            return out;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public boolean hasMeterKey(String key) {
        try {
            return readings.getJSONObject("series").has(key);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 今天真实采集到的样本数（取两块表里较少的那个）。
     * 必须用真实样本数而不是「计划已过时刻数」——后者按时间推进，App 被杀掉照样增长，
     * 拿它当健康信号会掩盖「停了三天」这种哑失败。
     */
    public int samplesToday() {
        try {
            java.util.Calendar zero = java.util.Calendar.getInstance();
            zero.set(java.util.Calendar.HOUR_OF_DAY, 0);
            zero.set(java.util.Calendar.MINUTE, 0);
            zero.set(java.util.Calendar.SECOND, 0);
            zero.set(java.util.Calendar.MILLISECOND, 0);
            long since = zero.getTimeInMillis();

            JSONObject series = readings.getJSONObject("series");
            JSONArray names = series.names();
            if (names == null || names.length() == 0) {
                return 0;
            }
            int min = Integer.MAX_VALUE;
            for (int i = 0; i < names.length(); i++) {
                JSONArray list = series.optJSONArray(names.getString(i));
                int n = 0;
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject r = list.optJSONObject(j);
                        if (r != null && r.optBoolean("ok", false) && r.optLong("ts", 0) >= since) {
                            n++;
                        }
                    }
                }
                min = Math.min(min, n);
            }
            return min == Integer.MAX_VALUE ? 0 : min;
        } catch (Exception e) {
            return 0;
        }
    }

    public void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            main.post(r);
        }
    }

    /** 提醒文案：写清「现在剩多少 / 到了哪一档」，避免只发一个数字看不懂 */
    private static String alertText(JSONObject m, double value, double level, boolean byQty) {
        String unit = m.optString("alertUnit", byQty ? "" : "元");
        String now = byQty ? fmt1(value) : round2Str(value);
        return (byQty ? "剩余电量 " : "剩余余额 ") + now + unit
                + "，已到 " + fmt1(level) + unit + " 提醒线，建议尽快充值";
    }

    private static String fmt1(double v) {
        return String.valueOf(Math.round(v * 10) / 10.0);
    }

    private static String round2Str(double v) {
        return String.valueOf(Math.round(v * 100) / 100.0);
    }

    public void setAlertSink(AlertSink sink) {
        this.alertSink = sink;
    }

    public String panelUrl() {
        return "http://127.0.0.1:" + LocalServer.PORT + "/";
    }

    public synchronized void ensureServer() {
        if (server != null) {
            return;
        }
        LocalServer s = new LocalServer(app, this);
        try {
            s.start();
            server = s;
            Log.i(TAG, "本地面板已监听 " + panelUrl());
        } catch (Exception e) {
            // 绑定失败必须把引用置空：否则后续再也不会重试，面板永远打不开
            Log.e(TAG, "本地面板启动失败（稍后可重试）: " + e.getMessage(), e);
        }
    }
}