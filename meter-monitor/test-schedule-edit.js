'use strict';
/**
 * 计划手工编辑自检（增删时间点 + 恢复默认）
 *
 *   node test-schedule-edit.js <port>
 *
 * 前提：该端口上跑着一个用隔离数据目录启动的实例（避免污染真实计划）。
 * 默认方案（config.json）：工作日 15 次 / 非工作日 24 次。
 */

const http = require('http');

const port = Number(process.argv[2]) || 8792;

function request(method, pathName, body) {
  return new Promise((resolve, reject) => {
    const payload = body ? JSON.stringify(body) : null;
    const req = http.request({
      host: '127.0.0.1', port: port, path: pathName, method: method, timeout: 15000,
      headers: payload
        ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) }
        : {},
    }, (res) => {
      let raw = '';
      res.on('data', (c) => (raw += c));
      res.on('end', () => {
        let parsed = null;
        try { parsed = JSON.parse(raw); } catch (e) { parsed = { raw: raw.slice(0, 300) }; }
        resolve({ status: res.statusCode, body: parsed });
      });
    });
    req.on('error', reject);
    if (payload) req.write(payload);
    req.end();
  });
}

const getState = () => request('GET', '/api/state').then((r) => r.body);
const setSchedule = (body) => request('POST', '/api/schedule', body);
const mins = (list) => list.map((x) => x.min);
const labels = (list) => list.map((x) => x.label);

let failed = 0;
function check(name, pass, detail) {
  console.log((pass ? 'PASS  ' : 'FAIL  ') + name + (detail ? '   ' + detail : ''));
  if (!pass) failed++;
}
const eq = (a, b) => JSON.stringify(a) === JSON.stringify(b);

const WORKDAY_DEFAULT = [0, 420, 450, 480, 510, 540, 570, 720, 780, 1110,
  1140, 1200, 1260, 1320, 1380];

(async () => {
  // ---- 默认方案 ----
  let s = await getState();
  check('默认 工作日 15 次', s.schedule.counts.workday === 15, '实际 ' + s.schedule.counts.workday);
  check('默认 非工作日 24 次', s.schedule.counts.offday === 24, '实际 ' + s.schedule.counts.offday);
  check('默认工作日时刻与预期一致', eq(mins(s.schedule.workdaySlots), WORKDAY_DEFAULT),
    labels(s.schedule.workdaySlots).join(' '));
  check('默认未被标记为已修改', s.schedule.overridden.workday === false && s.schedule.overridden.offday === false);

  // ---- 删除 07:30 ----
  let list = mins(s.schedule.workdaySlots).filter((m) => m !== 450);
  let r = await setSchedule({ workday: list });
  s = r.body;
  check('删除 07:30 后 工作日 14 次', s.schedule.counts.workday === 14, '实际 ' + s.schedule.counts.workday);
  check('07:30 确实消失', labels(s.schedule.workdaySlots).indexOf('07:30') < 0);
  check('其他时刻保持不变（09:30 仍在）', labels(s.schedule.workdaySlots).indexOf('09:30') >= 0);
  check('工作日被标记为自定义', s.schedule.overridden.workday === true);
  check('非工作日仍是默认（未被牵连）', s.schedule.overridden.offday === false &&
    s.schedule.counts.offday === 24, '非工作日 ' + s.schedule.counts.offday + ' 次');

  // ---- 增加 14:30 ----
  list = mins(s.schedule.workdaySlots).concat([870]);
  r = await setSchedule({ workday: list });
  s = r.body;
  check('增加 14:30 后 工作日 15 次', s.schedule.counts.workday === 15, '实际 ' + s.schedule.counts.workday);
  const wl = labels(s.schedule.workdaySlots);
  check('14:30 已插入且顺序正确（13:00 在它前面，18:30 在它后面）',
    wl.indexOf('14:30') > wl.indexOf('13:00') && wl.indexOf('14:30') < wl.indexOf('18:30'),
    wl.join(' '));

  // ---- 重复时刻只保留一个 ----
  r = await setSchedule({ workday: mins(s.schedule.workdaySlots).concat([870, 870]) });
  check('重复的 14:30 被去重', r.body.schedule.counts.workday === 15, '实际 ' + r.body.schedule.counts.workday);

  // ---- 改非工作日 ----
  r = await setSchedule({ offday: [0, 480, 960] });
  s = r.body;
  check('非工作日改成 3 次', s.schedule.counts.offday === 3, '实际 ' + s.schedule.counts.offday);
  check('非工作日时刻 = 00:00 08:00 16:00', eq(labels(s.schedule.offdaySlots), ['00:00', '08:00', '16:00']),
    labels(s.schedule.offdaySlots).join(' '));
  check('工作日自定义保持不变', s.schedule.counts.workday === 15);

  // ---- 非法输入被拒 ----
  let bad = await setSchedule({ workday: [1440] });
  check('1440 分钟被拒绝（400）', bad.status === 400, '状态 ' + bad.status);
  bad = await setSchedule({ workday: ['08:30'] });
  check('字符串时刻被拒绝（400）', bad.status === 400, '状态 ' + bad.status);
  bad = await setSchedule({ workday: 'nope' });
  check('非数组被拒绝（400）', bad.status === 400, '状态 ' + bad.status);

  // ---- 恢复默认 ----
  r = await setSchedule({ action: 'reset' });
  s = r.body;
  check('重置后 工作日回到 15 次', s.schedule.counts.workday === 15, '实际 ' + s.schedule.counts.workday);
  check('重置后 非工作日回到 24 次', s.schedule.counts.offday === 24, '实际 ' + s.schedule.counts.offday);
  check('重置后时刻表与默认完全一致',
    eq(mins(s.schedule.workdaySlots), WORKDAY_DEFAULT), labels(s.schedule.workdaySlots).join(' '));
  check('重置后覆盖标记清除',
    s.schedule.overridden.workday === false && s.schedule.overridden.offday === false);

  console.log('\n' + (failed ? '存在失败项' : '全部通过'));
  process.exit(failed ? 1 : 0);
})().catch((e) => {
  console.error('校验出错: ' + e.message);
  process.exit(1);
});