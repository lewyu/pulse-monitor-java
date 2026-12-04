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
    // 设置面板里实例候选的刷新时间（面板常开，快照在变）
    candAt: 0,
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
    // 告警记录：级别筛选 / 搜索 / 合并重复（持久化），展开集合与渲染签名只在内存里
    ev: {
      lvl: store.get('evLvl', 'all'),
      q: '',
      merge: store.get('evMerge', true),
      sig: '',
      top: 0,
      open: new Set(),
      map: new Map(),
    },
    // 每个主机的告警事件游标（事件 id 在每台机器上各自从 1 开始）
    seen: {},
    // net = 下行（recv），netUp = 上行（sent）；两条线各画各的，长度始终一致
    hist: { cpu: [], mem: [], net: [], netUp: [] },
    detailName: null,
    detailHost: null,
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

  // svc:<服务key>@<instId>:<字段> —— 实例级告警。
  // 实例身份一定是 "port:<端口>"，所以直接找 '@port:' 切分，
  // 比找 '@' 稳（jar 路径里偶尔会有 @，比如 app@2.0.jar）
  function parseInstAlert(key) {
    const k = key || '';
    if (!k.startsWith('svc:')) return null;
    const at = k.indexOf('@port:');
    if (at < 5) return null;
    const rest = k.slice(at + 1);
    const colon = rest.lastIndexOf(':');
    if (colon <= 0) return null;
    const field = rest.slice(colon + 1);
    if (field !== 'cpu' && field !== 'mem_mb' && field !== 'backlog') return null;
    return { id: k.slice(4, at), instId: rest.slice(0, colon), field };
  }

  /** 当前快照里所有实例级告警：Map<服务key, Map<instId, Set<字段>>> */
  function instAlertMap(snap) {
    const out = new Map();
    ((snap && snap.alerts) || []).forEach((a) => {
      const p = parseInstAlert(localAlertKey(snap, a.key));
      if (!p) return;
      let byInst = out.get(p.id);
      if (!byInst) { byInst = new Map(); out.set(p.id, byInst); }
      let fields = byInst.get(p.instId);
      if (!fields) { fields = new Set(); byInst.set(p.instId, fields); }
      fields.add(p.field);
    });
    return out;
  }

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

  /** 读主题里的颜色变量：曲线和卡片图标用同一个值，改了 --ok / --accent 两边一起变。 */
  const cssColor = (name, fallback) => {
    const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
    return v || fallback;
  };

  const palette = () => {
    const dark = document.documentElement.dataset.theme === 'dark';
    return {
      cpu: dark ? '#818cf8' : '#6366f1',
      mem: dark ? '#2dd4bf' : '#0d9488',
      // 网络两条线跟着卡片上的 ↓ / ↑ 图标走：↓ 用 --ok，↑ 用 --accent
      netDown: cssColor('--ok', dark ? '#34d399' : '#0f9d63'),
      netUp: cssColor('--accent', dark ? '#818cf8' : '#4f46e5'),
      grid: dark ? 'rgba(255,255,255,.07)' : 'rgba(16,24,40,.07)',
      text: dark ? '#75819a' : '#8a94a8',
      axis: dark ? 'rgba(255,255,255,.12)' : 'rgba(16,24,40,.1)',
    };
  };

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

  /**
   * 迷你折线。extra 是可选第二条线 { data, color }：共用同一条纵轴，
   * 只给第一条铺渐变面积，第二条只描线，避免两层半透明叠在一起发浑。
   */
  function drawSpark(canvas, data, color, forceMax, extra) {
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    if (!data || data.length < 2) return;
    const p = palette();
    const extraData = extra && extra.data && extra.data.length > 1 ? extra.data : null;
    const peak = extraData ? Math.max(...data, ...extraData) : Math.max(...data);
    const maxV = forceMax || Math.max(10, peak) * 1.2;
    const pad = 2;
    const xOf = (i, len) => pad + (i * (w - pad * 2)) / (len - 1);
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

    if (extraData) {
      ctx.beginPath();
      extraData.forEach((v, i) => {
        const px = xOf(i, extraData.length);
        const py = y(v);
        if (i === 0) ctx.moveTo(px, py); else ctx.lineTo(px, py);
      });
      ctx.strokeStyle = extra.color;
      ctx.lineWidth = 1.6;
      ctx.stroke();
      ctx.beginPath();
      ctx.arc(xOf(extraData.length - 1, extraData.length), y(extraData[extraData.length - 1]), 2.2, 0, Math.PI * 2);
      ctx.fillStyle = extra.color;
      ctx.fill();
    }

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
    drawSpark($('sparkNet'), state.hist.net, p.netDown, 0, { data: state.hist.netUp, color: p.netUp });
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
    state.hist.netUp.push(sys.net.sent_rate / 1024);
    ['cpu', 'mem', 'net', 'netUp'].forEach((k) => { if (state.hist[k].length > 90) state.hist[k].shift(); });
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
      const k = a.key || '';
      // 单位跟着告警类型走：以前只区分 mem，端口积压（连接数）会被显示成 500%
      const isMem = k.includes(':mem');
      const isBl = k.includes(':backlog');
      const isGone = k.includes(':gone');
      const isCnt = k.endsWith(':count') || k.endsWith(':portcount');
      const fmt = (v) => {
        const n = Math.round(v);
        if (isMem) return `${n} MB`;
        if (isBl || isCnt) return `${n} 个`;
        if (isGone) return `${n}s`;
        return `${n}%`;
      };
      chips.push(`<span class="chip ${a.level} ${muted ? 'muted' : ''}" title="${esc(a.message)}">
        <b>${esc(a.title)}</b> ${esc(fmt(a.value))} / ${esc(fmt(a.threshold))}</span>`);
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

  function updateRow(ref, s, maxMem, alertKeys, portGoneIds, instAlert, pgIdx) {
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

    // 端口标签带上 backlog：数值来自服务行的 port_stats，不额外请求
    const blMap = {};
    (s.port_stats || []).forEach((st) => { blMap[st.port] = st.backlog || 0; });
    // 被「监控端口」选中、或属于某个「端口分组」的端口要突出显示，
    // 并且优先占据前三个位置 —— 否则端口多的时候高亮会被 +N 折叠掉
    const watchPorts = new Set((s.watch_ports || []).map(Number));
    const flagOf = (p) => (watchPorts.has(Number(p)) ? 2 : 0)
      + (pgIdx && pgIdx.has(Number(p)) ? 1 : 0);
    const shownPorts = s.ports
      .map((p, i) => ({ p, i, f: flagOf(p) }))
      .sort((a, b) => (b.f - a.f) || (a.i - b.i))
      .slice(0, 3)
      .map((o) => o.p);
    const flags = shownPorts.map((p) => (watchPorts.has(Number(p)) ? 'w' : '')
      + (pgIdx && pgIdx.has(Number(p)) ? 'g' : '')).join('.');
    const portKey = `${shownPorts.join(',')}|${s.ports.length}`
      + `|${shownPorts.map((p) => blMap[p] || 0).join(',')}|${flags}`;
    if (c.portKey !== portKey) {
      c.portKey = portKey;
      ref.tags.innerHTML = s.ports.length
        ? shownPorts.map((x) => tablePortHtml(x, watchPorts, pgIdx, blMap)).join('')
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
      || alertKeys.has(`svc:${id}:count`) || alertKeys.has(`svc:${id}:backlog`)
      || alertKeys.has(`svc:${id}:portcount`)
      || portGoneIds.has(id)
      || (instAlert && instAlert.has(id));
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
      // 快照里已经带了实例（按端口聚合）：直接用，不必每 1.8 秒回连采集器的 /detail。
      // 只有快照没有实例（无端口服务 / 老采集器）时才回落到 /api/service。
      const svc = state.snap && (state.snap.services || []).find((x) => svcKey(x) === key);
      const snapInst = svc && Array.isArray(svc.instances) ? svc.instances : null;
      let rows;
      let fromSnap = false;
      if (snapInst && snapInst.length) {
        fromSnap = true;
        rows = snapInst.map((i) => ({
          id: i.id, pid: (i.pids || []).join(','), cpu: i.cpu, mem_mb: i.mem_mb,
          threads: i.threads, ports: i.ports || [], backlog: i.backlog || 0,
          shared: !!i.shared, thr: i.thresholds || null,
          own: !!i.own, backlogOwn: !!i.backlog_own,
          started: svc.oldest_start, cmd: '',
        }));
      } else {
        const detail = await api(withHost(`/api/service?key=${encodeURIComponent(key)}`));
        if (detail.process_error) throw new Error(detail.process_error);
        rows = detail.processes || [];
      }
      if (!ref.instTr) return; // 拉取途中被收起了
      rows = rows.slice().sort((a, b) => (b.cpu || 0) - (a.cpu || 0));
      // 实例级告警：只标注命中的那一格，别整行红（一行红说不清是 CPU 还是积压）
      const instA = instAlertMap(state.snap).get(key) || new Map();
      // 端口高亮口径和服务行一致：监控端口（该服务自己的白名单）+ 全局端口分组
      const instWatch = new Set(((svc && svc.watch_ports) || []).map(Number));
      const instPg = portGroupIndex(state.snap);
      const body = rows.length ? rows.map((p) => {
        const fields = instA.get(p.id) || new Set();
        const bl = p.backlog || 0;
        const blTh = p.thr && p.thr.backlog ? p.thr.backlog : 0;
        // 有实例级积压告警时以引擎为准；没有就按生效阈值预判（和服务级积压同口径）
        const blWarn = fields.has('backlog') || (blTh > 0 && bl > blTh);
        const blCls = blWarn ? ' class="warn"' : '';
        const cpuCls = fields.has('cpu') ? ' class="warn"' : '';
        const memCls = fields.has('mem_mb') ? ' class="warn"' : '';
        const portTxt = (p.ports || []).length
          ? p.ports.map((x) => tablePortHtml(x, instWatch, instPg, null)).join(' ')
          : '<span class="dim">—</span>';
        const watchTxt = p.own
          ? '<span class="dim tag-own" title="已配置实例级阈值：设置 → 监控名单 → 该服务">已监控</span>'
          : '';
        return `
        <tr${fields.size ? ' class="alerting"' : ''}>
          <td>${portTxt}${p.shared ? ' <span class="dim" title="多个进程共享同一端口，本行 CPU/内存为合计">共享</span>' : ''}${watchTxt}</td>
          <td${cpuCls}>${(p.cpu || 0).toFixed(1)}%</td>
          <td${memCls}>${fmtMem(p.mem_mb || 0)}</td>
          <td>${p.threads}</td>
          <td class="mono dim">${esc(String(p.pid || '—'))}</td>
          <td${blCls}>${bl || '<span class="dim">0</span>'}</td>
          <td class="dim">${p.started ? fmtStart(p.started) : '—'}</td>
          <td class="dim ell" title="${esc(p.cmd || '')}">${p.cmd ? esc(p.cmd) : '—'}</td>
        </tr>`;
      }).join('') : '<tr><td colspan="8" class="dim">没有实例明细</td></tr>';
      const instTotal = svc && svc.inst_count ? svc.inst_count : rows.length;
      const procTotal = svc && svc.count ? svc.count : rows.length;
      // 「实例」是进程数，「端口实例」才是有稳定身份的实例：无端口的 worker / 渲染进程
      // 只算进程，不进端口身份体系，两个数字必须分开说清楚
      const head = instTotal === procTotal
        ? `${instTotal} 个实例`
        : `${instTotal} 个端口实例 · 共 ${procTotal} 个进程`;
      const more = fromSnap && instTotal > rows.length
        ? ` · 仅显示 CPU 前 ${rows.length} 个` : '';
      const src = fromSnap ? '' : ' · 来自采集器明细';
      ref.instTr.firstElementChild.innerHTML = `
        <div class="inst-head">实例明细 <span class="dim">${head} · 按 CPU 倒序${more}${src}</span></div>
        <table class="inst-table">
          <thead><tr><th>端口</th><th>CPU</th><th>内存</th><th>线程</th><th>PID</th><th>Backlog</th><th>启动时间</th><th>启动命令</th></tr></thead>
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

  /**
   * 折叠视图能用的组名：端口分组在前、业务线在后，与服务端 groupOf() 的优先级一致；
   * 同名只留一个（两边同名在视图里本来就是同一组）。
   */
  function groupNameList(snap) {
    const out = [];
    const push = (g) => {
      const n = g && g.name;
      if (n && !out.includes(n)) out.push(n);
    };
    ((snap && snap.port_groups) || []).forEach(push);
    ((snap && snap.groups) || []).forEach(push);
    return out;
  }

  /** 折叠开关是否可用：看 groups 或 port_groups 任一有配置，缺一个就置灰会让另一侧白配 */
  function hasAnyGroup(snap) {
    return groupNameList(snap).length > 0;
  }

  /** 端口分组索引：port → 第一个包含它的分组名（服务端同样按配置顺序、第一条生效） */
  function portGroupIndex(snap) {
    const idx = new Map();
    ((snap && snap.port_groups) || []).forEach((g) => {
      (g.ports || []).forEach((p) => {
        const n = Number(p);
        if (n > 0 && !idx.has(n)) idx.set(n, g.name || '端口分组');
      });
    });
    return idx;
  }

  /**
   * 端口标签：实心 = 已纳入「监控端口」，虚线圈 = 属于某个「端口分组」。
   * 传了 blMap 就把 backlog 挂成小字（服务行用；实例行有单独一列，不传）。
   */
  function tablePortHtml(port, watchSet, pgIdx, blMap) {
    const n = Number(port);
    const b = blMap ? (blMap[port] || 0) : 0;
    const cls = ['tag'];
    const tips = [];
    if (watchSet && watchSet.has(n)) {
      cls.push('pv-watch');
      tips.push('已纳入监控端口');
    }
    const g = pgIdx && pgIdx.get(n);
    if (g) {
      cls.push('pv-group');
      tips.push('端口分组：' + g);
    }
    if (b) {
      tips.push('backlog ' + b + '：已完成握手但还没被 accept');
    }
    return `<span class="${cls.join(' ')}"${tips.length ? ` title="${esc(tips.join('；'))}"` : ''}>`
      + `${port}${b ? `<i class="bl">${b}</i>` : ''}</span>`;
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
    // svc:<id>:port:<port>:gone → 该服务本轮有端口消失告警
    const portGoneIds = new Set();
    alertKeys.forEach((k) => {
      const i = k.indexOf(':port:');
      if (i > 0) portGoneIds.add(k.slice(4, i));
    });
    // 实例级告警（@port:xxxx:字段）→ 服务行要跟着红，实例子表要红到具体单元格
    const instAlert = instAlertMap(snap);

    // 没配任何分组时把开关置灰，而不是让它点了没反应
    const allGroups = groupNameList(snap);
    const hasGroups = allGroups.length > 0;
    const gt = $('groupToggle');
    const gtState = hasGroups ? '1' : '0';
    if (gt.dataset.ready !== gtState) {
      gt.dataset.ready = gtState;
      gt.disabled = !hasGroups;
      gt.title = hasGroups ? '按 config.json 的 groups / port_groups 折叠分组'
        : '未配置分组（config.json 的 groups 或 port_groups）';
    }

    const pgIdx = portGroupIndex(snap);
    list.forEach((s) => {
      const id = svcKey(s);
      keep.add(id);
      const ref = ensureRow(id);
      updateRow(ref, s, maxMem, alertKeys, portGoneIds, instAlert, pgIdx);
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

    const grouping = state.groupOn && hasGroups;
    let buckets = null;
    let groupNames = [];
    if (grouping) {
      buckets = new Map();
      list.forEach((s) => {
        const g = s.group || UNGROUPED;
        if (!buckets.has(g)) buckets.set(g, []);
        buckets.get(g).push(s);
      });
      // 配置里的顺序优先（端口分组在前），未分组永远排最后
      groupNames = allGroups.filter((n) => buckets.has(n));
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
  //
  // 下拉里的一行：离线必须带上「多久没数据」，告警数标「离线前」——那是该机最后
  // 一次上报时的值，不是实时值（服务端用接收时间判存活，见 Hub.hostsInfo）。
  function hostLabel(h) {
    const flags = [];
    if (h.online === false) {
      flags.push('离线');
      const age = Number(h.age) || 0;
      if (age >= 60) flags.push(`${Math.round(age / 60)} 分钟无数据`);
      else if (age >= 5) flags.push(`${Math.round(age)} 秒无数据`);
    }
    const n = h.alerts || 0;
    if (n) flags.push(h.alerts_stale ? `${n} 告警·离线前` : `${n} 告警`);
    return `${esc(h.name)}${flags.length ? `（${flags.join(' · ')}）` : ''}`;
  }

  function renderHosts(list, current) {
    if (!Array.isArray(list) || !list.length) return;
    state.hosts = list;
    const names = list.map((h) => h.name).filter(Boolean);
    if (!names.length) return;

    // 上次选的主机可能已经下线/改名：退回这一帧的主机，再退回列表第一个
    let needRefresh = false;
    if (!state.host || !names.includes(state.host)) {
      const pick = names.includes(current) ? current : names[0];
      if (pick && pick !== state.host) {
        state.host = pick;
        store.set('host', pick);
        // 这一帧不是选中机器的数据，下拉先画对，再去重新拉视图
        needRefresh = pick !== current;
      }
    }

    const sel = $('hostSel');
    const labels = list.map((h) => hostLabel(h));
    const sig = labels.join('|') + '#' + state.host;
    if (sel.dataset.sig !== sig) {
      sel.dataset.sig = sig;
      sel.innerHTML = list.map((h, i) =>
        `<option value="${esc(h.name)}"${h.name === state.host ? ' selected' : ''}>${labels[i]}</option>`
      ).join('');
    }
    const wrap = $('hostPickWrap');
    wrap.classList.toggle('hide', names.length <= 1);
    const me = list.find((h) => h.name === state.host);
    wrap.classList.toggle('offline', !!me && me.online === false);
    wrap.title = me
      ? `${me.name} · ${me.online === false ? '已离线' : '在线'} · ${me.services || 0} 个服务`
        + `${me.age >= 2 ? ` · ${Math.round(me.age)} 秒前收到数据` : ''}`
        + `${me.alerts_stale ? ` · ${me.alerts} 条离线前告警` : ''}`
      : '切换要查看的机器';

    // 标题上的告警数是「所有主机合计」，切到别的机器也不会把别的机器的告警漏掉
    const total = list.reduce((n, h) => n + (h.alerts || 0), 0);
    document.title = `${total ? `(${total}) ` : ''}Pulse · 服务监控`;

    if (needRefresh) {
      scheduleRefresh();
      seedHistory();
    }
  }

  // 没有 SSE 帧时（采集器全停、或标签页被挂起后恢复）下拉自己也会老：
  // 否则最后一帧永远停在「在线」，看起来像机器还活着。
  async function refreshHosts() {
    try {
      const hl = await api('/api/hosts');
      renderHosts(hl.hosts, hl.active);
    } catch (_) { /* 采集器可能还没出第一份数据 */ }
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
    const label = text || '正在切换主机…';
    const placeholder = tbody.querySelector('.placeholder');
    if (placeholder) {
      // 连续切主机时沿用旧占位行，但文案必须跟着当前目标改
      placeholder.firstElementChild.textContent = label;
    } else {
      const tr = document.createElement('tr');
      tr.className = 'placeholder';
      tr.innerHTML = `<td colspan="8" class="empty">${esc(label)}</td>`;
      tbody.appendChild(tr);
    }
  }

  async function switchHost(name) {
    if (!name || name === state.host) return;
    state.host = name;
    store.set('host', name);
    state.snap = null;
    state.alertSig = '';
    // 事件 id、告警状态都是按主机独立编号的，切机器后必须重置，否则会用上一台的游标
    state.ev.sig = '';
    state.ev.top = 0;
    state.ev.open.clear();
    state.hist = { cpu: [], mem: [], net: [] };
    closeModal($('detailModal'));
    clearTable(`正在切换到 ${name}…`);
    drawAllSparks();
    setText($('hostLine'), `${name} · 读取中…`);
    await scheduleRefresh();
    seedHistory();
  }

  // ---------------------------------------------------------------- 告警记录
  // 三件事：级别筛选（带各档计数）、关键词搜索、相邻重复合并。
  // 同一服务持续超标时会按 cooldown 反复推送，40 条的窗口很快被同一条占满；
  // 默认把「同 key 连续」的记录并成一行，标 ×N 与时间范围，展开看单条明细。
  const EV_LABEL = { critical: '严重', warn: '警告', info: '提示', ok: '恢复' };
  const EV_FILTER = { critical: 'critical', warn: 'warn', info: 'info', ok: 'info' };

  /** 告警 key → 服务 key（svc:systemd:nginx.service:cpu → systemd:nginx.service）。取不到返回空。 */
  function evSvcKey(key) {
    let k = String(key || '');
    const bar = k.indexOf('|');            // 多主机时 key 前缀是 <host>|
    if (bar >= 0) k = k.slice(bar + 1);
    if (k.startsWith('life:')) return k.slice(5);
    if (!k.startsWith('svc:')) return '';
    return k.slice(4)
      .replace(/@port:\d+:(?:cpu|mem|backlog)$/, '')
      .replace(/:port:\d+:gone$/, '')
      .replace(/:(?:cpu|mem|backlog|count|portcount)$/, '');
  }

  /** 标题 + 正文：message 一般以「标题：」开头，去掉重复的那一段，只留数值描述 */
  function evBody(e) {
    const title = e.title || '';
    let msg = e.message || '';
    if (title && msg.startsWith(title)) {
      msg = msg.slice(title.length).replace(/^[：:]\s*/, '');
    }
    return { title: title || msg, msg };
  }

  function evClock(ts) {
    const d = new Date((ts || 0) * 1000);
    const pad = (n) => String(n).padStart(2, '0');
    return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  function evDay(ts) {
    const d = new Date((ts || 0) * 1000);
    const today = new Date();
    const start = (x) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
    const diff = Math.round((start(today) - start(d)) / 86400000);
    const pad = (n) => String(n).padStart(2, '0');
    return {
      key: `${d.getFullYear()}-${d.getMonth()}-${d.getDate()}`,
      label: diff === 0 ? '今天' : diff === 1 ? '昨天'
        : `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`,
    };
  }

  function evVisible(events) {
    const q = state.ev.q.trim().toLowerCase();
    return events.filter((e) => {
      if (state.ev.lvl !== 'all' && (EV_FILTER[e.level] || 'info') !== state.ev.lvl) return false;
      if (!q) return true;
      return `${e.title || ''} ${e.message || ''} ${e.key || ''}`.toLowerCase().includes(q);
    });
  }

  /**
   * 把事件折成「一次故障一行」。
   *
   * <p>不能只合并相邻同 key：5 个服务同时告警时，同一条的重复推送中间隔着别人的记录，
   * 相邻判断会一条都并不掉。这里按 key 记忆上一次出现，10 分钟内继续上报就并进同一行；
   * 恢复（ok）单独成行并把这次故障「收口」，否则合并后的行会变成绿色的「已恢复」，
   * 把期间的真实告警盖掉。
   */
  const EV_MERGE_GAP = 10 * 60;

  function evRuns(list) {
    const open = new Map();
    const runs = [];
    list.forEach((e) => {
      const cls = e.level === 'ok' ? 'ok' : 'alert';
      const k = `${e.key}|${cls}`;
      const last = open.get(k);
      if (state.ev.merge && last && (e.ts - last.last.ts) <= EV_MERGE_GAP) {
        last.items.push(e);
        last.last = e;
        if (e.level === 'critical') last.level = 'critical';  // 期间升级过就按最高级显示
        return;
      }
      const run = { gid: `${e.key}#${e.id}`, key: e.key, level: e.level, first: e, last: e, items: [e] };
      runs.push(run);
      open.set(k, run);
    });
    // 按「最近一次发生」倒序：正在持续的故障永远在最上面
    return runs.sort((a, b) => (b.last.ts || 0) - (a.last.ts || 0));
  }

  function evDetailHtml(run) {
    const n = run.items.length;
    const e = run.last;
    const svc = evSvcKey(run.key);
    const hasSvc = !!(state.snap && (state.snap.services || []).some((s) => (s.key || s.name) === svc));
    const span = n > 1
      ? `${evClock(run.first.ts)} → ${evClock(run.last.ts)}（共 ${n} 次）`
      : `${new Date((e.ts || 0) * 1000).toLocaleString('zh-CN')}`;
    // 端口消失 / 进程变动这类事件阈值是 0，显示「0 / 阈值 0」只会让人困惑
    const meter = e.threshold > 0
      ? `<dt>数值</dt><dd>${esc(String(e.value == null ? '—' : e.value))} / 阈值 ${esc(String(e.threshold))}</dd>`
      : '';
    return `
      <li class="ev-detail" data-for="${esc(run.gid)}">
        <dl class="ev-kv">
          <dt>时间</dt><dd>${esc(span)}</dd>
          <dt>级别</dt><dd>${esc(EV_LABEL[run.level] || '提示')}${e.muted ? '（静音期，未推送）' : ''}</dd>
          ${meter}
          <dt>主机</dt><dd>${esc(e.host || '—')}</dd>
          <dt>Key</dt><dd><code>${esc(run.key)}</code></dd>
        </dl>
        ${hasSvc ? `<button class="btn ghost sm" data-goto="${esc(svc)}">在服务列表中查看</button>` : ''}
      </li>`;
  }

  function syncEvFilter() {
    document.querySelectorAll('#evFilter button')
      .forEach((b) => b.classList.toggle('on', b.dataset.lvl === state.ev.lvl));
  }

  /** 页签切换：告警记录有自己的工具条，服务列表那排过滤项要让位 */
  function setTab(name) {
    document.querySelectorAll('.tab')
      .forEach((b) => b.classList.toggle('active', b.dataset.tab === name));
    $('tabServices').classList.toggle('hidden', name !== 'services');
    $('tabEvents').classList.toggle('hidden', name !== 'events');
    const panel = $('tabEvents').closest('.panel');
    if (panel) panel.classList.toggle('ev-mode', name === 'events');
    if (name === 'events') {
      $('eventCount').classList.remove('hot');
      renderEvents(true);   // 停在这一页时也按最新一帧重算（可能刚切过主机）
    }
  }

  function renderEvents(force) {
    const snap = state.snap || {};
    const limit = Math.max(1, Number(snap.event_limit) || 200);
    const events = (snap.events || []).slice(-limit);
    const list = $('eventList');
    if (!list) return;
    setText($('evWindow'), `每台主机保留最近 ${limit} 条 · 重启后清空`);

    // 计数按当前保留窗口的全量算：切筛选时数字不跟着变，才知道还剩多少
    const counts = { all: events.length, critical: 0, warn: 0, info: 0 };
    events.forEach((e) => { counts[EV_FILTER[e.level] || 'info'] += 1; });
    setText($('evNall'), String(counts.all));
    setText($('evNcritical'), String(counts.critical));
    setText($('evNwarn'), String(counts.warn));
    setText($('evNinfo'), String(counts.info));
    setText($('eventCount'), String(counts.all));
    const newest = events[events.length - 1];
    setText($('evNote'), newest ? `最近 ${fmtClock(newest.ts)}` : '—');

    // 有新记录但用户不在这个页签：徽标变红，切过去再看
    const top = newest ? newest.id : 0;
    if (state.ev.top && top > state.ev.top && $('tabEvents').classList.contains('hidden')) {
      $('eventCount').classList.add('hot');
    }
    state.ev.top = top;

    const sig = `${counts.all}:${top}:${state.ev.lvl}:${state.ev.merge ? 1 : 0}:${state.ev.q}`;
    if (!force && sig === state.ev.sig) return;
    state.ev.sig = sig;

    if (!events.length) {
      list.innerHTML = '<li class="empty">暂无告警记录：触发阈值、实例数偏离、端口消失时会记录在这里</li>';
      return;
    }
    // 筛选 + 合并后按「新 → 旧」渲染，跨天插一条日期分隔
    const shown = evVisible(events);
    state.ev.map = new Map();
    if (!shown.length) {
      list.innerHTML = '<li class="empty">没有匹配的记录'
        + '<button class="btn ghost sm" id="evReset" type="button">清除筛选</button></li>';
      return;
    }
    const runs = evRuns(shown);
    const html = [];
    let day = '';
    runs.forEach((run) => {
      state.ev.map.set(run.gid, run);
      const d = evDay(run.last.ts);
      if (d.key !== day) {
        day = d.key;
        html.push(`<li class="ev-date">${esc(d.label)}</li>`);
      }
      html.push(evRowHtml(run));
    });

    // 粘在底部看历史时，新增记录会顶上来：按「底部距离」还原滚动位置，视线不跳
    const body = list.parentElement;
    const before = body ? body.scrollHeight - body.scrollTop : 0;
    const scrolled = body && body.scrollTop > 8;
    list.innerHTML = html.join('');
    if (scrolled) body.scrollTop = body.scrollHeight - before;
  }

  function evRowHtml(run) {
    const n = run.items.length;
    const e = run.last;
    const body = evBody(e);
    const muted = run.items.every((x) => x.muted);
    const open = state.ev.open.has(run.gid);
    return `
      <li class="ev-row${open ? ' open' : ''}${muted ? ' muted' : ''}" data-gid="${esc(run.gid)}" tabindex="0">
        <span class="ev-t">${esc(evClock(e.ts))}</span>
        <span class="ev-lvl ${esc(run.level)}">${esc(EV_LABEL[run.level] || '提示')}</span>
        <span class="ev-main">
          <span class="ev-title">${esc(body.title)}${muted ? '<em class="mtag">静音期</em>' : ''}</span>
          ${body.msg ? `<span class="ev-msg">${esc(body.msg)}</span>` : ''}
        </span>
        ${n > 1 ? `<span class="ev-x" title="合并了 ${n} 条同类记录">×${n}</span>` : ''}
        <svg class="ico ev-caret"><use href="#i-chev" /></svg>
      </li>
      ${open ? evDetailHtml(run) : ''}`;
  }

  function toggleEvRow(li) {
    const gid = li.dataset.gid;
    const run = state.ev.map.get(gid);
    if (!run) return;
    const open = !state.ev.open.has(gid);
    if (open) state.ev.open.add(gid);
    else state.ev.open.delete(gid);
    li.classList.toggle('open', open);
    const next = li.nextElementSibling;
    if (open) li.insertAdjacentHTML('afterend', evDetailHtml(run));
    else if (next && next.classList.contains('ev-detail')) next.remove();
  }

  /** 从告警跳到服务列表：定位到那一条并闪一下，避免用户再自己搜一遍 */
  function focusService(key) {
    const svc = ((state.snap && state.snap.services) || []).find((s) => (s.key || s.name) === key);
    if (!svc) {
      showToast({ level: 'info', title: '服务已不在列表', message: '这条告警对应的服务当前没有实例', time: '' });
      return;
    }
    setTab('services');
    const input = $('searchInput');
    input.value = svcLabel(svc);
    state.q = input.value;
    resetOrder();
    updateTable(state.snap);
    requestAnimationFrame(() => {
      const sel = `#svcBody tr[data-key="${String(key).replace(/["\\]/g, '\\$&')}"]`;
      const tr = document.querySelector(sel);
      if (!tr) return;
      tr.classList.add('flash');
      tr.scrollIntoView({ block: 'center', behavior: 'smooth' });
      setTimeout(() => tr.classList.remove('flash'), 1700);
    });
  }

  function exportEvents() {
    const snap = state.snap || {};
    const limit = Math.max(1, Number(snap.event_limit) || 200);
    const events = evVisible((snap.events || []).slice(-limit));
    if (!events.length) {
      showToast({ level: 'info', title: '没有可导出的记录', message: '当前筛选条件下为空', time: '' });
      return;
    }
    const head = ['时间', '级别', '主机', '标题', '内容', 'key', '数值', '阈值', '静音期'];
    const lines = [head.join(',')];
    events.slice().reverse().forEach((e) => {
      lines.push([
        new Date((e.ts || 0) * 1000).toLocaleString('zh-CN'), EV_LABEL[e.level] || e.level,
        e.host || '', e.title || '', e.message || '', e.key || '',
        e.value == null ? '' : e.value, e.threshold == null ? '' : e.threshold,
        e.muted ? '是' : '否',
      ].map(csvCell).join(','));
    });
    downloadCsv(lines, 'pulse-alerts');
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
    renderEvents();
    updateMuteUI();
    handleEvents(snap);
    // 面板开着时服务列表还在变，业务线命中数要跟着重算，不能停在「—」
    const settings = $('settingsModal');
    if (settings && !settings.classList.contains('hidden')) {
      updateGroupPreview();
      // 实例候选来自当前快照（哪些服务有端口实例），面板常开时会变 —— 5 秒刷一次
      if (Date.now() - state.candAt > 5000) {
        state.candAt = Date.now();
        refreshRowCandidates();
        fillBizPortList();
      }
    }
    // 非 root 采集时端口读不全：实例身份会缺失，必须让用户看见而不是自己猜
    const cov = snap.system && snap.system.port_coverage;
    const pw = $('portWarn');
    if (pw) {
      const bad = cov != null && cov < 0.9;
      pw.classList.toggle('hide', !bad);
      pw.title = bad
        ? `端口识别覆盖 ${Math.round(cov * 100)}%：读不到其他账户进程的 fd，实例身份不完整。`
          + '请用 root 或 CAP_SYS_PTRACE 运行采集器。'
        : '';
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
    if (maxId < last) {
      // Web / 采集器重启后事件编号会从 1 重新开始。旧游标比新编号大时，
      // 不重置就会把之后所有新告警都当成历史吞掉；这里只补弹最新一条，
      // 不重放整段历史，避免重启后突然刷屏。
      state.seen[host] = maxId;
      const newest = events[events.length - 1];
      if (newest && !newest.muted) {
        showToast(newest);
        browserNotify(newest);
      }
      return;
    }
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
    $('setEventLimit').value = cfg.event_limit != null ? cfg.event_limit : 200;
    $('thSystemCpu').value = th.system_cpu;
    $('thSystemMem').value = th.system_mem;
    $('thDisk').value = th.disk;
    $('thSvcCpu').value = th.service_cpu;
    $('thSvcMem').value = th.service_mem_mb;
    $('thCpuMode').value = th.cpu_mode === 'sum' ? 'sum' : 'max';
    $('thMemMode').value = th.mem_mode === 'sum' ? 'sum' : 'max';
    $('thAlertAll').checked = !!th.alert_all_services;
    $('thPortBacklog').value = th.port_backlog != null ? th.port_backlog : 0;
    $('thPortSustain').value = th.port_sustain_seconds != null ? th.port_sustain_seconds : 15;
    $('thPortGap').value = th.port_gap_seconds != null ? th.port_gap_seconds : 30;
    $('thHideSystem').checked = !!cfg.hide_system;
    $('thBrowserNotify').checked = !!cfg.notify_browser;
    renderWatchList(cfg.watch || []);
    renderGroupList(cfg.groups || []);
    renderPortGroupList(cfg.port_groups || []);
  }

  // ---------------------------------------------------------------- 实例级阈值
  // 数据直接读写 row.dataset.watch，保存时 saveSettings 原样带走 —— 不引入新接口，
  // 也就不会出现「新加的规则被前面那条 match 规则挡住」的问题。
  function readWatch(row) {
    try { return JSON.parse(row.dataset.watch || '{}') || {}; } catch (_) { return {}; }
  }

  function writeWatch(row, obj) {
    row.dataset.watch = JSON.stringify(obj);
  }

  // 一条规则能不能命中某个服务 —— 口径必须和 Hub.WatchRule.hit 一致：
  // 有 key 就按 key/名称精确匹配并忽略正则；否则正则 find（子串命中）几个字段；最后才比 name。
  function ruleHit(rule, s) {
    if (!rule) return false;
    const key = (rule.key || '').trim();
    const name = (rule.name || '').trim();
    if (key) return key === (s.key || '') || key === (s.name || '');
    const src = (rule.match || '').trim();
    if (src) {
      let rx;
      try {
        // Java 的行内标志 (?i) 在 JS 里不合法，转成 i 标志
        const m = /^\(\?i\)/.exec(src);
        rx = m ? new RegExp(src.slice(m[0].length), 'i') : new RegExp(src);
      } catch (_) {
        // Java 专属写法（如 \Q…\E）在 JS 里会抛错：按「不命中」处理，
        // 宁可不给候选，也不能把别的服务的实例塞进来
        return false;
      }
      return [s.key, s.artifact, s.cmd, s.exe, s.name]
        .some((v) => v && rx.test(String(v)));
    }
    return !!name && name === (s.name || '');
  }

  /**
   * 把快照里的端口实例按「第一条命中它的规则」分组。
   * 和引擎口径一致（match 取第一条），所以被前面规则挡住的规则拿到的是空列表，
   * 而不是把别人的实例塞进来 —— 后者点「+」存下去永远不会生效。
   */
  function ruleCandidates(rules) {
    const services = (state.snap && state.snap.services) || [];
    const out = rules.map(() => []);
    services.forEach((s) => {
      let idx = -1;
      for (let i = 0; i < rules.length; i++) {
        if (ruleHit(rules[i], s)) { idx = i; break; }
      }
      if (idx < 0) return;
      const insts = (s.instances || []).filter((i) => i && i.id);
      if (!insts.length) return;
      const port = (i) => parseInt(String(i.id).replace('port:', ''), 10) || 0;
      insts.sort((a, b) => port(a) - port(b));
      out[idx].push({ svc: s.name || s.key || '', insts });
    });
    return out;
  }

  function fillRowDatalist(row, groups) {
    const dl = row.querySelector('.wi-dl');
    const pick = row.querySelector('.wi-pick');
    const hint = row.querySelector('.wi-hint');
    if (!dl) return;
    dl.innerHTML = '';
    const seen = new Set();
    (groups || []).forEach((g) => {
      g.insts.forEach((i) => {
        if (seen.has(i.id)) return;
        const port = portNum(i.id);
        if (!port) return;
        seen.add(i.id);
        const o = document.createElement('option');
        // value 只放端口号：选中后输入框里是 8080，不是 port:8080，读起来更直观
        o.value = String(port);
        o.textContent = `${port} · ${g.svc}`;
        dl.appendChild(o);
      });
    });
    if (pick) {
      pick.placeholder = seen.size
        ? `8080（本规则下 ${seen.size} 个端口，可下拉选）`
        : '8080（本规则暂无实例，可直接手填）';
    }
    if (hint) {
      hint.classList.toggle('hide', seen.size > 0);
    }
  }

  /** 规则顺序以 DOM 为准（还没保存的规则也要参与「第一条命中」的计算） */
  function refreshRowCandidates() {
    const rows = Array.from(document.querySelectorAll('#watchList .watch-row'));
    if (!rows.length) return;
    const cands = ruleCandidates(rows.map(readWatch));
    rows.forEach((row, i) => fillRowDatalist(row, cands[i]));
  }

  /** 阈值行：点标签展开，只在这一行里编辑该端口的独立阈值 */
  function instRowEl(id, ov) {
    const el = document.createElement('div');
    el.className = 'wi-row';
    el.dataset.inst = id;
    const v = (k) => (ov && ov[k] != null ? ov[k] : '');
    el.innerHTML = `
        <span class="wi-id" title="实例身份 = port:<主端口>，端口不变就能跨重启追踪">${esc(id)}</span>
        <input type="number" min="1" placeholder="CPU%" value="${v('cpu')}" data-f="cpu" />
        <input type="number" min="1" placeholder="内存MB" value="${v('mem_mb')}" data-f="mem_mb" />
        <input type="number" min="1" placeholder="积压" title="留空不判积压；填了才单独判这个端口" value="${v('backlog')}" data-f="backlog" />
        <button class="wi-fold" type="button" title="收起（已填的阈值会保留）">收起</button>`;
    return el;
  }

  /** "8080" / "port:8080" / 带空白的输入 → 端口号；非法返回 0 */
  function portNum(v) {
    const m = /(\d{1,5})/.exec(String(v == null ? '' : v));
    const p = m ? parseInt(m[1], 10) : 0;
    return p > 0 && p < 65536 ? p : 0;
  }

  /** 这条规则要监控的端口：ports 白名单 ∪ instances 里出现过的端口（旧配置只有后者） */
  function watchPortList(item) {
    const out = [];
    const push = (p) => {
      if (p && !out.includes(p)) out.push(p);
    };
    (Array.isArray(item.ports) ? item.ports : []).forEach((p) => push(portNum(p)));
    Object.keys(item.instances || {}).forEach((k) => push(portNum(k)));
    return out.sort((a, b) => a - b);
  }

  function portTagHtml(port, item, open) {
    const ov = (item.instances || {})[`port:${port}`];
    const hasTh = !!ov && Object.keys(ov).length > 0;
    const cls = ['wi-tag'];
    if (hasTh) cls.push('has-th');
    if (open.has(port)) cls.push('on');
    const th = hasTh
      ? Object.keys(ov).map((k) => {
        const n = k === 'cpu' ? 'CPU' : k === 'mem_mb' ? '内存' : '积压';
        return `${n} ${ov[k]}${k === 'mem_mb' ? 'MB' : ''}`;
      }).join(' · ')
      : '未设独立阈值（跟随服务级）';
    return `<span class="${cls.join(' ')}" data-port="${port}" title="${esc(th)}；点击可编辑阈值">`
      + `<b>${port}</b>${hasTh ? '<i class="dot"></i>' : ''}`
      + `<button class="wi-tag-x" type="button" title="不再监控该端口">×</button></span>`;
  }

  let wiDlSeq = 0;

  /**
   * 监控端口：输入框可下拉选本规则下的现有端口，也能手填；添加后以标签展示。
   * 数据落在 watch[].ports（端口维度监控范围）和 watch[].instances（各端口阈值），
   * 两者都直接写 row.dataset.watch，由面板的「保存」一起提交。
   */
  function watchInstsEl(row) {
    const box = document.createElement('div');
    box.className = 'watch-insts';
    box._open = new Set();
    const dlId = `wi-dl-${++wiDlSeq}`;
    box.innerHTML = `
        <div class="wi-head">
          <span class="wi-title">监控端口</span>
          <span class="wi-sub">留空 = 该服务全部端口；点标签可设这个端口的独立阈值</span>
        </div>
        <div class="wi-tags"></div>
        <div class="wi-add">
          <input class="wi-pick" list="${dlId}" placeholder="8080（可下拉选，也可手填）" />
          <button class="wi-add-btn" type="button">+ 添加端口</button>
        </div>
        <div class="wi-ths"></div>
        <p class="wi-hint hide">该规则没有匹配到带端口的服务：可能被前面的规则覆盖了，或服务还没上报端口</p>`;
    const dl = document.createElement('datalist');
    dl.id = dlId;
    dl.className = 'wi-dl';
    box.appendChild(dl);

    const toast = (title, message) =>
      showToast({ level: 'warn', title, message, time: fmtClock(Date.now() / 1000) });

    function syncThresholds() {
      const item = readWatch(row);
      const insts = {};
      box.querySelectorAll('.wi-ths .wi-row').forEach((r) => {
        const one = {};
        r.querySelectorAll('input[data-f]').forEach((inp) => {
          const v = inp.value.trim();
          if (v !== '' && Number(v) > 0) one[inp.dataset.f] = Number(v);
        });
        if (Object.keys(one).length) insts[r.dataset.inst] = one;
      });
      // 没展开编辑的端口：原样保留已有阈值，不能被这次的同步冲掉
      Object.keys(item.instances || {}).forEach((k) => {
        if (!insts[k] && !box._open.has(portNum(k))) insts[k] = item.instances[k];
      });
      if (Object.keys(insts).length) item.instances = insts; else delete item.instances;
      writeWatch(row, item);
    }

    function render() {
      const item = readWatch(row);
      const ports = watchPortList(item);
      // 旧配置只有 instances 没有 ports：补出白名单，保存后端口维度就按这些端口判
      if (ports.length && !Array.isArray(item.ports)) {
        item.ports = ports.slice();
        writeWatch(row, item);
      }
      const tags = box.querySelector('.wi-tags');
      tags.innerHTML = ports.length
        ? ports.map((p) => portTagHtml(p, item, box._open)).join('')
        : '<span class="wi-none">未指定 —— 该服务的全部端口都在监控范围内</span>';
      const ths = box.querySelector('.wi-ths');
      ths.innerHTML = '';
      ports.filter((p) => box._open.has(p))
        .forEach((p) => ths.appendChild(instRowEl(`port:${p}`, (item.instances || {})[`port:${p}`])));
    }

    function addPort() {
      const pick = box.querySelector('.wi-pick');
      const port = portNum(pick.value);
      if (!port) {
        toast('端口号不合法', '填 8080 或 port:8080 都行');
        return;
      }
      const item = readWatch(row);
      const ports = watchPortList(item);
      if (ports.includes(port)) {
        toast('该端口已在监控里', String(port));
        pick.value = '';
        return;
      }
      item.ports = ports.concat(port).sort((a, b) => a - b);
      writeWatch(row, item);
      pick.value = '';
      render();
    }

    box.addEventListener('input', (e) => {
      if (e.target.classList.contains('wi-pick')) return;
      if (e.target.closest('.wi-ths')) syncThresholds();
    });
    box.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && e.target.classList.contains('wi-pick')) {
        e.preventDefault();
        addPort();
      }
    });
    box.addEventListener('click', (e) => {
      const item = readWatch(row);
      // 先处理标签上的 ×，它嵌在标签里，不能被「展开」逻辑吃掉
      if (e.target.classList.contains('wi-tag-x')) {
        e.stopPropagation();
        const port = portNum(e.target.closest('.wi-tag').dataset.port);
        const ports = watchPortList(item).filter((p) => p !== port);
        if (ports.length) item.ports = ports; else delete item.ports;
        if (item.instances && item.instances[`port:${port}`]) {
          delete item.instances[`port:${port}`];
          if (!Object.keys(item.instances).length) delete item.instances;
        }
        box._open.delete(port);
        writeWatch(row, item);
        render();
        return;
      }
      const tag = e.target.closest('.wi-tag');
      if (tag) {
        const port = portNum(tag.dataset.port);
        if (box._open.has(port)) box._open.delete(port); else box._open.add(port);
        render();
        return;
      }
      if (e.target.classList.contains('wi-fold')) {
        const id = e.target.closest('.wi-row').dataset.inst;
        syncThresholds();
        box._open.delete(portNum(id));
        render();
        return;
      }
      if (e.target.classList.contains('wi-add-btn')) addPort();
    });

    render();
    return box;
  }

  function watchRowEl(item) {
    const el = document.createElement('div');
    el.className = 'watch-row';
    el.dataset.watch = JSON.stringify(item);
    const kind = item.key ? 'key' : item.match ? '规则' : '名称';
    const text = item.name || item.key || item.match || '（规则）';
    el.innerHTML = `
        <span class="wn" title="${esc(item.key || item.match || item.name || '')}"><i class="wk">${kind}</i><span class="t">${esc(text)}</span></span>
        <label class="wcell"><span>CPU %</span>
          <input type="number" min="1" placeholder="CPU%" value="${item.cpu != null ? item.cpu : ''}" data-f="cpu" />
        </label>
        <label class="wcell"><span>内存 MB</span>
          <input type="number" min="1" placeholder="内存 MB" value="${item.mem_mb != null ? item.mem_mb : ''}" data-f="mem_mb" />
        </label>
        <label class="wcell"><span>实例数</span>
          <input type="number" min="1" placeholder="实例数" title="期望实例数：填了就检查实际数量是否偏离，留空不检查"
            value="${item.expected_instances != null ? item.expected_instances : ''}" data-f="expected_instances" />
        </label>
        <label class="wcell"><span>端口数</span>
          <input type="number" min="1" placeholder="端口数" title="期望监听端口数：共享端口时与实例数不同，留空不检查"
            value="${item.expected_ports != null ? item.expected_ports : ''}" data-f="expected_ports" />
        </label>
        <button class="rm" type="button" title="移出监控名单">移除</button>`;
    el.appendChild(watchInstsEl(el));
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
    // 候选按「这条规则实际能命中哪些服务」来填，不能用全量快照
    refreshRowCandidates();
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
    refreshRowCandidates();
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

  // ---------------------------------------------------------------- 端口分组
  // 只按端口归组：服务监听的端口与该组端口有交集就归进来。优先级高于业务线正则，
  // 真正的归属在服务端 Hub.groupOf() 算，这里只负责编辑和命中数预估。

  function pgTagHtml(port) {
    return `<span class="wi-tag pg-tag" data-port="${port}" title="点击 × 移除该端口">`
      + `<b>${port}</b><button class="wi-tag-x" type="button" title="移除该端口">×</button></span>`;
  }

  function portGroupRowEl(item) {
    const el = document.createElement('div');
    el.className = 'biz-row pg-row';
    el.innerHTML = `
        <input type="text" data-f="name" placeholder="分组名称" value="${esc(item.name || '')}" />
        <div class="pg-cell">
          <div class="pg-tags"></div>
          <div class="pg-add">
            <input class="pg-pick" list="bizPortList" placeholder="8080（可下拉选，也可手填）" />
            <button class="pg-add-btn" type="button" title="添加端口">+</button>
          </div>
        </div>
        <span class="cnt" title="按当前服务列表估算的命中数">—</span>
        <button class="rm" type="button" title="删除这个分组">移除</button>`;

    const ports = [];
    (item.ports || []).forEach((p) => {
      const n = parseInt(p, 10);
      if (n > 0 && n < 65536 && !ports.includes(n)) ports.push(n);
    });
    ports.sort((a, b) => a - b);

    const paint = () => {
      const box = el.querySelector('.pg-tags');
      box.innerHTML = ports.length
        ? ports.map(pgTagHtml).join('')
        : '<span class="pg-none">还没加端口，这行不会生效</span>';
    };
    paint();

    const addPort = () => {
      const pick = el.querySelector('.pg-pick');
      const port = portNum(pick.value);
      if (!port) {
        groupWarn('端口号不合法：填 8080 或 port:8080 都行');
        return;
      }
      if (ports.includes(port)) {
        groupWarn('端口 ' + port + ' 已在这个分组里');
        pick.value = '';
        return;
      }
      ports.push(port);
      ports.sort((a, b) => a - b);
      pick.value = '';
      paint();
      updateGroupPreview();
    };

    el.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && e.target.classList.contains('pg-pick')) {
        e.preventDefault();
        addPort();
      }
    });
    el.addEventListener('click', (e) => {
      if (e.target.classList.contains('wi-tag-x')) {
        e.stopPropagation();
        const port = Number(e.target.closest('.pg-tag').dataset.port);
        const at = ports.indexOf(port);
        if (at >= 0) ports.splice(at, 1);
        paint();
        updateGroupPreview();
        return;
      }
      if (e.target.classList.contains('pg-add-btn')) addPort();
    });
    el.querySelector('.rm').addEventListener('click', () => {
      const box = el.parentElement;
      el.remove();
      if (box && !box.querySelector('.pg-row')) {
        box.innerHTML = '<p class="empty">还没有端口分组。加一条后，监听这些端口的服务会归到同一组。</p>';
      }
      updateGroupPreview();
    });
    return el;
  }

  function renderPortGroupList(groups) {
    const box = $('portGroupList');
    box.innerHTML = '';
    if (!groups.length) {
      box.innerHTML = '<p class="empty">还没有端口分组。加一条后，监听这些端口的服务会归到同一组。</p>';
    } else {
      groups.forEach((g) => box.appendChild(portGroupRowEl(g)));
    }
    fillBizPortList();
    updateGroupPreview();
  }

  /** 端口候选：当前快照里所有服务监听端口的并集，去重升序 */
  function fillBizPortList() {
    const dl = $('bizPortList');
    if (!dl) return;
    const set = new Set();
    ((state.snap && state.snap.services) || []).forEach((s) => {
      (s.ports || []).forEach((p) => set.add(Number(p)));
    });
    dl.innerHTML = [...set].filter((p) => p > 0).sort((a, b) => a - b)
      .map((p) => `<option value="${p}">${p}</option>`).join('');
  }

  function addPortGroup() {
    const nameEl = $('portGroupNameInput');
    const name = nameEl.value.trim();
    if (!name) {
      groupWarn('分组名称不能为空');
      nameEl.focus();
      return;
    }
    const names = Array.from(document.querySelectorAll('#portGroupList .pg-row'))
      .map((r) => r.querySelector('[data-f="name"]').value.trim());
    if (names.includes(name)) {
      groupWarn('端口分组「' + name + '」已存在');
      nameEl.focus();
      return;
    }
    const box = $('portGroupList');
    const empty = box.querySelector('.empty');
    if (empty) empty.remove();
    box.appendChild(portGroupRowEl({ name, ports: [] }));
    nameEl.value = '';
    nameEl.focus();
    updateGroupPreview();
  }

  /**
   * 命中数预估：端口分组优先，剩下的按业务线顺序先命中优先 —— 和服务端 groupOf() 同一口径。
   * 这里算错的话，运营会按错的数字调配置，所以两边的顺序必须一致。
   */
  function updateGroupPreview() {
    const pgRows = Array.from(document.querySelectorAll('#portGroupList .pg-row'));
    const lineRows = Array.from(document.querySelectorAll('#groupList .biz-row'));
    const services = (state.snap && state.snap.services) || [];

    const pgPorts = pgRows.map((row) => Array.from(row.querySelectorAll('.pg-tag'))
      .map((t) => Number(t.dataset.port)).filter((p) => p > 0));
    const compiled = lineRows.map((row) => {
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

    // 同一个端口配在两条分组里：后面的那条永远轮不到，标出来而不是让人猜
    const owner = new Map();
    pgRows.forEach((row, i) => {
      row.querySelectorAll('.pg-tag').forEach((t) => {
        const p = Number(t.dataset.port);
        const first = owner.get(p);
        if (first === undefined) {
          owner.set(p, i);
          return;
        }
        if (first !== i) {
          const ownerName = pgRows[first].querySelector('[data-f="name"]').value.trim() || `第 ${first + 1} 条`;
          t.classList.add('dup');
          t.title = `端口 ${p} 已被「${ownerName}」占用，这里不会生效`;
        } else {
          t.classList.remove('dup');
        }
      });
    });

    const pgCounts = pgRows.map(() => 0);
    const lineCounts = lineRows.map(() => 0);
    let ungrouped = 0;
    services.forEach((s) => {
      const ports = Array.isArray(s.ports) ? s.ports.map(Number) : [];
      for (let i = 0; i < pgPorts.length; i += 1) {
        if (pgPorts[i].length && ports.some((p) => pgPorts[i].includes(p))) {
          pgCounts[i] += 1;
          return;
        }
      }
      for (let i = 0; i < compiled.length; i += 1) {
        const re = compiled[i];
        if (!re) continue;
        if (GROUP_FIELDS.some((f) => re.test(s[f] || ''))) {
          lineCounts[i] += 1;
          return;
        }
      }
      ungrouped += 1;
    });

    let pgPending = 0;
    pgRows.forEach((row, i) => {
      const cnt = row.querySelector('.cnt');
      if (!pgPorts[i].length) {
        pgPending += 1;
        cnt.textContent = '—';
        cnt.classList.remove('zero');
        cnt.title = '还没加端口，这条分组不会生效';
        return;
      }
      cnt.textContent = services.length ? String(pgCounts[i]) : '—';
      cnt.classList.toggle('zero', services.length > 0 && pgCounts[i] === 0);
      cnt.title = services.length
        ? `当前 ${services.length} 个服务里 ${pgCounts[i]} 个监听了这些端口（优先于业务线）`
        : '采集数据就绪后显示命中数';
    });

    let invalid = 0;
    lineRows.forEach((row, i) => {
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
      cnt.textContent = services.length ? String(lineCounts[i]) : '—';
      cnt.classList.toggle('zero', services.length > 0 && lineCounts[i] === 0);
      cnt.title = services.length
        ? `当前 ${services.length} 个服务里命中 ${lineCounts[i]} 个（端口分组优先，其余按顺序先命中优先）`
        : '采集数据就绪后显示命中数';
    });

    const pgSum = $('portGroupSummary');
    if (pgSum) {
      if (!pgRows.length) {
        pgSum.textContent = '';
        pgSum.className = 'biz-sum';
      } else if (!services.length) {
        pgSum.textContent = '采集数据就绪后会显示每条分组的命中数';
        pgSum.className = 'biz-sum';
      } else {
        const hit = pgCounts.reduce((a, b) => a + b, 0);
        pgSum.textContent = pgPending
          ? `端口分组命中 ${hit} 个服务；还有 ${pgPending} 条分组没加端口（不会生效）`
          : `端口分组命中 ${hit} 个服务（优先于业务线正则）`;
        pgSum.className = pgPending ? 'biz-sum warn' : 'biz-sum';
      }
    }

    const sum = $('groupSummary');
    if (!lineRows.length) {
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
    const eventLimit = Number($('setEventLimit').value);
    if (!Number.isInteger(eventLimit) || eventLimit < 40 || eventLimit > 1000) {
      $('setEventLimit').focus();
      showToast({ level: 'warn', title: '告警记录保留条数无效', message: '请输入 40～1000 之间的整数', time: '' });
      return;
    }
    const watch = Array.from(document.querySelectorAll('#watchList .watch-row')).map((row) => {
      let item;
      try { item = JSON.parse(row.dataset.watch || '{}'); } catch (_) { item = { name: row.dataset.key || '' }; }
      const out = Object.assign({}, item);
      const cpu = row.querySelector('[data-f="cpu"]').value;
      const mem = row.querySelector('[data-f="mem_mb"]').value;
      const expect = row.querySelector('[data-f="expected_instances"]').value;
      const expectPort = row.querySelector('[data-f="expected_ports"]').value;
      if (cpu !== '') out.cpu = Number(cpu); else delete out.cpu;
      if (mem !== '') out.mem_mb = Number(mem); else delete out.mem_mb;
      if (expect !== '' && Number(expect) > 0) out.expected_instances = Number(expect);
      else delete out.expected_instances;
      if (expectPort !== '' && Number(expectPort) > 0) out.expected_ports = Number(expectPort);
      else delete out.expected_ports;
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

    // 端口分组：名称必填、至少一个端口；端口从标签上读，天然不会重复
    const portGroups = [];
    let pgErr = '';
    Array.from(document.querySelectorAll('#portGroupList .pg-row')).forEach((row) => {
      const name = row.querySelector('[data-f="name"]').value.trim();
      const ports = Array.from(row.querySelectorAll('.pg-tag'))
        .map((t) => Number(t.dataset.port)).filter((p) => p > 0).sort((a, b) => a - b);
      if (!name && !ports.length) return;
      if (!name) { pgErr = '有一条端口分组没填名称'; return; }
      if (!ports.length) { pgErr = '端口分组「' + name + '」还没加端口'; return; }
      portGroups.push({ name, ports });
    });
    if (pgErr) {
      groupWarn(pgErr);
      return;
    }
    const dupPg = portGroups.map((g) => g.name).find((n, i, arr) => arr.indexOf(n) !== i);
    if (dupPg) {
      groupWarn('端口分组名称重复：' + dupPg);
      return;
    }

    const patch = {
      interval: Number($('setInterval').value),
      cooldown: Number($('thCooldown').value),
      event_limit: eventLimit,
      hide_system: $('thHideSystem').checked,
      notify_browser: $('thBrowserNotify').checked,
      watch,
      groups,
      port_groups: portGroups,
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
        port_backlog: Number($('thPortBacklog').value) || 0,
        port_sustain_seconds: Number($('thPortSustain').value) || 0,
        port_gap_seconds: Number($('thPortGap').value) || 0,
        alert_all_services: $('thAlertAll').checked,
      },
    };
    try {
      state.cfg = await api('/api/config', { method: 'POST', body: JSON.stringify(patch) });
      state.showSystem = !state.cfg.hide_system;
      $('showSystem').checked = state.showSystem;
      resetOrder();
      if (state.snap) {
        // 立刻放开工具栏的分组开关，不用等下一帧快照
        state.snap.groups = state.cfg.groups || [];
        state.snap.port_groups = state.cfg.port_groups || [];
        state.snap.event_limit = state.cfg.event_limit;
        updateTable(state.snap);
        renderEvents(true);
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
    // 固定住打开时的机器；即使 state.host 暂时为空，也用当前快照主机兜底
    state.detailHost = state.host || (state.snap && state.snap.host && state.snap.host.name) || null;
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
    const host = state.detailHost;
    if (!id) return;
    try {
      const hostQ = host ? `&host=${encodeURIComponent(host)}` : '';
      const [detail, hist] = await Promise.all([
        api(`/api/service?key=${encodeURIComponent(id)}${hostQ}`),
        api(`/api/history?key=${encodeURIComponent(id)}&limit=180${hostQ}`),
      ]);
      // 同一个服务 key 可能同时存在于多台机器：请求返回时已经切了主机/换了详情，
      // 旧响应必须丢弃，否则 B 的弹窗会显示 A 的进程和曲线。
      if (state.detailName !== id || state.detailHost !== host) return;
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

      const procErr = detail.process_error || '';
      const rows = (detail.processes || []).map((p) => `
        <tr>
          <td>${p.pid}</td>
          <td>${(p.cpu || 0).toFixed(1)}%</td>
          <td>${(p.mem_mb || 0).toFixed(1)} MB</td>
          <td>${p.threads}</td>
          <td class="dim">${p.session == null ? '—' : p.session}</td>
          <td class="dim">${fmtStart(p.started)}</td>
          <td>${(p.ports || []).length ? p.ports.map((x) => `<span class="tag">${x}</span>`).join(' ') : '<span class="dim">—</span>'}</td>
        </tr>`).join('');
      // 空数组有两种含义：进程真的没了，或回连采集器失败。后者必须给出可操作的原因
      $('detailProcs').innerHTML = procErr
        ? `<tr><td colspan="7" class="empty">无法读取进程明细：${esc(procErr)}</td></tr>`
        : rows || '<tr><td colspan="7" class="empty">进程已退出</td></tr>';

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

  /** 带 BOM 的 CSV：Excel 直接双击打开不乱码 */
  function downloadCsv(lines, prefix) {
    const blob = new Blob([`\ufeff${lines.join('\r\n')}`], { type: 'text/csv;charset=utf-8' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    const d = new Date();
    const pad = (n) => String(n).padStart(2, '0');
    a.download = `${prefix}-${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}`
      + `-${pad(d.getHours())}${pad(d.getMinutes())}.csv`;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 3000);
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
    downloadCsv(lines, 'pulse-services');
  }

  // ---------------------------------------------------------------- 弹窗
  // 有弹窗时给 body 打标记：右下角提示条会盖住弹窗底部按钮，交给 CSS 收起来
  const syncModalFlag = () => {
    document.body.classList.toggle('modal-open',
      !!document.querySelector('.modal:not(.hidden)'));
  };
  const openModal = (el) => {
    el.classList.remove('hidden');
    syncModalFlag();
  };
  function closeModal(el) {
    el.classList.add('hidden');
    syncModalFlag();
    if (el.id === 'detailModal') {
      clearInterval(state.detailTimer);
      state.detailName = null;
      state.detailHost = null;
      state.detailBuilt = false;
    }
  }

  // ---------------------------------------------------------------- 绑定
  function bindUi() {
    document.querySelectorAll('.tab').forEach((btn) => {
      btn.addEventListener('click', () => setTab(btn.dataset.tab));
    });

    // ---- 告警记录：级别筛选 / 搜索 / 合并重复 / 展开明细 / 导出
    $('evFilter').addEventListener('click', (e) => {
      const btn = e.target.closest('button[data-lvl]');
      if (!btn) return;
      state.ev.lvl = btn.dataset.lvl;
      store.set('evLvl', state.ev.lvl);
      syncEvFilter();
      renderEvents(true);
    });
    $('evSearch').addEventListener('input', (e) => {
      state.ev.q = e.target.value;
      renderEvents(true);
    });
    $('evMerge').addEventListener('change', (e) => {
      state.ev.merge = e.target.checked;
      store.set('evMerge', state.ev.merge);
      renderEvents(true);
    });
    $('evExport').addEventListener('click', exportEvents);
    $('eventList').addEventListener('click', (e) => {
      if (e.target.closest('#evReset')) {
        state.ev.lvl = 'all';
        state.ev.q = '';
        $('evSearch').value = '';
        store.set('evLvl', 'all');
        syncEvFilter();
        renderEvents(true);
        return;
      }
      const goto = e.target.closest('button[data-goto]');
      if (goto) {
        focusService(goto.dataset.goto);
        return;
      }
      const row = e.target.closest('li.ev-row');
      if (row) toggleEvRow(row);
    });
    $('eventList').addEventListener('keydown', (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      const row = e.target.closest('li.ev-row');
      if (!row) return;
      e.preventDefault();
      toggleEvRow(row);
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
    $('portGroupAdd').addEventListener('click', addPortGroup);
    $('portGroupNameInput').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { e.preventDefault(); addPortGroup(); }
    });
    $('portGroupList').addEventListener('input', updateGroupPreview);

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
  let refreshQueued = false;
  async function scheduleRefresh() {
    // 切主机时如果正好有一次旧刷新在途，直接 return 会让新主机永远等不到刷新
    // （离线主机没有 SSE 帧），所以排队，等当前请求结束后再补一次。
    if (refreshing) { refreshQueued = true; return; }
    refreshing = true;
    try {
      const snap = await api(withHost('/api/snapshot'));
      render(snap);
    } catch (_) { /* 采集器可能还没出第一份数据 */ }
    finally {
      refreshing = false;
      if (refreshQueued) {
        refreshQueued = false;
        scheduleRefresh();
      }
    }
  }

  async function seedHistory() {
    const host = state.host;
    try {
      const h = await api(withHost('/api/history?name=__system__&limit=90'));
      // 请求期间又切了主机：旧主机的曲线不能盖到新主机上
      if (host !== state.host) return;
      if (!h.points || h.points.length < 2) return;
      state.hist.cpu = h.points.map((p) => p[1]);
      state.hist.mem = h.points.map((p) => p[2]);
      state.hist.net = h.points.map((p) => p[3]);
      // 升级前的历史点只有 4 列，没有上行；用 0 补齐，别让两条线错位
      state.hist.netUp = h.points.map((p) => (p.length > 4 ? p[4] : 0));
      drawAllSparks();
    } catch (_) { /* ignore */ }
  }

  async function start() {
    const saved = store.get('theme', null);
    applyTheme(saved || (window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'));
    bindUi();
    syncEvFilter();
    $('evMerge').checked = !!state.ev.merge;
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
    await refreshHosts();

    await scheduleRefresh();
    seedHistory();

    // 下拉里的「在线 / 离线 / 几分钟无数据」不能只靠 SSE 帧喂：采集器全停时没有帧，
    // 最后状态会一直挂着。5 秒对一次主机清单，页面不可见时跳过。
    setInterval(() => { if (!document.hidden) refreshHosts(); }, 5000);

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
