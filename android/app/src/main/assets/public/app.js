'use strict';
/* 水电余量监控 · 前端 */

var state = null;
var nextRunAt = null;
var CHARTS = {}; // uid -> 图表几何信息
var PINNED = {}; // uid -> 选中的区间序号
var EDIT_PLAN = false; // 是否展开「查询计划」编辑器
var RESET_ARMED = false; // 「恢复默认」是否已展开确认

function $(id) { return document.getElementById(id); }

function escapeHtml(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
    return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
  });
}

function pad2(n) { return (n < 10 ? '0' : '') + n; }

function fmtNum(v, digits) {
  if (v == null || !isFinite(v)) return '—';
  return Number(v).toFixed(digits == null ? 2 : digits);
}

function fmtTime(ts) {
  if (!ts) return '—';
  var d = new Date(ts);
  return pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
}

function fmtClock(ts) {
  var d = new Date(ts);
  return pad2(d.getHours()) + ':' + pad2(d.getMinutes());
}

function fmtFullTime(ts) {
  if (!ts) return '—';
  var d = new Date(ts);
  return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' +
    pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
}

function fmtDuration(ms) {
  if (ms == null) return '';
  if (ms <= 0) return '即将执行';
  var s = Math.floor(ms / 1000);
  var h = Math.floor(s / 3600);
  var m = Math.floor((s % 3600) / 60);
  var sec = s % 60;
  if (h > 0) return h + ':' + pad2(m) + ':' + pad2(sec);
  return pad2(m) + ':' + pad2(sec);
}

function fmtDays(d) {
  if (d == null || !isFinite(d)) return null;
  if (d >= 999) return '999+';
  if (d >= 10) return d.toFixed(0);
  return d.toFixed(1);
}

/** 下次查询时刻的友好写法：今天只给时间，明天/后天带前缀 */
function fmtNextLabel(ts) {
  if (!ts) return '--:--';
  var now = new Date();
  var d = new Date(ts);
  var today = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  var that = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  var diff = Math.round((that - today) / 86400000);
  var clock = fmtClock(ts);
  if (diff === 0) return clock;
  if (diff === 1) return '明天 ' + clock;
  if (diff === 2) return '后天 ' + clock;
  return pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + clock;
}

/* --------------------------------------------------------- 余额小走势 */

function sparkline(trend) {
  if (!trend || trend.length < 2) {
    return '<div class="spark-empty">趋势采集中（累计两次以上查询并出现余额下降后展示）</div>';
  }
  var W = 300, H = 62, PAD = 6;
  var vals = trend.map(function (p) { return p.amount; });
  var min = Math.min.apply(null, vals);
  var max = Math.max.apply(null, vals);
  // 余额没有变化时，把平线放在竖直居中位置，而不是贴到底部像“没数据”
  if (max === min) { min = min - 1; max = max + 1; }
  var xOf = function (i) { return PAD + (i / (trend.length - 1)) * (W - PAD * 2); };
  var yOf = function (v) { return PAD + (1 - (v - min) / (max - min)) * (H - PAD * 2); };

  var pts = trend.map(function (p, i) { return xOf(i).toFixed(1) + ',' + yOf(p.amount).toFixed(1); });
  var area = 'M' + xOf(0).toFixed(1) + ',' + (H - PAD).toFixed(1) + ' L' + pts.join(' L') +
    ' L' + xOf(trend.length - 1).toFixed(1) + ',' + (H - PAD).toFixed(1) + ' Z';
  var last = trend[trend.length - 1];
  var first = trend[0];
  var color = last.amount <= first.amount ? '#2f6bff' : '#12a05c';
  var gid = 'g' + Math.random().toString(36).slice(2, 8);

  return '<svg class="spark" viewBox="0 0 ' + W + ' ' + H + '" preserveAspectRatio="none" role="img" ' +
    'aria-label="余额走势">' +
    '<defs><linearGradient id="' + gid + '" x1="0" y1="0" x2="0" y2="1">' +
    '<stop offset="0%" stop-color="' + color + '" stop-opacity="0.22"/>' +
    '<stop offset="100%" stop-color="' + color + '" stop-opacity="0"/>' +
    '</linearGradient></defs>' +
    '<path d="' + area + '" fill="url(#' + gid + ')"/>' +
    '<polyline points="' + pts.join(' ') + '" fill="none" stroke="' + color + '" ' +
    'stroke-width="1.8" stroke-linejoin="round" stroke-linecap="round" ' +
    'vector-effect="non-scaling-stroke"/>' +
    '<circle cx="' + xOf(trend.length - 1).toFixed(1) + '" cy="' + yOf(last.amount).toFixed(1) +
    '" r="2.6" fill="' + color + '"/>' +
    '</svg>';
}

/* ------------------------------------------------------- 用量折线图 */

var CHART_W = 480;
var CHART_H = 200;
var CHART_PAD = { l: 48, r: 16, t: 16, b: 28 };

/** 把原始步长归整到 1 / 2 / 5 × 10^k，保证刻度值是"整数样"的数 */
function niceStep(raw) {
  if (!(raw > 0) || !isFinite(raw)) return 1;
  var exp = Math.floor(Math.log(raw) / Math.LN10);
  var base = Math.pow(10, exp);
  var f = raw / base;
  var ladder = [1, 2, 5, 10];
  for (var i = 0; i < ladder.length; i++) {
    if (f <= ladder[i] + 1e-9) return ladder[i] * base;
  }
  return 10 * base;
}

/** 打印这个步长需要几位小数 */
function decimalsOf(v) {
  for (var d = 0; d <= 4; d++) {
    var scaled = v * Math.pow(10, d);
    if (Math.abs(scaled - Math.round(scaled)) < 1e-9) return d;
  }
  return 4;
}

/* 当天累计用量：把今天所有可测区间的用量按时间累加
 * 口径：区间归属到它的「结束时刻」，所以在 00:00 处锚定 0 点，
 *       跨越零点的那个区间整段计入今天（计划里有 00:00 这一次采集，实际几乎不会跨零点）。
 */
function todayCumulative(m) {
  var dayStart = new Date();
  dayStart.setHours(0, 0, 0, 0);
  var t0 = dayStart.getTime();

  var segs = (m.usage || []).filter(function (p) { return p.ts >= t0; });
  var cum = 0;
  var pts = [];
  segs.forEach(function (p, i) {
    cum += p.usage;
    pts.push({
      ts: p.ts, value: Math.round(cum * 10000) / 10000,
      segIndex: i, seg: p
    });
  });
  return { dayStart: t0, segs: segs, pts: pts, total: Math.round(cum * 10000) / 10000 };
}

/** 横轴刻度用「整点」而不是按数据点取，手工连点刷新也不会挤成一团 */
function hourTicks(dayStart, now) {
  var spanH = Math.max(0.5, (now - dayStart) / 3600000);
  var ladder = [1, 2, 3, 4, 6, 12];
  var stepH = ladder[ladder.length - 1];
  for (var i = 0; i < ladder.length; i++) {
    if (spanH / ladder[i] <= 6) { stepH = ladder[i]; break; }
  }
  var ticks = [];
  for (var h = 0; h <= 24; h += stepH) {
    var t = dayStart + h * 3600000;
    if (t > now + 60000) break;
    ticks.push(t);
  }
  return ticks;
}

function buildCumulativeChart(uid, model, jumps, unit, digits, color) {
  var innerW = CHART_W - CHART_PAD.l - CHART_PAD.r;
  var innerH = CHART_H - CHART_PAD.t - CHART_PAD.b;

  var t0 = model.dayStart;
  var t1 = Math.max(Date.now(), t0 + 3600000); // 至少显示到当前整小时
  var pts = model.pts;
  if (pts.length) t1 = Math.max(t1, pts[pts.length - 1].ts);

  var vmax = model.total > 0 ? model.total * 1.15 : 1;
  var gridCount = 4;
  var step = niceStep(vmax / gridCount);
  var ymax = step * gridCount;
  var yDigits = decimalsOf(step);

  var xOf = function (ts) {
    return CHART_PAD.l + ((ts - t0) / (t1 - t0)) * innerW;
  };
  var yOf = function (v) {
    return CHART_PAD.t + innerH - (v / ymax) * innerH;
  };

  CHARTS[uid] = {
    model: model, unit: unit, digits: digits, color: color,
    xOf: xOf, yOf: yOf, t0: t0, t1: t1, W: CHART_W, H: CHART_H,
    pad: CHART_PAD
  };

  var svg = [];
  svg.push('<svg class="linechart" viewBox="0 0 ' + CHART_W + ' ' + CHART_H + '" role="img" ' +
    'aria-label="当天累计用量折线图">');
  svg.push('<defs><linearGradient id="c' + uid + '" x1="0" y1="0" x2="0" y2="1">' +
    '<stop offset="0%" stop-color="' + color + '" stop-opacity="0.24"/>' +
    '<stop offset="100%" stop-color="' + color + '" stop-opacity="0.02"/>' +
    '</linearGradient></defs>');

  // 纵轴网格
  for (var g = 0; g <= gridCount; g++) {
    var val = step * g;
    var y = yOf(val);
    svg.push('<line x1="' + CHART_PAD.l + '" y1="' + y.toFixed(1) + '" x2="' +
      (CHART_W - CHART_PAD.r) + '" y2="' + y.toFixed(1) + '" ' +
      'stroke="' + (g === 0 ? '#cfd8ea' : '#eef2f9') + '" stroke-width="1"/>');
    svg.push('<text x="' + (CHART_PAD.l - 8) + '" y="' + (y + 3.5).toFixed(1) +
      '" text-anchor="end" class="ax">' + esc(val.toFixed(yDigits)) + '</text>');
  }

  // 横轴整点刻度（落在 00/03/06… 这类整齐位置，不随数据点疏密变化）
  hourTicks(t0, t1).forEach(function (t) {
    var d = new Date(t);
    var label = pad2(d.getHours()) + ':00';
    var x = xOf(t);
    var anchor = 'middle';
    if (x < CHART_PAD.l + 14) anchor = 'start';
    if (x > CHART_W - CHART_PAD.r - 14) anchor = 'end';
    svg.push('<line x1="' + x.toFixed(1) + '" y1="' + (CHART_H - CHART_PAD.b) + '" x2="' +
      x.toFixed(1) + '" y2="' + (CHART_H - CHART_PAD.b + 3) + '" stroke="#dfe6f2" stroke-width="1"/>');
    svg.push('<text x="' + x.toFixed(1) + '" y="' + (CHART_H - CHART_PAD.b + 16) +
      '" text-anchor="' + anchor + '" class="ax">' + esc(label) + '</text>');
  });

  // 起点锚定 0
  var all = [{ ts: t0, value: 0, seg: null }].concat(pts);

  // 面积（整条曲线，缺失区间不挖洞，避免视觉断裂）
  if (all.length >= 2) {
    var areaPts = all.map(function (p) {
      return xOf(p.ts).toFixed(1) + ',' + yOf(p.value).toFixed(1);
    });
    svg.push('<path d="M' + xOf(t0).toFixed(1) + ',' + yOf(0).toFixed(1) +
      ' L' + areaPts.join(' L') + ' L' + xOf(all[all.length - 1].ts).toFixed(1) + ',' +
      yOf(0).toFixed(1) + ' Z" fill="url(#c' + uid + ')"/>');
  }

  // 折线：跨断点的连接画成虚线，表示这段用量没测到
  var solidRun = [];
  var flushSolid = function () {
    if (solidRun.length >= 2) {
      svg.push('<polyline points="' + solidRun.join(' ') + '" fill="none" stroke="' + color +
        '" stroke-width="2" stroke-linejoin="round" stroke-linecap="round"/>');
    }
    solidRun = [];
  };
  all.forEach(function (p, i) {
    var point = xOf(p.ts).toFixed(1) + ',' + yOf(p.value).toFixed(1);
    if (i > 0 && p.seg && p.seg.breakBefore) {
      var prev = all[i - 1];
      svg.push('<line x1="' + xOf(prev.ts).toFixed(1) + '" y1="' + yOf(prev.value).toFixed(1) +
        '" x2="' + xOf(p.ts).toFixed(1) + '" y2="' + yOf(p.value).toFixed(1) +
        '" stroke="' + color + '" stroke-width="1.6" stroke-dasharray="4 3" opacity="0.7"/>');
      solidRun = [point];
      return;
    }
    solidRun.push(point);
  });
  flushSolid();

  // 断点竖虚线
  var jumpLabels = 0;
  (jumps || []).forEach(function (j) {
    if (j.ts < t0 || j.ts > t1) return;
    var jx = xOf(j.ts);
    svg.push('<line x1="' + jx.toFixed(1) + '" y1="' + CHART_PAD.t + '" x2="' + jx.toFixed(1) +
      '" y2="' + (CHART_H - CHART_PAD.b) + '" stroke="#e8833a" stroke-width="1" ' +
      'stroke-dasharray="3 3" opacity="0.7"/>');
    if (jumpLabels < 3) {
      var jAnchor = 'middle';
      var lx = jx;
      if (jx < CHART_PAD.l + 18) { jAnchor = 'start'; lx = jx + 3; }
      if (jx > CHART_W - CHART_PAD.r - 18) { jAnchor = 'end'; lx = jx - 3; }
      svg.push('<text x="' + lx.toFixed(1) + '" y="' + (CHART_PAD.t - 3) +
        '" text-anchor="' + jAnchor + '" class="ax-jump">充值</text>');
    }
    jumpLabels++;
  });

  // 数据点（补录反推的点用橙色描边）
  pts.forEach(function (p) {
    var recovered = p.seg && p.seg.recovered;
    svg.push('<circle cx="' + xOf(p.ts).toFixed(1) + '" cy="' + yOf(p.value).toFixed(1) +
      '" r="' + (recovered ? 3.4 : 2.8) + '" fill="#fff" stroke="' +
      (recovered ? '#e8833a' : color) + '" stroke-width="2"/>');
  });

  // 每段区间的透明点击区域（点击 / 悬停看该区间用量）
  model.segs.forEach(function (s, i) {
    var xa = xOf(Math.max(s.from, t0));
    var xb = xOf(s.ts);
    if (xb - xa < 2) xb = xa + 2;
    svg.push('<rect class="seg-hit" data-uid="' + esc(uid) + '" data-seg="' + i + '" ' +
      'x="' + xa.toFixed(1) + '" y="' + CHART_PAD.t + '" width="' + (xb - xa).toFixed(1) +
      '" height="' + innerH + '" fill="transparent" style="cursor:pointer"/>');
  });

  // 选中区间的填充色块（画在最上层，仍让点击穿透到 seg-hit）
  if (PINNED[uid] != null && model.segs[PINNED[uid]]) {
    var s2 = model.segs[PINNED[uid]];
    var sa = Math.max(xOf(Math.max(s2.from, t0)), CHART_PAD.l);
    var sb = Math.min(xOf(s2.ts), CHART_W - CHART_PAD.r);
    svg.push('<rect x="' + sa.toFixed(1) + '" y="' + CHART_PAD.t + '" width="' +
      Math.max(2, sb - sa).toFixed(1) + '" height="' + innerH + '" fill="' + color +
      '" fill-opacity="0.12" stroke="' + color + '" stroke-opacity="0.45" ' +
      'stroke-dasharray="3 3" pointer-events="none"/>');
  }

  svg.push('</svg>');
  return svg.join('');
}

function segDetailHtml(c, segIndex) {
  if (!c || segIndex == null) return '';
  var s = c.model.segs[segIndex];
  if (!s) return '';
  var d = new Date(s.from);
  var e = new Date(s.ts);
  var span = pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ' – ' +
    pad2(e.getHours()) + ':' + pad2(e.getMinutes());
  return '<span class="sd-span">' + span + '</span>' +
    '<span class="sd-item">间隔 <b>' + s.hours + ' 小时</b></span>' +
    '<span class="sd-item">用量 <b>' + fmtNum(s.usage, c.digits) + ' ' + esc(c.unit) + '</b></span>' +
    '<span class="sd-item">当日累计 <b>' + fmtNum(c.model.pts[segIndex] ? c.model.pts[segIndex].value : 0, c.digits) +
    ' ' + esc(c.unit) + '</b></span>' +
    (s.recovered ? '<span class="sd-tag">含补录充值额反推</span>' : '');
}

function esc(s) { return escapeHtml(s); }

function renderUsageCard(m) {
  var points = m.usage || [];
  var jumps = m.jumps || [];
  var uid = 'u_' + m.key;
  var digits = m.kind === 'water' ? 3 : 2;
  var unit = m.qtyUnit || '';
  var color = m.kind === 'water' ? '#2f9bff' : '#f5a623';

  var head = '<div class="usage-card-head">' +
    '<div class="uc-title"><span class="uc-dot" style="background:' + color + '"></span>' +
    escapeHtml(m.label) + '当天累计用量<span class="uc-unit">' + escapeHtml(unit) + '</span></div>' +
    '</div>';

  var panel = renderJumpPanel(m);
  var model = todayCumulative(m);

  if (!model.segs.length) {
    var hint = jumps.length
      ? '今天还没有可用的区间：填上下方充值金额即可算出该段用量'
      : '今天还没有两次以上查询，攒够一段即可显示累计曲线（开启「自动查询」或点「立即刷新」）';
    return '<article class="card usage-card">' + head +
      '<div class="spark-empty">' + hint + '</div>' + panel + '</article>';
  }

  // 今日累计的补充指标
  var dayHours = Math.max(0.01, (Date.now() - model.dayStart) / 3600000);
  var missingToday = jumps.filter(function (j) {
    return j.ts >= model.dayStart && j.status !== 'recorded';
  }).length;

  var stats = '<div class="usage-stats">' +
    '<div class="stat"><div class="k">今日累计' + (missingToday ? ' *' : '') + '</div><div class="v">' +
      fmtNum(model.total, digits) + '<small>' + escapeHtml(unit) + '</small></div></div>' +
    '<div class="stat"><div class="k">日均速度</div><div class="v">' +
      fmtNum(model.total / dayHours, digits) + '<small>' + escapeHtml(unit) + '/h</small></div></div>' +
    '<div class="stat"><div class="k">今日区间数</div><div class="v">' +
      model.segs.length + '<small>段</small></div></div>' +
    '</div>';

  var sel = PINNED[uid];
  var detail = '<div class="seg-detail" data-uid="' + esc(uid) + '">' +
    (sel != null ? segDetailHtml(CHARTS[uid], sel)
      : '<span class="sd-idle">点击折线中间的线段，查看该区间用量</span>') + '</div>';

  return '<article class="card usage-card">' + head +
    '<div class="chart-wrap" data-uid="' + uid + '">' +
      buildCumulativeChart(uid, model, jumps, unit, digits, color) +
    '</div>' + detail + stats + panel + '</article>';
}

/* --------------------------------------------- 充值断点：手工补录表单 */

var EDITING = {}; // "key|ts" -> true，点了「改」后展开输入框

function jumpFormHtml(id, value) {
  return '<span class="jr-form">' +
    '<input class="jr-input" type="number" min="0" step="0.01" inputmode="decimal" ' +
    'placeholder="充了多少" value="' + (value != null ? esc(String(value)) : '') + '" data-id="' + esc(id) + '">' +
    '<span class="jr-unit">元</span>' +
    '<button class="jr-btn jr-ok" type="button">确定</button>' +
    '<button class="jr-btn jr-cancel" type="button">取消</button>' +
    '</span>';
}

function renderJumpPanel(m) {
  var jumps = m.jumps || [];
  if (!jumps.length) return '';
  var digits = m.kind === 'water' ? 3 : 2;
  var unit = m.qtyUnit || '';

  var rows = jumps.slice().reverse().map(function (j) {
    var id = m.key + '|' + j.ts;
    var editing = !!EDITING[id];
    var base = '<span class="jr-bar"></span>' +
      '<span class="jr-time">' + fmtTime(j.ts) + '</span>' +
      '<span class="jr-gain">余量 +' + fmtNum(j.gained, digits) + ' ' + esc(unit) + '</span>' +
      '<span class="jr-gap">间隔 ' + j.hours + 'h</span>';

    if (j.status === 'recorded' && !editing) {
      return '<div class="jump-row ok" data-id="' + esc(id) + '">' + base +
        '<span class="jr-res">已补录 ' + fmtNum(j.rechargeYuan, 2) + ' 元 → 该段用量 <b>' +
        fmtNum(j.recoveredUsage, digits) + ' ' + esc(unit) + '</b></span>' +
        '<button class="jr-btn jr-edit" type="button">改</button>' +
        '<button class="jr-btn jr-clear" type="button">清除</button></div>';
    }
    if (j.status === 'invalid' && !editing) {
      return '<div class="jump-row bad" data-id="' + esc(id) + '">' + base +
        '<span class="jr-res jr-err">' + esc(j.error) + '</span>' +
        '<button class="jr-btn jr-edit" type="button">重新填写</button></div>';
    }
    if (j.status === 'recorded' && editing) {
      return '<div class="jump-row ok" data-id="' + esc(id) + '">' + base +
        jumpFormHtml(id, j.rechargeYuan) + '</div>';
    }
    if (j.status === 'invalid' && editing) {
      return '<div class="jump-row bad" data-id="' + esc(id) + '">' + base +
        '<span class="jr-res jr-err">' + esc(j.error) + '</span>' + jumpFormHtml(id, j.rechargeYuan) + '</div>';
    }
    return '<div class="jump-row pending" data-id="' + esc(id) + '">' + base +
      jumpFormHtml(id, null) + '</div>';
  }).join('');

  var recorded = jumps.filter(function (j) { return j.status === 'recorded'; }).length;
  var summary = recorded === jumps.length
    ? '共 ' + jumps.length + ' 次余量上升，均已补录'
    : '检测到 ' + jumps.length + ' 次余量上升（充值/换表）：填上充值金额即可补回该段用量，不填则从曲线中剔除';

  return '<div class="jump-panel">' +
    '<div class="jp-head"><span class="jn-mark"></span>' + summary + '</div>' +
    rows + '</div>';
}

/** 提交补录：amountYuan 传 null 表示清除 */
function postRecharge(id, amountYuan) {
  var parts = String(id).split('|');
  var key = parts[0];
  var ts = Number(parts[1]);
  return fetch('/api/recharge', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ key: key, ts: ts, amountYuan: amountYuan })
  })
    .then(function (r) { return r.json(); })
    .then(function (data) {
      if (data && data.error) throw new Error(data.error);
      delete EDITING[id];
      state = data;
      render();
    })
    .catch(function (e) { alert('补录失败：' + e.message); });
}

/* ------------------------------------------------------------- 卡片 */

function renderCard(m) {
  var latest = m.latest;
  var statusClass = m.status || 'unknown';
  var iconChar = m.kind === 'water' ? '💧' : '⚡';
  var iconClass = m.kind === 'water' ? 'water' : 'power';
  var sub = [m.account, m.meterNo].filter(Boolean).join(' · ') || '—';

  var body;
  if (!latest) {
    body =
      '<div class="amount unknown"><span class="value">--</span><span class="unit">元</span></div>' +
      (m.error ? '<div class="err">读取失败：' + escapeHtml(m.error) + '</div>'
               : '<div class="err">尚未采集到数据，开启“自动查询”或点“立即刷新”</div>');
  } else {
    var dayCost = m.costPerHour != null ? m.costPerHour * 24 : null;
    var perDayQty = m.qtyPerHour != null ? m.qtyPerHour * 24 : null;
    var qtyDigits = m.kind === 'water' ? 3 : 2;
    var days = fmtDays(m.daysLeft);

    // 日消耗优先用「用量」口径（kWh / m³），与上面「今日累计」同源，不再一个用钱一个用量；
    // 数据不足以算用量速率时，退回旧的按金额口径（PC 端仍走这条）。
    var dayCell;
    if (perDayQty != null) {
      dayCell = fmtNum(perDayQty, qtyDigits) + '<small>' + escapeHtml(m.qtyUnit || '') + '</small>' +
        (m.ratePartial ? '<i class="partial" title="窗口内有未补录的充值断点，实际用量会更大">*</i>' : '');
    } else if (dayCost != null) {
      dayCell = fmtNum(dayCost, 2) + '<small>元</small>';
    } else {
      dayCell = '—';
    }

    body =
      '<div class="amount ' + (statusClass === 'ok' ? '' : statusClass) + '">' +
        '<span class="value">' + fmtNum(latest.amount, 2) + '</span>' +
        '<span class="unit">元</span>' +
      '</div>' +
      '<div class="stats">' +
        '<div class="stat"><div class="k">剩余' + (m.kind === 'water' ? '水量' : '电量') + '</div>' +
          '<div class="v">' + fmtNum(m.qty, m.kind === 'water' ? 2 : 1) +
          '<small>' + escapeHtml(m.qtyUnit || '') + '</small></div></div>' +
        '<div class="stat"><div class="k">单价</div>' +
          '<div class="v">' + fmtNum(m.unitPrice, 2) +
          '<small>' + escapeHtml(m.priceUnit || '') + '</small></div></div>' +
        '<div class="stat"><div class="k">日消耗</div>' +
          '<div class="v">' + dayCell + '</div></div>' +
        '<div class="stat"><div class="k">预计可用</div>' +
          '<div class="v">' + (days != null ? days + '<small>天</small>' : '采集中') + '</div></div>' +
      '</div>' +
      sparkline(m.trend);
  }

  return '<article class="card">' +
    '<div class="card-head">' +
      '<div class="card-title">' +
        '<div class="icon ' + iconClass + '">' + iconChar + '</div>' +
        '<div><h3>' + escapeHtml(m.label) + '</h3><div class="sub">' + escapeHtml(sub) + '</div></div>' +
      '</div>' +
      '<span class="badge ' + statusClass + '">' + escapeHtml(m.statusText) + '</span>' +
    '</div>' + body + '</article>';
}

/* ------------------------------------------------------------- 历史 */

function renderHistory(rows) {
  var tbody = document.querySelector('#historyTable tbody');
  if (!rows || !rows.length) {
    tbody.innerHTML = '<tr><td colspan="6" class="empty">暂无采集记录</td></tr>';
    return;
  }
  tbody.innerHTML = rows.map(function (r) {
    var qty = r.ok
      ? fmtNum(r.qty, r.qtyUnit === 'm³' ? 2 : 1) + ' ' + (r.qtyUnit || '')
      : '—';
    return '<tr>' +
      '<td>' + fmtTime(r.ts) + '</td>' +
      '<td>' + escapeHtml(r.label) + '</td>' +
      '<td class="num">' + (r.ok ? fmtNum(r.amount, 2) : '—') + '</td>' +
      '<td class="num">' + qty + '</td>' +
      '<td class="num">' + (r.ok ? fmtNum(r.unitPrice, 2) : '—') + '</td>' +
      '<td>' + (r.ok
        ? '<span class="pill ok">成功</span>'
        : '<span class="pill fail" title="' + escapeHtml(r.error || '') + '">失败</span>') +
      '</td></tr>';
  }).join('');
}

/* ------------------------------------------------------------- 计划条 */

function renderPlan(auto, schedule) {
  var el = $('plan');
  if (!auto) { el.innerHTML = ''; return; }

  var dayType = auto.todayIsWorkday ? '工作日' : '非工作日';
  var chips = (auto.todaySlots || []).map(function (s) {
    var cls = 'chip';
    if (s.passed) cls += ' passed';
    if (s.next && auto.enabled) cls += ' next';
    return '<span class="' + cls + '">' + escapeHtml(s.label) + '</span>';
  }).join('');

  var hint = auto.enabled
    ? '自动查询已开启'
    : '自动查询已关闭 · 计划仅供参考';
  var counts = '工作日 ' + auto.counts.workday + ' 次 / 非工作日 ' + auto.counts.offday + ' 次';
  var edited = schedule && (schedule.overridden.workday || schedule.overridden.offday);

  el.innerHTML = '<div class="plan-line">' +
    '<span class="plan-head">今日（' + dayType + '）计划</span>' +
    '<span class="plan-counts">' + counts + '</span>' +
    (edited ? '<span class="plan-edited">已手工修改</span>' : '') +
    '<span class="plan-hint' + (auto.enabled ? ' on' : '') + '">' + hint + '</span>' +
    '<button class="plan-toggle" id="planToggle" type="button">' +
      (EDIT_PLAN ? '收起编辑' : '编辑时间点') + '</button>' +
    '</div><div class="chips">' + chips + '</div>' +
    '<div class="plan-editor" id="planEditor"' + (EDIT_PLAN ? '' : ' hidden') + '></div>';
}

/* 计划编辑器：工作日 / 非工作日两组，可删除、可添加、可一键恢复默认 */
function renderPlanEditor(schedule) {
  var el = $('planEditor');
  if (!el || !schedule) return;

  var group = function (kind, title) {
    var list = kind === 'workday' ? schedule.workdaySlots : schedule.offdaySlots;
    var overridden = schedule.overridden[kind];
    var chips = list.length
      ? list.map(function (s) {
          return '<span class="echip' + (overridden ? ' own' : '') + '">' + escapeHtml(s.label) +
            '<button class="echip-x" type="button" data-kind="' + kind + '" data-min="' + s.min +
            '" title="删除这个时间点">×</button></span>';
        }).join('')
      : '<span class="echip-empty">一个时间点都没有，这一天不会自动查询</span>';

    return '<div class="pe-group">' +
      '<div class="pe-head"><b>' + title + '</b>' +
        '<span class="pe-count">' + list.length + ' 次' + (overridden ? ' · 自定义' : ' · 默认') + '</span>' +
        '<span class="pe-add"><input class="pe-input" type="time" step="60" data-kind="' + kind + '">' +
        '<button class="pe-btn pe-add-btn" type="button" data-kind="' + kind + '">添加</button></span>' +
      '</div>' +
      '<div class="chips">' + chips + '</div>' +
      '</div>';
  };

  el.innerHTML = group('workday', '工作日（周一至周五）') +
    group('offday', '非工作日（周六、周日）') +
    '<div class="pe-foot">' +
      (RESET_ARMED
        ? '<span class="pe-confirm">' +
            '<span class="pe-ask">恢复成 config.json 里的默认方案？</span>' +
            '<button class="pe-btn pe-reset-ok" type="button">确认恢复</button>' +
            '<button class="pe-btn pe-reset-cancel" type="button">取消</button>' +
          '</span>'
        : '<button class="pe-btn pe-reset" type="button">恢复默认方案</button>') +
      '<span class="pe-tip">修改后立即生效；「恢复默认」会回到 config.json 里的原始计划</span>' +
    '</div>';
}

/** 提交计划修改：只提交被改的那一天型，另一天继续沿用默认规则 */
function postSchedule(payload) {
  return fetch('/api/schedule', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
    .then(function (r) { return r.json(); })
    .then(function (data) {
      if (data && data.error) throw new Error(data.error);
      state = data;
      render();
    })
    .catch(function (e) { alert('修改计划失败：' + e.message); });
}

function slotsOfKind(kind) {
  var s = state && state.schedule;
  if (!s) return [];
  var list = kind === 'workday' ? s.workdaySlots : s.offdaySlots;
  return list.map(function (x) { return x.min; });
}

/* ------------------------------------------------- 近两周每日用量柱状图 */

/**
 * 每日用量柱状图。口径与「当天累计」一致：柱子高度 = 当天所有可测区间的用量之和。
 * 有未补录断点的那天画斜纹柱（实际用量比柱子高），没有可测数据的那天只画底座刻度，
 * 这样一眼能区分「那天用了 0」和「那天没采到数据」。
 */
function buildDailyBarChart(uid, m) {
  var days = m.daily || [];
  if (!days.length) return '';

  var digits = m.kind === 'water' ? 3 : 2;
  var unit = m.qtyUnit || '';
  var color = m.kind === 'water' ? '#2f9bff' : '#f5a623';

  var innerW = CHART_W - CHART_PAD.l - CHART_PAD.r;
  var innerH = CHART_H - CHART_PAD.t - CHART_PAD.b;
  var baseY = CHART_H - CHART_PAD.b;

  var vmax = 0;
  days.forEach(function (d) { if (d.usage > vmax) vmax = d.usage; });
  if (!(vmax > 0)) vmax = 1;

  // 纵轴：在 3~5 格里挑一个让柱子尽量占满高度的（避免最大值 2.11 却把顶画到 3.0）
  var step = niceStep(vmax / 3);
  var top = step * Math.ceil(vmax / step);
  for (var gc = 4; gc <= 5; gc++) {
    var s2 = niceStep(vmax / gc);
    var t2 = s2 * Math.ceil(vmax / s2);
    if (t2 > 0 && (!(top > 0) || t2 < top - 1e-9)) {
      step = s2;
      top = t2;
      if (top / vmax < 1.12) break;  // 已经贴得很紧，不用再试
    }
  }
  if (!(top > 0)) top = step;

  var yOf = function (v) { return baseY - (v / top) * innerH; };
  var decimals = Math.min(4, decimalsOf(step));

  var svg = [];
  svg.push('<svg class="linechart" viewBox="0 0 ' + CHART_W + ' ' + CHART_H + '" role="img" ' +
    'aria-label="近两周每日用量柱状图">');

  // 斜纹填充（有未补录断点）
  svg.push('<defs><pattern id="hatch' + uid + '" width="6" height="6" patternTransform="rotate(45)" ' +
    'patternUnits="userSpaceOnUse">' +
    '<rect width="6" height="6" fill="' + color + '" opacity="0.18"/>' +
    '<line x1="0" y1="0" x2="0" y2="6" stroke="' + color + '" stroke-width="2" opacity="0.55"/>' +
    '</pattern></defs>');

  // 横网格线 + 纵轴刻度
  for (var g = 0; g <= top + 1e-9; g += step) {
    var y = yOf(g);
    svg.push('<line x1="' + CHART_PAD.l + '" y1="' + y.toFixed(1) + '" x2="' +
      (CHART_W - CHART_PAD.r) + '" y2="' + y.toFixed(1) + '" stroke="#eef2f9" stroke-width="1"/>');
    svg.push('<text x="' + (CHART_PAD.l - 8) + '" y="' + (y + 3.5).toFixed(1) +
      '" text-anchor="end" class="axis-text">' + g.toFixed(decimals) + '</text>');
  }

  // 柱子
  var n = days.length;
  var slot = innerW / n;
  var barW = Math.max(4, slot * 0.62);

  days.forEach(function (d, i) {
    var cx = CHART_PAD.l + slot * (i + 0.5);
    var x0 = cx - barW / 2;
    var hasJump = (d.pendingJumps || 0) > 0;
    var hasData = (d.segments || 0) > 0;
    var h = (d.usage / top) * innerH;

    if (!hasData) {
      // 没采到数据：底座一个小横线，区别于「用了 0」
      svg.push('<line x1="' + x0.toFixed(1) + '" y1="' + (baseY - 1) + '" x2="' +
        (x0 + barW).toFixed(1) + '" y2="' + (baseY - 1) + '" stroke="#dfe6f1" stroke-width="3"/>');
    } else if (h > 0.4) {
      if (hasJump) {
        svg.push('<rect x="' + x0.toFixed(1) + '" y="' + (baseY - h).toFixed(1) + '" width="' +
          barW.toFixed(1) + '" height="' + h.toFixed(1) + '" rx="2" fill="url(#hatch' + uid + ')" ' +
          'stroke="' + color + '" stroke-width="1"/>');
      } else {
        svg.push('<rect x="' + x0.toFixed(1) + '" y="' + (baseY - h).toFixed(1) + '" width="' +
          barW.toFixed(1) + '" height="' + h.toFixed(1) + '" rx="2" fill="' + color + '" opacity="0.85"/>');
      }
    } else if (d.usage > 0) {
      // 极小值也保留可见性
      svg.push('<rect x="' + x0.toFixed(1) + '" y="' + (baseY - 2).toFixed(1) + '" width="' +
        barW.toFixed(1) + '" height="2" rx="1" fill="' + color + '"/>');
    }

    // 数值标签：柱子够高才写，避免糊在一起
    if (hasData && h > 22) {
      svg.push('<text x="' + cx.toFixed(1) + '" y="' + (baseY - h - 4).toFixed(1) +
        '" text-anchor="middle" class="bar-val">' + fmtNum(d.usage, digits) +
        (hasJump ? '*' : '') + '</text>');
    }
  });

  // 横轴日期：每 3 根标一次，并保证最后一根（今天）有标签；
  // 若"今天"和前一个标签只差 1 格，就把前一个去掉，否则两个标签会挤在一起。
  var labelIdx = [];
  for (var li = 0; li < n; li += 3) labelIdx.push(li);
  if (labelIdx[labelIdx.length - 1] !== n - 1) {
    if (labelIdx[labelIdx.length - 1] === n - 2) labelIdx.pop();
    labelIdx.push(n - 1);
  }
  labelIdx.forEach(function (i) {
    var mmdd = (days[i].date || '').slice(5);
    var cx = CHART_PAD.l + slot * (i + 0.5);
    svg.push('<text x="' + cx.toFixed(1) + '" y="' + (CHART_H - CHART_PAD.b + 16) +
      '" text-anchor="middle" class="axis-text">' + escapeHtml(mmdd) + '</text>');
  });

  svg.push('<line x1="' + CHART_PAD.l + '" y1="' + baseY + '" x2="' + (CHART_W - CHART_PAD.r) +
    '" y2="' + baseY + '" stroke="#dbe3f0" stroke-width="1"/>');
  svg.push('</svg>');
  return svg.join('');
}

function renderDailyCard(m) {
  var days = m.daily || [];
  var digits = m.kind === 'water' ? 3 : 2;
  var unit = m.qtyUnit || '';
  var color = m.kind === 'water' ? '#2f9bff' : '#f5a623';

  var head = '<div class="usage-card-head">' +
    '<div class="uc-title"><span class="uc-dot" style="background:' + color + '"></span>' +
    escapeHtml(m.label) + '每日用量<span class="uc-unit">' + escapeHtml(unit) + '</span></div>' +
    '</div>';

  if (!days.length) {
    return '<article class="card usage-card">' + head +
      '<div class="spark-empty">还没有可统计的每日数据</div></article>';
  }

  var total = 0, pendingDays = 0, dataDays = 0;
  days.forEach(function (d) {
    total += d.usage || 0;
    if ((d.pendingJumps || 0) > 0) pendingDays++;
    if ((d.segments || 0) > 0) dataDays++;
  });
  var avg = dataDays ? total / dataDays : 0;

  var stats = '<div class="usage-stats">' +
    '<div class="stat"><div class="k">近' + days.length + '天合计' + (pendingDays ? ' *' : '') +
      '</div><div class="v">' + fmtNum(total, digits) +
      '<small>' + escapeHtml(unit) + '</small></div></div>' +
    '<div class="stat"><div class="k">有数据天数</div><div class="v">' + dataDays +
      '<small>天</small></div></div>' +
    '<div class="stat"><div class="k">日均</div><div class="v">' + fmtNum(avg, digits) +
      '<small>' + escapeHtml(unit) + '</small></div></div>' +
    '</div>';

  return '<article class="card usage-card">' + head +
    '<div class="chart-wrap" data-uid="d_' + esc(m.key) + '">' +
      buildDailyBarChart('d_' + m.key, m) + '</div>' + stats + '</article>';
}

function renderDaily() {
  var section = $('dailySection');
  var grid = $('dailyGrid');
  if (!section || !grid) return;

  var meters = ((state && state.meters) || []).filter(function (m) {
    return m.daily && m.daily.length;
  });
  if (!meters.length) {
    section.hidden = true;
    return;
  }
  section.hidden = false;
  grid.innerHTML = meters.map(renderDailyCard).join('');
}

/* ------------------------------------------------------------- 渲染 */

function renderUsage() {
  if (!state) return;
  $('usageGrid').innerHTML = state.meters.map(renderUsageCard).join('');
  renderDaily();
}

function render() {
  if (!state) return;

  var auto = state.auto || { enabled: false };
  var stale = state.lastRefreshAt && Date.now() - state.lastRefreshAt > 12 * 3600 * 1000;
  document.querySelector('.dot').className = 'dot' + (stale ? ' stale' : '');

  var metaBits = [
    '上次查询 <b>' + fmtFullTime(state.lastRefreshAt) + '</b>',
    '查询方式 <b>' + (auto.enabled ? '按计划自动' : '仅手动') + '</b>',
    '成功表计 <b>' + state.meters.filter(function (m) { return !!m.latest; }).length +
      ' / ' + state.meters.length + '</b>'
  ];
  if (state.lastRefreshError) {
    metaBits.push('<span style="color:#d92d20">' + escapeHtml(state.lastRefreshError) + '</span>');
  }
  $('meta').innerHTML = metaBits.join('');

  renderPlan(auto, state.schedule);
  if (EDIT_PLAN) renderPlanEditor(state.schedule);

  $('grid').innerHTML = state.meters.map(renderCard).join('');
  renderUsage();

  nextRunAt = auto.enabled ? auto.nextRunAt : null;

  var toggle = $('autoToggle');
  if (toggle.checked !== !!auto.enabled) toggle.checked = !!auto.enabled;
  $('autoToggleWrap').classList.toggle('on', !!auto.enabled);

  $('qrs').innerHTML = state.meters
    .filter(function (m) { return !!m.qrImage; })
    .map(function (m) {
      return '<div class="qr" data-src="/' + escapeHtml(m.qrImage) + '">' +
        '<img src="/' + escapeHtml(m.qrImage) + '" alt="' + escapeHtml(m.label) + '二维码" />' +
        '<div><div class="t">' + escapeHtml(m.label) + '二维码</div>' +
        '<div class="d">点击放大 · 支付宝扫一扫</div></div></div>';
    }).join('');

  $('buildInfo').textContent = auto.enabled ? '自动查询：已开启' : '自动查询：已关闭';

  updateCountdown();
}

function updateCountdown() {
  var label = $('nextTime');
  var cd = $('countdown');
  var enabled = !!(state && state.auto && state.auto.enabled);

  if (!enabled) {
    label.textContent = '未开启';
    cd.textContent = '';
    return;
  }
  if (!nextRunAt) {
    label.textContent = '--:--';
    cd.textContent = '';
    return;
  }
  label.textContent = fmtNextLabel(nextRunAt);
  cd.textContent = '· ' + fmtDuration(nextRunAt - Date.now());
}

/* ------------------------------------------------------------- 数据 */

function fetchState() {
  return fetch('/api/state', { cache: 'no-store' })
    .then(function (r) { return r.json(); })
    .then(function (data) {
      state = data;
      render();
      return data;
    });
}

function fetchHistory() {
  return fetch('/api/history?hours=72', { cache: 'no-store' })
    .then(function (r) { return r.json(); })
    .then(function (rows) { renderHistory(rows); })
    .catch(function () { renderHistory([]); });
}

function doRefresh() {
  var btn = $('refreshBtn');
  btn.disabled = true;
  btn.textContent = '采集中…';
  fetch('/api/refresh', { method: 'POST' })
    .then(function (r) { return r.json(); })
    .then(function (data) { state = data; render(); return fetchHistory(); })
    .catch(function (e) { console.error(e); })
    .then(function () {
      btn.disabled = false;
      btn.textContent = '立即刷新';
    });
}

function setAuto(enabled) {
  var wrap = $('autoToggleWrap');
  wrap.classList.toggle('busy', true);
  fetch('/api/auto', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ enabled: enabled })
  })
    .then(function (r) { return r.json(); })
    .then(function (data) {
      if (data && data.error) { throw new Error(data.error); }
      state = data;
      render();
    })
    .catch(function (e) {
      console.error(e);
      // 失败时回滚开关外观
      $('autoToggle').checked = !enabled;
      alert('切换失败：' + e.message);
    })
    .then(function () { wrap.classList.remove('busy'); });
}

/* --------------------------------------------------- 图表：点线段看区间用量 */

function bindChartClick() {
  $('usageGrid').addEventListener('click', function (e) {
    var hit = e.target.closest ? e.target.closest('.seg-hit') : null;
    if (!hit) return;
    var uid = hit.getAttribute('data-uid');
    var idx = Number(hit.getAttribute('data-seg'));
    // 再点同一段则取消选中
    PINNED[uid] = (PINNED[uid] === idx) ? null : idx;
    renderUsage();
  });
}

/* ------------------------------------------------- 查询计划编辑器事件 */

$('plan').addEventListener('click', function (e) {
  var t = e.target;

  if (t.id === 'planToggle') {
    EDIT_PLAN = !EDIT_PLAN;
    $('planEditor').hidden = !EDIT_PLAN;
    $('planToggle').textContent = EDIT_PLAN ? '收起编辑' : '编辑时间点';
    if (EDIT_PLAN) renderPlanEditor(state.schedule);
    return;
  }

  // 删除某个时间点
  if (t.classList && t.classList.contains('echip-x')) {
    var kind = t.getAttribute('data-kind');
    var min = Number(t.getAttribute('data-min'));
    var list = slotsOfKind(kind).filter(function (m) { return m !== min; });
    return postSchedule(buildSchedulePayload(kind, list));
  }

  // 添加时间点
  if (t.classList && t.classList.contains('pe-add-btn')) {
    var k = t.getAttribute('data-kind');
    var input = $('plan').querySelector('.pe-input[data-kind="' + k + '"]');
    var val = input ? input.value : '';
    var m = parseHHMM(val);
    if (m == null) {
      alert('请输入形如 08:30 的时间');
      if (input) input.focus();
      return;
    }
    var cur = slotsOfKind(k);
    if (cur.indexOf(m) >= 0) {
      alert(fmtMinLabel(m) + ' 已在计划里了');
      return;
    }
    cur.push(m);
    cur.sort(function (a, b) { return a - b; });
    return postSchedule(buildSchedulePayload(k, cur));
  }

  // 恢复默认方案：先亮出「确认恢复 / 取消」，不做原生 confirm 弹窗
  if (t.classList && t.classList.contains('pe-reset')) {
    RESET_ARMED = true;
    return renderPlanEditor(state.schedule);
  }
  if (t.classList && t.classList.contains('pe-reset-ok')) {
    RESET_ARMED = false;
    return postSchedule({ action: 'reset' });
  }
  if (t.classList && t.classList.contains('pe-reset-cancel')) {
    RESET_ARMED = false;
    return renderPlanEditor(state.schedule);
  }
});

function buildSchedulePayload(kind, minutes) {
  var payload = {};
  payload[kind] = minutes;
  return payload;
}

function parseHHMM(v) {
  // <input type="time"> 可能返回 HH:MM 也可能带秒 HH:MM:SS
  var m = String(v || '').trim().match(/^(\d{1,2}):(\d{2})(?::\d{2})?$/);
  if (!m) return null;
  var h = Number(m[1]);
  var mi = Number(m[2]);
  if (h > 23 || mi > 59) return null;
  return h * 60 + mi;
}

function fmtMinLabel(m) {
  return pad2(Math.floor(m / 60)) + ':' + pad2(m % 60);
}

/* ------------------------------------------------------------- 启动 */

$('refreshBtn').addEventListener('click', doRefresh);

/* 充值断点面板：确定 / 改 / 清除 / 取消 */
$('usageGrid').addEventListener('click', function (e) {
  var btn = e.target.closest ? e.target.closest('.jr-btn') : null;
  if (!btn) return;
  var row = btn.closest('.jump-row');
  if (!row) return;
  var id = row.getAttribute('data-id');

  if (btn.classList.contains('jr-ok')) {
    var input = row.querySelector('.jr-input');
    var v = input ? Number(input.value) : NaN;
    if (!isFinite(v) || v <= 0) {
      alert('请输入大于 0 的充值金额（元）');
      if (input) input.focus();
      return;
    }
    return postRecharge(id, v);
  }
  if (btn.classList.contains('jr-clear')) return postRecharge(id, null);
  if (btn.classList.contains('jr-edit')) {
    EDITING[id] = true;
    renderUsage();
    var el = document.querySelector('.jump-row[data-id="' + id + '"] .jr-input');
    if (el) { el.focus(); el.select(); }
    return;
  }
  if (btn.classList.contains('jr-cancel')) {
    delete EDITING[id];
    return renderUsage();
  }
});

/* 回车即提交 */
$('usageGrid').addEventListener('keydown', function (e) {
  if (e.key !== 'Enter') return;
  if (!e.target.classList || !e.target.classList.contains('jr-input')) return;
  var row = e.target.closest('.jump-row');
  if (!row) return;
  var btn = row.querySelector('.jr-ok');
  if (btn) btn.click();
});

$('autoToggle').addEventListener('change', function (e) {
  setAuto(e.target.checked);
});

$('lightbox').addEventListener('click', function () {
  $('lightbox').hidden = true;
});

$('qrs').addEventListener('click', function (e) {
  var box = e.target.closest ? e.target.closest('.qr') : null;
  if (!box) return;
  $('lightboxImg').src = box.getAttribute('data-src');
  $('lightbox').hidden = false;
});

bindChartClick();

setInterval(function () {
  if (!state) return;
  var enabled = !!(state.auto && state.auto.enabled);
  updateCountdown();
  // 到点后服务端会自己采，前端补拉一次状态即可
  if (enabled && nextRunAt && Date.now() > nextRunAt + 5000) {
    nextRunAt = Date.now() + 30000;
    fetchState().then(fetchHistory);
  }
}, 1000);

setInterval(function () {
  fetchState().then(fetchHistory);
}, 60000);

fetchState().then(fetchHistory);