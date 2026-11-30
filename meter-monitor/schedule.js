'use strict';
/**
 * 查询计划计算
 *
 * 计划用「时间窗口 + 间隔」和「指定时刻」两类规则描述，最终展开成一天里的时刻集合。
 * 窗口两端都包含；时间以本地时区为准（本机为 Asia/Shanghai）。
 * "24:00" 视为窗口右端点，落到 00:00（同一时刻），用 % 1440 归一。
 */

function toMin(s) {
  if (s == null) return null;
  const m = String(s).trim().match(/^(\d{1,2}):(\d{2})$/);
  if (!m) return null;
  const h = Number(m[1]);
  const mi = Number(m[2]);
  if (h < 0 || h > 24 || mi < 0 || mi > 59) return null;
  if (h === 24 && mi !== 0) return null;
  return h * 60 + mi;
}

function pad2(n) {
  return (n < 10 ? '0' : '') + n;
}

function fmtMin(m) {
  const v = ((m % 1440) + 1440) % 1440;
  return pad2(Math.floor(v / 60)) + ':' + pad2(v % 60);
}

/** 把一份计划展开成升序、去重的分钟数列表
 *  支持三种写法：
 *    everyMinutes: [{from,to,step}]  窗口内按间隔跑
 *    at: ["12:00"]                   指定时刻
 *    slots: [420, 450]               直接把分钟数列出来（手工编辑后用这种）
 */
function slotsForPlan(plan) {
  const set = new Set();
  for (const w of (plan && plan.everyMinutes) || []) {
    const from = toMin(w.from);
    const to = toMin(w.to);
    const step = Number(w.step);
    if (from == null || to == null || !(step > 0)) continue;
    for (let m = from; m <= to; m += step) set.add(m % 1440);
  }
  for (const t of (plan && plan.at) || []) {
    const v = toMin(t);
    if (v != null) set.add(v % 1440);
  }
  for (const m of (plan && plan.slots) || []) {
    const v = Math.round(Number(m));
    if (Number.isFinite(v) && v >= 0 && v < 1440) set.add(v);
  }
  return Array.from(set).sort((a, b) => a - b);
}

/** 某一日期适用哪份计划 */
function planForDate(schedule, date) {
  const workdays = (schedule && schedule.workdays) || [1, 2, 3, 4, 5];
  const dow = date.getDay(); // 0 = 周日
  const isWorkday = workdays.indexOf(dow) >= 0;
  const plan = isWorkday ? schedule.workday : schedule.offday;
  return { isWorkday, slots: slotsForPlan(plan) };
}

function tsOfSlot(day, minute) {
  return new Date(day.getFullYear(), day.getMonth(), day.getDate(), Math.floor(minute / 60), minute % 60, 0, 0).getTime();
}

/**
 * 找出 ts 之后（strict=true 为严格大于）的第一个计划时刻。
 * 最多往后找 8 天，找不到返回 null。
 */
function nextSlotAtOrAfter(schedule, ts, options) {
  const strict = !!(options && options.strict);
  const base = new Date(ts);
  for (let off = 0; off <= 8; off++) {
    const day = new Date(base.getFullYear(), base.getMonth(), base.getDate() + off);
    const { isWorkday, slots } = planForDate(schedule, day);
    for (const m of slots) {
      const t = tsOfSlot(day, m);
      if (strict ? t > ts : t >= ts) return { ts: t, slot: m, isWorkday };
    }
  }
  return null;
}

/** 当天计划明细，带 passed / next 标记，供界面展示 */
function todayPlan(schedule, now) {
  const d = new Date(now);
  const { isWorkday, slots } = planForDate(schedule, d);
  const next = nextSlotAtOrAfter(schedule, now, { strict: false });
  const nextTs = next ? next.ts : null;
  return {
    isWorkday,
    counts: countSlots(schedule),
    slots: slots.map(function (m) {
      const t = tsOfSlot(d, m);
      return { min: m, label: fmtMin(m), passed: t < now, next: nextTs !== null && t === nextTs };
    }),
  };
}

/** 两种日型的时刻数，供界面显示「工作日 N 次 / 非工作日 M 次」 */
function countSlots(schedule) {
  return {
    workday: slotsForPlan(schedule.workday).length,
    offday: slotsForPlan(schedule.offday).length,
  };
}

/** 某日型的完整时刻列表（分钟数） */
function slotsOf(schedule, kind) {
  return slotsForPlan(kind === 'workday' ? schedule.workday : schedule.offday);
}

module.exports = {
  toMin, fmtMin, slotsForPlan, planForDate, nextSlotAtOrAfter, todayPlan, countSlots, slotsOf,
};