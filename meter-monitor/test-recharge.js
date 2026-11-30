'use strict';
/**
 * 充值场景自检（断点识别 + 手工补录 + 加密采样）
 *
 *   node test-recharge.js prepare            生成含一次充值的合成读数
 *   node test-recharge.js assert <port>      校验「未补录」状态
 *   node test-recharge.js manual <port>      校验补录 / 改错 / 清除的往返
 *   node test-recharge.js dense  <port>      校验断点后进入加密采样窗口
 *
 * 合成数据（昨天 07:00–12:00）：
 *   电  10.0 → 9.5 → 9.0 →【充值 100 元 +100 kWh，期间消耗 0.2】108.8 → 108.3 → 107.8
 *   水  1.20 → 1.19 →【充值 90 元 +10 m³，期间消耗 0】11.19 → 11.18 → 11.16
 */

const fs = require('fs');
const path = require('path');
const http = require('http');

const DATA_DIR = path.join(__dirname, '.rtest', 'data');
const POWER_JUMP_USAGE = 0.2; // 电：补录 100 元后该段应恢复出 0.2 kWh
const WATER_JUMP_USAGE = 0; // 水：补录 90 元后该段应恢复出 0 m³

function yesterdayAt(hour) {
  const d = new Date();
  d.setDate(d.getDate() - 1);
  d.setHours(hour, 0, 0, 0);
  return d.getTime();
}

function reading(key, label, kind, ts, qty, price) {
  return {
    ts: ts,
    key: key,
    label: label,
    ok: true,
    account: '缪家宅53-104',
    meterNo: key === 'power' ? '19000440818' : '50000097571',
    amount: Math.round(qty * price * 100) / 100,
    qty: qty,
    qtyUnit: kind === 'water' ? 'm³' : 'kWh',
    unitPrice: price,
    priceUnit: kind === 'water' ? '元/m³' : '元/kWh',
  };
}

function prepare() {
  fs.mkdirSync(DATA_DIR, { recursive: true });

  const powerQty = [10.0, 9.5, 9.0, 108.8, 108.3, 107.8];
  const waterQty = [1.2, 1.19, 11.19, 11.18, 11.16];
  const waterHours = [7, 8, 9, 10, 11];

  const power = powerQty.map((q, i) => reading('power', '电费', 'electricity', yesterdayAt(7 + i), q, 1));
  const water = waterQty.map((q, i) => reading('water', '水费', 'water', yesterdayAt(waterHours[i]), q, 9));

  fs.writeFileSync(path.join(DATA_DIR, 'readings.json'),
    JSON.stringify({ lastRefreshAt: yesterdayAt(12), series: { power: power, water: water } }, null, 2), 'utf8');
  fs.writeFileSync(path.join(DATA_DIR, 'settings.json'), JSON.stringify({ autoEnabled: false }), 'utf8');
  fs.writeFileSync(path.join(DATA_DIR, 'recharges.json'), JSON.stringify({ records: {} }), 'utf8');

  console.log('已生成合成读数: ' + DATA_DIR);
  console.log('  电: ' + powerQty.join(' → '));
  console.log('  水: ' + waterQty.join(' → '));
}

function request(port, method, pathName, body) {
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

const getState = (port) => request(port, 'GET', '/api/state').then((r) => r.body);
const meterOf = (state, key) => state.meters.find((m) => m.key === key);
const setRecharge = (port, key, ts, amountYuan) =>
  request(port, 'POST', '/api/recharge', { key, ts, amountYuan });

let failed = 0;
function check(name, pass, detail) {
  console.log((pass ? 'PASS  ' : 'FAIL  ') + name + (detail ? '   ' + detail : ''));
  if (!pass) failed++;
}
const near = (a, b, tol) => a != null && Math.abs(a - b) <= (tol == null ? 1e-6 : tol);
const fmtT = (ts) => new Date(ts).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });

/* --------------------------------------------------- 未补录状态 */

async function assertPending(port) {
  const state = await getState(port);
  const power = meterOf(state, 'power');
  const water = meterOf(state, 'water');

  check('电 · 用量点数=4（充值段被剔除）', power.usage.length === 4, '实际 ' + power.usage.length);
  check('电 · 断点数量=1', power.jumps.length === 1, '实际 ' + power.jumps.length);
  check('电 · 断点状态=pending', power.jumps[0] && power.jumps[0].status === 'pending',
    '实际 ' + (power.jumps[0] && power.jumps[0].status));
  check('电 · 断点记录余量上升 99.8 kWh', near(power.jumps[0].gained, 99.8), '实际 ' + (power.jumps[0] && power.jumps[0].gained));
  check('电 · 充值后首个用量点带断点标记（曲线断开）', power.usage[2].breakBefore === true);
  check('电 · 用量合计=2.0（真实 2.2，缺充值段 0.2）',
    near(power.usage.reduce((s, p) => s + p.usage, 0), 2.0, 1e-9));
  check('电 · 速率基准重置到充值后 =0.5 元/小时', near(power.costPerHour, 0.5, 1e-9), '实际 ' + power.costPerHour);
  check('电 · 预计可用≈8.98 天', near(power.daysLeft, 107.8 / 12, 1e-6), '实际 ' + power.daysLeft);

  check('水 · 用量点数=3（5 读数 4 区间，剔除充值段）', water.usage.length === 3, '实际 ' + water.usage.length);
  check('水 · 断点状态=pending', water.jumps[0] && water.jumps[0].status === 'pending');
  check('水 · 断点充入量 10 m³', near(water.jumps[0].gained, 10, 1e-9));
  check('水 · 速率基准重置 =0.135 元/小时', near(water.costPerHour, 0.135, 1e-9), '实际 ' + water.costPerHour);

  console.log('\n' + (failed ? '存在失败项' : '全部通过'));
  process.exit(failed ? 1 : 0);
}

/* --------------------------------------------------- 补录往返 */

async function assertManual(port) {
  const before = await getState(port);
  const powerTs = meterOf(before, 'power').jumps[0].ts;
  const waterTs = meterOf(before, 'water').jumps[0].ts;

  // ① 补录 100 元 → 该段恢复 0.2 kWh，曲线接上
  let r = await setRecharge(port, 'power', powerTs, 100);
  let power = meterOf(r.body, 'power');
  check('电 · 补录 100 元后状态=recorded', power.jumps[0].status === 'recorded', '实际 ' + power.jumps[0].status);
  check('电 · 反推该段用量 = 0.2 kWh', near(power.jumps[0].recoveredUsage, POWER_JUMP_USAGE, 1e-9),
    '实际 ' + power.jumps[0].recoveredUsage + '（9.0 + 100 − 108.8）');
  check('电 · 用量点数回到 5', power.usage.length === 5, '实际 ' + power.usage.length);
  check('电 · 合计回到真实值 2.2', near(power.usage.reduce((s, p) => s + p.usage, 0), 2.2, 1e-9),
    '实际 ' + power.usage.reduce((s, p) => s + p.usage, 0));
  const rec = power.usage.find((p) => p.recovered);
  check('电 · 恢复点被标记为 recovered', !!rec && near(rec.usage, 0.2, 1e-9),
    rec ? fmtT(rec.ts) + ' = ' + rec.usage : '未找到');
  check('电 · 恢复后该点不再断开曲线', rec && rec.breakBefore === false);

  // ② 水：补录 90 元（9 元/m³ → +10 m³），该段消耗 0
  r = await setRecharge(port, 'water', waterTs, 90);
  const water = meterOf(r.body, 'water');
  check('水 · 补录 90 元后反推该段用量 = 0', near(water.jumps[0].recoveredUsage, WATER_JUMP_USAGE, 1e-9),
    '实际 ' + water.jumps[0].recoveredUsage + '（1.19 + 10 − 11.19）');
  check('水 · 用量点数回到 4', water.usage.length === 4, '实际 ' + water.usage.length);

  // ③ 金额填错（1 元反推出负消耗）→ invalid，不写入用量
  r = await setRecharge(port, 'power', powerTs, 1);
  power = meterOf(r.body, 'power');
  check('电 · 填 1 元时状态=invalid（负消耗被拒）', power.jumps[0].status === 'invalid',
    '实际 ' + power.jumps[0].status);
  check('电 · invalid 时给出可读原因', !!power.jumps[0].error && power.jumps[0].error.indexOf('不可能为负') >= 0,
    power.jumps[0].error);
  check('电 · invalid 时不污染用量（点数回到 4）', power.usage.length === 4, '实际 ' + power.usage.length);

  // ④ 清除 → 回到 pending
  r = await setRecharge(port, 'power', powerTs, null);
  power = meterOf(r.body, 'power');
  check('电 · 清除后状态=pending', power.jumps[0].status === 'pending', '实际 ' + power.jumps[0].status);
  check('电 · 清除后用量点数=4', power.usage.length === 4);

  // ⑤ 伪造断点时间应被拒绝
  const bad = await setRecharge(port, 'power', 12345, 100);
  check('电 · 非法断点时间被拒绝（400）', bad.status === 400, '状态 ' + bad.status + ' ' + JSON.stringify(bad.body));

  // ⑥ 未知表计被拒绝
  const badKey = await setRecharge(port, 'gas', powerTs, 100);
  check('未知表计被拒绝（400）', badKey.status === 400, '状态 ' + badKey.status);

  // ⑦ 留下一个正常补录状态，便于界面核对
  await setRecharge(port, 'power', powerTs, 100);
  const final = await getState(port);
  check('最终状态：两块表都已补录',
    meterOf(final, 'power').jumps[0].status === 'recorded' &&
    meterOf(final, 'water').jumps[0].status === 'recorded');

  console.log('\n' + (failed ? '存在失败项' : '全部通过'));
  process.exit(failed ? 1 : 0);
}

/* ----------------------------------------------------------- 入口 */

const mode = process.argv[2];
const port = Number(process.argv[3]) || 8790;

(async () => {
  if (mode === 'prepare') return prepare();
  if (mode === 'assert') return assertPending(port);
  if (mode === 'manual') return assertManual(port);
  console.log('用法: node test-recharge.js prepare|assert|manual [port]');
  process.exit(1);
})().catch((e) => {
  console.error('校验出错: ' + e.message);
  process.exit(1);
});