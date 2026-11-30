'use strict';
/**
 * 水电余量监控服务
 *  - 通过二维码对应的充值中心页面（Alipay 环境）读取剩余电量 / 剩余水量 / 剩余金额
 *  - 是否自动查询由开关控制，默认关闭；开启后按 config.json 里的工作日 / 非工作日计划执行
 *  - 历史留存在 data/readings.json，开关状态留在 data/settings.json
 * 依赖：仅 Node 标准库（Node >= 14）
 */

const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const { URL } = require('url');
const sched = require('./schedule');

const ROOT = __dirname;
const PUBLIC_DIR = path.join(ROOT, 'public');
const DATA_DIR = path.join(ROOT, 'data');

const CONFIG = JSON.parse(readJsonText(path.join(ROOT, 'config.json')));

/**
 * 读 JSON 文件，容忍 Windows 记事本 / PowerShell 写出的 UTF-8 BOM。
 * 不处理的话 JSON.parse 会抛错，进而被 catch 静默降级成默认值（例如开关被误判为关闭）。
 */
function readJsonText(file) {
  let text = fs.readFileSync(file, 'utf8');
  if (text.charCodeAt(0) === 0xfeff) text = text.slice(1);
  return text;
}

// 环境变量覆盖，便于验证（METER_PORT / METER_INTERVAL_MINUTES / METER_SCHEDULE_JSON / METER_DATA_DIR）
if (process.env.METER_PORT) CONFIG.port = Number(process.env.METER_PORT);
if (process.env.METER_SCHEDULE_JSON) CONFIG.schedule = JSON.parse(process.env.METER_SCHEDULE_JSON);
if (process.env.METER_DATA_DIR) {
  // 仅在测试时用于隔离数据目录
  CONFIG._dataDir = path.resolve(process.env.METER_DATA_DIR);
}

const DATA_PATH = CONFIG._dataDir || DATA_DIR;
const STORE_PATH = path.join(DATA_PATH, 'readings.json');
const SETTINGS_PATH = path.join(DATA_PATH, 'settings.json');
const RECHARGE_PATH = path.join(DATA_PATH, 'recharges.json');
const SCHEDULE_PATH = path.join(DATA_PATH, 'schedule.json');

const HISTORY_LIMIT = Number(CONFIG.historyLimit) || 3000;
const TICK_MS = 20000; // 每 20 秒核对一次计划时刻，能扛住休眠唤醒后的时间跳变

// 页面必须是支付宝内置浏览器环境，否则服务端只返回“暂不支持”的空壳。
// UA 带 AlipayClient + URL 带 &by=ali 即可拿到真实数据，无需真正扫码。
const ALIPAY_UA =
  CONFIG.alipayUserAgent ||
  'Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 ' +
    '(KHTML, like Gecko) Mobile/15E148 Ariver/1.1.0 AliApp(AP/10.5.0) Nebula AlipayClient/10.5.0';

/* ------------------------------------------------------------------ 状态 */

const state = {
  series: {}, // key -> [reading]
  recharges: {}, // "key|ts" -> { key, ts, amountYuan, createdAt }
  lastRefreshAt: null,
  lastRefreshError: null,
  lastRefreshBy: null,
  refreshing: false,
  nextRunAt: null,
  nextRunIsWorkday: null,
  nextRunSlot: null,
};

// 自动查询开关：默认关闭，必须由使用者在界面上手工开启
const settings = { autoEnabled: false };

// 计划覆盖：null 表示沿用 config.json 里的规则；给数组表示这一天型改成显式时刻表
// { workday: [420, 450, …] | null, offday: [...] | null }
const scheduleOverrides = { workday: null, offday: null };

/** 生效中的计划（config 规则 + 手工覆盖） */
function effectiveSchedule() {
  return {
    workdays: CONFIG.schedule.workdays || [1, 2, 3, 4, 5],
    workday: scheduleOverrides.workday ? { slots: scheduleOverrides.workday } : CONFIG.schedule.workday,
    offday: scheduleOverrides.offday ? { slots: scheduleOverrides.offday } : CONFIG.schedule.offday,
  };
}

/* ------------------------------------------------------------------ 存储 */

function ensureDirs() {
  for (const dir of [DATA_PATH, PUBLIC_DIR]) {
    if (!fs.existsSync(dir)) fs.mkdirSync(dir, { recursive: true });
  }
}

function loadStore() {
  try {
    const raw = JSON.parse(readJsonText(STORE_PATH));
    for (const meter of CONFIG.meters) {
      const list = raw.series && raw.series[meter.key];
      state.series[meter.key] = Array.isArray(list) ? list : [];
    }
    state.lastRefreshAt = raw.lastRefreshAt || null;
  } catch (err) {
    for (const meter of CONFIG.meters) state.series[meter.key] = [];
  }
}

function saveStore() {
  const payload = { lastRefreshAt: state.lastRefreshAt, series: state.series };
  const tmp = STORE_PATH + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), 'utf8');
  fs.renameSync(tmp, STORE_PATH);
}

function loadSettings() {
  try {
    const raw = JSON.parse(readJsonText(SETTINGS_PATH));
    settings.autoEnabled = !!raw.autoEnabled;
  } catch (err) {
    settings.autoEnabled = false;
  }
}

function saveSettings() {
  fs.writeFileSync(SETTINGS_PATH, JSON.stringify({ autoEnabled: settings.autoEnabled }, null, 2), 'utf8');
}

/* ---- 计划覆盖（手工增删查询时刻）---- */
function loadScheduleOverrides() {
  try {
    const raw = JSON.parse(readJsonText(SCHEDULE_PATH));
    for (const kind of ['workday', 'offday']) {
      const list = raw && raw[kind];
      scheduleOverrides[kind] = Array.isArray(list)
        ? list.filter((m) => Number.isFinite(Number(m)) && m >= 0 && m < 1440)
            .map((m) => Math.round(Number(m)))
            .sort((a, b) => a - b)
        : null;
    }
  } catch (err) {
    scheduleOverrides.workday = null;
    scheduleOverrides.offday = null;
  }
}

function saveScheduleOverrides() {
  // 两天型都回到默认时直接删文件，保持「文件存在 = 有自定义」这个不变式
  if (scheduleOverrides.workday === null && scheduleOverrides.offday === null) {
    if (fs.existsSync(SCHEDULE_PATH)) fs.unlinkSync(SCHEDULE_PATH);
    return;
  }
  const payload = { workday: scheduleOverrides.workday, offday: scheduleOverrides.offday };
  const tmp = SCHEDULE_PATH + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), 'utf8');
  fs.renameSync(tmp, SCHEDULE_PATH);
}

/* ---- 充值补录 ----
 * 充值那一段的余量差里混着"充进去的"和"用掉的"，单看读数无法拆分。
 * 程序不猜：由使用者手工填本次充值金额，再据此反推该段真实消耗。
 */
function rechargeId(key, ts) {
  return key + '|' + ts;
}

function loadRecharges() {
  try {
    const raw = JSON.parse(readJsonText(RECHARGE_PATH));
    state.recharges = (raw && raw.records) || {};
  } catch (err) {
    state.recharges = {};
  }
}

function saveRecharges() {
  const tmp = RECHARGE_PATH + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify({ records: state.recharges }, null, 2), 'utf8');
  fs.renameSync(tmp, RECHARGE_PATH);
}

/** 确认 key 的那条序列在 ts 处确实是一次「余量上升」，避免前端传脏数据 */
function findJump(key, ts) {
  const list = state.series[key] || [];
  for (let i = 1; i < list.length; i++) {
    if (list[i].ts !== ts) continue;
    const a = list[i - 1];
    const b = list[i];
    if (!a.ok || !b.ok || a.qty == null || b.qty == null) return null;
    if (b.qty > a.qty + 1e-9) return { a: a, b: b };
    return null;
  }
  return null;
}

/* ------------------------------------------------------------- 页面抓取 */

function fetchHtml(url) {
  return new Promise((resolve, reject) => {
    let target;
    try {
      target = new URL(url);
    } catch (e) {
      return reject(new Error('URL 非法: ' + url));
    }
    const lib = target.protocol === 'https:' ? https : http;
    const req = lib.request(
      {
        protocol: target.protocol,
        hostname: target.hostname,
        port: target.port || (target.protocol === 'https:' ? 443 : 80),
        path: target.pathname + target.search,
        method: 'GET',
        headers: {
          'User-Agent': ALIPAY_UA,
          Accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
          'Accept-Language': 'zh-CN,zh;q=0.9',
          Connection: 'close',
        },
      },
      (res) => {
        if ([301, 302, 303, 307, 308].indexOf(res.statusCode) >= 0 && res.headers.location) {
          res.resume();
          const next = new URL(res.headers.location, url).toString();
          return fetchHtml(next).then(resolve, reject);
        }
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () =>
          resolve({ status: res.statusCode, body: Buffer.concat(chunks).toString('utf8') })
        );
      }
    );
    req.setTimeout(Number(CONFIG.requestTimeoutMs) || 20000, () => req.destroy(new Error('请求超时')));
    req.on('error', reject);
    req.end();
  });
}

/* --------------------------------------------------------------- 解析 */

const RE_NAME = /font-weight:\s*bold;\s*color:\s*#0063F7;[^>]*>([^<]+)</i;
const RE_METID = /id="metid"[^>]*>([^<]+)</i;
const RE_QTY_POWER = /剩余电量:[\s\S]{0,600}?<label[^>]*>(-?[\d.]+)<\/label>\s*<span>\s*kWh/i;
const RE_QTY_WATER = /剩余水量:[\s\S]{0,600}?<label[^>]*>(-?[\d.]+)<\/label>\s*<span>\s*m(?:³|3)/i;
const RE_AMOUNT = /剩余金额:[\s\S]{0,600}?<label[^>]*>(-?[\d.]+)<\/label>\s*<span>\s*元\s*</i;
const RE_PRICE_POWER = /综合费用:[\s\S]{0,600}?<label[^>]*>([\d.]+)<\/label>\s*<span>\s*元\/kWh/i;
const RE_PRICE_WATER = /综合费用:[\s\S]{0,600}?<label[^>]*>([\d.]+)<\/label>\s*<span>\s*元\/m(?:³|3)/i;

function num(re, html) {
  const m = html.match(re);
  if (!m) return null;
  const v = Number(m[1]);
  return Number.isFinite(v) ? v : null;
}

function str(re, html) {
  const m = html.match(re);
  return m ? m[1].trim() : null;
}

/** 从 “暂不支持 / 二维码过旧” 之类空壳页里尽力挖出原因 */
function detectShellError(html) {
  const alerts = html.match(/\$\.alert\(\s*['"]([^'"]+)['"]/g);
  if (alerts) {
    const msg = alerts.map((s) => s.replace(/\$\.alert\(\s*['"]/, '').replace(/['"]$/, ''));
    if (msg.length) return msg.join(' / ');
  }
  if (html.indexOf('本浏览器暂不支持') >= 0) return '服务端判定为非支付宝环境';
  if (html.indexOf('二维码过旧') >= 0) return '二维码已过期';
  return null;
}

function parseMeterPage(kind, html) {
  const amount = num(RE_AMOUNT, html);
  const qty = num(kind === 'water' ? RE_QTY_WATER : RE_QTY_POWER, html);
  const price = num(kind === 'water' ? RE_PRICE_WATER : RE_PRICE_POWER, html);

  if (amount === null) {
    const reason = detectShellError(html) || '页面未包含余额信息（长度 ' + html.length + '）';
    return { ok: false, error: reason };
  }

  return {
    ok: true,
    account: str(RE_NAME, html),
    meterNo: str(RE_METID, html),
    amount: amount,
    qty: qty,
    qtyUnit: kind === 'water' ? 'm³' : 'kWh',
    unitPrice: price,
    priceUnit: kind === 'water' ? '元/m³' : '元/kWh',
  };
}

/* ------------------------------------------------------------ 采集流程 */

async function readOne(meter) {
  const ts = Date.now();
  const base = { ts: ts, key: meter.key, label: meter.label };
  try {
    const res = await fetchHtml(meter.url);
    if (res.status !== 200) {
      return Object.assign(base, { ok: false, error: 'HTTP ' + res.status });
    }
    const parsed = parseMeterPage(meter.kind, res.body);
    return Object.assign(base, parsed);
  } catch (err) {
    return Object.assign(base, { ok: false, error: (err && err.message) || String(err) });
  }
}

async function refreshAll(reason) {
  if (state.refreshing) return state;
  state.refreshing = true;
  const triggeredBy = reason || 'manual';
  try {
    const results = await Promise.all(CONFIG.meters.map((m) => readOne(m)));
    const rises = [];
    for (const reading of results) {
      const list = state.series[reading.key] || (state.series[reading.key] = []);
      const prev = list[list.length - 1];
      // 1 分钟内且数值完全相同则不重复落库
      if (prev && prev.ok === reading.ok && reading.ts - prev.ts < 60000 && prev.amount === reading.amount) {
        continue;
      }
      list.push(reading);
      if (list.length > HISTORY_LIMIT) list.splice(0, list.length - HISTORY_LIMIT);

      // 余量上升 = 充值/换表，该段用量算不出来，提醒去界面补录
      if (prev && prev.ok && reading.ok && prev.qty != null && reading.qty != null &&
          reading.qty > prev.qty + 1e-9) {
        rises.push(reading.label + ' +' + (Math.round((reading.qty - prev.qty) * 10000) / 10000) +
          (reading.qtyUnit || ''));
      }
    }
    state.lastRefreshAt = Date.now();
    state.lastRefreshError = null;
    state.lastRefreshBy = triggeredBy;
    saveStore();
    const okCount = results.filter((r) => r.ok).length;
    console.log(
      '[' + new Date().toLocaleString('zh-CN') + '] 采集完成(' + triggeredBy + '): ' +
        okCount + '/' + results.length + ' 成功' +
        results.map((r) => ' ' + r.label + '=' + (r.ok ? r.amount + '元' : '失败(' + r.error + ')')).join('')
    );
    if (rises.length) {
      console.log('  检测到余量上升: ' + rises.join('、') + ' → 该段用量已剔除，请在界面上补录充值金额');
    }
  } catch (err) {
    state.lastRefreshError = (err && err.message) || String(err);
    console.error('采集异常:', state.lastRefreshError);
  } finally {
    state.refreshing = false;
  }
  return state;
}

/* ------------------------------------------------------------ 自动计划 */

let lastSlotTs = Date.now(); // 已处理到的计划时刻，避免重复触发
let firing = false;

function recomputeNext() {
  if (!settings.autoEnabled) {
    state.nextRunAt = null;
    state.nextRunIsWorkday = null;
    state.nextRunSlot = null;
    return null;
  }
  const next = sched.nextSlotAtOrAfter(effectiveSchedule(), lastSlotTs, { strict: true });
  state.nextRunAt = next ? next.ts : null;
  state.nextRunIsWorkday = next ? next.isWorkday : null;
  state.nextRunSlot = next ? next.slot : null;
  return next;
}

/**
 * 每 20 秒核对一次：到点就采一次。
 * 用「最近处理过的计划时刻」推进，不依赖一次性长定时器，
 * 这样机器休眠 / 改系统时间后醒来只会补采一次，不会连发一串。
 */
function tick() {
  if (!settings.autoEnabled) {
    recomputeNext();
    return;
  }
  const now = Date.now();
  recomputeNext(); // 界面倒计时始终指向下一个计划点

  const settle = () => {
    firing = false;
    tick();
  };

  const next = sched.nextSlotAtOrAfter(effectiveSchedule(), lastSlotTs, { strict: true });
  if (next && now >= next.ts && !firing) {
    firing = true;
    lastSlotTs = now; // 落后多个时刻时只补一次
    refreshAll('scheduled').then(settle, settle);
  }
}

function setAutoEnabled(enabled) {
  settings.autoEnabled = !!enabled;
  saveSettings();
  if (settings.autoEnabled) {
    // 开启后从当前时刻开始排计划，不回补今天已经过去的时刻
    lastSlotTs = Date.now();
  }
  recomputeNext();
  console.log('自动查询已' + (settings.autoEnabled ? '开启' : '关闭') +
    (settings.autoEnabled && state.nextRunAt
      ? '，下次 ' + new Date(state.nextRunAt).toLocaleString('zh-CN')
      : ''));
  return settings.autoEnabled;
}

/* ------------------------------------------------------------ 统计口径 */

function okSeries(key) {
  return (state.series[key] || []).filter((r) => r.ok && typeof r.amount === 'number');
}

/**
 * 用「余额下降速率」推算可用天数。
 * 只在观察到余额真实下降时给结论；充值导致余额上升时重新起算。
 */
function summarize(meter) {
  const list = okSeries(meter.key);
  const latest = list.length ? list[list.length - 1] : null;
  const summary = {
    key: meter.key,
    label: meter.label,
    kind: meter.kind,
    account: meter.account || null,
    qrImage: meter.qrImage || null,
    warnAmount: meter.warnAmount,
    dangerAmount: meter.dangerAmount,
    latest: latest,
    samples: list.length,
    costPerHour: null,
    daysLeft: null,
    trend: [],
    usage: [],
    jumps: [],
    stretchHours: 0,
    status: 'unknown',
    statusText: '暂无数据',
    error: null,
  };

  if (!latest) {
    const raw = (state.series[meter.key] || []).slice(-1)[0];
    summary.error = raw ? raw.error || null : null;
    summary.account = (raw && raw.account) || summary.account;
    return summary;
  }

  summary.account = latest.account || summary.account;
  summary.meterNo = latest.meterNo;
  summary.qty = latest.qty;
  summary.qtyUnit = latest.qtyUnit;
  summary.unitPrice = latest.unitPrice;
  summary.priceUnit = latest.priceUnit;

  // 最近 24 小时的余额变化速率
  const now = latest.ts;

  summary.trend = list.slice(-200).map((r) => ({ ts: r.ts, amount: r.amount, qty: r.qty }));

  /* ---- 断点识别 ----
   * 用量只能靠「相邻两次读数相减」得出。一旦余量上升（充值 / 换表 / 人工修正），
   * 单看两次读数无法把「充进去的量」和「期间消耗」分开 —— 程序不猜：
   *   · 没填充值额 → 该段整体放弃，记成 pending，界面提示你补录；
   *   · 填了充值额 → 用 消耗 = 上次余量 + 充入量 − 本次余量 精确反推，补回该段；
   *   · 填的金额反推出负数 → 记成 invalid，提示金额对不上。
   */
  const price = latest.unitPrice;
  const usage = [];
  const jumps = [];
  let pendingBreak = false;

  for (let i = 1; i < summary.trend.length; i++) {
    const a = summary.trend[i - 1];
    const b = summary.trend[i];
    if (a.qty == null || b.qty == null) continue;
    const delta = a.qty - b.qty;
    const hours = Math.round(((b.ts - a.ts) / 3600000) * 100) / 100;

    if (delta < 0) {
      const gained = Math.round(-delta * 10000) / 10000;
      const rec = state.recharges[rechargeId(meter.key, b.ts)] || null;
      const jump = {
        ts: b.ts,
        from: a.ts,
        hours: hours,
        qtyFrom: a.qty,
        qtyTo: b.qty,
        amountFrom: a.amount,
        amountTo: b.amount,
        gained: gained,
        unitPrice: price,
        status: 'pending', // 默认待补录；填了金额后改为 recorded / invalid
        rechargeYuan: null,
        recoveredUsage: null,
        error: null,
      };

      if (rec && typeof rec.amountYuan === 'number') {
        jump.rechargeYuan = rec.amountYuan;
        const rechargeQty = price > 0 ? rec.amountYuan / price : null;
        if (rechargeQty == null) {
          jump.status = 'invalid';
          jump.error = '该表单价未知，无法把金额换算成余量';
        } else {
          // 消耗 = 上次余量 + 充入余量 − 本次余量
          const consumed = Math.round((a.qty + rechargeQty - b.qty) * 10000) / 10000;
          if (consumed < -1e-6) {
            jump.status = 'invalid';
            jump.error = '按 ' + rec.amountYuan + ' 元反推该段消耗为 ' + consumed + ' ' +
              (summary.qtyUnit || '') + '，不可能为负，请核对金额';
          } else {
            jump.status = 'recorded';
            jump.recoveredUsage = consumed;
            usage.push({
              ts: b.ts,
              from: a.ts,
              hours: hours,
              usage: consumed,
              rate: (b.ts - a.ts) > 0 ? Math.round((consumed / ((b.ts - a.ts) / 3600000)) * 10000) / 10000 : null,
              breakBefore: pendingBreak,
              recovered: true, // 该点由「手工充值额」反推，画图时区分标记
              rechargeYuan: rec.amountYuan,
            });
            pendingBreak = false;
            jumps.push(jump);
            continue;
          }
        }
      }
      jumps.push(jump);
      pendingBreak = true;
      continue;
    }

    usage.push({
      ts: b.ts,
      from: a.ts,
      hours: hours,
      usage: Math.round(delta * 10000) / 10000,
      rate: (b.ts - a.ts) > 0 ? Math.round((delta / ((b.ts - a.ts) / 3600000)) * 10000) / 10000 : null,
      breakBefore: pendingBreak, // 与上一个用量点之间隔着一个断点，画图时断开
      recovered: false,
    });
    pendingBreak = false;
  }
  summary.usage = usage;
  summary.jumps = jumps;

  /* ---- 当前连续下降段 ----
   * 速率只在这段里算。若沿用「最早一条读数」当基准，充值后降幅会变成负数，
   * 「预计可用」会白白空转一整天。遇到断点即重置基准。
   */
  const stretch = [];
  for (let i = summary.trend.length - 1; i >= 0; i--) {
    const cur = summary.trend[i];
    if (stretch.length) {
      const later = stretch[stretch.length - 1]; // 比 cur 更晚的一条
      if (cur.qty != null && later.qty != null && later.qty > cur.qty) break; // 中间发生过充值
      if (now - cur.ts > 24 * 3600 * 1000) break;
    }
    stretch.push(cur);
  }
  const base = stretch[stretch.length - 1] || null;
  summary.stretchHours = base ? Math.round(((now - base.ts) / 3600000) * 100) / 100 : 0;

  if (base && base !== latest && now - base.ts >= 15 * 60 * 1000) {
    const hours = (now - base.ts) / 3600000;
    const drop = base.amount - latest.amount;
    if (drop > 0) {
      summary.costPerHour = drop / hours;
      summary.daysLeft = latest.amount / (summary.costPerHour * 24);
    }
  }

  // 状态：绝对阈值 + 可用天数取更严格的一档
  let level = 0; // 0 正常 1 关注 2 告警
  if (latest.amount <= meter.dangerAmount) level = Math.max(level, 2);
  else if (latest.amount <= meter.warnAmount) level = Math.max(level, 1);
  if (summary.daysLeft !== null) {
    if (summary.daysLeft < 3) level = Math.max(level, 2);
    else if (summary.daysLeft < 7) level = Math.max(level, 1);
  }
  summary.status = ['ok', 'warn', 'danger'][level];
  summary.statusText = ['余额充足', '余额偏低', '余额告急'][level];
  return summary;
}

/* ------------------------------------------------------------ HTTP 层 */

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.ico': 'image/x-icon',
};

function sendJson(res, code, data) {
  const body = JSON.stringify(data);
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

function sendFile(res, filePath) {
  fs.readFile(filePath, (err, buf) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      return res.end('404 Not Found');
    }
    res.writeHead(200, {
      'Content-Type': MIME[path.extname(filePath).toLowerCase()] || 'application/octet-stream',
      'Cache-Control': 'no-cache',
      'Content-Length': buf.length,
    });
    res.end(buf);
  });
}

function readJsonBody(req, cb) {
  let raw = '';
  req.on('data', (c) => {
    raw += c;
    if (raw.length > 200000) req.destroy();
  });
  req.on('end', () => {
    // 只把「解析失败」交给 cb 的 error 分支。
    // 之前把 cb(...) 也包在 try 里，回调内部一报错就会被伪装成「请求体不是合法 JSON」。
    if (!raw) {
      cb(null, {});
      return;
    }
    let parsed;
    try {
      parsed = JSON.parse(raw);
    } catch (e) {
      cb(e);
      return;
    }
    cb(null, parsed);
  });
  req.on('error', (e) => cb(e));
}

function scheduleView() {
  const schedNow = effectiveSchedule();
  const plan = sched.todayPlan(schedNow, Date.now());
  const toList = (kind) => sched.slotsOf(schedNow, kind).map((m) => ({ min: m, label: sched.fmtMin(m) }));
  return {
    workdays: schedNow.workdays,
    workdaySlots: toList('workday'),
    offdaySlots: toList('offday'),
    counts: plan.counts,
    todayIsWorkday: plan.isWorkday,
    todaySlots: plan.slots,
    overridden: {
      workday: scheduleOverrides.workday !== null,
      offday: scheduleOverrides.offday !== null,
    },
    // 默认方案（config 里的规则），供「重置」按钮预览
    defaults: {
      workday: sched.slotsOf(CONFIG.schedule, 'workday').map((m) => ({ min: m, label: sched.fmtMin(m) })),
      offday: sched.slotsOf(CONFIG.schedule, 'offday').map((m) => ({ min: m, label: sched.fmtMin(m) })),
    },
  };
}

function buildState() {
  const now = Date.now();
  const plan = sched.todayPlan(effectiveSchedule(), now);
  return {
    now: now,
    auto: {
      enabled: settings.autoEnabled,
      nextRunAt: state.nextRunAt,
      nextRunIsWorkday: state.nextRunIsWorkday,
      nextRunSlot: state.nextRunSlot,
      todayIsWorkday: plan.isWorkday,
      todaySlots: plan.slots,
      counts: plan.counts,
      tickMs: TICK_MS,
    },
    schedule: scheduleView(),
    lastRefreshAt: state.lastRefreshAt,
    lastRefreshBy: state.lastRefreshBy,
    refreshing: state.refreshing,
    lastRefreshError: state.lastRefreshError,
    meters: CONFIG.meters.map(summarize),
  };
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://' + (req.headers.host || 'localhost'));
  const pathname = decodeURIComponent(url.pathname);

  // ---- API ----
  if (pathname === '/api/state') {
    return sendJson(res, 200, buildState());
  }

  if (pathname === '/api/refresh' && req.method === 'POST') {
    return refreshAll('manual').then(() => sendJson(res, 200, buildState()));
  }

  if (pathname === '/api/auto' && req.method === 'POST') {
    return readJsonBody(req, (err, body) => {
      if (err) return sendJson(res, 400, { error: '请求体不是合法 JSON' });
      if (typeof body.enabled !== 'boolean') {
        return sendJson(res, 400, { error: 'enabled 必须是布尔值' });
      }
      setAutoEnabled(body.enabled);
      return sendJson(res, 200, buildState());
    });
  }

  if (pathname === '/api/schedule' && req.method === 'POST') {
    return readJsonBody(req, (err, body) => {
      if (err) return sendJson(res, 400, { error: '请求体不是合法 JSON' });
      // 两种子操作：set 保存时刻表；reset 恢复 config.json 的默认方案
      const action = body && body.action === 'reset' ? 'reset' : 'set';
      if (action === 'reset') {
        scheduleOverrides.workday = null;
        scheduleOverrides.offday = null;
        saveScheduleOverrides();
        lastSlotTs = Date.now(); // 换回默认方案后重新排
        recomputeNext();
        console.log('查询计划已恢复默认（config.json）');
        return sendJson(res, 200, buildState());
      }

      const kinds = ['workday', 'offday'];
      const next = {};
      for (const kind of kinds) {
        const raw = body && body[kind];
        if (raw === undefined) {
          next[kind] = scheduleOverrides[kind];
          continue;
        }
        if (!Array.isArray(raw)) return sendJson(res, 400, { error: kind + ' 必须是分钟数数组' });
        const list = [];
        for (const item of raw) {
          const v = Math.round(Number(item));
          if (!Number.isFinite(v) || v < 0 || v > 1439) {
            return sendJson(res, 400, { error: kind + ' 含非法时刻: ' + item });
          }
          if (list.indexOf(v) < 0) list.push(v);
        }
        next[kind] = list.sort((a, b) => a - b);
      }

      scheduleOverrides.workday = next.workday;
      scheduleOverrides.offday = next.offday;
      saveScheduleOverrides();
      lastSlotTs = Date.now(); // 计划变了，从现在起重新排，不回补旧时刻
      recomputeNext();
      const eff = effectiveSchedule();
      console.log('查询计划已更新: 工作日 ' + sched.slotsOf(eff, 'workday').length + ' 次 / 非工作日 ' +
        sched.slotsOf(eff, 'offday').length + ' 次' +
        (state.nextRunAt ? '，下次 ' + new Date(state.nextRunAt).toLocaleString('zh-CN') : ''));
      return sendJson(res, 200, buildState());
    });
  }

  if (pathname === '/api/recharge' && req.method === 'POST') {
    return readJsonBody(req, (err, body) => {
      if (err) return sendJson(res, 400, { error: '请求体不是合法 JSON' });
      const key = body && body.key;
      const ts = Number(body && body.ts);
      if (!key || !state.series[key]) return sendJson(res, 400, { error: '未知表计: ' + key });
      if (!ts) return sendJson(res, 400, { error: '缺少断点时间 ts' });
      const jump = findJump(key, ts);
      if (!jump) return sendJson(res, 400, { error: '该时间点不是余量上升断点，拒绝写入' });

      const id = rechargeId(key, ts);
      // amountYuan 为 null / 0 / 负数 视为撤销补录
      if (body.amountYuan == null || body.amountYuan === '' || Number(body.amountYuan) <= 0) {
        if (state.recharges[id]) {
          delete state.recharges[id];
          saveRecharges();
        }
        return sendJson(res, 200, buildState());
      }
      const amountYuan = Number(body.amountYuan);
      if (!isFinite(amountYuan) || amountYuan <= 0) {
        return sendJson(res, 400, { error: '充值金额必须是正数' });
      }
      state.recharges[id] = {
        key: key,
        ts: ts,
        amountYuan: Math.round(amountYuan * 100) / 100,
        createdAt: Date.now(),
      };
      saveRecharges();
      console.log('[' + new Date().toLocaleString('zh-CN') + '] 补录充值: ' +
        key + ' @ ' + new Date(ts).toLocaleString('zh-CN') + ' = ' + state.recharges[id].amountYuan + ' 元');
      return sendJson(res, 200, buildState());
    });
  }

  if (pathname === '/api/history') {
    const hours = Number(url.searchParams.get('hours')) || 72;
    const since = Date.now() - hours * 3600 * 1000;
    const merged = [];
    for (const meter of CONFIG.meters) {
      for (const r of state.series[meter.key] || []) {
        if (r.ts >= since) merged.push(r);
      }
    }
    merged.sort((a, b) => b.ts - a.ts);
    return sendJson(res, 200, merged.slice(0, 300));
  }

  if (pathname === '/api/series') {
    const key = url.searchParams.get('key');
    const hours = Number(url.searchParams.get('hours')) || 168;
    if (!key || !state.series[key]) return sendJson(res, 404, { error: '未知表计: ' + key });
    const since = Date.now() - hours * 3600 * 1000;
    return sendJson(
      res,
      200,
      state.series[key].filter((r) => r.ts >= since)
    );
  }

  // ---- 静态资源 ----
  const rel = pathname === '/' ? '/index.html' : pathname;
  const filePath = path.join(PUBLIC_DIR, path.normalize(rel).replace(/^(\.\.[/\\])+/, ''));
  if (filePath.indexOf(PUBLIC_DIR) !== 0) {
    res.writeHead(403).end('403 Forbidden');
    return;
  }
  sendFile(res, filePath);
});

/* ---------------------------------------------------------------- 启动 */

/**
 * 启动后自动在默认浏览器里打开面板，省掉手点地址栏。
 * 设 METER_NO_BROWSER=1 可关闭（自动化的场合用）。
 */
function openBrowser(targetUrl) {
  if (process.env.METER_NO_BROWSER === '1') return;
  if (CONFIG.autoOpenBrowser === false) return;
  try {
    const cp = require('child_process');
    if (process.platform === 'win32') {
      cp.spawn('cmd', ['/c', 'start', '""', targetUrl], { detached: true, stdio: 'ignore' }).unref();
    } else if (process.platform === 'darwin') {
      cp.spawn('open', [targetUrl], { detached: true, stdio: 'ignore' }).unref();
    } else {
      cp.spawn('xdg-open', [targetUrl], { detached: true, stdio: 'ignore' }).unref();
    }
    console.log('已在浏览器中打开 ' + targetUrl);
  } catch (err) {
    console.log('自动打开浏览器失败（可手动访问）: ' + err.message);
  }
}

server.on('error', (err) => {
  const origin = 'http://' + (CONFIG.host || '127.0.0.1') + ':' + (CONFIG.port || 8770);
  if (err.code === 'EADDRINUSE') {
    console.error('端口 ' + (CONFIG.port || 8770) + ' 已在监听：可能已经有一个实例在运行。');
    console.error('  · 只是想看面板：直接打开 ' + origin);
    console.error('  · 想重启：先双击「停止.cmd」再启动');
  } else if (err.code === 'EACCES') {
    console.error('端口 ' + (CONFIG.port || 8770) + ' 无法监听（被系统保留或权限不足）。');
    console.error('  换一个端口：改 config.json 里的 port');
  } else {
    console.error('服务启动失败: ' + err.message);
  }
  process.exit(1);
});

function main() {
  ensureDirs();
  loadStore();
  loadSettings();
  loadRecharges();
  loadScheduleOverrides();

  if (process.argv.indexOf('--once') >= 0) {
    refreshAll('cli').then(() => {
      console.log(JSON.stringify(buildState(), null, 2));
      process.exit(0);
    });
    return;
  }

  server.listen(Number(CONFIG.port) || 8770, CONFIG.host || '127.0.0.1', () => {
    const addr = server.address();
    const origin = 'http://' + (CONFIG.host || '127.0.0.1') + ':' + addr.port;
    console.log('水电余量监控已启动: ' + origin);
    const schedNow = effectiveSchedule();
    const wdSlots = sched.slotsOf(schedNow, 'workday');
    const odSlots = sched.slotsOf(schedNow, 'offday');
    console.log('查询计划: 工作日 ' + wdSlots.length + ' 次 / 非工作日 ' + odSlots.length + ' 次' +
      (scheduleOverrides.workday || scheduleOverrides.offday ? '（含手工修改）' : '（默认方案）'));
    // 把展开结果打出来，配置写错（比如窗口起点被改）能立刻看见
    console.log('  工作日: ' + wdSlots.map(sched.fmtMin).join(' '));
    console.log('  非工作日: ' + odSlots.map(sched.fmtMin).join(' '));
    console.log('自动查询: ' + (settings.autoEnabled ? '已开启' : '已关闭（需在界面上手工开启）'));
    recomputeNext();
    if (settings.autoEnabled && state.nextRunAt) {
      console.log('下次查询: ' + new Date(state.nextRunAt).toLocaleString('zh-CN'));
    }
    // 启动时不做任何自动查询；到点才采
    setInterval(tick, TICK_MS);
    tick();
    openBrowser(origin);
  });
}

process.on('uncaughtException', (err) => console.error('未捕获异常:', err));
main();