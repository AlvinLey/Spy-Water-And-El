'use strict';
/* 计划计算自检：展开工作日 / 非工作日一天的时刻，并验证 nextSlot 推进 */
const fs = require('fs');
const path = require('path');
const sched = require('./schedule');

const CONFIG = JSON.parse(fs.readFileSync(path.join(__dirname, 'config.json'), 'utf8'));
const S = CONFIG.schedule;

function show(label, dateStr) {
  const d = new Date(dateStr);
  const { isWorkday, slots } = sched.planForDate(S, d);
  console.log(`${label}  ${dateStr}  ${isWorkday ? '工作日' : '非工作日'}  共 ${slots.length} 次`);
  console.log('  ' + slots.map(sched.fmtMin).join(' '));
  return slots;
}

// 2026-11-30 是周一；2026-12-05 是周六
const wd = show('工作日', '2026-11-30T08:00:00');
const od = show('非工作日', '2026-12-05T08:00:00');

const expectWorkday = ['00:00', '07:00', '07:30', '08:00', '08:30', '09:00', '09:30',
  '12:00', '13:00', '18:30', '19:00', '20:00', '21:00', '22:00', '23:00'];
const gotWorkday = wd.map(sched.fmtMin);

const expectOffday = [];
for (let h = 0; h < 24; h++) expectOffday.push((h < 10 ? '0' : '') + h + ':00');
const gotOffday = od.map(sched.fmtMin);

function cmp(name, got, expect) {
  const ok = got.length === expect.length && got.every((v, i) => v === expect[i]);
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}`);
  if (!ok) {
    console.log('  期望: ' + expect.join(' '));
    console.log('  实际: ' + got.join(' '));
    console.log('  多余: ' + got.filter((v) => expect.indexOf(v) < 0).join(' '));
    console.log('  缺失: ' + expect.filter((v) => got.indexOf(v) < 0).join(' '));
  }
  return ok;
}

let allOk = true;
allOk = cmp('工作日时刻表', gotWorkday, expectWorkday) && allOk;
allOk = cmp('非工作日时刻表', gotOffday, expectOffday) && allOk;

// nextSlot 推进：从工作日 09:31 出发应跳到 12:00，13:00 之后要一路到 18:30
const cases = [
  ['2026-11-30T09:31:00', '12:00'],
  ['2026-11-30T13:00:00', '18:30'],
  ['2026-11-30T16:10:00', '18:30'],
  ['2026-11-30T17:00:00', '18:30'], // 17:00 不再是一次采集
  ['2026-11-30T18:30:00', '19:00'],
  ['2026-11-30T23:30:00', '2026-12-01 00:00'],
  ['2026-11-30T00:30:00', '07:00'],
  ['2026-12-04T23:30:00', '2026-12-05 00:00'], // 周五夜里 -> 周六 00:00
  ['2026-12-05T23:30:00', '2026-12-06 00:00'], // 周六夜里 -> 周日 00:00
  ['2026-12-06T23:30:00', '2026-12-07 00:00'], // 周日夜 -> 周一 00:00
];
for (const [from, expect] of cases) {
  const t = new Date(from).getTime();
  const n = sched.nextSlotAtOrAfter(S, t, { strict: true });
  const got = n ? sched.fmtMin(n.slot) : 'null';
  const full = n ? new Date(n.ts) : null;
  const gotFull = full
    ? full.getFullYear() + '-' + String(full.getMonth() + 1).padStart(2, '0') + '-' + String(full.getDate()).padStart(2, '0') + ' ' + sched.fmtMin(n.slot)
    : 'null';
  const expectFull = expect.indexOf(' ') >= 0 ? expect : from.slice(0, 10) + ' ' + expect;
  const ok = gotFull === expectFull;
  console.log(`${ok ? 'PASS' : 'FAIL'}  next(${from}) = ${gotFull}  期望 ${expectFull}`);
  allOk = ok && allOk;
}

// 严格/非严格边界
const at0730 = new Date('2026-11-30T07:30:00').getTime();
const strictRes = sched.nextSlotAtOrAfter(S, at0730, { strict: true });
const inclRes = sched.nextSlotAtOrAfter(S, at0730, { strict: false });
const boundaryOk = sched.fmtMin(strictRes.slot) === '08:00' && sched.fmtMin(inclRes.slot) === '07:30';
console.log(`${boundaryOk ? 'PASS' : 'FAIL'}  边界: 严格取下一个=${sched.fmtMin(strictRes.slot)}(期望08:00) 含当刻=${sched.fmtMin(inclRes.slot)}(期望07:30)`);
allOk = boundaryOk && allOk;

// todayPlan 标记
const tp = sched.todayPlan(S, new Date('2026-11-30T09:31:00').getTime());
const nextMarked = tp.slots.filter((s) => s.next).map((s) => s.label);
const passedCount = tp.slots.filter((s) => s.passed).length;
const tpOk = nextMarked.length === 1 && nextMarked[0] === '12:00' && passedCount === 7;
console.log(`${tpOk ? 'PASS' : 'FAIL'}  todayPlan: next=${nextMarked.join(',')}(期望12:00) 已过=${passedCount}(期望7) 工作日=${tp.isWorkday}`);
allOk = tpOk && allOk;

// 显式时刻表（手工编辑后用的写法）
const explicit = sched.slotsForPlan({ slots: [870, 60, 60, 420] });
const explicitOk = JSON.stringify(explicit) === JSON.stringify([60, 420, 870]);
console.log(`${explicitOk ? 'PASS' : 'FAIL'}  slots 显式时刻表: ${explicit.map(sched.fmtMin).join(' ')}(期望 01:00 07:00 14:30)`);
allOk = explicitOk && allOk;

const explicitPlan = sched.planForDate({ workdays: [1], workday: { slots: [480, 600] }, offday: { slots: [] } },
  new Date('2026-11-30T00:00:00'));
const explicitPlanOk = explicitPlan.isWorkday && JSON.stringify(explicitPlan.slots) === JSON.stringify([480, 600]);
console.log(`${explicitPlanOk ? 'PASS' : 'FAIL'}  slots 计划参与日程判定: ${explicitPlan.slots.map(sched.fmtMin).join(' ')}`);
allOk = explicitPlanOk && allOk;

// 空计划（把某天型的时刻全删掉）不应崩溃，只是当天不查询
const emptyNext = sched.nextSlotAtOrAfter(
  { workdays: [1], workday: { slots: [] }, offday: { slots: [780] } },
  new Date('2026-11-30T08:00:00').getTime(), { strict: true });
const emptyOk = !!emptyNext && sched.fmtMin(emptyNext.slot) === '13:00' && emptyNext.isWorkday === false;
console.log(`${emptyOk ? 'PASS' : 'FAIL'}  工作日清空后自动顺延到非工作日: ${emptyNext ? sched.fmtMin(emptyNext.slot) : 'null'}(期望 13:00)`);
allOk = emptyOk && allOk;

console.log('\n' + (allOk ? '全部通过' : '存在失败项'));
process.exit(allOk ? 0 : 1);