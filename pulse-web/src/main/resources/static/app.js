/* ============================================================
   Pulse 前端
   - SSE 实时快照
   - 表格增量更新（只改动变化的单元格，避免整表重绘）
   - 监控开关乐观更新（点击立即生效，不回拉整份快照）
   ============================================================ */
(() => {
  'use strict';

  const TOKEN = new URLSearchParams(location.search).get('token')
    || localStorage.getItem('pulse_token') || '';
  if (TOKEN) localStorage.setItem('pulse_token', TOKEN);

  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g,
    (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

  // 服务身份：key 用于分组/告警/接口寻址，label 只用于展示（旧快照没有 key 时退回 name）
  const svcKey = (s) => s.key || s.name;
  const svcLabel = (s) => s.label || s.name;

  // 阈值口径：max = 单实例峰值（默认，多实例不叠加），sum = 所有实例合计。
  // 表格里显示的数值、进度条染色、告警判定必须取同一个数，否则「看着没超却报警」。
  const cpuVal = (s) => (s.cpu_mode === 'sum'
    ? (s.cpu || 0)
    : (s.cpu_max != null ? s.cpu_max : s.cpu || 0));
  const memVal = (s) => (s.mem_mode === 'sum'
    ? (s.mem_mb || 0)
    : (s.mem_max != null ? s.mem_max : s.mem_mb || 0));
  const modeText = (m) => (m === 'sum' ? '所有实例合计' : '单实例峰值');
  const fmtPct = (v) => `${(v || 0) >= 100 ? (v || 0).toFixed(0) : (v || 0).toFixed(1)}%`;
  const fmtMem = (v) => ((v || 0) >= 1024 ? `${((v || 0) / 1024).toFixed(2)}G` : `${Math.round(v || 0)}M`);

  function cpuHint(s) {
    if (!s || (s.count || 1) <= 1) {
      return `阈值口径：${modeText(s && s.cpu_mode)}`;
    }
    return `峰值 ${fmtPct(s.cpu_max)} · 合计 ${fmtPct(s.cpu)} · 平均 ${fmtPct(s.cpu_avg)}\n`
      + `共 ${s.count} 个实例，阈值口径：${modeText(s.cpu_mode)}`;
  }

  function memHint(s) {
    if (!s || (s.count || 1) <= 1) {
      return `阈值口径：${modeText(s && s.mem_mode)}`;
    }
    return `峰值 ${fmtMem(s.mem_max)} · 合计 ${fmtMem(s.mem_mb)} · 平均 ${fmtMem(s.mem_avg)}\n`
      + `共 ${s.count} 个实例，阈值口径：${modeText(s.mem_mode)}`;
  }

  const store = {
    get(k, d) {
      try {
        const v = localStorage.getItem('pulse.' + k);
        return v === null ? d : JSON.parse(v);
      } catch (_) { return d; }
    },
    set(k, v) { try { localStorage.setItem('pulse.' + k, JSON.stringify(v)); } catch (_) { /* ignore */ } },
  };

  const state = {
    snap: null,
    cfg: null,
    // 多主机：host 是当前查看的机器，空表示「跟随最近推送的那台」（单机部署即恒为此态）
    host: store.get('host', ''),
    hosts: [],
    sort: store.get('sort', 'mem_mb'),
    dir: store.get('dir', -1),
    q: '',
    showSystem: true,
    onlyWatched: store.get('onlyWatched', false),
    onlyPorts: store.get('onlyPorts', false),
    rows: new Map(),
    orderKey: '',
    emptyRow: null,
    // 业务线折叠：groupOn 开关 + 被收起的组名集合（只影响视图，不影响告警口径）
    groupOn: store.get('groupOn', false),
    collapsed: new Set(store.get('collapsedGroups', [])),
    groupRows: new Map(),
    alertSig: '',
    eventsKey: '',
    // 每个主机的告警事件游标（事件 id 在每台机器上各自从 1 开始）
    seen: {},
    hist: { cpu: [], mem: [], net: [] },
    detailName: null,
    detailTimer: null,
    detailBuilt: false,
  };

  // ---------------------------------------------------------------- 基础
  const apiUrl = (path) => TOKEN
    ? path + (path.includes('?') ? '&' : '?') + 'token=' + encodeURIComponent(TOKEN)
    : path;

  // 多主机：读接口都带 host，服务端据此返回对应机器的快照 / 历史 / 进程明细
  const withHost = (path) => (state.host
    ? path + (path.includes('?') ? '&' : '?') + 'host=' + encodeURIComponent(state.host)
    : path);

  // 告警 key 形如 web-01|svc:<key>:cpu，比较表格染色时去掉主机前缀
  const localAlertKey = (snap, key) => {
    const host = (snap && snap.host && snap.host.name) || '';
    const k = key || '';
    return host && k.startsWith(`${host}|`) ? k.slice(host.length + 1) : k;
  };

  async function api(path, opts = {}) {
    const res = await fetch(apiUrl(path), {
      ...opts,
      headers: { 'Content-Type': 'application/json', 'X-Token': TOKEN, ...(opts.headers || {}) },
    });
    if (!res.ok) {
      const text = await res.text().catch(() => '');
      throw new Error(`HTTP ${res.status} ${text.slice(0, 120)}`);
    }
    return res.json();
  }

  function fmtBytes(v, digits = 1) {
    if (v == null || isNaN(v)) return '—';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let i = 0;
    let n = Number(v);
    while (n >= 1024 && i < units.length - 1) { n /= 1024; i += 1; }
    return `${n.toFixed(i === 0 ? 0 : digits)} ${units[i]}`;
  }
  const fmtRate = (v) => `${fmtBytes(v, 1)}/s`;

  function fmtUptime(sec) {
    if (!sec || sec < 0) return '—';
    const d = Math.floor(sec / 86400);
    const h = Math.floor((sec % 86400) / 3600);
    const m = Math.floor((sec % 3600) / 60);
    if (d) return `${d} 天 ${h} 小时`;
    if (h) return `${h} 小时 ${m} 分`;
    return `${m} 分钟`;
  }

  function fmtStart(ts) {
    if (!ts) return '—';
    const d = new Date(ts * 1000);
    const pad = (n) => String(n).padStart(2, '0');
    const hm = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    return Date.now() - d.getTime() < 86400000
      ? hm : `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${hm}`;
  }

  const fmtClock = (ts) => new Date(ts * 1000).toLocaleTimeString('zh-CN', { hour12: false });

  function setText(el, value) {
    if (el && el.__v !== value) { el.textContent = value; el.__v = value; }
  }

  const levelOf = (value, threshold) => {
    if (!threshold || threshold <= 0) return '';
    if (value > threshold * 1.25) return 'danger';
    if (value > threshold) return 'warn';
    return '';
  };

  const palette = () => (document.documentElement.dataset.theme === 'dark'
    ? { cpu: '#818cf8', mem: '#2dd4bf', net: '#60a5fa', grid: 'rgba(255,255,255,.07)', text: '#75819a', axis: 'rgba(255,255,255,.12)' }
    : { cpu: '#6366f1', mem: '#0d9488', net: '#2563eb', grid: 'rgba(16,24,40,.07)', text: '#8a94a8', axis: 'rgba(16,24,40,.1)' });

  // ---------------------------------------------------------------- 主题
  function applyTheme(theme) {
    document.documentElement.dataset.theme = theme;
    const use = $('themeBtn').querySelector('use');
    use.setAttribute('href', theme === 'dark' ? '#i-moon' : '#i-sun');
    $('themeBtn').title = theme === 'dark' ? '切换浅色主题（T）' : '切换深色主题（T）';
    store.set('theme', theme);
    drawAllSparks();
    if (state.detailBuilt) drawTrend();
  }

  function toggleTheme() {
    applyTheme(document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark');
  }

  // ---------------------------------------------------------------- 折线图
  function prepCanvas(canvas) {
    const dpr = window.devicePixelRatio || 1;
    const w = canvas.clientWidth || 220;
    const h = canvas.clientHeight || 44;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    return { ctx, w, h };
  }

  function drawSpark(canvas, data, color, forceMax) {
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    if (!data || data.length < 2) return;
    const p = palette();
    const maxV = forceMax || Math.max(10, ...data) * 1.2;
    const pad = 2;
    const stepX = (w - pad * 2) / (data.length - 1);
    const y = (v) => h - pad - (Math.min(Math.max(v, 0), maxV) / maxV) * (h - pad * 2);

    ctx.strokeStyle = p.grid;
    ctx.lineWidth = 1;
    [0.34, 0.68].forEach((r) => {
      ctx.beginPath();
      ctx.moveTo(0, Math.round(h * r) + 0.5);
      ctx.lineTo(w, Math.round(h * r) + 0.5);
      ctx.stroke();
    });

    const grad = ctx.createLinearGradient(0, 0, 0, h);
    grad.addColorStop(0, hexA(color, 0.22));
    grad.addColorStop(1, hexA(color, 0));
    ctx.beginPath();
    ctx.moveTo(pad, y(data[0]));
    data.forEach((v, i) => ctx.lineTo(pad + i * stepX, y(v)));
    ctx.lineTo(pad + (data.length - 1) * stepX, h);
    ctx.lineTo(pad, h);
    ctx.closePath();
    ctx.fillStyle = grad;
    ctx.fill();

    ctx.beginPath();
    data.forEach((v, i) => {
      const px = pad + i * stepX;
      const py = y(v);
      if (i === 0) ctx.moveTo(px, py); else ctx.lineTo(px, py);
    });
    ctx.strokeStyle = color;
    ctx.lineWidth = 1.8;
    ctx.lineJoin = 'round';
    ctx.stroke();

    ctx.beginPath();
    ctx.arc(pad + (data.length - 1) * stepX, y(data[data.length - 1]), 2.4, 0, Math.PI * 2);
    ctx.fillStyle = color;
    ctx.fill();
  }

  function hexA(hex, alpha) {
    const n = parseInt(hex.slice(1), 16);
    return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${alpha})`;
  }

  function drawAllSparks() {
    if (!state.snap) return;
    const p = palette();
    drawSpark($('sparkCpu'), state.hist.cpu, p.cpu, 100);
    drawSpark($('sparkMem'), state.hist.mem, p.mem, 100);
    drawSpark($('sparkNet'), state.hist.net, p.net);
  }

  // ---------------------------------------------------------------- 概览
  function updateStats(snap) {
    const watched = snap.services.filter((s) => s.watched).length;
    setText($('statSvc'), String(snap.services.length));
    setText($('statProc'), String(snap.system.proc_count));
    setText($('statThread'), String(snap.system.thread_count));
    setText($('statWatch'), String(watched));
    const alertEl = $('statAlert');
    setText(alertEl, String(snap.alerts.length));
    alertEl.className = snap.alerts.length ? 'hot' : '';
    alertEl.title = `${snap.host.name} 的活动告警数（其它主机的告警在右上角主机下拉里）`;
    setText($('statCost'), snap.cost_ms != null ? `${snap.cost_ms.toFixed(1)} ms` : '—');
    setText($('statUptime'), fmtUptime(snap.host.uptime));
    setText($('footLeft'), `Pulse Monitor · 采集源 ${snap.source || 'psutil'}`
      + ` · 采样 ${snap.interval}s · ${snap.host.name}`);
    setText($('footRight'), `${snap.host.os} · ${snap.host.cores} 核 · 更新于 ${snap.time}`);
    setText($('hostLine'), `${snap.host.name} · ${snap.host.os} · ${snap.host.cores} 逻辑核 · ${snap.host.runtime || ('Java ' + (snap.host.java || ''))}`);
  }

  function updateKpis(snap) {
    const sys = snap.system;
    const th = snap.thresholds;
    setText($('coreCount'), `${snap.host.cores} 核`);
    setText($('kpiCpu'), sys.cpu.toFixed(1));
    setText($('kpiMem'), sys.mem.percent.toFixed(1));
    setText($('memSub'), `${fmtBytes(sys.mem.used)} / ${fmtBytes(sys.mem.total)}`);
    setText($('kpiDisk'), sys.disk.percent.toFixed(1));
    setText($('diskMount'), sys.disk.mount);
    setText($('diskFoot'), `已用 ${fmtBytes(sys.disk.used)} · 可用 ${fmtBytes(sys.disk.free)}`);
    setText($('netDown'), fmtRate(sys.net.recv_rate));
    setText($('netUp'), fmtRate(sys.net.sent_rate));
    setText($('netTotal'), `累计 ↓${fmtBytes(sys.net.recv_total)} · ↑${fmtBytes(sys.net.sent_total)}`);

    const memBar = $('memBar');
    memBar.style.width = `${Math.min(100, sys.mem.percent)}%`;
    memBar.className = levelOf(sys.mem.percent, th.system_mem);
    const diskBar = $('diskBar');
    diskBar.style.width = `${Math.min(100, sys.disk.percent)}%`;
    diskBar.className = levelOf(sys.disk.percent, th.disk);

    state.hist.cpu.push(sys.cpu);
    state.hist.mem.push(sys.mem.percent);
    state.hist.net.push(sys.net.recv_rate / 1024);
    ['cpu', 'mem', 'net'].forEach((k) => { if (state.hist[k].length > 90) state.hist[k].shift(); });
    drawAllSparks();

    const strip = $('coresStrip');
    const per = sys.per_core || [];
    if (strip.childElementCount !== per.length) {
      strip.innerHTML = per.map(() => '<i><b></b></i>').join('');
      state.coreBars = Array.from(strip.querySelectorAll('b'));
    }
    state.coreBars = state.coreBars || [];
    per.forEach((v, i) => {
      const bar = state.coreBars[i];
      if (!bar) return;
      bar.style.width = `${Math.min(100, v)}%`;
      bar.style.background = v > 80 ? '#ef4444' : v > 55 ? '#f59e0b' : '#8b93f8';
    });
  }

  // ---------------------------------------------------------------- 告警条
  function renderAlertBar(snap) {
    // 一律用「当前是否静音」决定样式，避免取消静音后残留上一帧的灰色
    const muted = (snap.mute_until || 0) > Date.now() / 1000;
    const sig = snap.alerts.map((a) => `${a.key}:${a.level}:${a.value}`).join('|')
      + '#' + (muted ? (snap.mute_forever ? 'forever' : Math.round((snap.mute_until || 0) / 60)) : '0');
    if (sig === state.alertSig) return;
    state.alertSig = sig;
    const bar = $('alertBar');
    const chips = [];
    if (muted) {
      const when = snap.mute_forever ? '永久静音' : `静音至 ${fmtClock(snap.mute_until)}`;
      chips.push(`<span class="chip info"><svg class="ico" style="width:13px;height:13px"><use href="#i-bell-off"/></svg>
        ${when}</span>`);
    }
    if (!snap.alerts.length) {
      if (!muted) {
        bar.innerHTML = '<span class="alert-idle"><svg class="ico"><use href="#i-check"/></svg>指标正常，暂无告警</span>';
      } else {
        bar.innerHTML = chips.join('');
      }
      return;
    }
    snap.alerts.forEach((a) => {
      const isMem = a.key.includes(':mem');
      const val = isMem ? `${Math.round(a.value)} MB` : `${a.value}%`;
      const thr = isMem ? `${Math.round(a.threshold)} MB` : `${a.threshold}%`;
      chips.push(`<span class="chip ${a.level} ${muted ? 'muted' : ''}" title="${esc(a.message)}">
        <b>${esc(a.title)}</b> ${esc(val)} / ${esc(thr)}</span>`);
    });
    bar.innerHTML = chips.join('');
  }

  // ---------------------------------------------------------------- 表格
  function ensureRow(id) {
    let ref = state.rows.get(id);
    if (ref) return ref;
    const tr = document.createElement('tr');
    tr.dataset.key = id;
    tr.innerHTML = `
      <td class="c-name">
        <div class="svc"><button class="exp" data-act="expand" title="展开实例列表">▸</button><i class="dot off"></i><span class="nm"></span><span class="sys-tag hide">系统</span></div>
      </td>
      <td class="c-cpu"><div class="mini"><span class="num">—</span><span class="track"><i></i></span></div></td>
      <td class="c-mem"><div class="mini"><span class="num">—</span><span class="track"><i></i></span></div></td>
      <td class="c-port"><div class="tags"></div></td>
      <td class="c-count"></td>
      <td class="c-start dim"></td>
      <td class="c-user dim"></td>
      <td class="c-ops"><div class="ops">
        <button class="act" data-act="watch"></button>
        <button class="act ghost" data-act="detail">详情</button>
      </div></td>`;
    ref = {
      tr,
      dot: tr.querySelector('.dot'),
      nm: tr.querySelector('.nm'),
      exp: tr.querySelector('.exp'),
      instTr: null,
      instBusy: false,
      instAt: 0,
      sysTag: tr.querySelector('.sys-tag'),
      cpuNum: tr.querySelector('.c-cpu .num'),
      cpuBar: tr.querySelector('.c-cpu i'),
      memNum: tr.querySelector('.c-mem .num'),
      memBar: tr.querySelector('.c-mem i'),
      tags: tr.querySelector('.tags'),
      count: tr.querySelector('.c-count'),
      start: tr.querySelector('.c-start'),
      user: tr.querySelector('.c-user'),
      watchBtn: tr.querySelector('[data-act="watch"]'),
      cache: {},
    };
    state.rows.set(id, ref);
    return ref;
  }

  function updateRow(ref, s, maxMem, alertKeys) {
    const c = ref.cache;

    const label = svcLabel(s);
    if (c.name !== label) {
      ref.nm.textContent = label;
      ref.nm.title = s.artifact || s.exe || label;
      c.name = label;
    }
    // 单实例没有「展开」的意义（详情里能看到同一个进程），只在多实例时才给入口
    const multi = (s.count || 1) > 1;
    if (c.multi !== multi) {
      c.multi = multi;
      ref.exp.classList.toggle('hide', !multi);
      if (!multi && ref.instTr) collapseInstances(ref);
    }
    const expTip = `展开 ${s.count} 个实例`;
    if (c.expTip !== expTip) { ref.exp.title = expTip; c.expTip = expTip; }
    if (c.watched !== !!s.watched) {
      c.watched = !!s.watched;
      ref.tr.classList.toggle('watched', c.watched);
      ref.dot.classList.toggle('off', !c.watched);
      ref.watchBtn.textContent = c.watched ? '取消' : '监控';
      ref.watchBtn.classList.toggle('on', c.watched);
      ref.watchBtn.title = c.watched ? '从监控名单移除' : '加入监控名单并告警';
    }
    if (c.sys !== !!s.system) {
      c.sys = !!s.system;
      ref.sysTag.classList.toggle('hide', !c.sys);
    }

    const cpu = cpuVal(s);
    const cpuTxt = fmtPct(cpu);
    if (c.cpuTxt !== cpuTxt) { ref.cpuNum.textContent = cpuTxt; c.cpuTxt = cpuTxt; }
    const cpuTip = cpuHint(s);
    if (c.cpuTip !== cpuTip) { ref.cpuNum.title = cpuTip; c.cpuTip = cpuTip; }
    const cpuW = Math.round(Math.min(100, Math.max(0, cpu)) * 10) / 10;
    if (c.cpuW !== cpuW) { ref.cpuBar.style.width = `${cpuW}%`; c.cpuW = cpuW; }
    const cpuCls = levelOf(cpu, s.thresholds && s.thresholds.cpu);
    if (c.cpuCls !== cpuCls) { ref.cpuBar.className = cpuCls; c.cpuCls = cpuCls; }

    const mem = memVal(s);
    const memTxt = fmtMem(mem);
    if (c.memTxt !== memTxt) { ref.memNum.textContent = memTxt; c.memTxt = memTxt; }
    const memTip = memHint(s);
    if (c.memTip !== memTip) { ref.memNum.title = memTip; c.memTip = memTip; }
    const memW = Math.round(Math.min(100, (mem / maxMem) * 100));
    if (c.memW !== memW) { ref.memBar.style.width = `${memW}%`; c.memW = memW; }
    const memCls = levelOf(mem, s.thresholds && s.thresholds.mem_mb);
    if (c.memCls !== memCls) { ref.memBar.className = memCls; c.memCls = memCls; }

    const portKey = `${s.ports.slice(0, 3).join(',')}|${s.ports.length}`;
    if (c.portKey !== portKey) {
      c.portKey = portKey;
      ref.tags.innerHTML = s.ports.length
        ? s.ports.slice(0, 3).map((x) => `<span class="tag">${x}</span>`).join('')
          + (s.ports.length > 3 ? `<span class="tag">+${s.ports.length - 3}</span>` : '')
        : '<span class="dim">—</span>';
    }

    // 期望实例数只在监控项里配：配了才显示「当前/期望」，否则还是单个数字
    const expected = s.expected_instances || 0;
    const countTxt = expected > 0 ? `${s.count}/${expected}` : String(s.count);
    if (c.countTxt !== countTxt) { ref.count.textContent = countTxt; c.countTxt = countTxt; }
    const countCls = expected > 0 && s.count !== expected
      ? (s.count < expected ? 'short' : 'over') : '';
    if (c.countCls !== countCls) {
      ref.count.className = countCls ? `c-count ${countCls}` : 'c-count';
      c.countCls = countCls;
    }
    const countTip = expected > 0 ? `期望 ${expected} 个实例，当前 ${s.count} 个` : '';
    if (c.countTip !== countTip) { ref.count.title = countTip; c.countTip = countTip; }
    const startTxt = fmtStart(s.oldest_start);
    if (c.startTxt !== startTxt) { ref.start.textContent = startTxt; c.startTxt = startTxt; }
    const userTxt = (s.username || '—').slice(0, 16);
    if (c.userTxt !== userTxt) { ref.user.textContent = userTxt; ref.user.title = s.username || ''; c.userTxt = userTxt; }

    const id = svcKey(s);
    const alerting = alertKeys.has(`svc:${id}:cpu`) || alertKeys.has(`svc:${id}:mem`)
      || alertKeys.has(`svc:${id}:count`);
    if (c.alerting !== alerting) { ref.tr.classList.toggle('alerting', alerting); c.alerting = alerting; }
  }

  // ---------------------------------------------------------------- 行内实例展开
  // 只展开「当前这一行」的实例：数据按需拉 /api/service，不和快照一起推，避免每 2 秒
  // 把几百个进程明细全塞进 SSE。
  function collapseInstances(ref) {
    if (ref.instTr) {
      ref.instTr.remove();
      ref.instTr = null;
    }
    if (ref.exp) {
      ref.exp.textContent = '▸';
      ref.exp.classList.remove('on');
    }
  }

  async function loadInstances(ref, key) {
    if (!ref.instTr || ref.instBusy) return;
    ref.instBusy = true;
    ref.instAt = Date.now();
    try {
      const detail = await api(withHost(`/api/service?key=${encodeURIComponent(key)}`));
      const rows = (detail.processes || []).slice().sort((a, b) => (b.cpu || 0) - (a.cpu || 0));
      if (!ref.instTr) return; // 拉取途中被收起了
      const body = rows.length ? rows.map((p) => `
        <tr>
          <td class="mono">${p.pid}</td>
          <td>${(p.cpu || 0).toFixed(1)}%</td>
          <td>${fmtMem(p.mem_mb || 0)}</td>
          <td>${p.threads}</td>
          <td>${(p.ports || []).length ? p.ports.map((x) => `<span class="tag">${x}</span>`).join(' ') : '<span class="dim">—</span>'}</td>
          <td class="dim">${fmtStart(p.started)}</td>
          <td class="dim ell" title="${esc(p.cmd || '')}">${esc(p.cmd || '—')}</td>
        </tr>`).join('') : '<tr><td colspan="7" class="dim">没有实例明细</td></tr>';
      ref.instTr.firstElementChild.innerHTML = `
        <div class="inst-head">实例明细 <span class="dim">${rows.length} 个进程 · 按 CPU 倒序</span></div>
        <table class="inst-table">
          <thead><tr><th>PID</th><th>CPU</th><th>内存</th><th>线程</th><th>端口</th><th>启动时间</th><th>启动命令</th></tr></thead>
          <tbody>${body}</tbody>
        </table>`;
    } catch (err) {
      if (ref.instTr) {
        ref.instTr.firstElementChild.innerHTML = `<p class="dim">实例明细读取失败：${esc(err.message)}</p>`;
      }
    } finally {
      ref.instBusy = false;
    }
  }

  function toggleExpand(key) {
    const ref = state.rows.get(key);
    if (!ref) return;
    if (ref.instTr) {
      collapseInstances(ref);
      return;
    }
    const tr = document.createElement('tr');
    tr.className = 'inst-row';
    tr.innerHTML = '<td colspan="8" class="inst-cell"><p class="dim">加载实例明细…</p></td>';
    ref.tr.after(tr);
    ref.instTr = tr;
    ref.exp.textContent = '▾';
    ref.exp.classList.add('on');
    loadInstances(ref, key);
  }

  function filterServices(snap) {
    const q = state.q.trim().toLowerCase();
    const list = snap.services.filter((s) => {
      if (!state.showSystem && s.system) return false;
      if (state.onlyWatched && !s.watched) return false;
      if (state.onlyPorts && !(s.ports && s.ports.length)) return false;
      if (!q) return true;
      return svcLabel(s).toLowerCase().includes(q)
        || (s.key || '').toLowerCase().includes(q)
        || (s.artifact || '').toLowerCase().includes(q)
        || (s.unit || '').toLowerCase().includes(q)
        || (s.ports || []).some((p) => String(p).includes(q))
        || (s.pids || []).some((p) => String(p).includes(q))
        || (s.username || '').toLowerCase().includes(q);
    });
    const key = state.sort;
    list.sort((a, b) => {
      if (key === 'name') return svcLabel(a).localeCompare(svcLabel(b)) * state.dir;
      // 排序也按「表格里看到的口径值」走，否则点 CPU 列排序会觉得顺序不对
      const va = key === 'cpu' ? cpuVal(a) : key === 'mem_mb' ? memVal(a) : (a[key] || 0);
      const vb = key === 'cpu' ? cpuVal(b) : key === 'mem_mb' ? memVal(b) : (b[key] || 0);
      return (va - vb) * state.dir;
    });
    return list;
  }

  function updateTable(snap) {
    const tbody = $('svcBody');
    const placeholder = tbody.querySelector('.placeholder');
    if (placeholder) placeholder.remove();
    const list = filterServices(snap);
    const keep = new Set();
    const maxMem = Math.max(1, ...list.map((s) => memVal(s)));
    // 告警 key 里带主机前缀，行染色用去掉前缀后的 key 比较
    const alertKeys = new Set(snap.alerts.map((a) => localAlertKey(snap, a.key)));

    // 没配业务线时把开关置灰，而不是让它点了没反应
    const hasGroups = (snap.groups || []).length > 0;
    const gt = $('groupToggle');
    const gtState = hasGroups ? '1' : '0';
    if (gt.dataset.ready !== gtState) {
      gt.dataset.ready = gtState;
      gt.disabled = !hasGroups;
      gt.title = hasGroups ? '按 config.json 的 groups 折叠业务线' : '未配置业务线（config.json 的 groups）';
    }

    list.forEach((s) => {
      const id = svcKey(s);
      keep.add(id);
      const ref = ensureRow(id);
      updateRow(ref, s, maxMem, alertKeys);
      // 展开着的实例子表跟着父行刷新（节流 1.8s；被折叠隐藏的行不用拉）
      if (ref.instTr && ref.tr.isConnected && !ref.instBusy && Date.now() - ref.instAt > 1800) {
        loadInstances(ref, id);
      }
    });

    state.rows.forEach((ref, id) => {
      if (!keep.has(id)) {
        collapseInstances(ref);
        ref.tr.remove();
        state.rows.delete(id);
      }
    });

    if (!list.length) {
      if (!state.emptyRow) {
        state.emptyRow = document.createElement('tr');
        state.emptyRow.innerHTML = '<td colspan="8" class="empty">没有匹配的服务</td>';
      }
      if (!state.emptyRow.isConnected) tbody.appendChild(state.emptyRow);
    } else if (state.emptyRow && state.emptyRow.isConnected) {
      state.emptyRow.remove();
    }

    const grouping = state.groupOn && (snap.groups || []).length > 0;
    let buckets = null;
    let groupNames = [];
    if (grouping) {
      buckets = new Map();
      list.forEach((s) => {
        const g = s.group || UNGROUPED;
        if (!buckets.has(g)) buckets.set(g, []);
        buckets.get(g).push(s);
      });
      // 配置里的顺序优先，未分组永远排最后
      groupNames = (snap.groups || []).map((g) => g.name).filter((n) => buckets.has(n));
      if (buckets.has(UNGROUPED)) groupNames.push(UNGROUPED);
      // 组头每帧更新文本（只有顺序变化时才重建 DOM）
      groupNames.forEach((n) => updateGroupRow(ensureGroupRow(n), n, buckets.get(n), state.collapsed.has(n)));
      state.groupRows.forEach((head, n) => {
        if (!groupNames.includes(n)) { head.tr.remove(); state.groupRows.delete(n); }
      });
    } else if (state.groupRows.size) {
      state.groupRows.forEach((head) => head.tr.remove());
      state.groupRows.clear();
    }

    const orderKey = grouping
      ? `G1|${groupNames.map((n) => n + (state.collapsed.has(n) ? '-c' : '')).join('|')}`
        // 服务自身的归属也要进 key：否则某个服务换了业务线时不会重排
        + `|${list.map((s) => `${svcKey(s)}@${s.group || ''}`).join('|')}`
      : `G0|${list.map((s) => svcKey(s)).join('|')}`;
    if (orderKey !== state.orderKey) {
      state.orderKey = orderKey;
      const frag = document.createDocumentFragment();
      const shown = new Set();
      const put = (node) => { if (node) { frag.appendChild(node); shown.add(node); } };
      if (grouping) {
        groupNames.forEach((n) => {
          const head = state.groupRows.get(n);
          if (!head) return;
          put(head.tr);
          if (state.collapsed.has(n)) return; // 收起：只留组头
          (buckets.get(n) || []).forEach((s) => {
            const ref = state.rows.get(svcKey(s));
            if (!ref) return;
            put(ref.tr);
            // 实例子表必须跟着父行走，否则排序后会和别的服务错位
            put(ref.instTr);
          });
        });
      } else {
        list.forEach((s) => {
          const ref = state.rows.get(svcKey(s));
          if (!ref) return;
          put(ref.tr);
          put(ref.instTr);
        });
      }
      tbody.appendChild(frag);
      // 折起的组、被过滤掉的行都不该留在 DOM 里（ref 保留，展开时直接复用）
      Array.from(tbody.children).forEach((ch) => {
        if (ch !== state.emptyRow && !shown.has(ch)) ch.remove();
      });
    }
  }

  // ---------------------------------------------------------------- 业务线分组
  // 分组只作用在视图：组头是独立的 tr，收起时不渲染组内服务行；告警与历史仍按服务 key。
  const UNGROUPED = '未分组';

  function ensureGroupRow(name) {
    let head = state.groupRows.get(name);
    if (head) return head;
    const tr = document.createElement('tr');
    tr.className = 'group-row';
    tr.dataset.group = name;
    tr.innerHTML = `
      <td colspan="8">
        <div class="ghead">
          <span class="gcaret">▾</span>
          <span class="gname"></span>
          <span class="gmeta dim"></span>
        </div>
      </td>`;
    head = { tr, caret: tr.querySelector('.gcaret'), name: tr.querySelector('.gname'), meta: tr.querySelector('.gmeta'), cache: {} };
    state.groupRows.set(name, head);
    return head;
  }

  function updateGroupRow(head, name, items, collapsed) {
    if (head.cache.name !== name) {
      head.name.textContent = name;
      head.cache.name = name;
    }
    // 组头是「大盘」视角：服务数、实例数、组内 CPU 合计与内存合计
    const inst = items.reduce((a, s) => a + (s.count || 1), 0);
    const cpu = items.reduce((a, s) => a + (s.cpu || 0), 0);
    const mem = items.reduce((a, s) => a + (s.mem_mb || 0), 0);
    const meta = `${items.length} 个服务 · ${inst} 个实例 · CPU ${cpu.toFixed(1)}% · 内存 ${fmtMem(mem)}`;
    if (head.cache.meta !== meta) { head.meta.textContent = meta; head.cache.meta = meta; }
    if (head.cache.collapsed !== collapsed) {
      head.cache.collapsed = collapsed;
      head.tr.classList.toggle('collapsed', collapsed);
      head.caret.textContent = collapsed ? '▸' : '▾';
    }
  }

  function toggleGroup(name) {
    if (state.collapsed.has(name)) state.collapsed.delete(name);
    else state.collapsed.add(name);
    store.set('collapsedGroups', Array.from(state.collapsed));
    state.orderKey = ''; // 收起/展开改变了可见行，强制重排
    if (state.snap) updateTable(state.snap);
  }

  function setGrouping(on) {
    state.groupOn = !!on;
    store.set('groupOn', state.groupOn);
    state.orderKey = '';
    if (state.snap) updateTable(state.snap);
  }

  function resetOrder() { state.orderKey = ''; }


  // ---------------------------------------------------------------- 主机切换
  // 一台 Web 接多台采集器时，SSE 每一帧只属于一台机器：非当前主机的帧只用来
  // 刷新下拉里的「在线/离线/告警数」，不进主视图，避免画面来回跳。
  function renderHosts(list, current) {
    if (!Array.isArray(list) || !list.length) return;
    state.hosts = list;
    const names = list.map((h) => h.name).filter(Boolean);
    if (!names.length) return;

    // 上次选的主机可能已经下线/改名：退回这一帧的主机，再退回列表第一个
    if (!state.host || !names.includes(state.host)) {
      const pick = names.includes(current) ? current : names[0];
      if (pick && pick !== state.host) {
        state.host = pick;
        store.set('host', pick);
        if (pick !== current) {
          // 这一帧不是选中机器的数据，重新拉一次
          scheduleRefresh();
          seedHistory();
          return;
        }
      }
    }

    const sel = $('hostSel');
    const sig = names.join('|') + '#' + state.host + '#'
      + list.map((h) => (h.online === false ? '0' : '1') + (h.alerts || 0)).join(',');
    if (sel.dataset.sig !== sig) {
      sel.dataset.sig = sig;
      sel.innerHTML = list.map((h) => {
        const flags = [];
        if (h.online === false) flags.push('离线');
        if (h.alerts) flags.push(`${h.alerts} 告警`);
        return `<option value="${esc(h.name)}"${h.name === state.host ? ' selected' : ''}>`
          + `${esc(h.name)}${flags.length ? `（${flags.join(' · ')}）` : ''}</option>`;
      }).join('');
    }
    const wrap = $('hostPickWrap');
    wrap.classList.toggle('hide', names.length <= 1);
    const me = list.find((h) => h.name === state.host);
    wrap.classList.toggle('offline', !!me && me.online === false);
    wrap.title = me
      ? `${me.name} · ${me.online === false ? '已离线' : '在线'} · ${me.services || 0} 个服务`
        + `${me.age ? ` · ${Math.round(me.age)} 秒前更新` : ''}`
      : '切换要查看的机器';

    // 标题上的告警数是「所有主机合计」，切到别的机器也不会把别的机器的告警漏掉
    const total = list.reduce((n, h) => n + (h.alerts || 0), 0);
    document.title = `${total ? `(${total}) ` : ''}Pulse · 服务监控`;
  }

  function clearTable(text) {
    state.rows.forEach((ref) => { collapseInstances(ref); ref.tr.remove(); });
    state.rows.clear();
    state.groupRows.forEach((head) => head.tr.remove());
    state.groupRows.clear();
    if (state.emptyRow) state.emptyRow.remove();
    state.orderKey = '';
    const tbody = $('svcBody');
    if (!tbody) return;
    if (!tbody.querySelector('.placeholder')) {
      const tr = document.createElement('tr');
      tr.className = 'placeholder';
      tr.innerHTML = `<td colspan="8" class="empty">${esc(text || '正在切换主机…')}</td>`;
      tbody.appendChild(tr);
    }
  }

  async function switchHost(name) {
    if (!name || name === state.host) return;
    state.host = name;
    store.set('host', name);
    state.snap = null;
    state.alertSig = '';
    state.eventsKey = '';
    state.hist = { cpu: [], mem: [], net: [] };
    closeModal($('detailModal'));
    clearTable(`正在切换到 ${name}…`);
    drawAllSparks();
    setText($('hostLine'), `${name} · 读取中…`);
    await scheduleRefresh();
    seedHistory();
  }

  // ---------------------------------------------------------------- 告警记录
  function renderEvents(snap) {
    const events = snap.events || [];
    const key = events.length ? `${events[events.length - 1].id}:${events.length}` : '0';
    setText($('eventCount'), String(events.length));
    if (key === state.eventsKey) return;
    state.eventsKey = key;
    const list = $('eventList');
    if (!events.length) {
      list.innerHTML = '<li class="empty">暂无告警记录</li>';
      return;
    }
    list.innerHTML = events.slice().reverse().map((e) => `
      <li${e.muted ? ' class="muted"' : ''}>
        <span class="t">${esc(e.time)}</span>
        <span class="lvl ${esc(e.level)}"></span>
        <span class="msg">${esc(e.message)}${e.muted ? '<em class="mtag">静音期</em>' : ''}</span>
      </li>`).join('');
  }

  // ---------------------------------------------------------------- 总渲染
  function render(snap) {
    const name = (snap.host && snap.host.name) || '';
    if (name) {
      if (!state.host) {
        state.host = name;
        store.set('host', state.host);
      }
      // 别的机器推来的帧不覆盖当前视图（也不能污染 state.snap，否则点监控会操作错机器）
      if (name !== state.host) return;
    }
    state.snap = snap;
    renderHosts(snap.hosts, name);
    updateStats(snap);
    updateKpis(snap);
    renderAlertBar(snap);
    updateTable(snap);
    renderEvents(snap);
    updateMuteUI();
    handleEvents(snap);
    // 面板开着时服务列表还在变，业务线命中数要跟着重算，不能停在「—」
    const settings = $('settingsModal');
    if (settings && !settings.classList.contains('hidden')) {
      updateGroupPreview();
    }
  }

  // ---------------------------------------------------------------- 事件推送
  // 每台机器的告警引擎各自从 1 开始编号，所以游标必须按主机分开存，
  // 否则 A 机的 id 会推进 B 机的游标，导致漏弹或重复弹。
  function handleEvents(snap) {
    const events = snap.events || [];
    const host = (snap.host && snap.host.name) || 'default';
    const known = Object.prototype.hasOwnProperty.call(state.seen, host);
    if (!events.length) {
      if (!known) state.seen[host] = 0;
      return;
    }
    const maxId = Math.max(...events.map((e) => e.id));
    if (!known) {
      // 第一次见到这台机器：历史事件不补弹，只记下起点
      state.seen[host] = maxId;
      return;
    }
    const last = state.seen[host] || 0;
    const fresh = events.filter((e) => e.id > last);
    if (!fresh.length) return;
    state.seen[host] = maxId;
    // muted=true 表示这条事件产生时正处于静音期，只留痕不打扰
    fresh.filter((e) => !e.muted).forEach((e) => { showToast(e); browserNotify(e); });
  }

  const TOAST_ICON = { warn: '#i-alert', critical: '#i-alert', ok: '#i-check', info: '#i-info' };
  const TOAST_TITLE = { warn: '阈值告警', critical: '严重告警', ok: '已恢复', info: '服务变动' };

  function showToast(e) {
    const box = $('toasts');
    const ttl = e.level === 'critical' ? 11000 : 6500;
    // 最多保留 4 条：必须同步从 DOM 摘掉最老的，dismiss() 只打标记、动画结束才移除，
    // 拿它当循环条件会永远循环（第 5 条 toast 出现时页面直接卡死）
    while (box.children.length >= 4) {
      const oldest = box.firstElementChild;
      if (!oldest) break;
      oldest.remove();
    }
    const el = document.createElement('div');
    el.className = `toast ${e.level || 'info'}`;
    // 多主机时在标题里带上是哪台机器，否则「pay CPU 峰值」这类标题分不清来源
    const where = e.host && e.host !== state.host ? `${esc(e.host)} · ` : '';
    el.innerHTML = `
      <span class="ticon"><svg class="ico"><use href="${TOAST_ICON[e.level] || '#i-info'}"/></svg></span>
      <div class="tbody">
        <div class="tt"><span>${String(e.key || '').endsWith('mute:summary') ? '静音' : (TOAST_TITLE[e.level] || '提示')} · ${where}${esc(e.title || '')}</span><time>${esc(e.time || '')}</time></div>
        <div class="tm">${esc(e.message || '')}</div>
      </div>
      <span class="prog" style="animation-duration:${ttl}ms"></span>`;
    el.addEventListener('click', () => dismiss(el));
    box.appendChild(el);
    setTimeout(() => dismiss(el), ttl);
  }

  function dismiss(el) {
    if (!el || el.classList.contains('leaving')) return;
    el.classList.add('leaving');
    setTimeout(() => el.remove(), 220);
  }

  function browserNotify(e) {
    if (!state.cfg || !state.cfg.notify_browser) return;
    if (!('Notification' in window) || Notification.permission !== 'granted') return;
    if (e.level === 'ok') return;
    try {
      new Notification(`Pulse · ${e.title}`, { body: e.message, tag: `pulse-${e.key}`, silent: false });
    } catch (_) { /* ignore */ }
  }

  // ---------------------------------------------------------------- 监控开关（乐观更新）
  async function toggleWatch(id) {
    const snap = state.snap;
    if (!snap) return;
    const svc = snap.services.find((s) => svcKey(s) === id);
    if (!svc) return;
    const label = svcLabel(svc);
    const next = !svc.watched;
    const prev = svc.watched;
    svc.watched = next;
    snap.watch = next
      ? [...(snap.watch || []), { key: id, name: label }]
      : (snap.watch || []).filter((w) => (w.key ? w.key !== id : w.name !== label));
    updateTable(snap);  // 立即反馈，不等网络

    try {
      const res = next
        ? await api('/api/watch', { method: 'POST', body: JSON.stringify({ key: id, name: label }) })
        : await api(`/api/watch/${encodeURIComponent(id)}`, { method: 'DELETE' });
      if (res.watch) snap.watch = res.watch;
      if (state.cfg) state.cfg.watch = res.watch;
      showToast({
        level: 'ok',
        title: next ? '已加入监控' : '已移出监控',
        message: next ? `${label} 超过阈值时会推送告警` : `${label} 不再单独告警`,
        time: fmtClock(Date.now() / 1000),
      });
    } catch (err) {
      svc.watched = prev;
      snap.watch = prev
        ? [...(snap.watch || []), { key: id, name: label }]
        : (snap.watch || []).filter((w) => (w.key ? w.key !== id : w.name !== label));
      updateTable(snap);
      showToast({ level: 'warn', title: '操作失败', message: err.message, time: '' });
    }
  }

  // ---------------------------------------------------------------- 设置
  async function loadConfig() {
    state.cfg = await api('/api/config');
    return state.cfg;
  }

  function fillSettings(cfg) {
    const th = cfg.thresholds;
    $('setInterval').value = String(cfg.interval);
    $('thSustain').value = th.sustain_seconds;
    $('thInstanceSustain').value = th.instance_sustain_seconds != null ? th.instance_sustain_seconds : 15;
    $('thCooldown').value = cfg.cooldown;
    $('thSystemCpu').value = th.system_cpu;
    $('thSystemMem').value = th.system_mem;
    $('thDisk').value = th.disk;
    $('thSvcCpu').value = th.service_cpu;
    $('thSvcMem').value = th.service_mem_mb;
    $('thCpuMode').value = th.cpu_mode === 'sum' ? 'sum' : 'max';
    $('thMemMode').value = th.mem_mode === 'sum' ? 'sum' : 'max';
    $('thAlertAll').checked = !!th.alert_all_services;
    $('thHideSystem').checked = !!cfg.hide_system;
    $('thBrowserNotify').checked = !!cfg.notify_browser;
    renderWatchList(cfg.watch || []);
    renderGroupList(cfg.groups || []);
  }

  function watchRowEl(item) {
    const el = document.createElement('div');
    el.className = 'watch-row';
    el.dataset.watch = JSON.stringify(item);
    const kind = item.key ? 'key' : item.match ? '规则' : '名称';
    const text = item.name || item.key || item.match || '（规则）';
    el.innerHTML = `
        <span class="wn" title="${esc(item.key || item.match || item.name || '')}"><i class="wk">${kind}</i><span class="t">${esc(text)}</span></span>
        <input type="number" min="1" placeholder="CPU%" value="${item.cpu != null ? item.cpu : ''}" data-f="cpu" />
        <input type="number" min="1" placeholder="内存 MB" value="${item.mem_mb != null ? item.mem_mb : ''}" data-f="mem_mb" />
        <input type="number" min="1" placeholder="实例数" title="期望实例数：填了就检查实际数量是否偏离，留空不检查"
          value="${item.expected_instances != null ? item.expected_instances : ''}" data-f="expected_instances" />
        <button class="rm" type="button" title="移出监控名单">移除</button>`;
    el.querySelector('.rm').addEventListener('click', () => {
      const box = el.parentElement;
      el.remove();
      if (box && !box.querySelector('.watch-row')) {
        box.innerHTML = '<p class="empty">还没有监控的服务，回列表点「监控」加入</p>';
      }
    });
    return el;
  }

  function renderWatchList(watch) {
    const box = $('watchList');
    box.innerHTML = '';
    if (!watch.length) {
      box.innerHTML = '<p class="empty">还没有监控的服务，回列表点「监控」加入</p>';
      return;
    }
    watch.forEach((w) => box.appendChild(watchRowEl(w)));
  }

  function addWatchRule() {
    const input = $('watchRuleInput');
    const rule = input.value.trim();
    if (!rule) return;
    try {
      // 先本地校验正则，避免存进去一条永远不生效的规则
      new RegExp(rule);
    } catch (err) {
      showToast({ level: 'warn', title: '正则不合法', message: err.message, time: '' });
      return;
    }
    const box = $('watchList');
    const empty = box.querySelector('.empty');
    if (empty) empty.remove();
    box.appendChild(watchRowEl({ match: rule }));
    input.value = '';
  }

  // ---------------------------------------------------------------- 业务线
  // 服务端按「key / 运行物 / 启动命令 / 展示名」匹配正则；这里用同一组字段估算命中数，
  // 只作面板里的提示，真正的归属仍以服务端下发的 group 为准。
  const GROUP_FIELDS = ['key', 'artifact', 'cmd', 'name'];

  function groupRowEl(item) {
    const el = document.createElement('div');
    el.className = 'biz-row';
    el.innerHTML = `
        <input type="text" data-f="name" placeholder="业务线名称" value="${esc(item.name || '')}" />
        <input type="text" data-f="match" placeholder="正则，如 /opt/pay/.*" value="${esc(item.match || '')}" />
        <span class="cnt" title="按当前服务列表估算的命中数">—</span>
        <button class="rm" type="button" title="删除这条业务线">移除</button>`;
    el.querySelector('.rm').addEventListener('click', () => {
      const box = el.parentElement;
      el.remove();
      if (box && !box.querySelector('.biz-row')) {
        box.innerHTML = '<p class="empty">还没有业务线。加一条后，服务按正则归组，列表可折叠查看。</p>';
      }
      updateGroupPreview();
    });
    return el;
  }

  function renderGroupList(groups) {
    const box = $('groupList');
    box.innerHTML = '';
    if (!groups.length) {
      box.innerHTML = '<p class="empty">还没有业务线。加一条后，服务按正则归组，列表可折叠查看。</p>';
    } else {
      groups.forEach((g) => box.appendChild(groupRowEl(g)));
    }
    updateGroupPreview();
  }

  function groupWarn(message) {
    showToast({ level: 'warn', title: '业务线配置未生效', message, time: '' });
  }

  function addGroup() {
    const nameEl = $('groupNameInput');
    const matchEl = $('groupMatchInput');
    const name = nameEl.value.trim();
    const match = matchEl.value.trim();
    if (!name) {
      groupWarn('业务线名称不能为空');
      nameEl.focus();
      return;
    }
    const names = Array.from(document.querySelectorAll('#groupList .biz-row'))
      .map((r) => r.querySelector('[data-f="name"]').value.trim());
    if (names.includes(name)) {
      groupWarn('业务线「' + name + '」已存在');
      nameEl.focus();
      return;
    }
    if (!match) {
      groupWarn('匹配规则不能为空，否则这条业务线收不到任何服务');
      matchEl.focus();
      return;
    }
    try {
      new RegExp(match);
    } catch (err) {
      groupWarn('正则不合法：' + err.message);
      matchEl.focus();
      return;
    }
    const box = $('groupList');
    const empty = box.querySelector('.empty');
    if (empty) empty.remove();
    box.appendChild(groupRowEl({ name, match }));
    nameEl.value = '';
    matchEl.value = '';
    nameEl.focus();
    updateGroupPreview();
  }

  /** 按「配置顺序、先命中优先」估算每条业务线能收多少服务 */
  function updateGroupPreview() {
    const rows = Array.from(document.querySelectorAll('#groupList .biz-row'));
    const services = (state.snap && state.snap.services) || [];
    const compiled = rows.map((row) => {
      const input = row.querySelector('[data-f="match"]');
      const text = input.value.trim();
      input.classList.remove('bad');
      if (!text) return null;
      try {
        return new RegExp(text);
      } catch (_) {
        input.classList.add('bad');
        return false;
      }
    });
    const counts = rows.map(() => 0);
    let ungrouped = 0;
    services.forEach((s) => {
      for (let i = 0; i < compiled.length; i += 1) {
        const re = compiled[i];
        if (!re) continue;
        if (GROUP_FIELDS.some((f) => re.test(s[f] || ''))) {
          counts[i] += 1;
          return;
        }
      }
      ungrouped += 1;
    });
    let invalid = 0;
    rows.forEach((row, i) => {
      const matchInput = row.querySelector('[data-f="match"]');
      const cnt = row.querySelector('.cnt');
      const broken = compiled[i] === false;
      if (broken) {
        invalid += 1;
        matchInput.title = '正则不合法，这条业务线不会生效，也无法保存';
        cnt.textContent = '—';
        cnt.classList.remove('zero');
        cnt.title = '正则不合法';
        return;
      }
      matchInput.removeAttribute('title');
      cnt.textContent = services.length ? String(counts[i]) : '—';
      cnt.classList.toggle('zero', services.length > 0 && counts[i] === 0);
      cnt.title = services.length
        ? `当前 ${services.length} 个服务里命中 ${counts[i]} 个（按顺序，先命中的业务线优先）`
        : '采集数据就绪后显示命中数';
    });
    const sum = $('groupSummary');
    if (!rows.length) {
      sum.textContent = '';
      sum.className = 'biz-sum';
    } else if (invalid > 0) {
      sum.textContent = `有 ${invalid} 条规则正则写错了（输入框标红），修正后才能保存`;
      sum.className = 'biz-sum warn';
    } else if (!services.length) {
      sum.textContent = '采集数据就绪后会显示每条业务线的命中数';
      sum.className = 'biz-sum';
    } else {
      sum.textContent = ungrouped > 0
        ? `当前 ${services.length} 个服务：已归组 ${services.length - ungrouped} 个，还有 ${ungrouped} 个会归到「未分组」`
        : `当前 ${services.length} 个服务已全部归组`;
      sum.className = ungrouped > 0 ? 'biz-sum warn' : 'biz-sum';
    }
  }

  async function saveSettings() {
    const watch = Array.from(document.querySelectorAll('#watchList .watch-row')).map((row) => {
      let item;
      try { item = JSON.parse(row.dataset.watch || '{}'); } catch (_) { item = { name: row.dataset.key || '' }; }
      const out = Object.assign({}, item);
      const cpu = row.querySelector('[data-f="cpu"]').value;
      const mem = row.querySelector('[data-f="mem_mb"]').value;
      const expect = row.querySelector('[data-f="expected_instances"]').value;
      if (cpu !== '') out.cpu = Number(cpu); else delete out.cpu;
      if (mem !== '') out.mem_mb = Number(mem); else delete out.mem_mb;
      if (expect !== '' && Number(expect) > 0) out.expected_instances = Number(expect);
      else delete out.expected_instances;
      return out;
    }).filter((it) => it && (it.key || it.name || it.match));

    // 业务线：正则先本地验一遍，写错的服务端会静默丢弃，界面上就「怎么配都不生效」
    const groups = [];
    let groupErr = '';
    Array.from(document.querySelectorAll('#groupList .biz-row')).forEach((row) => {
      const name = row.querySelector('[data-f="name"]').value.trim();
      const match = row.querySelector('[data-f="match"]').value.trim();
      if (!name && !match) return;
      if (!name) { groupErr = '有一条业务线没填名称'; return; }
      if (!match) { groupErr = '「' + name + '」还没填匹配规则'; return; }
      try {
        new RegExp(match);
      } catch (err) {
        groupErr = '「' + name + '」的正则不合法：' + err.message;
        return;
      }
      groups.push({ name, match });
    });
    if (groupErr) {
      groupWarn(groupErr);
      return;
    }
    const dupGroup = groups.map((g) => g.name).find((n, i, arr) => arr.indexOf(n) !== i);
    if (dupGroup) {
      groupWarn('业务线名称重复：' + dupGroup);
      return;
    }

    const patch = {
      interval: Number($('setInterval').value),
      cooldown: Number($('thCooldown').value),
      hide_system: $('thHideSystem').checked,
      notify_browser: $('thBrowserNotify').checked,
      watch,
      groups,
      thresholds: {
        system_cpu: Number($('thSystemCpu').value),
        system_mem: Number($('thSystemMem').value),
        disk: Number($('thDisk').value),
        service_cpu: Number($('thSvcCpu').value),
        service_mem_mb: Number($('thSvcMem').value),
        cpu_mode: $('thCpuMode').value,
        mem_mode: $('thMemMode').value,
        sustain_seconds: Number($('thSustain').value),
        instance_sustain_seconds: Number($('thInstanceSustain').value),
        alert_all_services: $('thAlertAll').checked,
      },
    };
    try {
      state.cfg = await api('/api/config', { method: 'POST', body: JSON.stringify(patch) });
      state.showSystem = !state.cfg.hide_system;
      $('showSystem').checked = state.showSystem;
      resetOrder();
      if (state.snap) {
        // 立刻放开工具栏「按业务线」开关，不用等下一帧快照
        state.snap.groups = state.cfg.groups || [];
        updateTable(state.snap);
      }
      closeModal($('settingsModal'));
      if (state.cfg.notify_browser && 'Notification' in window && Notification.permission === 'default') {
        Notification.requestPermission();
      }
      showToast({ level: 'ok', title: '设置已保存', message: '阈值与采样间隔已生效', time: fmtClock(Date.now() / 1000) });
    } catch (err) {
      showToast({ level: 'warn', title: '保存失败', message: err.message, time: '' });
    }
  }

  // ---------------------------------------------------------------- 详情
  function buildDetail(id) {
    $('detailBody').innerHTML = `
      <div class="detail-grid">
        <div class="box"><span>实例数</span><strong id="dCount">—</strong></div>
        <div class="box"><span id="dCpuLabel">CPU（相对单核）</span><strong id="dCpu">—</strong><em class="sub" id="dCpuSub"></em></div>
        <div class="box"><span id="dMemLabel">内存</span><strong id="dMem">—</strong><em class="sub" id="dMemSub"></em></div>
        <div class="box"><span>线程</span><strong id="dThreads">—</strong></div>
        <div class="box"><span>监听端口</span><strong id="dPorts" style="font-size:12.5px">—</strong></div>
        <div class="box"><span>账户</span><strong id="dUser" style="font-size:12.5px">—</strong></div>
      </div>
      <p class="detail-exe" id="dExe">—</p>
      <p class="detail-exe" id="dCmd" hidden>—</p>
      <div class="trend-head">
        <h3>近 5 分钟走势</h3>
        <div class="legend">
          <span><i style="background:#6366f1"></i><span id="dLegendCpu">CPU 峰值 %</span></span>
          <span><i style="background:#0d9488"></i><span id="dLegendMem">内存 合计 MB</span></span>
        </div>
      </div>
      <canvas class="trend" id="detailTrend"></canvas>
      <table class="table">
        <thead><tr><th>PID</th><th>CPU</th><th>内存</th><th>线程</th><th>会话</th><th>启动于</th><th>端口</th></tr></thead>
        <tbody id="detailProcs"><tr><td colspan="7" class="empty">加载中…</td></tr></tbody>
      </table>`;
    state.detailBuilt = id;
  }

  async function openDetail(id, label) {
    state.detailName = id;
    $('detailTitle').textContent = label || id;
    state.detailBuilt = false;
    buildDetail(id);
    openModal($('detailModal'));
    await refreshDetail(true);
    clearInterval(state.detailTimer);
    state.detailTimer = setInterval(() => refreshDetail(false), 3000);
  }

  let detailPoints = [];
  let detailCpuIdx = 3;
  let detailMemIdx = 4;

  async function refreshDetail(initial) {
    const id = state.detailName;
    if (!id) return;
    try {
      const [detail, hist] = await Promise.all([
        api(withHost(`/api/service?key=${encodeURIComponent(id)}`)),
        api(withHost(`/api/history?key=${encodeURIComponent(id)}&limit=180`)),
      ]);
      const svc = detail.service;
      setText($('dCount'), svc.expected_instances > 0
        ? `${svc.count} / ${svc.expected_instances}` : String(svc.count));
      setText($('dCpuLabel'), `CPU（${svc.cpu_mode === 'sum' ? '合计' : '峰值'}，相对单核）`);
      setText($('dCpu'), fmtPct(cpuVal(svc)));
      setText($('dCpuSub'), (svc.count || 1) > 1
        ? `峰值 ${fmtPct(svc.cpu_max)} · 合计 ${fmtPct(svc.cpu)} · 平均 ${fmtPct(svc.cpu_avg)}`
        : '');
      setText($('dMemLabel'), `内存（${svc.mem_mode === 'sum' ? '合计' : '峰值'}）`);
      setText($('dMem'), fmtBytes(memVal(svc) * 1024 * 1024));
      setText($('dMemSub'), (svc.count || 1) > 1
        ? `峰值 ${fmtMem(svc.mem_max)} · 合计 ${fmtMem(svc.mem_mb)} · 平均 ${fmtMem(svc.mem_avg)}`
        : '');
      setText($('dThreads'), String(svc.threads));
      setText($('dPorts'), svc.ports.join(', ') || '—');
      setText($('dUser'), svc.username || '—');
      setText($('dExe'), `路径：${svc.artifact || svc.exe || '（无访问权限）'}`);
      $('detailTitle').title = svc.key || '';
      const cmdEl = $('dCmd');
      cmdEl.hidden = !svc.cmd;
      setText(cmdEl, svc.cmd ? `启动命令：${svc.cmd}` : '');

      const rows = detail.processes.map((p) => `
        <tr>
          <td>${p.pid}</td>
          <td>${(p.cpu || 0).toFixed(1)}%</td>
          <td>${(p.mem_mb || 0).toFixed(1)} MB</td>
          <td>${p.threads}</td>
          <td class="dim">${p.session == null ? '—' : p.session}</td>
          <td class="dim">${fmtStart(p.started)}</td>
          <td>${(p.ports || []).length ? p.ports.map((x) => `<span class="tag">${x}</span>`).join(' ') : '<span class="dim">—</span>'}</td>
        </tr>`).join('');
      $('detailProcs').innerHTML = rows || '<tr><td colspan="7" class="empty">进程已退出</td></tr>';

      detailPoints = hist.points || [];
      // 走势与阈值口径保持一致：max 模式画峰值，sum 模式画合计；
      // 旧 web 只返回 [ts, cpu, mem] 三列时，索引自动退回。
      const cols = detailPoints.length ? detailPoints[detailPoints.length - 1].length : 5;
      detailCpuIdx = Math.min(svc.cpu_mode === 'sum' ? 1 : 3, cols - 1);
      detailMemIdx = Math.min(svc.mem_mode === 'sum' ? 2 : 4, cols - 1);
      setText($('dLegendCpu'), svc.cpu_mode === 'sum' ? 'CPU 合计 %' : 'CPU 峰值 %');
      setText($('dLegendMem'), svc.mem_mode === 'sum' ? '内存 合计 MB' : '内存 峰值 MB');
      drawTrend();
    } catch (err) {
      if (initial) $('detailBody').innerHTML = `<p class="empty">加载失败：${esc(err.message)}</p>`;
    }
  }

  function drawTrend() {
    const canvas = $('detailTrend');
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    const p = palette();
    const pts = detailPoints;
    (ctx.font = '11px -apple-system, "Microsoft YaHei", sans-serif');
    (ctx.fillStyle = p.text);
    if (!pts || pts.length < 2) {
      ctx.textAlign = 'center';
      ctx.fillText('采样中，稍等几秒…', w / 2, h / 2);
      return;
    }
    const padL = 40;
    const padR = 46;
    const padT = 12;
    const padB = 20;
    const iw = Math.max(10, w - padL - padR);
    const ih = Math.max(10, h - padT - padB);
    const cpuMax = Math.max(10, Math.ceil(Math.max(...pts.map((x) => x[detailCpuIdx] || 0)) * 1.2));
    const memMax = Math.max(64, Math.ceil(Math.max(...pts.map((x) => x[detailMemIdx] || 0)) * 1.15));
    const t0 = pts[0][0];
    const t1 = pts[pts.length - 1][0];
    const span = Math.max(1, t1 - t0);
    const X = (t) => padL + ((t - t0) / span) * iw;
    const Ycpu = (v) => padT + ih - (v / cpuMax) * ih;
    const Ymem = (v) => padT + ih - (v / memMax) * ih;

    ctx.strokeStyle = p.grid;
    ctx.lineWidth = 1;
    ctx.textAlign = 'left';
    for (let i = 0; i <= 4; i += 1) {
      const y = padT + (ih / 4) * i;
      ctx.beginPath();
      ctx.moveTo(padL, y + 0.5);
      ctx.lineTo(padL + iw, y + 0.5);
      ctx.stroke();
      ctx.fillStyle = p.text;
      ctx.fillText(`${Math.round(cpuMax - (cpuMax / 4) * i)}%`, 4, y + 4);
      const memLabel = memMax - (memMax / 4) * i;
      ctx.textAlign = 'right';
      ctx.fillText(memLabel >= 1024 ? `${(memLabel / 1024).toFixed(1)}G` : `${Math.round(memLabel)}M`, w - 4, y + 4);
      ctx.textAlign = 'left';
    }

    // CPU 面积
    const grad = ctx.createLinearGradient(0, padT, 0, padT + ih);
    grad.addColorStop(0, hexA('#6366f1', 0.2));
    grad.addColorStop(1, hexA('#6366f1', 0));
    ctx.beginPath();
    ctx.moveTo(X(pts[0][0]), Ycpu(pts[0][detailCpuIdx] || 0));
    pts.forEach((pt) => ctx.lineTo(X(pt[0]), Ycpu(pt[detailCpuIdx] || 0)));
    ctx.lineTo(X(pts[pts.length - 1][0]), padT + ih);
    ctx.lineTo(X(pts[0][0]), padT + ih);
    ctx.closePath();
    ctx.fillStyle = grad;
    ctx.fill();

    // CPU 线
    ctx.beginPath();
    pts.forEach((pt, i) => (i
      ? ctx.lineTo(X(pt[0]), Ycpu(pt[detailCpuIdx] || 0))
      : ctx.moveTo(X(pt[0]), Ycpu(pt[detailCpuIdx] || 0))));
    ctx.strokeStyle = '#6366f1';
    ctx.lineWidth = 2;
    ctx.lineJoin = 'round';
    ctx.stroke();

    // 内存线
    ctx.beginPath();
    pts.forEach((pt, i) => (i
      ? ctx.lineTo(X(pt[0]), Ymem(pt[detailMemIdx] || 0))
      : ctx.moveTo(X(pt[0]), Ymem(pt[detailMemIdx] || 0))));
    ctx.strokeStyle = '#0d9488';
    ctx.lineWidth = 2;
    ctx.setLineDash([4, 3]);
    ctx.stroke();
    ctx.setLineDash([]);

    const last = pts[pts.length - 1];
    [[X(last[0]), Ycpu(last[detailCpuIdx] || 0), '#6366f1'],
      [X(last[0]), Ymem(last[detailMemIdx] || 0), '#0d9488']].forEach(([x, y, color]) => {
      ctx.beginPath();
      ctx.arc(x, y, 3, 0, Math.PI * 2);
      ctx.fillStyle = color;
      ctx.fill();
    });

    ctx.fillStyle = p.text;
    ctx.textAlign = 'left';
    ctx.fillText(fmtClock(t0), padL, h - 5);
    ctx.textAlign = 'right';
    ctx.fillText(fmtClock(t1), padL + iw, h - 5);
  }

  // ---------------------------------------------------------------- 静音
  function updateMuteUI() {
    const snap = state.snap;
    const muted = !!(snap && (snap.mute_until || 0) > Date.now() / 1000);
    const forever = muted && !!snap.mute_forever;
    const btn = $('muteBtn');
    btn.classList.toggle('active', muted);
    btn.classList.toggle('forever', forever);
    btn.querySelector('use').setAttribute('href', muted ? '#i-bell-off' : '#i-bell');
    btn.title = forever ? '永久静音中（M）'
      : muted ? `静音中，至 ${fmtClock(snap.mute_until)}（M）` : '静音告警（M）';
    // 未静音时「取消静音」没有意义，置灰避免误点
    const off = document.querySelector('#muteMenu button[data-mute="0"]');
    if (off) {
      off.disabled = !muted;
      off.textContent = muted ? '取消静音' : '当前未静音';
    }
    const always = document.querySelector('#muteMenu button[data-mute="forever"]');
    if (always) always.classList.toggle('on', forever);
    const title = document.querySelector('#muteMenu .menu-title');
    if (title) {
      title.textContent = forever ? '永久静音中'
        : muted ? `静音中，还剩 ${Math.max(1, Math.ceil(((snap.mute_until || 0) - Date.now() / 1000) / 60))} 分钟`
          : '静音告警';
    }
  }

  async function setMute(minutes, forever = false) {
    try {
      const body = forever ? { forever: true } : { minutes };
      const res = await api('/api/mute', { method: 'POST', body: JSON.stringify(body) });
      if (state.cfg) state.cfg.mute_until = res.mute_until;
      if (state.snap) {
        state.snap.mute_until = res.mute_until;
        state.snap.mute_forever = !!res.forever;
        // 取消静音的瞬间就把本帧告警恢复为正常色，不必等服务端下一帧
        state.snap.alerts.forEach((a) => { a.muted = !!res.muted; });
        state.alertSig = '';
        renderAlertBar(state.snap);
      }
      updateMuteUI();
      const n = Number(res.suppressed) || 0;
      showToast({
        level: 'ok',
        title: forever ? '已永久静音' : minutes ? `已静音 ${minutes} 分钟` : '已取消静音',
        message: forever
          ? '告警推送将一直关闭，直到你手动点「取消静音」'
          : minutes
            ? '期间不再推送告警，指标仍会继续采集'
            : (n ? `告警推送已恢复，静音期间曾有 ${n} 项告警被抑制` : '告警推送已恢复'),
        time: fmtClock(Date.now() / 1000),
      });
    } catch (err) {
      showToast({ level: 'warn', title: '操作失败', message: err.message, time: '' });
    }
  }

  // ---------------------------------------------------------------- 导出
  function csvCell(v) {
    const s = String(v == null ? '' : v);
    return /[",\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  }

  function exportCsv() {
    if (!state.snap) return;
    const list = filterServices(state.snap);
    const hostName = (state.snap.host && state.snap.host.name) || state.host || '';
    const head = ['主机', '服务名', '服务key', '实例数', 'CPU口径值(单核%)', 'CPU峰值(单核%)', 'CPU合计(单核%)', 'CPU均值(单核%)',
      '内存口径值(MB)', '内存峰值(MB)', '内存合计(MB)', '内存占比(%)', '线程数', '端口', '启动时间', '账户', '运行物', '监控中'];
    const lines = [head.join(',')];
    list.forEach((s) => {
      lines.push([
        hostName, svcLabel(s), s.key || s.name, s.count,
        // 口径值与告警判定同源；峰值/合计同时导出，方便事后判断是不是「多实例叠加」
        cpuVal(s), s.cpu_max, s.cpu, s.cpu_avg,
        memVal(s), s.mem_max, s.mem_mb, s.mem_percent, s.threads,
        (s.ports || []).join(' '), s.oldest_start ? new Date(s.oldest_start * 1000).toLocaleString('zh-CN') : '',
        s.username || '', s.artifact || s.exe || '', s.watched ? '是' : '否',
      ].map(csvCell).join(','));
    });
    const blob = new Blob([`\ufeff${lines.join('\r\n')}`], { type: 'text/csv;charset=utf-8' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    const d = new Date();
    const pad = (n) => String(n).padStart(2, '0');
    a.download = `pulse-services-${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}-${pad(d.getHours())}${pad(d.getMinutes())}.csv`;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 3000);
  }

  // ---------------------------------------------------------------- 弹窗
  const openModal = (el) => el.classList.remove('hidden');
  function closeModal(el) {
    el.classList.add('hidden');
    if (el.id === 'detailModal') {
      clearInterval(state.detailTimer);
      state.detailName = null;
      state.detailBuilt = false;
    }
  }

  // ---------------------------------------------------------------- 绑定
  function bindUi() {
    document.querySelectorAll('.tab').forEach((btn) => {
      btn.addEventListener('click', () => {
        document.querySelectorAll('.tab').forEach((b) => b.classList.remove('active'));
        btn.classList.add('active');
        $('tabServices').classList.toggle('hidden', btn.dataset.tab !== 'services');
        $('tabEvents').classList.toggle('hidden', btn.dataset.tab !== 'events');
      });
    });

    $('svcBody').addEventListener('click', (ev) => {
      // 组头整行可点：收起/展开这条业务线
      const groupTr = ev.target.closest('tr.group-row');
      if (groupTr) {
        toggleGroup(groupTr.dataset.group);
        return;
      }
      const btn = ev.target.closest('button[data-act]');
      if (!btn) return;
      const tr = btn.closest('tr');
      const key = tr && tr.dataset.key;
      if (!key) return;
      const label = tr.querySelector('.nm') ? tr.querySelector('.nm').textContent : key;
      if (btn.dataset.act === 'expand') toggleExpand(key);
      else if (btn.dataset.act === 'detail') openDetail(key, label);
      else toggleWatch(key);
    });

    document.querySelectorAll('th.sortable').forEach((th) => {
      th.classList.toggle('sorted', th.dataset.sort === state.sort);
      th.classList.toggle('asc', th.dataset.sort === state.sort && state.dir === 1);
      th.addEventListener('click', () => {
        const key = th.dataset.sort;
        if (state.sort === key) state.dir = -state.dir;
        else { state.sort = key; state.dir = key === 'name' ? 1 : -1; }
        store.set('sort', state.sort);
        store.set('dir', state.dir);
        document.querySelectorAll('th.sortable').forEach((x) => x.classList.remove('sorted', 'asc'));
        th.classList.add('sorted');
        if (state.dir === 1) th.classList.add('asc');
        resetOrder();
        if (state.snap) updateTable(state.snap);
      });
    });

    $('searchInput').addEventListener('input', (e) => {
      state.q = e.target.value;
      resetOrder();
      if (state.snap) updateTable(state.snap);
    });
    $('showSystem').addEventListener('change', (e) => {
      state.showSystem = e.target.checked;
      resetOrder();
      if (state.snap) updateTable(state.snap);
    });
    $('onlyWatched').addEventListener('change', (e) => {
      state.onlyWatched = e.target.checked;
      store.set('onlyWatched', state.onlyWatched);
      resetOrder();
      if (state.snap) updateTable(state.snap);
    });
    $('onlyPorts').addEventListener('change', (e) => {
      state.onlyPorts = e.target.checked;
      store.set('onlyPorts', state.onlyPorts);
      resetOrder();
      if (state.snap) updateTable(state.snap);
    });
    $('groupToggle').addEventListener('change', (e) => setGrouping(e.target.checked));
    $('exportBtn').addEventListener('click', exportCsv);
    $('hostSel').addEventListener('change', (e) => switchHost(e.target.value));

    $('themeBtn').addEventListener('click', toggleTheme);
    $('settingsBtn').addEventListener('click', async () => {
      try {
        fillSettings(await loadConfig());
        openModal($('settingsModal'));
      } catch (err) {
        showToast({ level: 'warn', title: '读取配置失败', message: err.message, time: '' });
      }
    });
    $('saveSettings').addEventListener('click', saveSettings);
    $('watchRuleAdd').addEventListener('click', addWatchRule);
    $('watchRuleInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') addWatchRule();
    });
    $('groupAdd').addEventListener('click', addGroup);
    $('groupNameInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { e.preventDefault(); addGroup(); }
    });
    $('groupMatchInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { e.preventDefault(); addGroup(); }
    });
    $('groupList').addEventListener('input', updateGroupPreview);

    $('muteBtn').addEventListener('click', (e) => {
      e.stopPropagation();
      $('muteMenu').classList.toggle('hidden');
    });
    $('muteMenu').addEventListener('click', (e) => {
      const btn = e.target.closest('button[data-mute]');
      if (!btn || btn.disabled) return;
      $('muteMenu').classList.add('hidden');
      const val = btn.dataset.mute;
      if (val === 'forever') setMute(0, true);
      else setMute(Number(val));
    });
    document.addEventListener('click', (e) => {
      if (!e.target.closest('.mute-wrap')) $('muteMenu').classList.add('hidden');
    });

    document.querySelectorAll('[data-close]').forEach((btn) => {
      btn.addEventListener('click', () => closeModal(btn.closest('.modal')));
    });
    document.querySelectorAll('.modal').forEach((m) => {
      m.addEventListener('click', (e) => { if (e.target === m) closeModal(m); });
    });

    document.addEventListener('keydown', (e) => {
      const tag = (document.activeElement && document.activeElement.tagName) || '';
      const typing = /^(INPUT|SELECT|TEXTAREA)$/.test(tag);
      if (e.key === 'Escape') {
        document.querySelectorAll('.modal:not(.hidden)').forEach(closeModal);
        $('muteMenu').classList.add('hidden');
        if (typing) document.activeElement.blur();
        return;
      }
      if (typing) return;
      if (e.key === '/') { e.preventDefault(); $('searchInput').focus(); }
      else if (e.key === 't' || e.key === 'T') toggleTheme();
      else if (e.key === 'm' || e.key === 'M') $('muteMenu').classList.toggle('hidden');
      else if (e.key === 'r' || e.key === 'R') { scheduleRefresh(); }
    });
  }

  // ---------------------------------------------------------------- 连接
  function setConn(ok, text) {
    const pill = $('connPill');
    pill.classList.toggle('on', ok);
    pill.classList.toggle('off', !ok);
    setText($('connText'), text);
  }

  let refreshing = false;
  async function scheduleRefresh() {
    if (refreshing) return;
    refreshing = true;
    try {
      const snap = await api(withHost('/api/snapshot'));
      render(snap);
    } catch (_) { /* 采集器可能还没出第一份数据 */ }
    finally { refreshing = false; }
  }

  async function seedHistory() {
    try {
      const h = await api(withHost('/api/history?name=__system__&limit=90'));
      if (!h.points || h.points.length < 2) return;
      state.hist.cpu = h.points.map((p) => p[1]);
      state.hist.mem = h.points.map((p) => p[2]);
      state.hist.net = h.points.map((p) => p[3]);
      drawAllSparks();
    } catch (_) { /* ignore */ }
  }

  async function start() {
    const saved = store.get('theme', null);
    applyTheme(saved || (window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'));
    bindUi();
    $('onlyWatched').checked = !!state.onlyWatched;
    $('onlyPorts').checked = !!state.onlyPorts;
    $('groupToggle').checked = !!state.groupOn;

    try {
      const cfg = await loadConfig();
      state.showSystem = !cfg.hide_system;
      $('showSystem').checked = state.showSystem;
      if (cfg.notify_browser && 'Notification' in window && Notification.permission === 'default') {
        // 不主动弹权限框，等用户在设置里勾选后再申请
      }
    } catch (err) {
      console.warn('读取配置失败', err);
    }

    // 先拿主机清单：恢复上次查看的机器；那台机器已下线就退回在线的一台
    try {
      const hl = await api('/api/hosts');
      renderHosts(hl.hosts, hl.active);
    } catch (_) { /* 还没有任何采集器推送 */ }

    await scheduleRefresh();
    seedHistory();

    if (!('EventSource' in window)) {
      setConn(false, '轮询模式');
      setInterval(scheduleRefresh, 2000);
      return;
    }
    const es = new EventSource(apiUrl('/api/stream'));
    es.onopen = () => setConn(true, '实时连接');
    es.onmessage = (ev) => {
      let snap;
      try { snap = JSON.parse(ev.data); } catch (err) { console.error(err); return; }
      const name = (snap.host && snap.host.name) || '';
      // 主机列表要跟着所有帧走（含没在看的机器，用来标「离线 / N 告警」）
      renderHosts(snap.hosts, name);
      if (state.host && name && name !== state.host) {
        // 别的机器：不动主视图，但告警照样弹 —— 多机监控不能只看当前这台
        handleEvents(snap);
        return;
      }
      render(snap);
    };
    es.onerror = () => {
      setConn(false, '重连中');
      if (!state.snap) scheduleRefresh();
    };
  }

  // 脚本可能在 DOM 就绪后才加载（缓存/延迟注入），两种入口都要覆盖
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start, { once: true });
  } else {
    start();
  }
})();
