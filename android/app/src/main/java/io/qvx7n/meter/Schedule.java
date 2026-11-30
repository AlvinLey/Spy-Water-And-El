package io.qvx7n.meter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 查询计划计算 —— meter-monitor/schedule.js 的逐函数移植。
 *
 * 计划用「时间窗口 + 间隔」「指定时刻」「显式分钟数」三类规则描述，
 * 展开成一天里升序去重的分钟集合。窗口两端都包含；"24:00" 只允许当右端点，
 * 经 % 1440 归一到 00:00。行为必须与 PC 版一致，否则同一份 config 两边算出的
 * 时刻表会不同（test-schedule.js 的断言就是这条契约）。
 */
public final class Schedule {

    public static final int DAY_MIN = 1440;

    /** "HH:mm" → 分钟；非法返回 -1。24:00 仅当整点合法 */
    public static int toMin(String s) {
        if (s == null) {
            return -1;
        }
        String t = s.trim();
        // ^(\d{1,2}):(\d{2})$
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{1,2}):(\\d{2})$").matcher(t);
        if (!m.matches()) {
            return -1;
        }
        int h = Integer.parseInt(m.group(1));
        int mi = Integer.parseInt(m.group(2));
        if (h < 0 || h > 24 || mi < 0 || mi > 59) {
            return -1;
        }
        if (h == 24 && mi != 0) {
            return -1;
        }
        return h * 60 + mi;
    }

    public static String fmtMin(int minute) {
        int v = ((minute % DAY_MIN) + DAY_MIN) % DAY_MIN;
        return String.format("%02d:%02d", v / 60, v % 60);
    }

    /** 一份计划（workday/offday 其中一型）展开成升序去重分钟列表 */
    public static List<Integer> slotsForPlan(JSONObject plan) {
        Set<Integer> set = new HashSet<>();
        if (plan == null) {
            return new ArrayList<>(set);
        }
        JSONArray ev = plan.optJSONArray("everyMinutes");
        if (ev != null) {
            for (int i = 0; i < ev.length(); i++) {
                JSONObject w = ev.optJSONObject(i);
                if (w == null) {
                    continue;
                }
                int from = toMin(w.optString("from", null));
                int to = toMin(w.optString("to", null));
                int step = w.optInt("step", 0);
                if (from < 0 || to < 0 || step <= 0) {
                    continue;
                }
                for (int m = from; m <= to; m += step) {
                    set.add(((m % DAY_MIN) + DAY_MIN) % DAY_MIN);
                }
            }
        }
        JSONArray at = plan.optJSONArray("at");
        if (at != null) {
            for (int i = 0; i < at.length(); i++) {
                int v = toMin(at.optString(i, null));
                if (v >= 0) {
                    set.add(v % DAY_MIN);
                }
            }
        }
        JSONArray slots = plan.optJSONArray("slots");
        if (slots != null) {
            for (int i = 0; i < slots.length(); i++) {
                double d = slots.optDouble(i, Double.NaN);
                if (!Double.isNaN(d)) {
                    int v = (int) Math.round(d);
                    if (v >= 0 && v < DAY_MIN) {
                        set.add(v);
                    }
                }
            }
        }
        List<Integer> out = new ArrayList<>(set);
        Collections.sort(out);
        return out;
    }

    /** 某一日期适用哪份计划 */
    public static Result planForDate(JSONObject schedule, Calendar day) {
        JSONArray wds = schedule.optJSONArray("workdays");
        List<Integer> workdays = new ArrayList<>();
        if (wds != null) {
            for (int i = 0; i < wds.length(); i++) {
                workdays.add(wds.optInt(i, -1));
            }
        } else {
            for (int d = 1; d <= 5; d++) {
                workdays.add(d);
            }
        }
        // Calendar.DAY_OF_WEEK: 周日=1 … 周六=7；JS getDay(): 周日=0 … 周六=6
        int dow = day.get(Calendar.DAY_OF_WEEK) - 1;
        boolean isWorkday = workdays.contains(dow);
        JSONObject plan = schedule.optJSONObject(isWorkday ? "workday" : "offday");
        return new Result(isWorkday, slotsForPlan(plan));
    }

    public static class Result {
        public final boolean isWorkday;
        public final List<Integer> slots;

        Result(boolean isWorkday, List<Integer> slots) {
            this.isWorkday = isWorkday;
            this.slots = slots;
        }
    }

    public static long tsOfSlot(Calendar day, int minute) {
        Calendar c = (Calendar) day.clone();
        c.set(Calendar.HOUR_OF_DAY, minute / 60);
        c.set(Calendar.MINUTE, minute % 60);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    public static class SlotHit {
        public final long ts;
        public final int slot;
        public final boolean isWorkday;

        SlotHit(long ts, int slot, boolean isWorkday) {
            this.ts = ts;
            this.slot = slot;
            this.isWorkday = isWorkday;
        }
    }

    /** ts 之后（strict=true 为严格大于）的第一个计划时刻，最多向后找 8 天 */
    public static SlotHit nextSlotAtOrAfter(JSONObject schedule, long ts, boolean strict) {
        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(ts);
        for (int off = 0; off <= 8; off++) {
            Calendar day = (Calendar) base.clone();
            day.add(Calendar.DATE, off);
            Result r = planForDate(schedule, day);
            for (int m : r.slots) {
                long t = tsOfSlot(day, m);
                if (strict ? t > ts : t >= ts) {
                    return new SlotHit(t, m, r.isWorkday);
                }
            }
        }
        return null;
    }

    /** 当天计划明细，带 passed/next 标记（形状同 PC 版 todayPlan().slots） */
    public static JSONArray todaySlots(JSONObject schedule, long now) {
        Calendar d = Calendar.getInstance();
        d.setTimeInMillis(now);
        Result r = planForDate(schedule, d);
        SlotHit next = nextSlotAtOrAfter(schedule, now, false);
        long nextTs = next == null ? Long.MIN_VALUE : next.ts;
        JSONArray arr = new JSONArray();
        try {
            for (int m : r.slots) {
                long t = tsOfSlot(d, m);
                JSONObject o = new JSONObject();
                o.put("min", m);
                o.put("label", fmtMin(m));
                o.put("passed", t < now);
                o.put("next", nextTs != Long.MIN_VALUE && t == nextTs);
                arr.put(o);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return arr;
    }

    public static boolean todayIsWorkday(JSONObject schedule, long now) {
        Calendar d = Calendar.getInstance();
        d.setTimeInMillis(now);
        return planForDate(schedule, d).isWorkday;
    }

    /** { workday: N, offday: M } */
    public static JSONObject counts(JSONObject schedule) {
        try {
            JSONObject c = new JSONObject();
            c.put("workday", slotsForPlan(schedule.optJSONObject("workday")).size());
            c.put("offday", slotsForPlan(schedule.optJSONObject("offday")).size());
            return c;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static List<Integer> slotsOf(JSONObject schedule, String kind) {
        return slotsForPlan(schedule.optJSONObject(kind));
    }

    private Schedule() {
    }
}