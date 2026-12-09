/* pwgraph 本地密码本与关系图谱 - 前端交互主模块 */

const ICONS = {
  copy: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="9" width="12" height="12" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>',
  check: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"/></svg>',
  eye: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/></svg>',
  eyeOff: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19m-6.72-1.07a3 3 0 1 1-4.24-4.24"/><line x1="1" y1="1" x2="23" y2="23"/></svg>',
  star: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2"><polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"/></svg>',
  starFill: '<svg viewBox="0 0 24 24" width="14" height="14" fill="currentColor" stroke="currentColor" stroke-width="1.5"><polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"/></svg>',
  graph: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2"><circle cx="6" cy="6" r="3"/><circle cx="18" cy="6" r="3"/><circle cx="12" cy="18" r="3"/><line x1="8.5" y1="7.5" x2="10.8" y2="15.3"/><line x1="15.5" y1="7.5" x2="13.2" y2="15.3"/><line x1="9" y1="6" x2="15" y2="6"/></svg>',
  edit: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2"><path d="M11 4H4a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7"/><path d="M18.5 2.5a2.121 2.121 0 0 1 3 3L12 15l-4 1 1-4 9.5-9.5z"/></svg>',
  link: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/><polyline points="15 3 21 3 21 9"/><line x1="10" y1="14" x2="21" y2="3"/></svg>',
  sun: '<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="5"/><line x1="12" y1="1" x2="12" y2="3"/><line x1="12" y1="21" x2="12" y2="23"/><line x1="4.22" y1="4.22" x2="5.64" y2="5.64"/><line x1="18.36" y1="18.36" x2="19.78" y2="19.78"/><line x1="1" y1="12" x2="3" y2="12"/><line x1="21" y1="12" x2="23" y2="12"/><line x1="4.22" y1="19.78" x2="5.64" y2="18.36"/><line x1="18.36" y1="5.64" x2="19.78" y2="4.22"/></svg>',
  moon: '<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>',
  all: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>',
  ident: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/></svg>',
  shield: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>',
  key: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 2l-2 2m-7.61 7.61a5.5 5.5 0 1 1-7.778 7.778 5.5 5.5 0 0 1 7.777-7.777zm0 0L15.5 7.5m0 0l3 3L22 7l-3-3m-3.5 3.5L19 4"/></svg>',
  plus: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>',
  trash: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg>',
  folder: '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/></svg>',
  grip: '<svg viewBox="0 0 16 16" width="12" height="12" fill="currentColor"><circle cx="5" cy="4" r="1.2"/><circle cx="11" cy="4" r="1.2"/><circle cx="5" cy="8" r="1.2"/><circle cx="11" cy="8" r="1.2"/><circle cx="5" cy="12" r="1.2"/><circle cx="11" cy="12" r="1.2"/></svg>',
};

const $ = (s, r = document) => r.querySelector(s);
const CLIENT_ID = (crypto.randomUUID ? crypto.randomUUID() : ("c_" + Math.random().toString(36).slice(2) + Date.now()));
const syncChan = (typeof BroadcastChannel !== "undefined") ? new BroadcastChannel("pwgraph_sync") : null;
function broadcastSync(type) {
  if (!syncChan) return;
  try { syncChan.postMessage({ type, sender: CLIENT_ID }); } catch (e) {}
}

function normalizeLayoutPref(raw) {
  return ["cards", "treemap", "matrix"].includes(raw) ? "matrix" : "list";
}

const DEFAULT_MASK_FIELDS = {
  username: true,
  identities: true,
  url: false,
  platform: false,
  category: false,
};

const MASK_FIELD_DEFS = [
  { key: "username", label: "账号 / 用户名", tip: "登录名、邮箱账号等敏感标识" },
  { key: "identities", label: "绑定手机 / 邮箱", tip: "关联的手机号、邮箱地址及身份备注" },
  { key: "url", label: "网址域名", tip: "网站地址或后台域名" },
  { key: "platform", label: "平台名与图标", tip: "如 GitHub、银行名等（默认不遮蔽）" },
  { key: "category", label: "分类名称", tip: "侧边栏与卡片分组名（默认不遮蔽）" },
];

function normalizeMaskFields(raw) {
  const src = (raw && typeof raw === "object") ? raw : {};
  const out = {};
  for (const [k, dv] of Object.entries(DEFAULT_MASK_FIELDS)) {
    out[k] = src[k] === undefined ? dv : !!src[k];
  }
  if (!Object.values(out).some(Boolean)) {
    return { ...DEFAULT_MASK_FIELDS };
  }
  return out;
}

function syncMaskAttrsOnApp() {
  const appEl = $("#app");
  if (!appEl) return;
  for (const { key } of MASK_FIELD_DEFS) {
    appEl.dataset["mask" + key.charAt(0).toUpperCase() + key.slice(1)] = state.maskFields[key] ? "1" : "0";
  }
}

const state = {
  accounts: [],
  identities: [],
  links: [],
  categories: [],
  uncategorizedIndex: null,
  audit: { summary: {}, reused_groups: [], account_health: {} },
  nav: "all",          // 'all' | 'pinned' | 'verifier' | 'graph' | 'identities' | 'audit'
  layout: normalizeLayoutPref(localStorage.getItem("pwgraph_layout")), // 'list' | 'matrix'
  sortBy: localStorage.getItem("pwgraph_sort") || "platform",
  catFilter: "",
  identFilter: "all",
  onlyIssues: false,
  sel: null,           // { type: 'account'|'identity', id: number }
  selectedIds: new Set(),
  privacyDefaultOn: true,
  maskFields: { ...DEFAULT_MASK_FIELDS },
  privacyMask: true,   // 刚解锁打开默认开启毛玻璃遮罩，防止屏幕或截图泄露
  _justEntered: false,
  revealedAccountIds: new Set(),
  revealedIdentityIds: new Set(),
  query: "",
  gateMode: null,
  status: null,
  csrfToken: "",
  pending: 0,
  syncDirty: false,
  syncDir: "",
  theme: localStorage.getItem("pwgraph_theme") || "light",
  graphHops: 2,
  graphFilter: "all",  // 'all' | 'email' | 'phone' | 'other' | 'reuse'
  initPwMode: "single", // 'single' | 'words'
  breach: null,        // 在线泄露检测的内存态（锁库即清，不入库）
  dataVersion: 0,
  idx: {
    accById: new Map(),
    identById: new Map(),
    identsByAcc: new Map(),
    accsByIdent: new Map(),
    merged: { identToAcc: {}, accToIdent: {} },
    searchAcc: new Map(),
    searchIdent: new Map(),
  },
};

let network = null;
let nodesDS = null;
let edgesDS = null;
let focusNode = null;
let _graphSig = "";
let _graphMetaSig = "";
/* 图谱焦点（「从某个账号进来，那个账号必须一眼找得到」）的单一真源。 */
let graphFocalId = null;          // 当前焦点节点 id（"a12" / "i5"），null 表示无焦点
let graphStabilized = false;       // 当前 vis.Network 是否已完成首次力导向稳定
let graphUserTransformed = false;  // 用户是否手动平移/缩放过当前视口（是则只做微调）
let graphUserScale = null;         // 用户手动缩放后的真实比例（切视图会触发 setSize 篡改，以此为准）
let graphPendingLocate = null;     // 待消费的定位请求 { nodeId, pulse }
let graphPulseState = null;        // 一次性入场脉冲 { nodeId, startMs, durationMs }
let graphPulseRaf = null;
/* 统一绘制管线的运行态 */
let graphWeights = {};
let graphFocusedMode = false;
let graphWeightRaf = null;
let graphFitZoom = 1;
let graphHoveredId = null;
let graphNodeCache = [];
let graphNodeMap = new Map();
let graphEdgeCache = [];
let graphAdj = new Map();
let graphAllAdj = new Map();
let keyfileData = null;
let unlockKeyfileData = null;
let initWordCount = 4;
let gateWordMode = false;
let totpTimer = null;
let totpGen = 0;
let detailGen = 0;
let detailRefreshHook = null;
let authEpoch = 0;
let heartbeatTimer = null;
let isShutDown = false;
let _openingAccountModal = false;
let _draggedCat = null;
let clipboardTimer = null;
let clipboardCountdown = 0;
let clipboardDeadlineMs = 0;
let clipboardNative = false;
let _suppressBlurShield = false;

function isBlurGuardEnabled() {
  try { return localStorage.getItem("pw_blur_guard") !== "0"; } catch (e) { return true; }
}
function setBlurGuardEnabled(on) {
  try { localStorage.setItem("pw_blur_guard", on ? "1" : "0"); } catch (e) {}
}
function setPrivacyShield(show) {
  const el = $("#privacy-shield");
  if (!el) return;
  if (!show) { el.hidden = true; return; }
  const appEl = $("#app");
  if (!appEl || appEl.hidden || !isBlurGuardEnabled() || _suppressBlurShield) return;
  el.hidden = false;
}

const _params = new URLSearchParams(location.search);
if (["graph", "verifier", "identities", "audit"].includes(_params.get("view"))) state.nav = _params.get("view");
let _initSel = _params.get("sel");
let _initQuery = _params.get("q") || "";

const AVATAR_PALETTE = [
  "linear-gradient(135deg,#2563eb,#1d4ed8)",
  "linear-gradient(135deg,#0891b2,#0e7490)",
  "linear-gradient(135deg,#7c3aed,#5b21b6)",
  "linear-gradient(135deg,#059669,#047857)",
  "linear-gradient(135deg,#d97706,#b45309)",
  "linear-gradient(135deg,#db2777,#be185d)",
  "linear-gradient(135deg,#4f46e5,#3730a3)",
  "linear-gradient(135deg,#0d9488,#115e59)",
];

const CAT_COLORS = {
  "邮箱": "#16a34a",
  "开发": "#2563eb",
  "交易": "#ea580c",
  "服务器": "#7c3aed",
  "卡商": "#db2777",
  "网盘": "#0891b2",
  "工具": "#ca8a04",
  "网络": "#0284c7",
  "账号": "#64748b",
};

function catStroke(cat) {
  if (!cat) return "#64748b";
  if (CAT_COLORS[cat]) return CAT_COLORS[cat];
  const cols = Object.values(CAT_COLORS);
  let h = 0;
  for (let i = 0; i < cat.length; i++) h = (h * 31 + cat.charCodeAt(i)) >>> 0;
  return cols[h % cols.length];
}

function avatarBg(name) {
  let h = 0;
  const s = name || "?";
  for (let i = 0; i < s.length; i++) h = (h * 33 + s.charCodeAt(i)) >>> 0;
  return AVATAR_PALETTE[h % AVATAR_PALETTE.length];
}

function avatarText(name) {
  const s = (name || "?").trim();
  if (!s) return "?";
  const ascii = s.match(/^[A-Za-z0-9]+/);
  if (ascii) return ascii[0].slice(0, 2).toUpperCase();
  return s.slice(0, 1);
}

/* ---------------- 主题与通知 ---------------- */
function applyTheme(t) {
  state.theme = t === "dark" ? "dark" : "light";
  document.documentElement.dataset.theme = state.theme;
  localStorage.setItem("pwgraph_theme", state.theme);
  const ico = state.theme === "dark" ? ICONS.sun : ICONS.moon;
  if ($("#btn-theme")) $("#btn-theme").innerHTML = ico;
  if ($("#gate-theme-btn")) $("#gate-theme-btn").innerHTML = ico;
  if (state.nav === "graph" && network) {
    renderGraph();
  }
}

function toast(msg, type = "info", duration = 2800) {
  const stack = $("#toast-stack");
  const el = document.createElement("div");
  el.className = `toast ${type}`;
  el.innerHTML = `<span>${escapeHtml(msg)}</span>`;
  stack.appendChild(el);
  setTimeout(() => {
    el.style.opacity = "0";
    el.style.transition = "opacity .2s";
    setTimeout(() => el.remove(), 220);
  }, duration);
}

function confirmDialog(title, desc, dangerText = "确定") {
  return new Promise(resolve => {
    openModal(title, `<p class="muted" style="line-height:1.6">${escapeHtml(desc)}</p>`, () => {
      // 同理：不先摘掉 onCancel，closeModal() 会抢先把 Promise 解成 false，
      // 表现是「点确认删除没任何反应」。
      _modalCancelCb = null;
      closeModal();
      resolve(true);
    }, {
      saveText: dangerText,
      dangerSave: true,
      onCancel: () => resolve(false),
    });
  });
}

/* ---------------- API 封装 ---------------- */
async function api(path, body, auto) {
  const headers = {};
  if (state.csrfToken) headers["X-PWGraph-Token"] = state.csrfToken;
  if (auto) headers["X-PWGraph-Auto"] = "1";
  const opt = body !== undefined
    ? { method: "POST", headers: { ...headers, "Content-Type": "application/json" }, body: JSON.stringify(body) }
    : { headers };
  const res = await fetch(path, opt);
  let data = null;
  try { data = await res.json(); } catch (e) { data = {}; }
  // 这几个接口的 401 是「密码不对」而不是「会话失效」，走锁库分支会把输错一次密码变成踢出登录。
  if (res.status === 401 && path !== "/api/unlock" && path !== "/api/quick" && path !== "/api/change_master" && path !== "/api/unlock_file" && path !== "/api/reset_by_keyfile" && path !== "/api/import_vault_merge" && path !== "/api/kf_create" && path !== "/api/kf_delete") {
    lockUI();
    throw new Error("locked");
  }
  if (!res.ok && (!data || typeof data !== "object" || !data.error)) {
    return { error: `请求失败 (${res.status})`, status: res.status };
  }
  return data;
}

/* ---------------- 启动与门禁 ---------------- */
async function boot() {
  applyTheme(state.theme);
  const st = await api("/api/status");
  state.status = st;
  state.csrfToken = st.csrf_token || "";
  state.pending = st.pending || 0;
  const brandName = st.name || "密码本";
  $("#gate-title").textContent = brandName;
  $("#sb-brand").textContent = brandName;
  const gateVer = $("#gate-version");
  if (gateVer) gateVer.textContent = st.version ? `v${st.version}` : "";

  if (!st.initialized) showGate("init");
  else if (st.unlocked) {
    if (st.needs_quick_setup) showGate("setup");
    else enter();
  } else {
    showGate("login");
  }
}

function renderHintBoxes(hint) {
  const wrap = $("#hint-boxes");
  wrap.innerHTML = "";
  for (const ch of String(hint || "")) {
    const span = document.createElement("span");
    const isRev = ch !== "*";
    span.className = "hint-char" + (isRev ? " revealed" : "");
    span.textContent = isRev ? ch : "•";
    wrap.appendChild(span);
  }
}

function parseHintPositions(raw) {
  const out = [];
  const seen = new Set();
  for (const part of String(raw || "").replace(/，/g, ",").split(",")) {
    const n = parseInt(part.trim(), 10);
    if (Number.isFinite(n) && n >= 1 && !seen.has(n)) {
      seen.add(n);
      out.push(n);
    }
  }
  return out;
}

/* ---------------- 助记词分组输入（统一表单行组件） ---------------- */
function collectWordRows(wrapSel, inputSel) {
  const root = typeof wrapSel === "string" ? $(wrapSel) : wrapSel;
  if (!root) return [];
  if (inputSel === ".gate-word") {
    return [...root.querySelectorAll(".gate-word")].map(x => x.value.trim());
  }
  return [...root.querySelectorAll(".word-row")].map(row => {
    const el = row.querySelector(inputSel);
    return el ? el.value.trim() : "";
  });
}

function renderWordRows({ wrap, count, singleCol = false, preserve = false, onInput = null, onEnter = null }) {
  if (!wrap) return;
  const n = Math.max(2, Math.min(8, Number(count) || 4));
  const prevA = preserve ? collectWordRows(wrap, ".word-a") : [];
  const prevB = preserve ? collectWordRows(wrap, ".word-b") : [];
  if (singleCol) {
    wrap.innerHTML = Array.from({ length: n }, (_, i) =>
      `<input type="password" class="gate-word" placeholder="第 ${i + 1} 组" autocomplete="new-password">`
    ).join("");
  } else {
    wrap.innerHTML = Array.from({ length: n }, (_, i) => `
      <div class="word-row">
        <span class="word-idx">${i + 1}</span>
        <input type="password" class="word-a" value="${escapeAttr(prevA[i] || "")}" placeholder="第 ${i + 1} 组" autocomplete="new-password">
        <input type="password" class="word-b" value="${escapeAttr(prevB[i] || "")}" placeholder="核对" autocomplete="new-password">
      </div>`).join("");
  }
  enhancePasswordFields(wrap);
  wrap.querySelectorAll("input").forEach(el => {
    if (onInput) el.addEventListener("input", onInput);
    if (onEnter) el.onkeydown = e => { if (e.key === "Enter") onEnter(); };
  });
}

function setInitMode(mode) {
  state.initPwMode = mode === "words" ? "words" : "single";
  const sw = $("#init-mode-switch");
  if (sw) sw.querySelectorAll("button").forEach(b => b.classList.toggle("on", b.dataset.mode === state.initPwMode));
  const single = $("#init-single");
  const words = $("#init-words");
  if (single) single.hidden = state.initPwMode !== "single";
  if (words) words.hidden = state.initPwMode !== "words";
  if (state.initPwMode === "words") {
    const rows = $("#init-word-rows");
    if (rows && !rows.children.length) renderInitWords(4);
    setTimeout(() => { const el = $("#init-word-rows input"); if (el) el.focus(); }, 40);
  }
}

function renderInitWords(count) {
  initWordCount = Math.max(2, Math.min(8, Number(count) || 4));
  renderWordRows({ wrap: $("#init-word-rows"), count: initWordCount, onInput: updInitWordTip });
  const addBtn = $("#init-add-word");
  if (addBtn) addBtn.disabled = initWordCount >= 8;
  updInitWordTip();
}

function updInitWordTip() {
  const tip = $("#init-word-tip");
  if (!tip) return;
  const parts = collectWordRows("#init-word-rows", ".word-a");
  const total = Array.from(parts.join("")).length;
  const filled = parts.filter(Boolean).length;
  tip.textContent = filled
    ? `拼接后共 ${total} 位（${filled}/${initWordCount} 组已填）`
    : "各组按顺序直接连起来就是主密码";
}

function renderGateWords(n) {
  renderWordRows({ wrap: $("#gate-words"), count: n, singleCol: true, onEnter: submitLogin });
}

function mountHintPreview({ primaryInput, fallbackInput, posInput, container, savedHint = "" }) {
  if (!posInput || !container) return;
  const draw = () => {
    const p1 = (primaryInput && primaryInput.value) || "";
    const p2 = (fallbackInput && fallbackInput.value) || "";
    const text = p1 || p2;
    const chars = text ? Array.from(text) : [];
    const hintChars = Array.from(savedHint || "");
    const n = text ? chars.length : (hintChars.length || 12);
    const parsed = parseHintPositions(posInput.value);
    let idxSet;
    if (parsed.length) {
      idxSet = new Set(parsed.filter(p => p >= 1 && p <= n).map(p => p - 1));
      if (!idxSet.size && n > 0) idxSet = new Set([0]);
    } else if (n > 0) {
      const mid = Math.floor(n / 2) + 1;
      idxSet = new Set([1, mid - 1, n - 1].filter(i => i >= 0 && i < n));
    } else {
      idxSet = new Set();
    }

    const modeTip = text
      ? "点击方格切换揭露位"
      : (savedHint ? `按当前主密码共 ${n} 位预览，输入密码可见真实字符` : "输入主密码即可实时预览真实字符");

    const cells = [];
    for (let i = 0; i < n; i++) {
      const rev = idxSet.has(i);
      const ch = rev ? (text ? chars[i] : "露") : "•";
      cells.push(`<button type="button" class="hint-cell ${rev ? "revealed" : ""}" data-pos="${i + 1}" title="第 ${i + 1} 位：点击${rev ? "遮蔽" : "揭露"}">
        <span class="hc-ch">${escapeHtml(ch)}</span>
        <span class="hc-idx">${i + 1}</span>
      </button>`);
    }

    container.innerHTML = `
      <div class="hint-preview-head">
        <span>遮罩预览（共 ${n} 位 · 揭露 ${idxSet.size} 位）</span>
        <span>${escapeHtml(modeTip)}</span>
      </div>
      <div class="hint-boxes" style="margin-top:0">${cells.join("")}</div>`;

    container.querySelectorAll(".hint-cell").forEach(btn => {
      btn.onclick = () => {
        const pos = Number(btn.dataset.pos);
        const cur = parseHintPositions(posInput.value);
        const base = cur.length ? cur : [...idxSet].map(x => x + 1);
        const next = base.includes(pos) ? base.filter(x => x !== pos) : [...base, pos].sort((a, b) => a - b);
        posInput.value = next.join(",");
        draw();
      };
    });
  };

  if (primaryInput) primaryInput.oninput = draw;
  if (fallbackInput) fallbackInput.oninput = draw;
  posInput.oninput = draw;
  draw();
}

function showGate(mode) {
  state.gateMode = mode;
  stopTotpTimer();
  stopVerifierTimer();
  $("#app").hidden = true;
  $("#gate").hidden = false;
  enhancePasswordFields($("#gate"));
  $("#gate-err").textContent = "";
  $("#gate-login").hidden = mode !== "login";
  $("#gate-init").hidden = mode !== "init";
  $("#gate-reset").hidden = mode !== "reset" && mode !== "setup";

  const banner = $("#gate-pending-banner");
  if (state.pending > 0 && mode !== "init") {
    banner.hidden = false;
    banner.textContent = `⏳ 内存中有 ${state.pending} 条待确认账号，解锁后需要你逐条确认才会入库。`;
  } else {
    banner.hidden = true;
  }

  if (mode === "init") {
    $("#gate-tip").textContent = "首次启用 · 设置主密码与日常简易密码";
    ["init-master", "init-master2", "init-quick", "init-hint-text"].forEach(id => {
      const el = $("#" + id);
      if (el) el.value = "";
    });
    setInitMode("single");
    renderInitWords(4);
    setTimeout(() => $("#init-master").focus(), 40);
  } else if (mode === "login") {
    $("#gate-tip").textContent = "本地零知识密码库 · 输入密码解锁";
    $("#gate-pw").value = "";
    $("#gate-quick-box").hidden = true;
    ["q-platform", "q-username", "q-password", "q-url", "q-phone", "q-email", "q-note"].forEach(id => {
      const el = $("#" + id);
      if (el) el.value = "";
    });
    $("#gate-unlock-kf-box").hidden = true;
    const kfTextEl = $("#unlock-kf-text");
    if (kfTextEl) kfTextEl.value = "";
    unlockKeyfileData = null;
    // 新版救援密钥可登记多把（锁定态下只能从明文头投影里数出数量），旧版 v1 也可能是唯一那把：
    // 两种存在都说明「有密钥能开库」，入口就得露出来，否则用户以为只能输密码。
    $("#gate-unlock-kf").hidden = !((state.status && state.status.has_keyfile) || (state.status && Number(state.status.kf_count) > 0));
    gateWordMode = false;
    const gw = $("#gate-words");
    if (gw) { gw.hidden = true; gw.innerHTML = ""; }
    const gatePwWrap = $("#gate-pw").closest(".pw-wrap") || $("#gate-pw");
    gatePwWrap.hidden = false;
    const toggle = $("#gate-word-toggle");
    if (toggle) {
      const canWords = !!(state.status && state.status.pw_mode === "words");
      toggle.hidden = !canWords;
      toggle.textContent = "改成按助记词组输入主密码";
    }
    const hintBox = $("#gate-hint-text");
    if (hintBox) {
      const ht = (state.status && state.status.hint_text) || "";
      hintBox.hidden = !ht;
      hintBox.textContent = ht ? `提示：${ht}` : "";
    }
    const envTip = $("#gate-env-tip");
    if (envTip) {
      if (state.status && state.status.env_changed) {
        envTip.hidden = false;
        envTip.textContent = "这台机器的环境变了（换过硬件或重装过系统），简易密码已自动失效。请先用主密码解锁，进去后在设置里重设一次简易密码即可。";
      } else {
        envTip.hidden = true;
      }
    }
    setTimeout(() => $("#gate-pw").focus(), 40);
  } else if (mode === "reset") {
    $("#gate-tip").textContent = "忘记简易密码 · 验证主密码重置";
    const hint = (state.status && state.status.hint) || "";
    $("#hint-line").hidden = !hint;
    renderHintBoxes(hint);
    const htLine = $("#hint-text-line");
    if (htLine) {
      const ht = (state.status && state.status.hint_text) || "";
      htLine.hidden = !ht;
      htLine.textContent = ht ? `提示词：${ht}` : "";
    }
    $("#gate-keyfile-box").hidden = true;
    keyfileData = null;
    ["reset-master", "reset-quick", "kf-master", "kf-check", "kf-quick", "kf-pos"].forEach(id => { $("#" + id).value = ""; });
    mountHintPreview({
      primaryInput: $("#kf-master"),
      posInput: $("#kf-pos"),
      container: $("#kf-hint-preview"),
      savedHint: hint,
    });
    setTimeout(() => $("#reset-master").focus(), 40);
  } else if (mode === "setup") {
    $("#gate-tip").textContent = "当前库尚未设定日常简易密码";
    $("#hint-line").hidden = true;
    ["reset-master", "reset-quick"].forEach(id => { $("#" + id).value = ""; });
    setTimeout(() => $("#reset-master").focus(), 40);
  }
}

async function submitLogin() {
  const err = $("#gate-err");
  err.textContent = "";
  let pw = "";
  if (gateWordMode) {
    const parts = collectWordRows("#gate-words", ".gate-word");
    if (parts.some(x => !x)) { err.textContent = "每一组都要填"; return; }
    pw = parts.join("");
  } else {
    pw = $("#gate-pw").value;
  }
  if (!pw) { err.textContent = "请输入密码"; return; }
  const r = await api("/api/unlock", { password: pw });
  if (r.error) { err.textContent = r.error; return; }
  if (r.needs_quick_setup) {
    state.status = await api("/api/status");
    state.pending = state.status.pending || 0;
    showGate("setup");
    return;
  }
  enter();
}

async function submitInit() {
  const err = $("#gate-err");
  err.textContent = "";
  const mode = state.initPwMode === "words" ? "words" : "single";
  let master = "";
  if (mode === "words") {
    const a = collectWordRows("#init-word-rows", ".word-a");
    const b = collectWordRows("#init-word-rows", ".word-b");
    if (a.some(x => !x)) { err.textContent = "每一组都要填，空组请删掉"; return; }
    if (a.join("") !== b.join("")) { err.textContent = "两遍助记词不一致，请核对"; return; }
    master = a.join("");
  } else {
    master = $("#init-master").value;
    if (master !== $("#init-master2").value) { err.textContent = "两次主密码不一致"; return; }
  }
  const quick = $("#init-quick").value;
  if (master.length < 8) { err.textContent = "主密码至少 8 位（几组助记词拼起来算总长）"; return; }
  if (quick.length < 4) { err.textContent = "简易密码至少 4 位"; return; }
  if (quick === master) { err.textContent = "简易密码不能和主密码相同"; return; }
  const payload = {
    master,
    quick,
    hint_text: $("#init-hint-text").value.trim(),
    pw_mode: mode,
  };
  if (mode === "words") payload.pw_groups = initWordCount;
  const r = await api("/api/init", payload);
  if (r.error) { err.textContent = r.error; return; }
  enter();
}

async function submitReset() {
  const master = $("#reset-master").value;
  const quick = $("#reset-quick").value;
  const err = $("#gate-err");
  err.textContent = "";
  if (!master) { err.textContent = "请输入主密码"; return; }
  if (quick.length < 4) { err.textContent = "简易密码至少 4 位"; return; }
  const r = await api("/api/quick", { master, quick });
  if (r.error) { err.textContent = r.error; return; }
  toast("简易密码已重置", "success");
  enter();
}

async function enter() {
  authEpoch += 1;
  keyfileData = null;
  unlockKeyfileData = null;
  $("#gate").hidden = true;
  $("#app").hidden = false;
  state._justEntered = true;
  state.privacyMask = true;
  state.revealedAccountIds.clear();
  state.revealedIdentityIds.clear();
  state.selectedIds.clear();
  syncMaskAttrsOnApp();
  if (typeof closeContextMenu === "function") closeContextMenu();
  if (_initQuery) {
    state.query = _initQuery;
    $("#search").value = _initQuery;
    _initQuery = "";
  }
  state.status = await api("/api/status");
  state.csrfToken = state.status.csrf_token || state.csrfToken;
  state.pending = state.status.pending || 0;
  $("#sb-brand").textContent = state.status.name || "密码本";
  // 用救援密钥进来的会话要提醒重设主密码；状态刚拉过，这里判 unlock_mode 才准
  syncUnlockBanner();
  await loadData();
  broadcastSync("unlocked");
  maybeShowPending();
}

/**
 * 解锁后如果有人通过「快速添加」接口往暂存区塞了东西，弹窗逐条确认。
 * 暂存是未认证就写进来的，没经验证，所以不能自动入库。
 */
async function maybeShowPending() {
  const st = state.status || {};
  if (!st.pending) return;
  let items = [];
  try {
    const r = await api("/api/pending_list");
    items = r.items || [];
  } catch (e) {
    return;
  }
  if (!items.length) return;

  const rows = items.map(it => `
    <label class="pend-row">
      <input type="checkbox" class="pend-chk" value="${it.idx}" checked>
      <span class="pend-main">${escapeHtml(it.platform || "未命名")}</span>
      <span class="pend-sub muted small">${escapeHtml(it.username || "")}${it.created_at ? " · " + escapeHtml(it.created_at) : ""}</span>
    </label>`).join("");

  const allRow = items.length > 1 ? `
    <label class="pend-row pend-all">
      <input type="checkbox" id="pend-all" checked>
      <span class="pend-main">全选 / 全不选</span>
      <span class="pend-sub muted small">共 ${items.length} 条</span>
    </label>` : "";

  openModal(`有 ${items.length} 条待确认的账号`, `
    <p class="muted small" style="margin:0 0 10px">这些是通过「快速添加」接口进来的，写入时没有密码保护。勾选确认后才会加密入库。</p>
    <div class="pend-list">${allRow}${rows}</div>
  `, async () => {
    const picked = [...document.querySelectorAll(".pend-chk:checked")].map(x => Number(x.value));
    if (!picked.length) return toast("没有选中任何一条", "warn");
    const rr = await api("/api/pending_commit", { indexes: picked });
    if (rr.error) return toast(rr.error, "error");
    closeModal();
    toast(`已入库 ${rr.committed} 条${rr.left ? `，还剩 ${rr.left} 条` : ""}`, "success", 4000);
    state.status = await api("/api/status");
    state.pending = state.status.pending || 0;
    await loadData();
    broadcastSync("reload");
  }, { saveText: "确认入库选中" });

  const cancelBtn = $("#modal-cancel");
  if (cancelBtn) {
    cancelBtn.textContent = "全部丢弃";
    cancelBtn.onclick = async () => {
      if (!(await confirmDialog("丢弃全部暂存", `确定丢弃这 ${items.length} 条暂存账号？丢弃后无法找回。`, "全部丢弃"))) {
        maybeShowPending();
        return;
      }
      await api("/api/pending_discard", { indexes: null });
      toast("已丢弃全部暂存", "warn");
      state.status = await api("/api/status");
      state.pending = state.status.pending || 0;
      await loadData();
      broadcastSync("reload");
    };
  }

  // 大批量时逐条取消太麻烦，给一个全选/全不选的总开关
  const allBox = $("#pend-all");
  if (allBox) {
    allBox.onchange = () => {
      document.querySelectorAll(".pend-chk").forEach(x => { x.checked = allBox.checked; });
    };
  }
}

function lockUI(fromSync = false) {
  authEpoch += 1;
  detailGen += 1;
  stopTotpTimer();
  stopVerifierTimer();
  vfPreviewData = null;
  vfLastRaw = "";
  vfStored = [];
  keyfileData = null;
  unlockKeyfileData = null;
  _modalCancelCb = null;
  _modalDownOnBackdrop = false;
  state.accounts = [];
  state.identities = [];
  state.links = [];
  state.categories = [];
  state.uncategorizedIndex = null;
  state.audit = { summary: {}, reused_groups: [], account_health: {} };
  rebuildDataIndexes();
  // 泄露检测结果是本次解锁的内存态，锁库就清干净，绝不让上一轮结果留到下一次解锁
  state.breach = null;
  stopBreachPoll();
  state.sel = null;
  state.selectedIds.clear();
  state.privacyDefaultOn = true;
  state.maskFields = { ...DEFAULT_MASK_FIELDS };
  state.privacyMask = true;
  state._justEntered = false;
  state.revealedAccountIds.clear();
  state.revealedIdentityIds.clear();
  syncMaskAttrsOnApp();
  closeContextMenu();
  renderBatchBar();
  focusNode = null;
  graphFocalId = null;
  graphStabilized = false;
  graphUserTransformed = false;
  graphUserScale = null;
  graphPendingLocate = null;
  stopGraphFocalPulse();
  stopGraphWeightAnim();
  graphWeights = {};
  graphFocusedMode = false;
  graphHoveredId = null;
  graphFitZoom = 1;
  graphNodeCache = [];
  graphNodeMap = new Map();
  graphEdgeCache = [];
  graphAdj = new Map();
  graphAllAdj = new Map();
  _graphSig = "";
  _graphMetaSig = "";
  if (network) { network.destroy(); network = null; }
  $("#detail").hidden = true;
  // 锁上就把界面上已经解密的内容一并撤掉：只把 #app 藏起来，DOM 里还留着账号名、
  // 分组、图谱节点和开着的弹窗，F12 或截图一样能看到。
  for (const sel of ["#accounts-wrap", "#sb-cats", "#identities-wrap", "#audit-wrap", "#verifier-wrap", "#graph", "#detail"]) {
    const box = $(sel);
    if (box) box.innerHTML = "";
  }
  const modalEl = $("#modal");
  if (modalEl) modalEl.hidden = true;
  const modalBody = $("#modal-body");
  if (modalBody) modalBody.innerHTML = "";
  // 重新锁上就忘了上次的「已关闭」：下次再拿密钥进来还得提醒一次
  _unlockBannerDismissed = false;
  const lockBanner = $("#unlock-banner");
  if (lockBanner) lockBanner.hidden = true;
  if (clipboardTimer || clipboardCountdown > 0) clearClipboardNow();
  else renderClipPill();
  setPrivacyShield(false);
  closeMobileSidebar();
  state.syncDirty = false;
  const syncDot = $("#sb-sync-dot");
  if (syncDot) syncDot.hidden = true;
  if (!fromSync) broadcastSync("locked");
  showGate("login");
}

async function refreshSyncBadge() {
  try {
    const st = await api("/api/sync/status", undefined, true);
    state.syncDir = st.sync_dir || "";
    state.syncDirty = !!st.needs_backup;
    const dot = $("#sb-sync-dot");
    if (dot) dot.hidden = !state.syncDirty;
    return st;
  } catch (e) {
    return null;
  }
}

/* ---------------- 数据加载与 O(1) 索引 ---------------- */
const EMPTY_ARR = Object.freeze([]);

function rebuildDataIndexes() {
  const accById = new Map();
  const identById = new Map();
  const identsByAcc = new Map();
  const accsByIdent = new Map();
  const searchAcc = new Map();
  const searchIdent = new Map();

  for (const a of state.accounts) accById.set(a.id, a);
  for (const i of state.identities) identById.set(i.id, i);

  for (const l of state.links) {
    const a = accById.get(l.account_id);
    const i = identById.get(l.identity_id);
    if (!a || !i) continue;
    let ia = identsByAcc.get(l.account_id);
    if (!ia) { ia = []; identsByAcc.set(l.account_id, ia); }
    ia.push(i);
    let ai = accsByIdent.get(l.identity_id);
    if (!ai) { ai = []; accsByIdent.set(l.identity_id, ai); }
    ai.push(a);
  }

  // O(A + I) 预计算原生邮箱合一映射
  const nativeEmailHostByVal = new Map();
  for (const a of state.accounts) {
    if (!isNativeEmailAccount(a.platform, a.username)) continue;
    const key = (a.username || "").trim().toLowerCase();
    if (key && !nativeEmailHostByVal.has(key)) nativeEmailHostByVal.set(key, a);
  }
  const identToAcc = {};
  const accToIdent = {};
  for (const ident of state.identities) {
    if (ident.kind !== "email") continue;
    const valLower = (ident.value || "").trim().toLowerCase();
    if (!valLower) continue;
    const host = nativeEmailHostByVal.get(valLower);
    if (host && !accToIdent[host.id]) {
      identToAcc[ident.id] = host.id;
      accToIdent[host.id] = ident;
    }
  }

  for (const a of state.accounts) {
    const ids = identsByAcc.get(a.id) || EMPTY_ARR;
    const parts = [a.platform, a.username, a.url, a.category, a.note];
    for (const i of ids) parts.push(i.value, i.label, i.owner_note);
    searchAcc.set(a.id, parts.filter(Boolean).join("\n").toLowerCase());
  }
  for (const i of state.identities) {
    const accts = accsByIdent.get(i.id) || EMPTY_ARR;
    const parts = [i.value, i.label, i.owner_note, i.note];
    for (const a of accts) parts.push(a.platform);
    searchIdent.set(i.id, parts.filter(Boolean).join("\n").toLowerCase());
  }

  state.idx = {
    accById,
    identById,
    identsByAcc,
    accsByIdent,
    merged: { identToAcc, accToIdent },
    searchAcc,
    searchIdent,
  };
  state.dataVersion += 1;
}

async function loadData() {
  const d = await api("/api/graph");
  state.accounts = d.accounts || [];
  state.identities = d.identities || [];
  state.links = d.links || [];
  state.categories = d.categories || [];
  state.uncategorizedIndex = d.uncategorized_index ?? null;
  const pm = d.privacy_mask_config;
  if (pm && typeof pm === "object") {
    state.privacyDefaultOn = pm.default_on !== undefined ? !!pm.default_on : true;
    state.maskFields = normalizeMaskFields(pm.fields);
  }
  if (state._justEntered) {
    state.privacyMask = state.privacyDefaultOn;
    state._justEntered = false;
  }
  syncMaskAttrsOnApp();
  state.audit = d.audit || { summary: {}, reused_groups: [], account_health: {} };
  rebuildDataIndexes();

  for (const id of [...state.selectedIds]) {
    if (!state.idx.accById.has(id)) state.selectedIds.delete(id);
  }
  for (const id of [...state.revealedAccountIds]) {
    if (!state.idx.accById.has(id)) state.revealedAccountIds.delete(id);
  }
  for (const id of [...state.revealedIdentityIds]) {
    if (!state.idx.identById.has(id)) state.revealedIdentityIds.delete(id);
  }

  if (_initSel) {
    const type = _initSel[0] === "a" ? "account" : "identity";
    const id = Number(_initSel.slice(1));
    const has = type === "account" ? state.idx.accById.has(id) : state.idx.identById.has(id);
    if (has) state.sel = { type, id };
    _initSel = null;
  }
  render();
  refreshSyncBadge();
}

function identitiesOf(accountId) {
  return state.idx.identsByAcc.get(accountId) || EMPTY_ARR;
}

function accountsOf(identityId) {
  return state.idx.accsByIdent.get(identityId) || EMPTY_ARR;
}

function matchAccount(a) {
  if (state.catFilter) {
    const cat = (a.category && a.category !== "未分类") ? a.category : "未分类";
    if (cat !== state.catFilter) return false;
  }
  if (state.nav === "pinned" && !a.pinned) return false;
  if (state.onlyIssues) {
    const h = (state.audit.account_health || {})[String(a.id)];
    if (!h || !h.issues || !h.issues.length) return false;
  }
  if (!state.query) return true;
  const hay = state.idx.searchAcc.get(a.id) || "";
  return hay.includes(state.query.toLowerCase());
}

/* ---------------- 隐私遮罩总开关、自定义范围与单条显隐 ---------------- */
function privacyToggleButtonHtml() {
  const on = !!state.privacyMask;
  return `<span class="privacy-ctl ${on ? "on" : ""}">
    <button type="button" class="privacy-eye-btn" data-toggle-privacy title="${on ? "当前已按设定范围遮蔽，点击清晰显示（右键可调范围）" : "点击恢复毛玻璃隐私遮罩"}">${on ? ICONS.eyeOff : ICONS.eye}<span>${on ? "隐私遮蔽" : "已显明文"}</span></button>
    <button type="button" class="privacy-cfg-btn" data-open-privacy-menu title="设置哪些内容需要遮蔽">▾</button>
  </span>`;
}

async function savePrivacyMaskConfig(nextDefaultOn, nextFields, onToggle = null) {
  const fields = { ...DEFAULT_MASK_FIELDS };
  for (const { key } of MASK_FIELD_DEFS) {
    fields[key] = !!(nextFields && nextFields[key]);
  }
  if (!Object.values(fields).some(Boolean)) {
    toast("请至少保留一项需要遮蔽的内容", "warn");
    return false;
  }
  state.privacyDefaultOn = !!nextDefaultOn;
  state.maskFields = fields;
  syncMaskAttrsOnApp();
  if (typeof onToggle === "function") onToggle();
  else render();

  try {
    const r = await api("/api/preferences", {
      privacy_mask_config: {
        default_on: state.privacyDefaultOn,
        fields: state.maskFields,
      },
    });
    if (r && r.error) {
      toast(r.error, "error");
      return false;
    }
    if (r && r.privacy_mask_config) {
      state.privacyDefaultOn = !!r.privacy_mask_config.default_on;
      state.maskFields = normalizeMaskFields(r.privacy_mask_config.fields);
      syncMaskAttrsOnApp();
    }
    refreshSyncBadge();
    broadcastSync("reload");
    return true;
  } catch (e) {
    return false;
  }
}

function openPrivacyScopeMenu(x, y, onToggle = null) {
  const menu = $("#ctx-menu");
  if (!menu) return;
  const drawMenu = () => {
    menu.innerHTML = `
      <div class="ctx-head">遮蔽内容范围（立即保存）</div>
      ${MASK_FIELD_DEFS.map(d => {
        const checked = !!state.maskFields[d.key];
        return `<button type="button" class="ctx-item" data-pm-field="${d.key}" title="${escapeAttr(d.tip)}">
          <span class="ctx-mark" style="width:14px;text-align:center">${checked ? "✓" : ""}</span>
          <span class="ctx-label">${escapeHtml(d.label)}</span>
        </button>`;
      }).join("")}
      <div class="ctx-sep"></div>
      <button type="button" class="ctx-item" data-pm-settings>${ICONS.edit}<span class="ctx-label">打开全局隐私防护设置…</span></button>
    `;
    menu.querySelectorAll("[data-pm-field]").forEach(btn => {
      btn.onclick = async e => {
        e.stopPropagation();
        const k = btn.dataset.pmField;
        const next = { ...state.maskFields, [k]: !state.maskFields[k] };
        const ok = await savePrivacyMaskConfig(state.privacyDefaultOn, next, onToggle);
        if (ok) drawMenu();
      };
    });
    const setBtn = menu.querySelector("[data-pm-settings]");
    if (setBtn) {
      setBtn.onclick = e => {
        e.stopPropagation();
        closeContextMenu();
        openSettingsModal("sec");
      };
    }
  };
  drawMenu();
  positionContextMenu(menu, x, y);
}

function bindPrivacyToggle(root = document, onToggle = null) {
  root.querySelectorAll("[data-toggle-privacy]").forEach(btn => {
    btn.onclick = e => {
      e.stopPropagation();
      closeContextMenu();
      state.privacyMask = !state.privacyMask;
      state.revealedAccountIds.clear();
      state.revealedIdentityIds.clear();
      if (typeof onToggle === "function") onToggle();
      else render();
    };
    btn.oncontextmenu = e => {
      e.preventDefault();
      e.stopPropagation();
      openPrivacyScopeMenu(e.clientX, e.clientY, onToggle);
    };
  });
  root.querySelectorAll("[data-open-privacy-menu]").forEach(btn => {
    btn.onclick = e => {
      e.stopPropagation();
      const rect = btn.getBoundingClientRect();
      openPrivacyScopeMenu(rect.right - 210, rect.bottom + 6, onToggle);
    };
  });
}

/* ---------------- 侧边栏分组排序与右键菜单 ---------------- */
function getOrderedSidebarCategories() {
  const catMap = {};
  state.accounts.forEach(a => {
    const c = (a.category && a.category !== "未分类") ? a.category : "未分类";
    catMap[c] = (catMap[c] || 0) + 1;
  });
  const named = [];
  const seen = new Set();
  for (const c of state.categories || []) {
    if (!c || c === "未分类" || seen.has(c)) continue;
    seen.add(c);
    named.push(c);
  }
  const extra = Object.entries(catMap)
    .filter(([c]) => c !== "未分类" && !seen.has(c))
    .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0], "zh-Hans-CN"))
    .map(([c]) => c);
  const allNamed = [...named, ...extra];

  const uncatCnt = catMap["未分类"] || 0;
  const showUncat = uncatCnt > 0 || state.catFilter === "未分类";
  const result = allNamed.map(name => ({ name, count: catMap[name] || 0, isUncat: false }));
  if (showUncat) {
    const rawIdx = state.uncategorizedIndex;
    const insertAt = (typeof rawIdx === "number" && rawIdx >= 0)
      ? Math.min(rawIdx, result.length)
      : result.length;
    result.splice(insertAt, 0, { name: "未分类", count: uncatCnt, isUncat: true });
  }
  return result;
}

function closeContextMenu() {
  const menu = $("#ctx-menu");
  if (!menu) return;
  menu.hidden = true;
  menu.innerHTML = "";
}

function positionContextMenu(menu, x, y, anchorAbove = false) {
  menu.hidden = false;
  const pad = 8;
  const mw = menu.offsetWidth || 210;
  const mh = menu.offsetHeight || 240;
  const targetY = anchorAbove ? (y - mh) : y;
  const left = Math.max(pad, Math.min(x, window.innerWidth - mw - pad));
  const top = Math.max(pad, Math.min(targetY, window.innerHeight - mh - pad));
  menu.style.left = left + "px";
  menu.style.top = top + "px";
}

function openPromptModal({ title, label, value = "", placeholder = "", saveText = "保存", maxlength = 60, selectAll = false, onSubmit }) {
  openModal(title, `
    <div class="field">
      <label>${escapeHtml(label)}</label>
      <input id="prompt-modal-inp" maxlength="${maxlength}" value="${escapeAttr(value)}" placeholder="${escapeAttr(placeholder)}" autocomplete="off">
    </div>
  `, async () => {
    const val = (($("#prompt-modal-inp") || {}).value || "").trim();
    await onSubmit(val);
  }, { saveText });
  const inp = $("#prompt-modal-inp");
  if (inp) {
    inp.onkeydown = e => { if (e.key === "Enter") { e.preventDefault(); $("#modal-save").click(); } };
    setTimeout(() => { inp.focus(); if (selectAll) inp.select(); }, 40);
  }
}

function openCategoryCreateModal(onCreated = null) {
  openPromptModal({
    title: "新建分组",
    label: "分组名称（支持创建空分组，稍后往里加账号）",
    placeholder: "如：银行金融 / 开发平台 / 常用邮箱",
    saveText: "创建分组",
    onSubmit: async name => {
      if (!name) return toast("分组名称不能为空", "warn");
      if (name === "未分类") return toast("「未分类」为系统保留名称", "warn");
      const r = await api("/api/category_create", { name });
      if (r.error) return toast(r.error, "error");
      closeModal();
      toast(`已创建分组「${r.name}」`, "success");
      await loadData();
      broadcastSync("reload");
      if (typeof onCreated === "function") onCreated(r.name);
    },
  });
}

function openCategoryRenameModal(oldName) {
  const isUncat = oldName === "未分类";
  openPromptModal({
    title: isUncat ? "把「未分类」账号移入分组" : `重命名分组 · ${oldName}`,
    label: isUncat ? "目标分组名称（全部未分类账号将归入此组）" : "新分组名称（组内全部账号同步更新）",
    value: isUncat ? "" : oldName,
    placeholder: "输入新名称",
    saveText: "保存名称",
    selectAll: !isUncat,
    onSubmit: async newName => {
      if (!newName) return toast("新分组名称不能为空", "warn");
      if (newName === "未分类") return toast("「未分类」为系统保留名称", "warn");
      const r = await api("/api/category_rename", { old_name: oldName, new_name: newName });
      if (r.error) return toast(r.error, "error");
      if (state.catFilter === oldName) state.catFilter = r.name;
      closeModal();
      toast(`已更新为「${r.name}」（同步 ${r.updated_accounts || 0} 个账号）`, "success");
      await loadData();
      broadcastSync("reload");
    },
  });
}

async function handleDeleteCategory(cat, count) {
  if (!cat || cat === "未分类") return;
  const ok = await confirmDialog(
    "删除分组",
    `确定删除分组「${cat}」？\n\n安全保证：删除分组绝对不会删除组里的任何账号！原组内 ${count} 个账号将全部保留并自动归回「未分类」。`,
    "确认删除分组",
  );
  if (!ok) return;
  const r = await api("/api/category_delete", { name: cat });
  if (r.error) return toast(r.error, "error");
  if (state.catFilter === cat) state.catFilter = "";
  toast(`已删除分组「${cat}」，${r.moved_to_uncategorized || 0} 个账号已归回「未分类」`, "success", 3400);
  await loadData();
  broadcastSync("reload");
}

function openCategoryContextMenu(x, y, cat, count) {
  const menu = $("#ctx-menu");
  if (!menu) return;
  const isUncat = cat === "未分类";
  menu.innerHTML = `
    <div class="ctx-head">${escapeHtml(cat)}（${count} 个账号）</div>
    <button type="button" class="ctx-item" data-cact="add">${ICONS.plus}<span class="ctx-label">在此分组添加账号</span></button>
    <button type="button" class="ctx-item" data-cact="rename">${ICONS.edit}<span class="ctx-label">${isUncat ? "全部归入指定分组…" : "编辑 / 改名…"}</span></button>
    <div class="ctx-sep"></div>
    <button type="button" class="ctx-item danger" data-cact="delete" ${isUncat ? "disabled title=\"默认兜底分组不可删除\"" : ""}>${ICONS.trash}<span class="ctx-label">删除分组（账号归未分类）</span></button>
  `;
  positionContextMenu(menu, x, y);
  menu.querySelector('[data-cact="add"]').onclick = () => {
    closeContextMenu();
    openAccountModal(null, { category: isUncat ? "" : cat });
  };
  menu.querySelector('[data-cact="rename"]').onclick = () => {
    closeContextMenu();
    openCategoryRenameModal(cat);
  };
  const delBtn = menu.querySelector('[data-cact="delete"]');
  if (delBtn && !isUncat) {
    delBtn.onclick = () => {
      closeContextMenu();
      handleDeleteCategory(cat, count);
    };
  }
}

async function applyBatchCategory(accountIds, category) {
  const ids = [...new Set((accountIds || []).map(Number).filter(n => n > 0))];
  if (!ids.length) return;
  const r = await api("/api/accounts_batch_category", { account_ids: ids, category });
  if (r.error) return toast(r.error, "error");
  const label = r.category ? `「${r.category}」` : "「未分类」";
  toast(`已将 ${ids.length} 个账号移入 ${label}`, "success");
  state.selectedIds.clear();
  renderBatchBar();
  await loadData();
  broadcastSync("reload");
}

function openAccountCategoryMenu(x, y, targetIds, anchorAbove = false) {
  const menu = $("#ctx-menu");
  if (!menu || !targetIds.length) return;
  const targets = targetIds.map(id => state.idx.accById.get(id)).filter(Boolean);
  const allUncat = targets.length > 0 && targets.every(a => !a.category || a.category === "未分类");
  const namedCats = getOrderedSidebarCategories().filter(c => !c.isUncat);
  const headText = targets.length === 1
    ? (state.privacyMask && state.maskFields.platform && !state.revealedAccountIds.has(targets[0].id)
      ? "已选 1 个账号 · 移动到分组"
      : `${targets[0].platform} · 移动到分组`)
    : `已选 ${targets.length} 个账号 · 批量改分组`;

  menu.innerHTML = `
    <div class="ctx-head">${escapeHtml(headText)}</div>
    <button type="button" class="ctx-item" data-bact="new">${ICONS.plus}<span class="ctx-label">新建分组并移入…</span></button>
    <div class="ctx-sep"></div>
    ${namedCats.map(c => {
      const allIn = targets.length > 0 && targets.every(a => a.category === c.name);
      return `<button type="button" class="ctx-item" data-bcat="${escapeAttr(c.name)}">
        <span class="cat-dot" style="background:${catStroke(c.name)}"></span>
        <span class="ctx-label">${escapeHtml(c.name)}</span>
        ${allIn ? `<span class="ctx-mark">✓</span>` : `<span class="ctx-sub">${c.count}</span>`}
      </button>`;
    }).join("") || `<div class="muted small" style="padding:5px 9px">暂无命名分组</div>`}
    <div class="ctx-sep"></div>
    <button type="button" class="ctx-item" data-bcat="">
      <span class="cat-dot" style="background:${catStroke("")}"></span>
      <span class="ctx-label">归回「未分类」</span>
      ${allUncat ? `<span class="ctx-mark">✓</span>` : ""}
    </button>
    ${targets.length === 1 ? `
      <div class="ctx-sep"></div>
      <button type="button" class="ctx-item" data-bact="edit">${ICONS.edit}<span class="ctx-label">编辑账号详情</span></button>
    ` : ""}
  `;
  positionContextMenu(menu, x, y, anchorAbove);

  menu.querySelector('[data-bact="new"]').onclick = () => {
    closeContextMenu();
    openPromptModal({
      title: `新建分组并移入（${targets.length} 个账号）`,
      label: "新分组名称",
      placeholder: "输入分组名称",
      saveText: "创建并移入",
      onSubmit: async name => {
        if (!name) return toast("分组名称不能为空", "warn");
        if (name === "未分类") return toast("「未分类」为系统保留名称", "warn");
        closeModal();
        await applyBatchCategory(targetIds, name);
      },
    });
  };

  menu.querySelectorAll("[data-bcat]").forEach(btn => {
    btn.onclick = () => {
      const cat = btn.dataset.bcat;
      closeContextMenu();
      applyBatchCategory(targetIds, cat);
    };
  });

  const editBtn = menu.querySelector('[data-bact="edit"]');
  if (editBtn && targets.length === 1) {
    editBtn.onclick = () => {
      closeContextMenu();
      openAccountModal(targets[0].id);
    };
  }
}

function pruneSelectionToFilter() {
  if (!state.selectedIds.size) return;
  const visible = new Set(state.accounts.filter(matchAccount).map(a => a.id));
  let changed = false;
  for (const id of [...state.selectedIds]) {
    if (!visible.has(id)) { state.selectedIds.delete(id); changed = true; }
  }
  if (changed) renderBatchBar();
}

function renderBatchBar() {
  const bar = $("#batch-bar");
  if (!bar) return;
  const isAccView = state.nav === "all" || state.nav === "pinned";
  if (!isAccView || state.selectedIds.size === 0 || ($("#app") && $("#app").hidden)) {
    bar.hidden = true;
    bar.innerHTML = "";
    return;
  }
  bar.hidden = false;
  bar.classList.toggle("above-clip", clipboardCountdown > 0);
  bar.innerHTML = `
    <span class="batch-count">已选 <strong>${state.selectedIds.size}</strong> 个账号</span>
    <button type="button" class="sm" id="batch-select-all">全选当前</button>
    <button type="button" class="sm primary" id="batch-move-btn">${ICONS.folder} 批量改分组 ▾</button>
    <button type="button" class="sm ghost" id="batch-cancel-btn">取消 (Esc)</button>
  `;
  $("#batch-select-all", bar).onclick = e => {
    e.stopPropagation();
    const visible = state.accounts.filter(matchAccount);
    visible.forEach(a => state.selectedIds.add(a.id));
    syncMultiSelectionDom();
  };
  $("#batch-move-btn", bar).onclick = e => {
    e.stopPropagation();
    const rect = e.currentTarget.getBoundingClientRect();
    openAccountCategoryMenu(rect.left, rect.top - 8, [...state.selectedIds], true);
  };
  $("#batch-cancel-btn", bar).onclick = e => {
    e.stopPropagation();
    state.selectedIds.clear();
    closeContextMenu();
    syncMultiSelectionDom();
  };
}

function syncMultiSelectionDom() {
  const wrap = $("#accounts-wrap");
  if (wrap) {
    wrap.querySelectorAll("[data-aid]").forEach(el => {
      const aid = Number(el.dataset.aid);
      const isMulti = state.selectedIds.has(aid);
      el.classList.toggle("multi-sel", isMulti);
      const av = el.querySelector(".plat-avatar");
      if (av) {
        let badge = av.querySelector(".sel-check-badge");
        if (isMulti && !badge) {
          badge = document.createElement("span");
          badge.className = "sel-check-badge";
          badge.textContent = "✓";
          av.appendChild(badge);
        } else if (!isMulti && badge) {
          badge.remove();
        }
      }
    });
  }
  renderBatchBar();
}

/* ---------------- 侧边栏与主渲染 ---------------- */
function closeMobileSidebar() {
  const appEl = $("#app");
  if (appEl) appEl.classList.remove("sb-open");
  const bd = $("#sb-backdrop");
  if (bd) bd.hidden = true;
}

function toggleMobileSidebar() {
  const appEl = $("#app");
  const bd = $("#sb-backdrop");
  if (!appEl) return;
  const next = !appEl.classList.contains("sb-open");
  appEl.classList.toggle("sb-open", next);
  if (bd) bd.hidden = !next;
}

function ensureSidebarDelegation() {
  const navEl = $("#sb-nav");
  if (navEl && !navEl.dataset.delegated) {
    navEl.dataset.delegated = "1";
    navEl.onclick = e => {
      const btn = e.target.closest("[data-nav]");
      if (!btn) return;
      state.nav = btn.dataset.nav;
      closeMobileSidebar();
      pruneSelectionToFilter();
      render();
    };
  }
  const clrBtn = $("#sb-cat-clear");
  if (clrBtn && !clrBtn.dataset.delegated) {
    clrBtn.dataset.delegated = "1";
    clrBtn.onclick = () => { state.catFilter = ""; pruneSelectionToFilter(); render(); };
  }
  const addCatBtn = $("#sb-cat-add");
  if (addCatBtn && !addCatBtn.dataset.delegated) {
    addCatBtn.dataset.delegated = "1";
    addCatBtn.onclick = () => openCategoryCreateModal();
  }

  const catWrap = $("#sb-cats");
  if (!catWrap || catWrap.dataset.delegated) return;
  catWrap.dataset.delegated = "1";
  const clearDragMarks = () => {
    catWrap.querySelectorAll(".sb-cat-row").forEach(el => {
      el.classList.remove("dragging", "drag-over-top", "drag-over-bottom");
    });
  };

  catWrap.onclick = e => {
    const more = e.target.closest("[data-cat-more]");
    if (more) {
      e.stopPropagation();
      const row = more.closest("[data-cat]");
      const c = more.dataset.catMore;
      const cnt = Number((row && row.dataset.catCount) || 0);
      const r = more.getBoundingClientRect();
      openCategoryContextMenu(r.right + 4, r.top, c, cnt);
      return;
    }
    const row = e.target.closest("[data-cat]");
    if (!row) return;
    const c = row.dataset.cat;
    state.catFilter = state.catFilter === c ? "" : c;
    if (state.nav !== "all" && state.nav !== "pinned") state.nav = "all";
    closeMobileSidebar();
    pruneSelectionToFilter();
    render();
  };

  catWrap.oncontextmenu = e => {
    const row = e.target.closest("[data-cat]");
    if (!row) return;
    e.preventDefault();
    e.stopPropagation();
    openCategoryContextMenu(e.clientX, e.clientY, row.dataset.cat, Number(row.dataset.catCount || 0));
  };

  catWrap.ondragstart = e => {
    const row = e.target.closest(".sb-cat-row");
    if (!row) return;
    _draggedCat = row.dataset.cat;
    row.classList.add("dragging");
    if (e.dataTransfer) {
      e.dataTransfer.effectAllowed = "move";
      e.dataTransfer.setData("text/plain", _draggedCat);
    }
  };

  catWrap.ondragover = e => {
    const row = e.target.closest(".sb-cat-row");
    if (!row || !_draggedCat || _draggedCat === row.dataset.cat) return;
    e.preventDefault();
    if (e.dataTransfer) e.dataTransfer.dropEffect = "move";
    const rect = row.getBoundingClientRect();
    const before = (e.clientY - rect.top) < rect.height / 2;
    row.classList.toggle("drag-over-top", before);
    row.classList.toggle("drag-over-bottom", !before);
  };

  catWrap.ondragleave = e => {
    const row = e.target.closest(".sb-cat-row");
    if (!row || (e.relatedTarget && row.contains(e.relatedTarget))) return;
    row.classList.remove("drag-over-top", "drag-over-bottom");
  };

  catWrap.ondrop = async e => {
    const row = e.target.closest(".sb-cat-row");
    if (!row) return;
    e.preventDefault();
    const c = row.dataset.cat;
    const src = _draggedCat;
    _draggedCat = null;
    const rect = row.getBoundingClientRect();
    const before = (e.clientY - rect.top) < rect.height / 2;
    clearDragMarks();
    if (!src || src === c) return;

    const names = getOrderedSidebarCategories().map(x => x.name);
    const fromIdx = names.indexOf(src);
    if (fromIdx < 0) return;
    names.splice(fromIdx, 1);
    let targetIdx = names.indexOf(c);
    if (targetIdx < 0) return;
    if (!before) targetIdx += 1;
    names.splice(targetIdx, 0, src);

    const prevCats = state.categories.slice();
    const prevUncat = state.uncategorizedIndex;
    const uncatPos = names.indexOf("未分类");
    const namedOrder = names.filter(n => n !== "未分类");
    state.categories = namedOrder;
    if (uncatPos >= 0) state.uncategorizedIndex = uncatPos;
    renderSidebar();
    if (state.layout === "matrix" && (state.nav === "all" || state.nav === "pinned")) {
      renderAccountsView();
    }
    try {
      const rr = await api("/api/category_reorder", {
        order: namedOrder,
        uncategorized_index: uncatPos >= 0 ? uncatPos : null,
      });
      if (rr && rr.error) {
        state.categories = prevCats;
        state.uncategorizedIndex = prevUncat;
        renderSidebar();
        toast(rr.error, "error");
      } else {
        refreshSyncBadge();
        broadcastSync("reload");
      }
    } catch (err) {
      state.categories = prevCats;
      state.uncategorizedIndex = prevUncat;
      renderSidebar();
      toast("保存分组顺序失败", "error");
    }
  };

  catWrap.ondragend = () => {
    _draggedCat = null;
    clearDragMarks();
  };
}

function renderSidebar() {
  ensureSidebarDelegation();
  const sum = state.audit.summary || {};
  const healthMap = state.audit.account_health || {};
  let riskCount = 0;
  for (const h of Object.values(healthMap)) {
    const iss = h && h.issues;
    if (iss && (iss.includes("reused") || iss.includes("weak") || iss.includes("missing_pw"))) riskCount += 1;
  }
  const pinnedCount = state.accounts.filter(a => a.pinned).length;

  const navDefs = [
    { id: "all", label: "全部账号", icon: ICONS.all, count: state.accounts.length },
    { id: "pinned", label: "收藏置顶", icon: ICONS.star, count: pinnedCount },
    { id: "graph", label: "关系图谱", icon: ICONS.graph, count: state.links.length },
    { id: "identities", label: "身份簿", icon: ICONS.ident, count: state.identities.length },
    { id: "audit", label: "安全体检", icon: ICONS.shield, count: riskCount > 0 ? riskCount : "优", warnCls: riskCount > 0 ? (sum.reused_accounts ? "danger" : "warn") : "" },
  ];

  $("#sb-nav").innerHTML = navDefs.map(n => `
    <button type="button" class="sb-item ${state.nav === n.id ? "active" : ""}" data-nav="${n.id}">
      ${n.icon}
      <span class="sb-label">${n.label}</span>
      <span class="sb-count ${n.warnCls || ""}">${n.count}</span>
    </button>
  `).join("");

  const cats = getOrderedSidebarCategories();
  $("#sb-cat-clear").hidden = !state.catFilter;

  const catWrap = $("#sb-cats");
  catWrap.classList.toggle("is-masked", !!state.privacyMask);
  catWrap.innerHTML = cats.map(it => {
    const active = state.catFilter === it.name && (state.nav === "all" || state.nav === "pinned");
    return `
      <div draggable="true" class="sb-cat-row ${active ? "active" : ""}" data-cat="${escapeAttr(it.name)}" data-cat-count="${it.count}" title="左键筛选 · 拖动排序 · 右键管理分组">
        <button type="button" class="sb-item sb-cat-item">
          <span class="cat-grip" aria-hidden="true">${ICONS.grip}</span>
          <span class="cat-dot" style="background:${catStroke(it.isUncat ? "" : it.name)}"></span>
          <span class="sb-label"${it.isUncat ? "" : ' data-priv="category"'}>${escapeHtml(it.name)}</span>
          <span class="sb-count">${it.count}</span>
        </button>
        <button type="button" class="cat-more-btn" data-cat-more="${escapeAttr(it.name)}" title="分组菜单">⋯</button>
      </div>`;
  }).join("") || '<div class="muted small" style="padding:4px 10px">暂无分组，点击上方 + 新建</div>';
}

function render() {
  renderSidebar();

  const isAccView = state.nav === "all" || state.nav === "pinned";
  if (state.nav === "verifier") state.sel = null;
  const vfBtn = $("#btn-verifier");
  if (vfBtn) {
    vfBtn.classList.toggle("active", state.nav === "verifier");
    const vc = $("#sb-verifier-count");
    if (vc) {
      const n = state.accounts.filter(a => a.has_totp).length;
      vc.textContent = n;
      vc.hidden = n === 0;
    }
  }
  $("#layout-switch").hidden = !isAccView;
  $("#view-accounts").hidden = !isAccView;
  $("#view-graph").hidden = state.nav !== "graph";
  $("#view-identities").hidden = state.nav !== "identities";
  $("#view-audit").hidden = state.nav !== "audit";
  $("#view-verifier").hidden = state.nav !== "verifier";
  if (state.nav !== "verifier") stopVerifierTimer();

  $("#search-clear").hidden = !state.query;
  $("#search-kbd").hidden = !!state.query;

  document.querySelectorAll("#layout-switch button").forEach(b => {
    b.classList.toggle("on", b.dataset.layout === state.layout);
  });

  if (isAccView) renderAccountsView();
  else if (state.nav === "graph") renderGraph();
  else if (state.nav === "identities") renderIdentitiesView();
  else if (state.nav === "audit") renderAuditView();
  else if (state.nav === "verifier") renderVerifierView();

  renderBatchBar();
  renderDetail();
}

/* ---------------- 账号列表 / 卡片矩阵二合一视图 ---------------- */
function sortAccounts(list) {
  const arr = list.slice();
  arr.sort((a, b) => {
    if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
    if (state.sortBy === "updated") {
      return (b.updated_at || b.created_at || "").localeCompare(a.updated_at || a.created_at || "");
    }
    if (state.sortBy === "created") {
      return (b.created_at || "").localeCompare(a.created_at || "");
    }
    if (state.sortBy === "links") {
      return identitiesOf(b.id).length - identitiesOf(a.id).length;
    }
    return (a.platform || "").localeCompare(b.platform || "", "zh-Hans-CN");
  });
  return arr;
}

function accountRiskBadge(aid) {
  const h = (state.audit.account_health || {})[String(aid)];
  if (!h || !h.issues) return "";
  if (h.issues.includes("reused")) return `<span class="badge danger" title="与其它账号共用密码">共用密码</span>`;
  if (h.issues.includes("missing_pw")) return `<span class="badge warning">未设密码</span>`;
  if (h.issues.includes("weak")) return `<span class="badge warning">弱密码</span>`;
  return "";
}

let _accountsRenderGen = 0;

function renderAccountOpsHtml(a, isMasked) {
  return `
    ${state.privacyMask ? `<button type="button" class="icon-btn priv-peek-btn" data-peek-aid="${a.id}" title="${isMasked ? "临时查看此条" : "恢复遮蔽此条"}">${isMasked ? ICONS.eye : ICONS.eyeOff}</button>` : ""}
    ${a.has_password ? `<button type="button" class="icon-btn" data-copy-pw="${a.id}" title="复制密码（30s自动清除）">${ICONS.copy}</button>` : ""}
    <button type="button" class="icon-btn ${a.pinned ? "active" : ""}" data-pin="${a.id}" title="${a.pinned ? "取消置顶" : "收藏置顶"}">${a.pinned ? ICONS.starFill : ICONS.star}</button>
    <button type="button" class="icon-btn" data-locate="${a.id}" title="在图谱中定位">${ICONS.graph}</button>`;
}

function renderAccountTitleHtml(a) {
  return `<div class="acc-title">
    <span class="plat-name" data-priv="platform">${escapeHtml(a.platform)}</span>
    ${a.pinned ? `<span style="color:var(--warning)" title="已置顶">★</span>` : ""}
    ${a.has_totp ? `<span class="badge success">2FA</span>` : ""}
    ${a.recovery_codes_count > 0 ? `<span class="badge neutral">备用码 ${a.recovery_codes_count}</span>` : ""}
    ${accountRiskBadge(a.id)}
  </div>`;
}

function renderAccountItemHtml(a, isCard = false) {
  const ids = identitiesOf(a.id);
  const isSel = state.sel && state.sel.type === "account" && state.sel.id === a.id;
  const isMulti = state.selectedIds.has(a.id);
  const isMasked = state.privacyMask && !state.revealedAccountIds.has(a.id);
  const catLabel = (a.category && a.category !== "未分类") ? a.category : "";
  const avatarHtml = `<div class="plat-avatar" style="background:${avatarBg(a.platform)}">
    <span class="plat-avatar-txt" data-priv="platform">${escapeHtml(avatarText(a.platform))}</span>
    ${isMulti ? `<span class="sel-check-badge">✓</span>` : ""}
  </div>`;
  const maxChips = isCard ? 3 : 2;
  const chipsHtml = `
    ${ids.slice(0, maxChips).map(it => identityChip(it, isMasked && state.maskFields.identities)).join("")}
    ${ids.length > maxChips ? `<span class="badge neutral">+${ids.length - maxChips}</span>` : ""}
    ${isCard && !ids.length ? `<span class="muted small">未绑定身份</span>` : ""}`;
  const copyUserBtn = a.username
    ? `<button type="button" class="icon-btn inline-copy" data-copy-user="${a.id}" title="复制账号">${ICONS.copy}</button>`
    : "";

  if (isCard) {
    return `<div class="acc-card ${isSel ? "sel" : ""} ${isMulti ? "multi-sel" : ""} ${isMasked ? "is-masked" : ""}" data-aid="${a.id}">
      <div class="acc-card-head">
        ${avatarHtml}
        <div class="acc-main">
          ${renderAccountTitleHtml(a)}
          <div class="acc-card-user">
            <span class="acc-user-text mono" data-priv="username">${escapeHtml(a.username || "未填用户名")}</span>
            ${copyUserBtn}
          </div>
        </div>
      </div>
      <div class="acc-chips" data-priv="identities">${chipsHtml}</div>
      <div class="acc-card-foot">
        <span class="muted small"${catLabel ? ' data-priv="category"' : ""}>${escapeHtml(catLabel || "未分类")}</span>
        <div style="display:flex;gap:3px">${renderAccountOpsHtml(a, isMasked)}</div>
      </div>
    </div>`;
  }

  return `<div class="acc-row ${isSel ? "sel" : ""} ${isMulti ? "multi-sel" : ""} ${isMasked ? "is-masked" : ""}" data-aid="${a.id}">
    ${avatarHtml}
    <div class="acc-main">
      ${renderAccountTitleHtml(a)}
      <div class="acc-sub">
        ${catLabel ? `<span data-priv="category">${escapeHtml(catLabel)}</span>` : ""}
        ${a.url ? `<span data-priv="url">${escapeHtml(shortHost(a.url))}</span>` : ""}
        ${a.updated_at ? `<span>更新于 ${escapeHtml(a.updated_at.slice(0, 10))}</span>` : ""}
      </div>
    </div>
    <div class="acc-user">
      <span class="acc-user-text mono" data-priv="username">${escapeHtml(a.username || "—")}</span>
      ${copyUserBtn}
    </div>
    <div class="acc-chips" data-priv="identities">${chipsHtml}</div>
    <div class="acc-quick-ops">${renderAccountOpsHtml(a, isMasked)}</div>
  </div>`;
}

function syncActiveSelectionDom(rootSelector, attrName, selType) {
  const root = $(rootSelector);
  if (!root) return;
  const activeId = state.sel && state.sel.type === selType ? state.sel.id : null;
  root.querySelectorAll(".sel").forEach(el => el.classList.remove("sel"));
  if (activeId !== null) {
    const nextEl = root.querySelector(`[${attrName}="${activeId}"]`);
    if (nextEl) nextEl.classList.add("sel");
  }
}

function ensureAccountsDelegation(wrap) {
  if (!wrap || wrap.dataset.delegated) return;
  wrap.dataset.delegated = "1";
  wrap.onclick = async e => {
    const emptyAdd = e.target.closest("#btn-empty-add-cat");
    if (emptyAdd) { openAccountModal(null, { category: state.catFilter === "未分类" ? "" : state.catFilter }); return; }
    const clrCat = e.target.closest("#btn-clear-cat");
    if (clrCat) { state.catFilter = ""; pruneSelectionToFilter(); render(); return; }
    const onlyIss = e.target.closest("#btn-only-issues");
    if (onlyIss) { state.onlyIssues = !state.onlyIssues; pruneSelectionToFilter(); render(); return; }
    const clFilter = e.target.closest("[data-cluster-filter]");
    if (clFilter) {
      e.stopPropagation();
      const c = clFilter.dataset.clusterFilter;
      state.catFilter = state.catFilter === c ? "" : c;
      pruneSelectionToFilter();
      render();
      return;
    }
    const clAdd = e.target.closest("[data-cluster-add]");
    if (clAdd) {
      e.stopPropagation();
      const c = clAdd.dataset.clusterAdd;
      openAccountModal(null, { category: c === "未分类" ? "" : c });
      return;
    }
    const peekBtn = e.target.closest("[data-peek-aid]");
    if (peekBtn) {
      e.stopPropagation();
      const aid = Number(peekBtn.dataset.peekAid);
      const revealed = state.revealedAccountIds.has(aid);
      if (revealed) state.revealedAccountIds.delete(aid);
      else state.revealedAccountIds.add(aid);
      const nowMasked = state.privacyMask && !state.revealedAccountIds.has(aid);
      const itemEl = peekBtn.closest("[data-aid]");
      if (itemEl) {
        itemEl.classList.toggle("is-masked", nowMasked);
        peekBtn.innerHTML = nowMasked ? ICONS.eye : ICONS.eyeOff;
        peekBtn.title = nowMasked ? "临时查看此条" : "恢复遮蔽此条";
      }
      if (state.sel && state.sel.type === "account" && state.sel.id === aid) renderDetail();
      return;
    }
    const copyUserBtn = e.target.closest("[data-copy-user]");
    if (copyUserBtn) {
      e.stopPropagation();
      const a = state.idx.accById.get(Number(copyUserBtn.dataset.copyUser));
      if (a && a.username) { copyText(a.username, "账号"); flashCopyBtn(copyUserBtn); }
      return;
    }
    const copyPwBtn = e.target.closest("[data-copy-pw]");
    if (copyPwBtn) {
      e.stopPropagation();
      const r = await api("/api/reveal?id=" + copyPwBtn.dataset.copyPw);
      if (r.password != null) { copyText(r.password, "密码", true); flashCopyBtn(copyPwBtn); }
      return;
    }
    const pinBtn = e.target.closest("[data-pin]");
    if (pinBtn) {
      e.stopPropagation();
      const aid = Number(pinBtn.dataset.pin);
      const a = state.idx.accById.get(aid);
      if (!a) return;
      await api("/api/account_pin", { id: aid, pinned: !a.pinned });
      await loadData();
      broadcastSync("reload");
      return;
    }
    const locBtn = e.target.closest("[data-locate]");
    if (locBtn) {
      e.stopPropagation();
      locateInGraph("account", Number(locBtn.dataset.locate));
      return;
    }
    const itemEl = e.target.closest("[data-aid]");
    if (!itemEl || e.target.closest("button")) return;
    const aid = Number(itemEl.dataset.aid);
    closeContextMenu();
    if (e.ctrlKey || e.metaKey) {
      e.preventDefault();
      if (state.selectedIds.has(aid)) state.selectedIds.delete(aid);
      else state.selectedIds.add(aid);
      syncMultiSelectionDom();
      return;
    }
    if (state.selectedIds.size > 0) {
      state.selectedIds.clear();
      syncMultiSelectionDom();
    }
    state.sel = { type: "account", id: aid };
    syncActiveSelectionDom("#accounts-wrap", "data-aid", "account");
    renderDetail();
  };

  wrap.oncontextmenu = e => {
    const head = e.target.closest(".matrix-cluster-head");
    if (head) {
      const sec = head.closest("[data-cluster-cat]");
      if (!sec) return;
      e.preventDefault();
      e.stopPropagation();
      const c = sec.dataset.clusterCat;
      const cnt = state.accounts.filter(a => ((a.category && a.category !== "未分类") ? a.category : "未分类") === c).length;
      openCategoryContextMenu(e.clientX, e.clientY, c, cnt);
      return;
    }
    const itemEl = e.target.closest("[data-aid]");
    if (!itemEl) return;
    e.preventDefault();
    e.stopPropagation();
    const aid = Number(itemEl.dataset.aid);
    if (!state.selectedIds.has(aid)) {
      state.selectedIds.clear();
      state.selectedIds.add(aid);
      syncMultiSelectionDom();
    }
    openAccountCategoryMenu(e.clientX, e.clientY, [...state.selectedIds]);
  };
}

function renderAccountsView() {
  const wrap = $("#accounts-wrap");
  ensureAccountsDelegation(wrap);
  const myRenderGen = ++_accountsRenderGen;

  if (!state.accounts.length) {
    wrap.innerHTML = `
      <div class="empty-state">
        <b>密码库还是空的</b>
        <p class="muted">点击右上角「+ 账号」录入第一条凭据，或在左下角打开密码生成器。</p>
      </div>`;
    return;
  }

  const filtered = sortAccounts(state.accounts.filter(matchAccount));
  const heading = state.catFilter
    ? `分类：${state.catFilter}`
    : (state.nav === "pinned" ? "收藏置顶" : "全部账号");

  const toolbarHtml = `
    <div class="toolbar">
      <div class="toolbar-left">
        <h2 class="view-heading">${escapeHtml(heading)} <span class="badge neutral">${filtered.length}</span></h2>
        ${state.catFilter ? `<button type="button" class="sm" id="btn-clear-cat">清除分类筛选</button>` : ""}
        <button type="button" class="sm ${state.onlyIssues ? "primary" : ""}" id="btn-only-issues">仅看待优化项</button>
        <span class="muted small">按住 Ctrl 多选 · 右键快捷分组</span>
      </div>
      <div class="toolbar-right">
        ${privacyToggleButtonHtml()}
        <select id="sort-select" title="排序方式">
          <option value="platform" ${state.sortBy === "platform" ? "selected" : ""}>按平台 A–Z</option>
          <option value="updated" ${state.sortBy === "updated" ? "selected" : ""}>最近修改</option>
          <option value="created" ${state.sortBy === "created" ? "selected" : ""}>最近添加</option>
          <option value="links" ${state.sortBy === "links" ? "selected" : ""}>绑定身份数</option>
        </select>
      </div>
    </div>`;

  if (!filtered.length) {
    const canQuickAddInCat = !!(state.catFilter && !state.query && !state.onlyIssues);
    wrap.innerHTML = toolbarHtml + `
      <div class="empty-state">
        <b>${canQuickAddInCat ? `分组「${escapeHtml(state.catFilter)}」暂时没有账号` : "没有匹配的账号"}</b>
        <p class="muted">${canQuickAddInCat ? "你可以直接在该分组下添加新账号，或从其它分组右键移入。" : "试试换个关键词或清除当前筛选条件。"}</p>
        ${canQuickAddInCat ? `<button type="button" class="primary" id="btn-empty-add-cat">+ 在「${escapeHtml(state.catFilter)}」添加账号</button>` : ""}
      </div>`;
    bindAccountsToolbar(wrap);
    return;
  }

  if (state.layout === "matrix") {
    const grouped = new Map();
    filtered.forEach(a => {
      const key = (a.category && a.category !== "未分类") ? a.category : "未分类";
      if (!grouped.has(key)) grouped.set(key, []);
      grouped.get(key).push(a);
    });
    const orderList = getOrderedSidebarCategories().map(x => x.name);
    const orderedKeys = [];
    const seenKeys = new Set();
    orderList.forEach(k => {
      if (grouped.has(k) && !seenKeys.has(k)) { seenKeys.add(k); orderedKeys.push(k); }
    });
    for (const k of grouped.keys()) {
      if (!seenKeys.has(k)) orderedKeys.push(k);
    }

    const total = filtered.length || 1;
    const clustersHtml = orderedKeys.map(catName => {
      const items = grouped.get(catName) || [];
      const isUncat = catName === "未分类";
      const color = catStroke(isUncat ? "" : catName);
      const pct = Math.max(4, Math.round((items.length / total) * 100));
      const spanCls = (orderedKeys.length === 1 || items.length >= 3)
        ? "span-12"
        : (items.length === 2 ? "span-6" : "span-4");
      return `
        <section class="matrix-cluster ${spanCls}" data-cluster-cat="${escapeAttr(catName)}" style="--c:${color}">
          <div class="matrix-cluster-head${state.privacyMask ? " is-masked" : ""}" title="右键管理该分组">
            <div class="matrix-cluster-title">
              <span class="cat-dot" style="background:${color}"></span>
              <span class="matrix-cluster-name"${isUncat ? "" : ' data-priv="category"'}>${escapeHtml(catName)}</span>
              <span class="matrix-cluster-count">${items.length}</span>
              <span class="matrix-share-wrap" title="占当前视图 ${pct}%">
                <span class="matrix-share-bar"><i style="width:${pct}%"></i></span>
                <span class="muted small">${pct}%</span>
              </span>
            </div>
            <div class="matrix-cluster-ops">
              <button type="button" class="sm ghost" data-cluster-filter="${escapeAttr(catName)}" title="${state.catFilter === catName ? "显示全部分类" : "只看此分组"}">${state.catFilter === catName ? "显示全部" : "只看此组"}</button>
              <button type="button" class="icon-btn" data-cluster-add="${escapeAttr(catName)}" title="在此分组添加账号">${ICONS.plus}</button>
            </div>
          </div>
          <div class="cluster-card-grid">
            ${items.map(a => renderAccountItemHtml(a, true)).join("")}
          </div>
        </section>`;
    }).join("");

    wrap.innerHTML = toolbarHtml + `<div class="matrix-board">${clustersHtml}</div>`;
    bindAccountsToolbar(wrap);
    return;
  }

  // 默认模式：现代高密度列表（首屏 200 条立即渲染，超大库分帧渐进追加以保持 <16ms 响应）
  const FIRST_BATCH = 200;
  const CHUNK_SIZE = 300;
  const headSlice = filtered.slice(0, FIRST_BATCH);
  wrap.innerHTML = toolbarHtml + `<div class="acc-list">${headSlice.map(a => renderAccountItemHtml(a, false)).join("")}</div>`;
  bindAccountsToolbar(wrap);

  if (filtered.length > FIRST_BATCH) {
    const listEl = $(".acc-list", wrap);
    let idx = FIRST_BATCH;
    const pump = () => {
      if (myRenderGen !== _accountsRenderGen || !listEl || !listEl.isConnected) return;
      const end = Math.min(idx + CHUNK_SIZE, filtered.length);
      let chunkHtml = "";
      for (let i = idx; i < end; i++) chunkHtml += renderAccountItemHtml(filtered[i], false);
      listEl.insertAdjacentHTML("beforeend", chunkHtml);
      idx = end;
      if (idx < filtered.length) requestAnimationFrame(pump);
    };
    requestAnimationFrame(pump);
  }
}

function bindAccountsToolbar(wrap) {
  const sort = $("#sort-select", wrap);
  if (sort) sort.onchange = () => {
    state.sortBy = sort.value;
    localStorage.setItem("pwgraph_sort", state.sortBy);
    renderAccountsView();
  };
  bindPrivacyToggle(wrap);
}

function flashCopyBtn(btn) {
  if (!btn) return;
  const orig = btn.innerHTML;
  btn.innerHTML = ICONS.check;
  btn.classList.add("copy-ok");
  setTimeout(() => {
    btn.innerHTML = orig;
    btn.classList.remove("copy-ok");
  }, 850);
}

function identityChip(i, masked = false) {
  const cls = ["chip"];
  if (i.kind === "phone") cls.push("phone");
  if (i.ownership === "other") cls.push("other");
  const prefix = i.kind === "phone" ? "☎" : (i.kind === "email" ? "@" : "•");
  const text = i.label ? `${i.label} · ${i.value}` : i.value;
  return `<span class="${cls.join(" ")}"${masked ? "" : ` title="${escapeAttr(text)}"`}>${prefix} ${escapeHtml(text)}</span>`;
}

/* ---------------- 身份簿视图 ---------------- */
function ensureIdentitiesDelegation(wrap) {
  if (!wrap || wrap.dataset.delegated) return;
  wrap.dataset.delegated = "1";
  wrap.onclick = e => {
    const segBtn = e.target.closest("#ident-filter-seg button");
    if (segBtn) { state.identFilter = segBtn.dataset.if; renderIdentitiesView(); return; }
    const peekBtn = e.target.closest("[data-peek-iid]");
    if (peekBtn) {
      e.stopPropagation();
      const iid = Number(peekBtn.dataset.peekIid);
      if (state.revealedIdentityIds.has(iid)) state.revealedIdentityIds.delete(iid);
      else state.revealedIdentityIds.add(iid);
      const nowMasked = state.privacyMask && !state.revealedIdentityIds.has(iid);
      const card = peekBtn.closest("[data-iid]");
      if (card) {
        card.classList.toggle("is-masked", nowMasked);
        peekBtn.innerHTML = nowMasked ? ICONS.eye : ICONS.eyeOff;
        peekBtn.title = nowMasked ? "临时查看此条" : "恢复遮蔽";
      }
      if (state.sel && state.sel.type === "identity" && state.sel.id === iid) renderDetail();
      return;
    }
    const jump = e.target.closest("[data-jump-acc]");
    if (jump) {
      e.stopPropagation();
      state.sel = { type: "account", id: Number(jump.dataset.jumpAcc) };
      renderDetail();
      return;
    }
    const copyBtn = e.target.closest("[data-copy-ident]");
    if (copyBtn) { e.stopPropagation(); copyText(copyBtn.dataset.copyIdent, "身份信息"); return; }
    const locBtn = e.target.closest("[data-locate-ident]");
    if (locBtn) { e.stopPropagation(); locateInGraph("identity", Number(locBtn.dataset.locateIdent)); return; }
    const editBtn = e.target.closest("[data-edit-ident]");
    if (editBtn) { e.stopPropagation(); openIdentityModal(Number(editBtn.dataset.editIdent)); return; }
    const card = e.target.closest("[data-iid]");
    if (card && !e.target.closest("button")) {
      state.sel = { type: "identity", id: Number(card.dataset.iid) };
      syncActiveSelectionDom("#identities-wrap", "data-iid", "identity");
      renderDetail();
    }
  };
}

function renderIdentitiesView() {
  const wrap = $("#identities-wrap");
  ensureIdentitiesDelegation(wrap);
  const qLower = state.query ? state.query.toLowerCase() : "";
  const items = state.identities.filter(i => {
    if (state.identFilter === "email" && i.kind !== "email") return false;
    if (state.identFilter === "phone" && i.kind !== "phone") return false;
    if (state.identFilter === "other" && i.ownership !== "other") return false;
    if (state.identFilter === "unused" && accountsOf(i.id).length > 0) return false;
    if (!qLower) return true;
    return (state.idx.searchIdent.get(i.id) || "").includes(qLower);
  });

  const filterBar = `
    <div class="toolbar">
      <div class="toolbar-left">
        <h2 class="view-heading">身份簿 <span class="badge neutral">${items.length}</span></h2>
        <div class="seg-switch" id="ident-filter-seg">
          <button type="button" data-if="all" class="${state.identFilter === "all" ? "on" : ""}">全部</button>
          <button type="button" data-if="email" class="${state.identFilter === "email" ? "on" : ""}">邮箱</button>
          <button type="button" data-if="phone" class="${state.identFilter === "phone" ? "on" : ""}">手机号</button>
          <button type="button" data-if="other" class="${state.identFilter === "other" ? "on" : ""}">他人号</button>
          <button type="button" data-if="unused" class="${state.identFilter === "unused" ? "on" : ""}">闲置未绑</button>
        </div>
      </div>
      <div class="toolbar-right">
        ${privacyToggleButtonHtml()}
      </div>
    </div>`;

  if (!items.length) {
    wrap.innerHTML = filterBar + `<div class="empty-state"><b>没有符合条件的邮箱或号码</b></div>`;
  } else {
    const { identToAcc } = computeMergedEmailMap();
    wrap.innerHTML = filterBar + `<div class="ident-grid">${items.map(i => {
      const accts = accountsOf(i.id);
      const hostId = identToAcc[i.id];
      const hostAcc = hostId ? state.idx.accById.get(hostId) : null;
      const isSel = state.sel && state.sel.type === "identity" && state.sel.id === i.id;
      const isMasked = state.privacyMask && !state.revealedIdentityIds.has(i.id);
      const iconChar = i.kind === "phone" ? "☎" : (i.kind === "email" ? "@" : "•");
      return `<div class="ident-card ${isSel ? "sel" : ""} ${i.ownership === "other" ? "other" : ""} ${isMasked ? "is-masked" : ""}" data-iid="${i.id}">
        <div class="ident-head">
          <div class="ident-icon ${i.kind}">${iconChar}</div>
          <div style="min-width:0;flex:1">
            <div style="font-weight:600;display:flex;align-items:center;gap:6px;flex-wrap:wrap">
              <span data-priv="identities">${escapeHtml(i.label || (i.kind === "phone" ? "手机号" : i.kind === "email" ? "邮箱" : "其他身份"))}</span>
              ${hostAcc ? `<span class="badge primary" data-priv="platform" style="cursor:pointer" data-jump-acc="${hostAcc.id}">主账号：${escapeHtml(hostAcc.platform)}</span>` : ""}
              ${i.ownership === "other" ? `<span class="badge danger" data-priv="identities">他人 · ${escapeHtml(i.owner_note || "未填归属")}</span>` : ""}
              <span class="badge neutral" style="margin-left:auto">${accts.length} 绑定</span>
            </div>
            <div class="mono" data-priv="identities" style="font-size:12.5px;color:var(--text-2);margin-top:3px;word-break:break-all">${escapeHtml(i.value)}</div>
          </div>
        </div>
        <div class="ident-bound-list" data-priv="platform">
          ${accts.slice(0, 6).map(a => `<span class="ident-plat-pill" data-jump-acc="${a.id}">${escapeHtml(a.platform)}</span>`).join("")}
          ${accts.length > 6 ? `<span class="badge neutral">+${accts.length - 6}</span>` : ""}
          ${!accts.length ? `<span class="muted small">暂未绑定任何平台</span>` : ""}
        </div>
        <div style="display:flex;justify-content:flex-end;gap:4px;border-top:1px dashed var(--border);padding-top:6px">
          ${state.privacyMask ? `<button type="button" class="sm ghost priv-peek-btn" data-peek-iid="${i.id}" title="${isMasked ? "临时查看此条" : "恢复遮蔽"}">${isMasked ? ICONS.eye : ICONS.eyeOff}</button>` : ""}
          <button type="button" class="sm ghost" data-copy-ident="${escapeAttr(i.value)}">复制</button>
          <button type="button" class="sm ghost" data-locate-ident="${i.id}">图谱查看</button>
          <button type="button" class="sm ghost" data-edit-ident="${i.id}">编辑</button>
        </div>
      </div>`;
    }).join("")}</div>`;
  }

  bindPrivacyToggle(wrap);
}

/* ---------------- 安全体检视图 ---------------- */
function ensureAuditDelegation(wrap) {
  if (!wrap || wrap.dataset.delegated) return;
  wrap.dataset.delegated = "1";
  wrap.onclick = e => {
    const accBtn = e.target.closest("[data-audit-acc]");
    if (accBtn) {
      state.sel = { type: "account", id: Number(accBtn.dataset.auditAcc) };
      renderDetail();
      return;
    }
    if (e.target.closest("[data-breach-start]")) { startBreachScan(); return; }
    if (e.target.closest("[data-breach-stop]")) { stopBreachScan(); return; }
    if (e.target.closest("[data-graph-reuse]")) {
      state.nav = "graph";
      state.graphFilter = "reuse";
      render();
    }
  };
}

function renderAuditView() {
  const wrap = $("#audit-wrap");
  ensureAuditDelegation(wrap);
  const sum = state.audit.summary || {};
  const score = sum.health_score ?? 100;
  const ringColor = score >= 85 ? "var(--success)" : (score >= 60 ? "var(--warning)" : "var(--danger)");
  const r = 46;
  const circ = 2 * Math.PI * r;
  const offset = circ * (1 - score / 100);

  const reusedGroups = state.audit.reused_groups || [];
  const healthMap = state.audit.account_health || {};
  const weakList = state.accounts.filter(a => {
    const h = healthMap[String(a.id)];
    return h && (h.issues.includes("weak") || h.issues.includes("missing_pw"));
  });
  const unlinkedList = state.accounts.filter(a => {
    const h = healthMap[String(a.id)];
    return h && h.issues.includes("no_identity");
  });
  const otherList = state.accounts.filter(a => {
    const h = healthMap[String(a.id)];
    return h && h.issues.includes("other_identity");
  });

  wrap.innerHTML = `
    <div class="toolbar">
      <div class="toolbar-left"><h2 class="view-heading">安全体检（Watchtower）</h2></div>
      <div class="toolbar-right">${privacyToggleButtonHtml()}</div>
    </div>
    <div class="audit-hero">
      <div class="score-ring">
        <svg viewBox="0 0 110 110">
          <circle cx="55" cy="55" r="${r}" fill="none" stroke="var(--bg-subtle)" stroke-width="10"/>
          <circle cx="55" cy="55" r="${r}" fill="none" stroke="${ringColor}" stroke-width="10"
            stroke-linecap="round" stroke-dasharray="${circ}" stroke-dashoffset="${offset}"/>
        </svg>
        <div class="score-val">
          <div class="score-num" style="color:${ringColor}">${score}</div>
          <div class="score-lbl">健康评分</div>
        </div>
      </div>
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-num" style="color:${sum.reused_accounts ? "var(--danger)" : "var(--success)"}">${sum.reused_accounts || 0}</div>
          <div class="kpi-lbl">共用密码账号（${sum.reused_groups_count || 0} 组）</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-num" style="color:${(sum.weak_accounts || 0) + (sum.missing_pw_accounts || 0) ? "var(--warning)" : "var(--success)"}">${(sum.weak_accounts || 0) + (sum.missing_pw_accounts || 0)}</div>
          <div class="kpi-lbl">弱密码 / 未设密码</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-num" style="color:var(--primary)">${sum.totp_accounts || 0}</div>
          <div class="kpi-lbl">已配置 2FA 动态口令</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-num">${sum.other_identity_accounts || 0}</div>
          <div class="kpi-lbl">绑定他人身份账号</div>
        </div>
      </div>
    </div>

    <div id="breach-section">${breachSectionHtml()}</div>

    <div class="audit-section">
      <h3>🔴 共用密码风险组 <span class="badge ${reusedGroups.length ? "danger" : "success"}">${reusedGroups.length}</span></h3>
      ${reusedGroups.length ? reusedGroups.map(g => {
        const accs = g.account_ids.map(id => state.idx.accById.get(id)).filter(Boolean);
        return `<div class="reuse-group-card">
          <div class="reuse-group-head">
            <span><strong>第 ${g.group_id} 组</strong> · 以下 ${accs.length} 个平台使用了完全相同的密码（一处泄露全部连坐）</span>
            <button type="button" class="sm" data-graph-reuse>在图谱中查看连线</button>
          </div>
          <div class="audit-items-row">
            ${accs.map(a => `<button type="button" class="audit-chip-btn ${state.privacyMask ? "is-masked" : ""}" data-audit-acc="${a.id}"><span data-priv="platform">${escapeHtml(a.platform)}</span> · <span class="mono" data-priv="username">${escapeHtml(a.username || "无账号")}</span></button>`).join("")}
          </div>
        </div>`;
      }).join("") : `<div class="note-box">未发现重复密码，所有已设密码彼此独立。</div>`}
    </div>

    <div class="audit-section">
      <h3>🟠 弱密码与未设密码 <span class="badge ${weakList.length ? "warning" : "success"}">${weakList.length}</span></h3>
      ${weakList.length ? `<div class="audit-items-row">
        ${weakList.map(a => {
          const h = healthMap[String(a.id)];
          const reason = h.issues.includes("missing_pw") ? "未设密码" : (h.strength_issues || []).join("、");
          return `<button type="button" class="audit-chip-btn ${state.privacyMask ? "is-masked" : ""}" data-audit-acc="${a.id}"><strong data-priv="platform">${escapeHtml(a.platform)}</strong>（${escapeHtml(reason || "强度偏弱")}）</button>`;
        }).join("")}
      </div>` : `<div class="note-box">当前全部账号密码强度达标。</div>`}
    </div>

    <div class="audit-section">
      <h3>⚪ 孤岛账号（未绑定任何邮箱 / 手机）<span class="badge neutral">${unlinkedList.length}</span></h3>
      ${unlinkedList.length ? `<div class="audit-items-row">
        ${unlinkedList.map(a => `<button type="button" class="audit-chip-btn ${state.privacyMask ? "is-masked" : ""}" data-audit-acc="${a.id}"><span data-priv="platform">${escapeHtml(a.platform)}</span>${a.username ? ` · <span data-priv="username">${escapeHtml(a.username)}</span>` : ""}</button>`).join("")}
      </div>` : `<div class="note-box">所有账号都已建立身份绑定。</div>`}
    </div>

    ${otherList.length ? `<div class="audit-section">
      <h3>🟣 绑定他人身份的账号 <span class="badge purple">${otherList.length}</span></h3>
      <div class="audit-items-row">
        ${otherList.map(a => `<button type="button" class="audit-chip-btn ${state.privacyMask ? "is-masked" : ""}" data-audit-acc="${a.id}"><span data-priv="platform">${escapeHtml(a.platform)}</span>${a.username ? ` · <span data-priv="username">${escapeHtml(a.username)}</span>` : ""}</button>`).join("")}
      </div>
    </div>` : ""}
  `;

  bindPrivacyToggle(wrap);
  if (state.breach && state.breach.status === "running") pollBreachStatus();
}

/* ---------------- 在线泄露检测（HIBP Pwned Passwords，k-匿名） ---------------- */
let breachPollTimer = null;

function stopBreachPoll() {
  if (breachPollTimer) {
    clearInterval(breachPollTimer);
    breachPollTimer = null;
  }
}

function patchBreachSection() {
  if (state.nav !== "audit") return;
  const sec = $("#breach-section");
  if (sec) sec.innerHTML = breachSectionHtml();
  else renderAuditView();
}

function pollBreachStatus() {
  if (breachPollTimer) return;
  breachPollTimer = setInterval(async () => {
    try {
      const st = await api("/api/breach_check/status");
      state.breach = st;
      patchBreachSection();
      if (!st || st.status !== "running") stopBreachPoll();
    } catch (e) {
      stopBreachPoll();
    }
  }, 800);
}

function askBreachConsent() {
  return new Promise(resolve => {
    openModal("开始在线泄露检测", `
      <p class="muted" style="line-height:1.7">这项检测会联网。发出去的东西只有：</p>
      <ul class="muted" style="line-height:1.7;margin:8px 0 12px;padding-left:20px">
        <li>每个不同密码的 <strong>SHA-1 前 5 位</strong>——同一段前缀对应成千上万条记录，对方推不出你的密码；</li>
        <li><strong>不发</strong>账号名、网址、备注、完整密码。</li>
      </ul>
      <p class="muted" style="line-height:1.7">会暴露的：你的 IP、检测时间，以及「你有多少个不同密码」这个大概数量。</p>
      <p class="muted" style="line-height:1.7">结果只放在本次解锁的内存里，锁库立即清掉，不落磁盘。随时可以停。</p>
    `, () => {
      // closeModal() 会把 onCancel 当成「取消」再回调一次，先把回调摘掉，
      // 否则 Promise 先被 resolve(false)，点「开始检测」就成了什么都不发生。
      _modalCancelCb = null;
      closeModal();
      resolve(true);
    }, {
      saveText: "开始检测",
      onCancel: () => resolve(false),
    });
  });
}

async function startBreachScan() {
  const ok = await askBreachConsent();
  if (!ok) return;
  try {
    const res = await api("/api/breach_check/start", {});
    if (res && res.error) { toast(res.error, "warning"); return; }
    state.breach = { status: "running", total: res.total || 0, checked: 0, hit_count: 0, clean_count: 0, failed_count: 0, hits: [], failed_ids: [] };
    patchBreachSection();
    pollBreachStatus();
  } catch (e) {
    if (e && e.message !== "locked") {
      toast("启动检测失败：" + (e.message || "请刷新页面后重试"), "warning", 4000);
    }
  }
}

async function stopBreachScan() {
  const res = await api("/api/breach_check/cancel", {});
  if (res && !res.error) state.breach = res;
  stopBreachPoll();
  patchBreachSection();
}

function breachGroupHtml(hit) {
  const accs = (hit.account_ids || []).map(id => state.idx.accById.get(id)).filter(Boolean);
  if (!accs.length) return "";
  return `<div class="reuse-group-card">
    <div class="reuse-group-head">
      <span><strong>已泄露 ${Number(hit.count).toLocaleString()} 次</strong> · 这串密码用在 ${accs.length} 个账号上，改一个就得一起改</span>
      <button type="button" class="sm" data-graph-reuse>在图谱中查看连线</button>
    </div>
    <div class="audit-items-row">
      ${accs.map(a => `<button type="button" class="audit-chip-btn ${state.privacyMask ? "is-masked" : ""}" data-audit-acc="${a.id}"><span data-priv="platform">${escapeHtml(a.platform)}</span>${a.username ? ` · <span class="mono" data-priv="username">${escapeHtml(a.username)}</span>` : ""}</button>`).join("")}
    </div>
  </div>`;
}

function breachSectionHtml() {
  const b = state.breach || {};
  const status = b.status || "idle";
  const total = b.total || 0;
  const checked = b.checked || 0;
  const hits = b.hits || [];
  const failedIds = b.failed_ids || [];
  const clean = b.clean_count || 0;
  let inner;
  if (status === "running") {
    const pct = total ? Math.round(checked / total * 100) : 0;
    inner = `<div class="note-box">正在检测 ${checked} / ${total} 个账号（${pct}%）· 命中 ${b.hit_count || 0} · 未发现 ${clean} · 未完成 ${b.failed_count || 0}</div>`;
  } else if (status === "idle") {
    inner = `<div class="note-box">本地体检看的是密码「弱不弱」，看不出它「有没有在别处泄露过」。这项检测会把每个密码的 SHA-1 前 5 位发给 api.pwnedpasswords.com，不发账号名、网址和完整密码；结果只留在本次解锁的内存里，锁库即清。</div>`;
  } else {
    const parts = [];
    if (hits.length) parts.push(hits.map(breachGroupHtml).join(""));
    if (failedIds.length) parts.push(`<div class="note-box">⚠ ${failedIds.length} 个账号的密码没能检测完（网络不通或被服务拒绝）。这部分<b>不算安全</b>，可以重试。</div>`);
    if (!hits.length && !failedIds.length) parts.push(`<div class="note-box">全部 ${clean} 个账号完成检测，都没在泄露库里出现过。</div>`);
    if (hits.length && !failedIds.length) parts.push(`<div class="note-box">共 ${b.hit_count || 0} 个账号命中，${clean} 个未在库中发现。</div>`);
    inner = parts.join("");
  }
  const btn = status === "running"
    ? `<button type="button" class="sm" data-breach-stop>停止检测</button>`
    : `<button type="button" class="sm primary" data-breach-start>${status === "idle" ? "开始在线检测" : "重新检测"}</button>`;
  const hitBadge = (status === "done" || status === "cancelled")
    ? `<span class="badge ${hits.length ? "danger" : "success"}">${b.hit_count || 0}</span>` : "";
  return `<div class="audit-section">
    <h3>🌐 密码泄露检测 ${hitBadge} <span class="badge neutral">需联网 · 仅桌面端</span></h3>
    ${inner}
    <div class="audit-items-row">${btn}</div>
  </div>`;
}

/* ---------------- 回收站 ---------------- */
/* 设计初心：删账号是手滑代价最大的操作，所以后端采用「删除时先快照、再真删」，
   回收站只是本机一份可恢复的备份；这里负责把它摆到人能看到、能点的地方。 */
async function openTrashPanel() {
  let payload;
  try {
    payload = await api("/api/trash");
  } catch (e) {
    return toast("读不到回收站，请刷新页面重试", "error", 4000);
  }
  if (payload && payload.error) return toast(payload.error, "error", 4000);
  const items = payload.items || [];
  const rows = items.length
    ? items.map(it => `
      <div class="cred-row" style="padding:6px 0">
        <div class="cred-label"><span>${escapeHtml(it.label || "（无名称）")}</span></div>
        <div class="cred-val">
          <span class="muted small">${it.entity === "account" ? "账号" : "身份"} · ${escapeHtml(String(it.deleted_at || "").replace("T", " ").slice(0, 16))}</span>
          <button type="button" class="sm" data-trash-restore="${it.id}">恢复</button>
          <button type="button" class="sm ghost" data-trash-purge="${it.id}">彻底删除</button>
        </div>
      </div>`).join("")
    : `<p class="muted small" style="padding:8px 0">回收站是空的。</p>`;

  openModal("回收站", `
    <p class="muted small">删掉的账号与身份先放在这里，最多保留最近 200 条。恢复会把密码历史和绑定关系一起带回来。</p>
    <p class="muted small">注意：点「彻底删除」之前，这些条目的密文仍然在库里（加密保存），彻底删除后才真的消失。</p>
    <div class="note-box" style="max-height:320px;overflow:auto;margin:10px 0">${rows}</div>
    ${items.length ? `<div class="audit-items-row"><button type="button" class="sm ghost" data-trash-purge-all>清空回收站</button></div>` : ""}
  `, closeModal, { saveText: "关闭" });

  const box = $("#modal-body");
  box.querySelectorAll("[data-trash-restore]").forEach(b => {
    b.onclick = async () => {
      const res = await api("/api/trash/restore", { id: Number(b.dataset.trashRestore) });
      if (res && res.error) return toast(res.error, "error", 4200);
      toast(res.links ? `已恢复，带回 ${res.links} 条绑定` : "已恢复", "success", 3400);
      await loadData();
      broadcastSync("reload");
      openTrashPanel();
    };
  });
  box.querySelectorAll("[data-trash-purge]").forEach(b => {
    b.onclick = async () => {
      const ok = await confirmDialog("彻底删除", "删掉之后就真的找不回来了，确定吗？", "彻底删除");
      if (!ok) { openTrashPanel(); return; }
      const res = await api("/api/trash/purge", { id: Number(b.dataset.trashPurge) });
      if (res && res.error) return toast(res.error, "error", 4000);
      toast("已彻底删除", "success", 2600);
      openTrashPanel();
    };
  });
  const purgeAll = box.querySelector("[data-trash-purge-all]");
  if (purgeAll) {
    purgeAll.onclick = async () => {
      const ok = await confirmDialog("清空回收站", "回收站里的条目会被永久删除，且无法恢复。", "清空");
      if (!ok) { openTrashPanel(); return; }
      const res = await api("/api/trash/purge", {});
      if (res && res.error) return toast(res.error, "error", 4000);
      toast(`已清空 ${res.purged} 条`, "success", 3000);
      openTrashPanel();
    };
  }
}

const NATIVE_EMAIL_HOSTS = [
  { domains: ["@gmail.com", "@googlemail.com"], keywords: ["谷歌", "google", "gmail"] },
  { domains: ["@163.com", "@126.com", "@yeah.net"], keywords: ["网易", "163", "126", "yeah"] },
  { domains: ["@qq.com", "@foxmail.com"], keywords: ["qq", "腾讯", "foxmail"] },
  { domains: ["@outlook.com", "@hotmail.com", "@live.com"], keywords: ["outlook", "hotmail", "微软", "microsoft"] },
  { domains: ["@icloud.com"], keywords: ["icloud", "apple", "苹果"] },
];

function isNativeEmailAccount(platform, username) {
  const u = (username || "").trim().toLowerCase();
  const p = (platform || "").trim().toLowerCase();
  if (!u.includes("@") || !p) return false;
  return NATIVE_EMAIL_HOSTS.some(rule =>
    rule.domains.some(d => u.endsWith(d)) && rule.keywords.some(k => p.includes(k)),
  );
}

function computeMergedEmailMap() {
  return state.idx.merged;
}

/* ---------------- 关系图谱 ---------------- */
function buildGraph() {
  // 颜色/渐变一律交给绘制引擎的调色板决定，这里只产出拓扑、几何盒与文案
  const nodes = [];
  const edges = [];
  const { identToAcc, accToIdent } = computeMergedEmailMap();

  const resolvedLinks = [];
  const edgeSeen = new Set();
  for (const l of state.links) {
    const mergedHostId = identToAcc[l.identity_id];
    const fromNode = "a" + l.account_id;
    const toNode = mergedHostId ? ("a" + mergedHostId) : ("i" + l.identity_id);
    if (fromNode === toNode) continue;
    const pairKey = fromNode < toNode ? `${fromNode}|${toNode}` : `${toNode}|${fromNode}`;
    if (edgeSeen.has(pairKey)) continue;
    edgeSeen.add(pairKey);
    resolvedLinks.push({ id: `e_${fromNode}_${toNode}`, from: fromNode, to: toNode });
  }

  const deg = {};
  resolvedLinks.forEach(e => {
    deg[e.from] = (deg[e.from] || 0) + 1;
    deg[e.to] = (deg[e.to] || 0) + 1;
  });

  const healthMap = state.audit.account_health || {};
  const masked = !!state.privacyMask;
  const maskPlat = masked && !!state.maskFields.platform;
  const maskUser = masked && !!state.maskFields.username;
  const maskIdent = masked && !!state.maskFields.identities;

  for (const a of state.accounts) {
    const d = deg["a" + a.id] || 0;
    const h = healthMap[String(a.id)] || {};
    const isReused = (h.issues || []).includes("reused");
    const isEmailHost = !!accToIdent[a.id];
    const pTxt = maskPlat ? `账号 #${a.id}` : a.platform;
    const uTxt = a.username ? (maskUser ? "••••••" : a.username) : "";
    const ttl = (maskPlat || maskUser)
      ? `${pTxt}${uTxt ? "\n" + uTxt : ""}\n（连接 ${d} 个）${isReused ? "\n⚠ 存在密码复用" : ""}`
      : `${a.platform}${a.username ? "\n" + a.username : ""}${a.note ? "\n" + a.note : ""}${isEmailHost ? "\n（原生邮箱主账号已合一）" : ""}\n（连接 ${d} 个）${isReused ? "\n⚠ 存在密码复用" : ""}`;
    // 世界单位视觉盒：半径随连接数 22→34 增长（对齐安卓 nodeBox 的 24–36dp 圆片）
    const r = Math.min(34, Math.max(22, 22 + Math.min(d, 8) * 1.5));
    nodes.push({
      id: "a" + a.id,
      label: "",
      title: ttl,
      shape: "custom",
      size: r,
      chosen: false,
      _box: { w: r * 2, h: r * 2, corner: r, circle: true },
      _title: pTxt,
      _subtitle: uTxt,
      _bannerLabel: uTxt ? `${pTxt} · ${uTxt}` : pTxt,
      _searchHay: (maskPlat || maskUser)
        ? `${pTxt} ${uTxt}`
        : `${pTxt} ${uTxt} ${a.note || ""} ${isEmailHost ? "原生邮箱主账号" : ""}`,
      _kind: "account",
      _id: a.id,
      _reused: isReused,
      _identKind: isEmailHost ? "email" : "",
      _category: a.category || "",
      _degree: d,
      _hidden: false,
      ctxRenderer: () => ({ drawNode() {}, nodeDimensions: { width: r * 2, height: r * 2 } }),
    });
  }

  for (const i of state.identities) {
    if (identToAcc[i.id]) continue; // 已合并到同名原生邮箱宿主账号
    const isOther = i.ownership === "other";
    const d = deg["i" + i.id] || 0;
    // 手机=横胶囊、邮箱=锐角矩形：形状本身就是一级编码，灰度下也能分辨
    const box = i.kind === "phone"
      ? { w: 56, h: 34, corner: 17, circle: false }
      : { w: 50, h: 36, corner: 7, circle: false };
    const kindLbl = i.kind === "phone" ? "手机" : (i.kind === "email" ? "邮箱" : "身份");
    const shortLbl = !!(i.label && i.label.length <= 6);
    const iTitle = maskIdent ? `${kindLbl} #${i.id}` : (shortLbl ? i.label : i.value);
    const iSub = maskIdent ? "" : (shortLbl ? i.value : "");
    const iTtl = maskIdent
      ? `${kindLbl}（隐私遮蔽中 · 连接 ${d} 个）`
      : `${i.kind === "phone" ? "手机" : "邮箱"}：${i.value}${isOther ? "\n（别人的：" + (i.owner_note || "") + "）" : ""}\n（连接 ${d} 个）`;
    nodes.push({
      id: "i" + i.id,
      label: "",
      title: iTtl,
      shape: "custom",
      size: Math.max(box.w, box.h) / 2,
      chosen: false,
      _box: box,
      _title: iTitle,
      _subtitle: iSub,
      _bannerLabel: iSub ? `${iTitle} · ${iSub}` : iTitle,
      _searchHay: maskIdent
        ? `${kindLbl} #${i.id}`
        : `${i.label || ""} ${i.value || ""} ${isOther ? (i.owner_note || "") : ""}`,
      _kind: "identity",
      _id: i.id,
      _identKind: i.kind,
      _other: isOther,
      _category: "",
      _degree: d,
      _hidden: false,
      ctxRenderer: () => ({ drawNode() {}, nodeDimensions: { width: box.w, height: box.h } }),
    });
  }

  for (const e of resolvedLinks) {
    edges.push({
      id: e.id,
      from: e.from,
      to: e.to,
      // 视觉全部自绘：vis 的边只留一个不可见的占位，避免两套线叠在一起
      color: { color: "rgba(0,0,0,0)", highlight: "rgba(0,0,0,0)", hover: "rgba(0,0,0,0)" },
      width: 0.1,
      chosen: false,
      smooth: { enabled: false },
      _isReuseEdge: false,
      _hidden: false,
    });
  }

  // 共用密码虚线警告边（仅在开启 reuse 图层时显示）
  if (state.graphFilter === "reuse") {
    for (const grp of state.audit.reused_groups || []) {
      const ids = grp.account_ids || [];
      for (let i = 0; i < ids.length - 1; i++) {
        edges.push({
          id: `reuse_${grp.group_id}_${ids[i]}_${ids[i + 1]}`,
          from: "a" + ids[i],
          to: "a" + ids[i + 1],
          color: { color: "rgba(0,0,0,0)", highlight: "rgba(0,0,0,0)", hover: "rgba(0,0,0,0)" },
          width: 0.1,
          chosen: false,
          smooth: { enabled: false },
          title: `共用密码风险组 #${grp.group_id}`,
          _isReuseEdge: true,
          _hidden: false,
        });
      }
    }
  }
  return { nodes, edges };
}

function renderGraphControlsState() {
  document.querySelectorAll("[data-hops]").forEach(b => {
    b.classList.toggle("on", Number(b.dataset.hops) === state.graphHops);
  });
  document.querySelectorAll("[data-gfilter]").forEach(b => {
    const f = b.dataset.gfilter;
    b.classList.toggle("on", f === state.graphFilter && f !== "reuse");
    b.classList.toggle("warn-on", f === state.graphFilter && f === "reuse");
  });
  const controls = $("#view-graph .graph-controls");
  if (controls) {
    let slot = $("#graph-privacy-pill", controls);
    if (!slot) {
      slot = document.createElement("div");
      slot.id = "graph-privacy-pill";
      slot.className = "graph-pill";
      slot.style.padding = "3px";
      controls.appendChild(slot);
    }
    slot.innerHTML = privacyToggleButtonHtml();
    bindPrivacyToggle(slot, () => { _graphSig = ""; renderGraph(); });
  }
  const banner = $("#graph-focus-banner");
  if (focusNode && nodesDS && nodesDS.get(focusNode)) {
    const n = nodesDS.get(focusNode);
    const label = n._bannerLabel || n._title || n.label || "";
    banner.hidden = false;
    banner.innerHTML = `<span>正在聚焦：<strong>${escapeHtml(String(label).replace(/\n/g, " · "))}</strong></span><button type="button" class="sm" id="btn-exit-focus">退出聚焦</button>`;
    $("#btn-exit-focus").onclick = () => toggleFocus(focusNode);
  } else {
    banner.hidden = true;
  }
}

/* ---------------- 图谱焦点高亮：当前账号在外侧加环 + 入场脉冲 + 摆到视口合适处 ----------------
   职责：解析「当前账号」对应的 vis 节点 id；在节点外侧自绘光环与一次性脉冲；把焦点节点摆进视口。
   设计初心：光环走 beforeDrawing 自绘，不写节点 color/borderWidth——那几个字段被搜索高亮、
        类型筛选、选中态三处反复覆写，写进节点必被冲掉；且 beforeDrawing 先于节点与标签绘制，
        物理上不可能盖住节点内文案与角标。脉冲只放一次（约 0.9 秒）后自停，不做常驻闪烁。
   数据源与口径：几何只从 nodesDS / network.getPositions / getBoundingBox 读取，不改任何节点字段；
        配色对齐安卓端 edgeActive（浅色 #2563eb / 深色 #60a5fa）。
   上下游：locateInGraph、图谱点击、详情抽屉联动都只设 graphPendingLocate，由本段统一消费。 */
function resolveGraphNodeId(type, id) {
  const { identToAcc } = computeMergedEmailMap();
  if (type === "identity" && identToAcc[id]) return "a" + identToAcc[id];
  return (type === "account" ? "a" : "i") + id;
}

function stopGraphFocalPulse() {
  if (graphPulseRaf !== null) {
    cancelAnimationFrame(graphPulseRaf);
    graphPulseRaf = null;
  }
  graphPulseState = null;
}

/* 只请求重绘一帧，不走 network.redraw()。
   原因（实测踩过）：vis 的 redraw() 会先 emit("setSize")，而 setSize → _setCameraState
   会按新旧画布尺寸比重算 scale；脉冲每帧 redraw 一次，scale 就会被连乘放大（实测 53 帧
   从 1.05 涨到 6.58，节点被炸成大圆、标签挤出视口）。 */
function requestGraphRedraw() {
  if (!network) return;
  if (network.body && network.body.emitter) {
    network.body.emitter.emit("_requestRedraw");
  } else {
    network.redraw();
  }
}

function startGraphFocalPulse(nodeId) {
  stopGraphFocalPulse();
  if (!network || !nodeId) return;
  const reduce = typeof window.matchMedia === "function"
    && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  if (reduce) { requestGraphRedraw(); return; }
  graphPulseState = { nodeId, startMs: performance.now(), durationMs: 880 };
  const tick = () => {
    if (!network || !graphPulseState || graphPulseState.nodeId !== nodeId) {
      graphPulseRaf = null;
      return;
    }
    const done = performance.now() - graphPulseState.startMs >= graphPulseState.durationMs;
    requestGraphRedraw();
    if (done) {
      graphPulseState = null;
      graphPulseRaf = null;
      return;
    }
    graphPulseRaf = requestAnimationFrame(tick);
  };
  graphPulseRaf = requestAnimationFrame(tick);
}

/* ---------------- 图谱统一绘制引擎（视觉对齐安卓 GraphCanvas.kt） ----------------
   职责：把背景（径向聚光 + 世界空间点阵）、连线（微曲贝塞尔 / 反向曲率共用密码 / 端点插座）、
        三类节点（渐变表面 + 顶部内高光 + 柔影或外晕 + 形状/图标双编码 + 计数角标）与胶囊防重叠标签，
        连同「当前账号」的外光环与入场脉冲，全部收口到一套 Canvas 自绘管线。
   设计初心：vis 只当布局与交互内核（力导向、拖拽、缩放、命中、focus/fit），视觉一律自己画——
        vis 的节点 color/borderWidth 会被搜索高亮、类型筛选、选中态反复覆写，写进节点必被冲掉；
        统一管线还能让「焦点高亮」天然长在新视觉里，不必维护两套绘制逻辑。
   数据源与口径：几何只读 nodesDS / network.getPositions / network.getScale / network.canvasToDOM；
        配色逐值对齐 android/.../ui/graph/GraphCanvas.kt 的 buildPalette / styleOf。
   上下游：renderGraph 绑定 beforeDrawing（背景）与 afterDrawing（主场景）；
        graphWeights 由 setGraphWeightTarget 维护，绘制层只读。 */
function prefsReducedMotion() {
  return typeof window.matchMedia === "function"
    && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
}

const _graphRgbCache = new Map();
function hexToRgb(hex) {
  const key = String(hex || "").trim();
  const hit = _graphRgbCache.get(key);
  if (hit) return hit;
  let h = key.startsWith("#") ? key.slice(1) : key;
  if (h.length === 3) h = h[0] + h[0] + h[1] + h[1] + h[2] + h[2];
  const v = parseInt(h, 16);
  const rgb = { r: (v >> 16) & 255, g: (v >> 8) & 255, b: v & 255 };
  _graphRgbCache.set(key, rgb);
  return rgb;
}
function rgbaStr(hex, alpha) {
  const c = hexToRgb(hex);
  const a = Math.max(0, Math.min(1, alpha));
  return `rgba(${c.r}, ${c.g}, ${c.b}, ${a})`;
}
function mixHex(a, b, t) {
  const ca = hexToRgb(a);
  const cb = hexToRgb(b);
  const r = Math.round(ca.r + (cb.r - ca.r) * t);
  const g = Math.round(ca.g + (cb.g - ca.g) * t);
  const bl = Math.round(ca.b + (cb.b - ca.b) * t);
  return "#" + ((1 << 24) + (r << 16) + (g << 8) + bl).toString(16).slice(1);
}

/* 深浅两套配色：与 GraphCanvas.kt 的 buildPalette 逐值对应 */
const GRAPH_PALETTES = {
  light: {
    dark: false,
    bgCenter: "#F8FAFC", bgEdge: "#EBF0F7",
    dot: "#64748B", dotAlpha: 0.16,
    edgeNeutral: "#94A3B8", edgeNeutralAlpha: 0.59, edgeMidAlpha: 0.50,
    edgeActive: "#2563EB", edgeActiveGlow: "#2563EB", edgeActiveGlowAlpha: 0.15,
    reuseEdge: "#DC2626", reuseEdgeAlpha: 0.75,
    accountFillTop: "#FFFFFF", accountFillBottom: "#E8EFF9",
    accountInner: "#FFFFFF", accountInnerAlpha: 0.95,
    accountShadow: "#0F172A", accountShadowAlpha: 0.15,
    textPrimary: "#1E293B", textSecondary: "#64748B",
    labelBacking: "#F4F7FB", labelBackingAlpha: 0.88,
    socketCut: "#F4F7FC",
    dimNodeAlpha: 0.40, dimEdgeAlpha: 0.12,
  },
  dark: {
    dark: true,
    bgCenter: "#111827", bgEdge: "#070B14",
    dot: "#94A3B8", dotAlpha: 0.11,
    edgeNeutral: "#475569", edgeNeutralAlpha: 0.38, edgeMidAlpha: 0.30,
    edgeActive: "#60A5FA", edgeActiveGlow: "#3B82F6", edgeActiveGlowAlpha: 0.22,
    reuseEdge: "#F87171", reuseEdgeAlpha: 0.78,
    accountFillTop: "#44567A", accountFillBottom: "#26324A",
    accountInner: "#FFFFFF", accountInnerAlpha: 0.12,
    accountShadow: "#000000", accountShadowAlpha: 0,
    textPrimary: "#E2E8F0", textSecondary: "#94A3B8",
    labelBacking: "#0B111E", labelBackingAlpha: 0.85,
    socketCut: "#0B1220",
    dimNodeAlpha: 0.36, dimEdgeAlpha: 0.10,
  },
};
function buildGraphPalette(isDark) {
  return isDark ? GRAPH_PALETTES.dark : GRAPH_PALETTES.light;
}

/* 连线身份侧主色：账号走分类色，手机琥珀、邮箱翡翠、他人玫瑰红 */
function graphIdentityAccent(n, pal) {
  if (!n) return pal.edgeNeutral;
  if (n._kind === "account") return catStroke(n._category);
  if (n._other) return "#F43F5E";
  if (n._identKind === "phone") return pal.dark ? "#F59E0B" : "#D97706";
  return pal.dark ? "#10B981" : "#059669";
}

/* 节点配色：账号按分类色掺渐变；其余三态（手机/邮箱/他人）查表 */
const IDENT_NODE_STYLES = {
  other: {
    light: { fillTop: "#FFF5F6", fillBottom: "#FFE4E6", border: "#E11D48", shadow: "#9F1239", tint: "#BE123C" },
    dark: { fillTop: "#401B23", fillBottom: "#291016", border: "#F43F5E", glow: "#F43F5E", glowAlpha: 0.13, tint: "#FDA4AF" },
  },
  phone: {
    light: { fillTop: "#FFFDF2", fillBottom: "#FEF3C7", border: "#D97706", shadow: "#78350F", tint: "#B45309" },
    dark: { fillTop: "#3A2914", fillBottom: "#24190B", border: "#F59E0B", glow: "#F59E0B", glowAlpha: 0.11, tint: "#FCD34D" },
  },
  email: {
    light: { fillTop: "#F2FDF8", fillBottom: "#D1FAE5", border: "#059669", shadow: "#064E3B", tint: "#047857" },
    dark: { fillTop: "#17392C", fillBottom: "#0E231B", border: "#10B981", glow: "#10B981", glowAlpha: 0.11, tint: "#6EE7B7" },
  },
};

function graphNodeStyle(n, pal) {
  if (n._kind === "account") {
    const accent = catStroke(n._category);
    return {
      fillTop: pal.dark ? mixHex(pal.accountFillTop, accent, 0.10) : "#FFFFFF",
      fillBottom: pal.dark ? mixHex(pal.accountFillBottom, accent, 0.12) : mixHex(accent, "#FFFFFF", 0.80),
      border: n._reused ? "#DC2626" : accent,
      borderAlpha: pal.dark ? 0.85 : 1,
      inner: pal.accountInner,
      innerAlpha: pal.accountInnerAlpha,
      glow: accent,
      glowAlpha: pal.dark ? 0.14 : 0,
      shadow: pal.accountShadow,
      shadowAlpha: pal.accountShadowAlpha,
      tint: pal.dark ? mixHex(accent, "#FFFFFF", 0.35) : mixHex(accent, "#000000", 0.15),
    };
  }
  const kindKey = n._other ? "other" : (n._identKind === "phone" ? "phone" : "email");
  const spec = IDENT_NODE_STYLES[kindKey][pal.dark ? "dark" : "light"];
  return {
    fillTop: spec.fillTop,
    fillBottom: spec.fillBottom,
    border: spec.border,
    borderAlpha: 1,
    inner: "#FFFFFF",
    innerAlpha: pal.dark ? 0.12 : 0.80,
    glow: spec.glow || spec.border,
    glowAlpha: pal.dark ? (spec.glowAlpha || 0.11) : 0,
    shadow: spec.shadow || "#000000",
    shadowAlpha: pal.dark ? 0 : 0.13,
    tint: spec.tint,
  };
}

function traceRoundRect(ctx, x, y, w, h, radius) {
  const r = Math.max(0, Math.min(radius, w / 2, h / 2));
  const x1 = x + w;
  const y1 = y + h;
  ctx.beginPath();
  ctx.moveTo(x + r, y);
  ctx.lineTo(x1 - r, y);
  ctx.quadraticCurveTo(x1, y, x1, y + r);
  ctx.lineTo(x1, y1 - r);
  ctx.quadraticCurveTo(x1, y1, x1 - r, y1);
  ctx.lineTo(x + r, y1);
  ctx.quadraticCurveTo(x, y1, x, y1 - r);
  ctx.lineTo(x, y + r);
  ctx.quadraticCurveTo(x, y, x + r, y);
  ctx.closePath();
}

/* 统一形状路径：圆 / 横胶囊 / 锐角矩形 */
function traceNodeShape(ctx, cx, cy, halfW, halfH, corner, isCircle) {
  if (isCircle) {
    ctx.beginPath();
    ctx.arc(cx, cy, halfW, 0, Math.PI * 2);
    return;
  }
  traceRoundRect(ctx, cx - halfW, cy - halfH, halfW * 2, halfH * 2, corner);
}

function anchorDistance(box, ux, uy) {
  const halfW = box.w / 2;
  const halfH = box.h / 2;
  if (box.circle) return halfW;
  const tx = Math.abs(ux) > 1e-4 ? halfW / Math.abs(ux) : Infinity;
  const ty = Math.abs(uy) > 1e-4 ? halfH / Math.abs(uy) : Infinity;
  return Math.min(tx, ty);
}

function drawPhoneGlyph(ctx, cx, cy, s, color) {
  const w = 13 * s, h = 17 * s;
  const left = cx - w / 2, top = cy - h / 2;
  ctx.strokeStyle = color;
  ctx.lineWidth = 1.8 * s;
  traceRoundRect(ctx, left, top, w, h, 2.6 * s);
  ctx.stroke();
  ctx.beginPath();
  ctx.moveTo(left + w * 0.28, top + h - 3.4 * s);
  ctx.lineTo(left + w * 0.72, top + h - 3.4 * s);
  ctx.stroke();
}

function drawMailGlyph(ctx, cx, cy, s, color) {
  const w = 16 * s, h = 12 * s;
  const left = cx - w / 2, top = cy - h / 2;
  ctx.strokeStyle = color;
  ctx.lineWidth = 1.8 * s;
  traceRoundRect(ctx, left, top, w, h, 1.8 * s);
  ctx.stroke();
  ctx.beginPath();
  ctx.moveTo(left + 1.4 * s, top + 1.8 * s);
  ctx.lineTo(left + w / 2, top + h / 2 + 1.4 * s);
  ctx.lineTo(left + w - 1.4 * s, top + 1.8 * s);
  ctx.stroke();
}

function ellipsizeCtx(ctx, text, maxW) {
  if (!text) return "";
  if (ctx.measureText(text).width <= maxW) return text;
  let lo = 1, hi = text.length - 1, best = 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (ctx.measureText(text.slice(0, mid) + "…").width <= maxW) {
      best = mid;
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }
  return text.slice(0, best) + "…";
}

/* 画布尺寸与设备像素比：vis 的 ctx 进来时带着世界变换，本引擎先把它复位到 CSS 像素坐标系 */
function graphCanvasMetrics(ctx) {
  const cv = ctx.canvas;
  const cssW = cv.clientWidth || 0;
  const cssH = cv.clientHeight || 0;
  const dpr = cssW > 0 ? (cv.width / cssW) : (window.devicePixelRatio || 1);
  return { w: cssW, h: cssH, dpr: dpr || 1 };
}

/* ---- 背基层：屏幕空间径向聚光 + 世界空间点阵（挂在 beforeDrawing） ---- */
function drawGraphBackdrop(ctx) {
  if (!network) return;
  const { w, h, dpr } = graphCanvasMetrics(ctx);
  if (!w || !h) return;
  const pal = buildGraphPalette(state.theme === "dark");
  ctx.save();
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  const cx = w * 0.5;
  const cy = h * 0.42;
  const g = ctx.createRadialGradient(cx, cy, 0, cx, cy, Math.max(w, h) * 0.78);
  g.addColorStop(0, pal.bgCenter);
  g.addColorStop(1, pal.bgEdge);
  ctx.fillStyle = g;
  ctx.fillRect(0, 0, w, h);

  // 点阵随缩放换挡，并在 0.95x→0.55x 之间按 smoothstep 淡出，避免临界点硬闪
  const zoom = network.getScale() || 1;
  const fadeT = Math.max(0, Math.min(1, (zoom - 0.55) / 0.40));
  const lod = fadeT * fadeT * (3 - 2 * fadeT);
  if (lod > 0.02) {
    let origin = null;
    try { origin = network.canvasToDOM({ x: 0, y: 0 }); } catch (e) { origin = null; }
    if (origin) {
      let step = 32;
      while (step * zoom < 38) step *= 2;
      while (step * zoom > 76) step /= 2;
      const left = (0 - origin.x) / zoom;
      const top = (0 - origin.y) / zoom;
      const right = (w - origin.x) / zoom;
      const bottom = (h - origin.y) / zoom;
      const cols = Math.floor((right - left) / step);
      const rows = Math.floor((bottom - top) / step);
      // 行列上限：极端缩放下宁可不出点阵，也不让一帧塞进几万个点
      if (cols <= 130 && rows <= 210) {
        ctx.fillStyle = rgbaStr(pal.dot, pal.dotAlpha * lod);
        const r = 1.1;
        ctx.beginPath();
        let x = Math.ceil(left / step) * step;
        while (x <= right) {
          const sx = origin.x + x * zoom;
          let y = Math.ceil(top / step) * step;
          while (y <= bottom) {
            const sy = origin.y + y * zoom;
            ctx.moveTo(sx + r, sy);
            ctx.arc(sx, sy, r, 0, Math.PI * 2);
            y += step;
          }
          x += step;
        }
        ctx.fill();
      }
    }
  }
  ctx.restore();
}

/* ---- 缓存：绘制层与 O(V+E) 邻接表只读扁平缓存 ---- */
function rebuildGraphCaches() {
  graphNodeCache = [];
  graphNodeMap = new Map();
  graphEdgeCache = [];
  graphAdj = new Map();
  graphAllAdj = new Map();
  if (!nodesDS) return;
  nodesDS.forEach(n => {
    if (!n._box || n.hidden) return;
    graphNodeCache.push(n);
    graphNodeMap.set(n.id, n);
  });
  const addAdj = (map, a, b) => {
    let s = map.get(a);
    if (!s) { s = new Set(); map.set(a, s); }
    s.add(b);
  };
  if (edgesDS) {
    edgesDS.forEach(e => {
      if (!e.hidden) graphEdgeCache.push(e);
      addAdj(graphAllAdj, e.from, e.to);
      addAdj(graphAllAdj, e.to, e.from);
      if (!e._isReuseEdge) {
        addAdj(graphAdj, e.from, e.to);
        addAdj(graphAdj, e.to, e.from);
      }
    });
  }
}

function syncGraphHiddenFlags() {
  if (!nodesDS) return;
  nodesDS.forEach(n => { n._hidden = !!n.hidden; });
  if (edgesDS) edgesDS.forEach(e => { e._hidden = !!e.hidden; });
  rebuildGraphCaches();
  requestGraphRedraw();
}

/* ---- 退让权重：200–260ms 缓动插值，只在绘制层做，不再批量改 DataSet ---- */
function stopGraphWeightAnim() {
  if (graphWeightRaf !== null) {
    cancelAnimationFrame(graphWeightRaf);
    graphWeightRaf = null;
  }
}

function setGraphWeightTarget(keepSet) {
  stopGraphWeightAnim();
  graphFocusedMode = !!keepSet;
  const target = {};
  let rising = 0;
  let falling = 0;
  for (const n of graphNodeCache) {
    const v = keepSet ? (keepSet.has(n.id) ? 1 : 0) : 1;
    target[n.id] = v;
    const cur = graphWeights[n.id] === undefined ? v : graphWeights[n.id];
    if (v > cur + 0.01) rising++;
    else if (v < cur - 0.01) falling++;
  }
  if (prefsReducedMotion() || (!rising && !falling)) {
    graphWeights = target;
    requestGraphRedraw();
    return;
  }
  const from = Object.assign({}, graphWeights);
  const duration = (falling > 0 && rising > 0) ? 220 : (falling > 0 ? 260 : 200);
  const startMs = performance.now();
  const tick = () => {
    const t = Math.min(1, (performance.now() - startMs) / duration);
    const e = t < 0.5 ? (2 * t * t) : (1 - Math.pow(-2 * t + 2, 2) / 2);
    const next = {};
    for (const id in target) {
      const f = from[id] === undefined ? target[id] : from[id];
      next[id] = f + (target[id] - f) * e;
    }
    graphWeights = next;
    requestGraphRedraw();
    if (t < 1) {
      graphWeightRaf = requestAnimationFrame(tick);
    } else {
      graphWeightRaf = null;
      graphWeights = target;
      requestGraphRedraw();
    }
  };
  graphWeightRaf = requestAnimationFrame(tick);
}

function graphWeightOf(id) {
  const v = graphWeights[id];
  return v === undefined ? 1 : v;
}

/* ---- 主场景：连线 → 光晕/焦点环 → 主体 → 描边 → 内容 → 标签（挂在 afterDrawing） ---- */
function drawGraphScene(ctx) {
  if (!network || !nodesDS || !graphNodeCache.length) return;
  const { w, h, dpr } = graphCanvasMetrics(ctx);
  if (!w || !h) return;
  const pal = buildGraphPalette(state.theme === "dark");
  const zoom = network.getScale() || 1;
  const comp = zoom / Math.max(0.65, Math.min(1.6, zoom));
  const px = 1 / Math.max(0.35, Math.min(1.6, zoom));
  const textDamp = Math.max(0.78, Math.min(1.30, Math.pow(zoom, 0.65)));

  let positions = {};
  let origin = null;
  try {
    positions = network.getPositions() || {};
    origin = network.canvasToDOM({ x: 0, y: 0 });
  } catch (e) {
    return;
  }
  if (!origin) return;

  ctx.save();
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.lineJoin = "round";
  ctx.lineCap = "round";

  // 屏幕坐标一次性换算（所有节点，供连线取端点），再挑出视口内的参与绘制
  const scr = new Map();
  for (const n of graphNodeCache) {
    const p = positions[n.id];
    if (!p) continue;
    scr.set(n.id, { x: origin.x + p.x * zoom, y: origin.y + p.y * zoom });
  }
  const visible = [];
  for (const n of graphNodeCache) {
    const s = scr.get(n.id);
    if (!s) continue;
    if (s.x < -140 || s.x > w + 140 || s.y < -140 || s.y > h + 140) continue;
    visible.push({ n, sx: s.x, sy: s.y });
  }
  const fastPerf = visible.length > 180;

  // ---- 层 1：连线（按权重升序：退让的先画，高亮的压在上面） ----
  const plans = [];
  for (let idx = 0; idx < graphEdgeCache.length; idx++) {
    const e = graphEdgeCache[idx];
    const a = graphNodeMap.get(e.from);
    const b = graphNodeMap.get(e.to);
    if (!a || !b) continue;
    const sa = scr.get(e.from);
    const sb = scr.get(e.to);
    if (!sa || !sb) continue;
    // 两端都在同一侧视野外就整条跳过（省掉大量不可见边的路径构造）
    if ((sa.x < -160 && sb.x < -160) || (sa.x > w + 160 && sb.x > w + 160)
      || (sa.y < -160 && sb.y < -160) || (sa.y > h + 160 && sb.y > h + 160)) continue;
    plans.push({
      e,
      a,
      b,
      sa,
      sb,
      w: Math.min(graphWeightOf(e.from), graphWeightOf(e.to)),
      order: idx,
    });
  }
  plans.sort((p, q) => (p.w - q.w) || (p.order - q.order));

  const sockets = [];
  for (const p of plans) {
    const dir = { x: p.sb.x - p.sa.x, y: p.sb.y - p.sa.y };
    const len = Math.hypot(dir.x, dir.y);
    if (len < 1) continue;
    const ux = dir.x / len;
    const uy = dir.y / len;
    const gap = 2 * zoom;
    const ra = anchorDistance(p.a._box, ux, uy) * zoom + gap;
    const rb = anchorDistance(p.b._box, -ux, -uy) * zoom + gap;
    const ax = p.sa.x + ux * ra;
    const ay = p.sa.y + uy * ra;
    const bx = p.sb.x - ux * rb;
    const by = p.sb.y - uy * rb;
    const chx = bx - ax;
    const chy = by - ay;
    const chord = Math.hypot(chx, chy);
    if (chord < 2) continue;
    const nx = -chy / chord;
    const ny = chx / chord;
    const sign = ax <= bx ? 1 : -1;
    // 共用密码走反向曲率，与普通绑定线一眼分开
    const curve = p.e._isReuseEdge
      ? -Math.min(chord * 0.18, 42 * zoom) * sign
      : Math.min(chord * 0.10, 26 * zoom) * sign;
    const cxp = (ax + bx) / 2 + nx * curve;
    const cyp = (ay + by) / 2 + ny * curve;

    const wt = p.w;
    const hot = graphFocusedMode && wt > 0.6;

    if (wt < 0.35) {
      // 退让发丝线：只留极淡轮廓
      ctx.strokeStyle = rgbaStr(p.e._isReuseEdge ? pal.reuseEdge : pal.edgeNeutral, pal.dimEdgeAlpha);
      ctx.lineWidth = Math.max(1, 1.25 * comp);
      ctx.setLineDash([]);
      ctx.beginPath();
      ctx.moveTo(ax, ay);
      ctx.quadraticCurveTo(cxp, cyp, bx, by);
      ctx.stroke();
      continue;
    }

    if (p.e._isReuseEdge) {
      ctx.strokeStyle = rgbaStr(pal.reuseEdge, pal.reuseEdgeAlpha * wt);
      ctx.lineWidth = 1.5 * comp;
      ctx.setLineDash([4 * zoom, 3.5 * zoom]);
      ctx.beginPath();
      ctx.moveTo(ax, ay);
      ctx.quadraticCurveTo(cxp, cyp, bx, by);
      ctx.stroke();
      ctx.setLineDash([]);
      // 风险锚点：曲线中点的小红点 + 底色切口
      const mx = ax * 0.25 + cxp * 0.5 + bx * 0.25;
      const my = ay * 0.25 + cyp * 0.5 + by * 0.25;
      ctx.beginPath();
      ctx.arc(mx, my, 3.5 * zoom, 0, Math.PI * 2);
      ctx.fillStyle = rgbaStr(pal.reuseEdge, 0.9 * wt);
      ctx.fill();
      ctx.beginPath();
      ctx.arc(mx, my, 1.3 * zoom, 0, Math.PI * 2);
      ctx.fillStyle = rgbaStr(pal.socketCut, 0.9 * wt);
      ctx.fill();
      continue;
    }

    if (hot) {
      // 高亮光带 + 实线双遍
      ctx.strokeStyle = rgbaStr(pal.edgeActiveGlow, pal.edgeActiveGlowAlpha * wt);
      ctx.lineWidth = 5 * comp;
      ctx.beginPath();
      ctx.moveTo(ax, ay);
      ctx.quadraticCurveTo(cxp, cyp, bx, by);
      ctx.stroke();
      ctx.strokeStyle = rgbaStr(pal.edgeActive, 0.95 * wt);
      ctx.lineWidth = 2.25 * comp;
      ctx.beginPath();
      ctx.moveTo(ax, ay);
      ctx.quadraticCurveTo(cxp, cyp, bx, by);
      ctx.stroke();
      sockets.push({ x: ax, y: ay, w: wt });
      sockets.push({ x: bx, y: by, w: wt });
    } else {
      // 普通绑定线：身份侧主色 → 中性中段 → 账号端中性灰的三色停靠渐变
      const identitySide = (p.b._kind === "identity") ? p.b : p.a;
      const accent = graphIdentityAccent(identitySide, pal);
      const fromAlpha = graphFocusedMode ? 0.45 : 0.62;
      const grad = ctx.createLinearGradient(ax, ay, bx, by);
      const accentFirst = identitySide.id === p.a.id;
      grad.addColorStop(0, rgbaStr(accentFirst ? accent : pal.edgeNeutral, (accentFirst ? fromAlpha : pal.edgeNeutralAlpha) * wt));
      grad.addColorStop(0.5, rgbaStr(pal.edgeNeutral, pal.edgeMidAlpha * wt));
      grad.addColorStop(1, rgbaStr(accentFirst ? pal.edgeNeutral : accent, (accentFirst ? pal.edgeNeutralAlpha : fromAlpha) * wt));
      ctx.strokeStyle = grad;
      ctx.lineWidth = 1.7 * comp;
      ctx.beginPath();
      ctx.moveTo(ax, ay);
      ctx.quadraticCurveTo(cxp, cyp, bx, by);
      ctx.stroke();
    }
  }

  // 端点插座：连线插进节点的那一点画实心小圆，衬一圈画布底色做切口
  for (const s of sockets) {
    const r = 2.2 * zoom;
    ctx.beginPath();
    ctx.arc(s.x, s.y, r + 1.3 * zoom, 0, Math.PI * 2);
    ctx.fillStyle = rgbaStr(pal.socketCut, 0.85 * s.w);
    ctx.fill();
    ctx.beginPath();
    ctx.arc(s.x, s.y, r, 0, Math.PI * 2);
    ctx.fillStyle = rgbaStr(pal.edgeActive, 0.95 * s.w);
    ctx.fill();
  }

  const ordered = visible.slice().sort((p, q) => graphWeightOf(p.n.id) - graphWeightOf(q.n.id));
  const styleById = new Map();
  for (const it of ordered) styleById.set(it.n.id, graphNodeStyle(it.n, pal));

  // ---- 层 2：柔影 / 深色外晕 + 统一焦点外光环与一次性脉冲 ----
  for (const it of ordered) {
    const n = it.n;
    const box = n._box;
    const st = styleById.get(n.id);
    const wt = graphWeightOf(n.id);
    const alpha = pal.dimNodeAlpha + (1 - pal.dimNodeAlpha) * wt;
    const isSel = n.id === graphFocalId;
    const grow = isSel ? 1.08 : 0.97 + 0.03 * wt;
    const halfW = (box.w / 2) * zoom * grow;
    const halfH = (box.h / 2) * zoom * grow;
    const half = Math.max(halfW, halfH);

    if (st.glowAlpha > 0.01 && wt > 0.2 && !fastPerf) {
      const glowR = half + 9 * zoom;
      const g1 = ctx.createRadialGradient(it.sx, it.sy, 0, it.sx, it.sy, glowR);
      g1.addColorStop(0, rgbaStr(st.glow, st.glowAlpha * wt));
      g1.addColorStop(1, "rgba(0,0,0,0)");
      ctx.fillStyle = g1;
      ctx.beginPath();
      ctx.arc(it.sx, it.sy, glowR, 0, Math.PI * 2);
      ctx.fill();
      const glow2 = half + 20 * zoom;
      const g2 = ctx.createRadialGradient(it.sx, it.sy, 0, it.sx, it.sy, glow2);
      g2.addColorStop(0, rgbaStr(st.glow, st.glowAlpha * 0.45 * wt));
      g2.addColorStop(1, "rgba(0,0,0,0)");
      ctx.fillStyle = g2;
      ctx.beginPath();
      ctx.arc(it.sx, it.sy, glow2, 0, Math.PI * 2);
      ctx.fill();
    }
    if (st.shadowAlpha > 0.01) {
      if (fastPerf) {
        // 大场景只留一层纯色淡影：500 节点下每帧建 500 个径向渐变是最贵的一笔，
        // 用等半径的实心圆近似柔影，肉眼几乎无差，帧时省一个量级
        ctx.fillStyle = rgbaStr(st.shadow, st.shadowAlpha * alpha * 0.45);
        ctx.beginPath();
        ctx.arc(it.sx, it.sy + 2.5 * zoom, half + 2 * zoom, 0, Math.PI * 2);
        ctx.fill();
      } else {
        // 浅色主题：宽而淡 + 窄而深双层柔影，替代昂贵的模糊
        const wide = half + 10 * zoom;
        const g1 = ctx.createRadialGradient(it.sx, it.sy + 3 * zoom, 0, it.sx, it.sy + 3 * zoom, wide);
        g1.addColorStop(0, rgbaStr(st.shadow, st.shadowAlpha * alpha));
        g1.addColorStop(1, "rgba(0,0,0,0)");
        ctx.fillStyle = g1;
        ctx.beginPath();
        ctx.arc(it.sx, it.sy + 3 * zoom, wide, 0, Math.PI * 2);
        ctx.fill();
        const tight = half + 3 * zoom;
        const g2 = ctx.createRadialGradient(it.sx, it.sy + 2 * zoom, 0, it.sx, it.sy + 2 * zoom, tight);
        g2.addColorStop(0, rgbaStr(st.shadow, st.shadowAlpha * 1.2 * alpha));
        g2.addColorStop(1, "rgba(0,0,0,0)");
        ctx.fillStyle = g2;
        ctx.beginPath();
        ctx.arc(it.sx, it.sy + 2 * zoom, tight, 0, Math.PI * 2);
        ctx.fill();
      }
    }

    // 当前账号：外晕 + 常驻外描边环 + 一次性入场脉冲，全部画在节点外侧
    if (isSel) {
      const rgbFocal = pal.dark ? "#60A5FA" : "#2563EB";
      ctx.lineWidth = 8 * px;
      ctx.strokeStyle = rgbaStr(rgbFocal, pal.dark ? 0.24 : 0.18);
      traceNodeShape(ctx, it.sx, it.sy, halfW + 6 * px, halfH + 6 * px, box.corner * zoom * grow + 6 * px, box.circle);
      ctx.stroke();
      ctx.lineWidth = 2.4 * px;
      ctx.strokeStyle = rgbaStr(rgbFocal, pal.dark ? 0.95 : 0.92);
      traceNodeShape(ctx, it.sx, it.sy, halfW + 4.5 * px, halfH + 4.5 * px, box.corner * zoom * grow + 4.5 * px, box.circle);
      ctx.stroke();
      if (graphPulseState && graphPulseState.nodeId === n.id) {
        const t = Math.min(1, (performance.now() - graphPulseState.startMs) / graphPulseState.durationMs);
        const ease = 1 - Math.pow(1 - t, 3);
        const pad = (3 + 23 * ease) * px;
        ctx.lineWidth = (2.8 - 1.6 * t) * px;
        ctx.strokeStyle = rgbaStr(rgbFocal, 0.72 * (1 - t));
        traceNodeShape(ctx, it.sx, it.sy, halfW + pad, halfH + pad, box.corner * zoom * grow + pad, box.circle);
        ctx.stroke();
      }
    }
  }

  // ---- 层 3：节点主体（对角渐变 + 顶部内高光） ----
  for (const it of ordered) {
    const n = it.n;
    const box = n._box;
    const st = styleById.get(n.id);
    const wt = graphWeightOf(n.id);
    const alpha = pal.dimNodeAlpha + (1 - pal.dimNodeAlpha) * wt;
    const isSel = n.id === graphFocalId;
    const grow = isSel ? 1.08 : 0.97 + 0.03 * wt;
    const halfW = (box.w / 2) * zoom * grow;
    const halfH = (box.h / 2) * zoom * grow;

    const grad = ctx.createLinearGradient(it.sx - halfW, it.sy - halfH, it.sx + halfW, it.sy + halfH);
    grad.addColorStop(0, rgbaStr(st.fillTop, alpha));
    grad.addColorStop(1, rgbaStr(st.fillBottom, alpha));
    ctx.fillStyle = grad;
    traceNodeShape(ctx, it.sx, it.sy, halfW, halfH, box.corner * zoom * grow, box.circle);
    ctx.fill();

    // 顶部内高光：只描一圈渐变环，靠左上的亮、右下的透
    const hlInset = Math.max(1, 1.2 * zoom);
    const hl = ctx.createLinearGradient(it.sx - halfW * 0.6, it.sy - halfH, it.sx + halfW * 0.4, it.sy + halfH * 0.55);
    hl.addColorStop(0, rgbaStr(st.inner, st.innerAlpha * alpha));
    hl.addColorStop(1, "rgba(0,0,0,0)");
    ctx.strokeStyle = hl;
    ctx.lineWidth = Math.max(1, 1.4 * comp);
    traceNodeShape(ctx, it.sx, it.sy, Math.max(1, halfW - hlInset), Math.max(1, halfH - hlInset),
      Math.max(0, box.corner * zoom * grow - hlInset), box.circle);
    ctx.stroke();
  }

  // ---- 层 4：节点描边（单独一遍，保证压在内高光之上） ----
  for (const it of ordered) {
    const n = it.n;
    const box = n._box;
    const st = styleById.get(n.id);
    const wt = graphWeightOf(n.id);
    const alpha = pal.dimNodeAlpha + (1 - pal.dimNodeAlpha) * wt;
    const isSel = n.id === graphFocalId;
    const grow = isSel ? 1.08 : 0.97 + 0.03 * wt;
    const halfW = (box.w / 2) * zoom * grow;
    const halfH = (box.h / 2) * zoom * grow;
    const isHover = n.id === graphHoveredId;
    const baseW = box.circle ? 1.9 : 2.0;
    let strokeW = baseW * comp;
    if (isSel) strokeW = 2.5 * comp;
    else if (isHover) strokeW = 2.2 * comp;
    const borderAlpha = (0.45 + (st.borderAlpha - 0.45) * wt) * (wt < 0.5 ? 0.7 : 1);

    if (box.circle && n._kind === "account" && (n._degree || 0) === 0) {
      // 孤立账号：外圈极细点虚线，一眼看出「没绑身份的孤岛」
      ctx.setLineDash([2 * zoom, 3 * zoom]);
      ctx.strokeStyle = rgbaStr(pal.dark ? "#64748B" : "#94A3B8", (pal.dark ? 0.45 : 0.55) * alpha);
      ctx.lineWidth = Math.max(1, 1 * comp);
      ctx.beginPath();
      ctx.arc(it.sx, it.sy, halfW + 3.5 * zoom, 0, Math.PI * 2);
      ctx.stroke();
      ctx.setLineDash([]);
    }

    if (n._other) ctx.setLineDash([5 * zoom, 3.5 * zoom]);
    else ctx.setLineDash([]);
    ctx.strokeStyle = rgbaStr(st.border, borderAlpha);
    ctx.lineWidth = strokeW;
    traceNodeShape(ctx, it.sx, it.sy, halfW, halfH, box.corner * zoom * grow, box.circle);
    ctx.stroke();
    ctx.setLineDash([]);
  }

  // ---- 层 5：节点内容（账号首字 / 手机图标 / 邮箱图标 / 计数角标） ----
  const glyphFont = `700 ${Math.max(8, 16 * zoom * textDamp).toFixed(1)}px "Microsoft YaHei UI","PingFang SC",system-ui,sans-serif`;
  const badgeFont = `700 ${Math.max(6.5, 9.5 * zoom * textDamp).toFixed(1)}px "Microsoft YaHei UI","PingFang SC",system-ui,sans-serif`;
  for (const it of ordered) {
    const n = it.n;
    const box = n._box;
    const st = styleById.get(n.id);
    const wt = graphWeightOf(n.id);
    if (wt < 0.45) continue;
    const alpha = pal.dimNodeAlpha + (1 - pal.dimNodeAlpha) * wt;
    const isSel = n.id === graphFocalId;
    const grow = isSel ? 1.08 : 1;
    const halfW = (box.w / 2) * zoom * grow;
    const halfH = (box.h / 2) * zoom * grow;

    if (n._kind === "account") {
      const ch = (n._title || "").slice(0, 1);
      if (ch && zoom > 0.42) {
        ctx.font = glyphFont;
        ctx.textAlign = "center";
        ctx.textBaseline = "middle";
        ctx.fillStyle = rgbaStr(st.tint, alpha);
        ctx.fillText(ch, it.sx, it.sy + 0.5);
      }
    } else {
      const iconColor = rgbaStr(st.tint, alpha);
      if (n._identKind === "phone") drawPhoneGlyph(ctx, it.sx, it.sy, zoom * grow * 1.18, iconColor);
      else drawMailGlyph(ctx, it.sx, it.sy, zoom * grow * 1.18, iconColor);

      if ((n._degree || 0) > 0 && zoom > 0.45) {
        const br = Math.max(4, 8 * zoom * grow);
        const bcx = it.sx + halfW - br * 0.55;
        const bcy = it.sy - halfH + br * 0.55;
        ctx.beginPath();
        ctx.arc(bcx, bcy, br + 1.2 * zoom, 0, Math.PI * 2);
        ctx.fillStyle = rgbaStr(pal.socketCut, 0.95 * alpha);
        ctx.fill();
        ctx.beginPath();
        ctx.arc(bcx, bcy, br, 0, Math.PI * 2);
        ctx.fillStyle = rgbaStr(st.border, alpha);
        ctx.fill();
        ctx.font = badgeFont;
        ctx.textAlign = "center";
        ctx.textBaseline = "middle";
        ctx.fillStyle = pal.dark ? "#0B1220" : "#FFFFFF";
        ctx.fillText(String(n._degree), bcx, bcy + 0.3);
      }
    }
  }

  // ---- 层 6：标签（胶囊底托 + 四方位贪心防重叠） ----
  drawGraphLabels(ctx, visible, pal, zoom, textDamp);

  ctx.restore();
}

/* 标签层：优先级 焦点 > 关联高亮 > 身份枢纽 > 有连接账号 > 孤立账号；
   四方位全撞时只强显焦点与身份节点，其余在未放大时宁可不画，绝不把字叠成一团。 */
function drawGraphLabels(ctx, visible, pal, zoom, textDamp) {
  if (zoom < 0.36 || !visible.length) return;
  const fontPx = 12.4 * Math.max(0.80, Math.min(1.25, 0.78 + 0.22 * zoom));
  ctx.font = `500 ${fontPx.toFixed(1)}px "Microsoft YaHei UI","PingFang SC",system-ui,sans-serif`;
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";

  const occupied = [];
  const halfMap = new Map();
  for (const it of visible) {
    const box = it.n._box;
    const grow = it.n.id === graphFocalId ? 1.08 : 1;
    const hw = (box.w / 2) * zoom * grow;
    const hh = (box.h / 2) * zoom * grow;
    halfMap.set(it.n.id, [hw, hh]);
    occupied.push({ x0: it.sx - hw, y0: it.sy - hh, x1: it.sx + hw, y1: it.sy + hh });
  }

  const rank = n => {
    if (n.id === graphFocalId) return 0;
    if (graphWeightOf(n.id) > 0.99) return 1;
    if (n._kind === "identity") return 2;
    if ((n._degree || 0) > 0) return 3;
    return 4;
  };
  const ordered = visible.slice().sort((a, b) => {
    const d = rank(a.n) - rank(b.n);
    return d !== 0 ? d : (b.n._degree || 0) - (a.n._degree || 0);
  });

  const padH = 5 * zoom;
  const padV = 1.5 * zoom;
  const gap = 9 * zoom;
  const maxW = Math.max(70, 150 * zoom);

  for (const it of ordered) {
    const n = it.n;
    const text = n._title || "";
    if (!text) continue;
    const wt = graphWeightOf(n.id);
    const shown = ellipsizeCtx(ctx, text, maxW);
    const tw = ctx.measureText(shown).width;
    const th = fontPx * 1.25;
    const hw = (halfMap.get(n.id) || [0, 0])[0];
    const hh = (halfMap.get(n.id) || [0, 0])[1];
    const bw = tw + padH * 2;
    const bh = th + padV * 2;

    const cands = [
      { x: it.sx, y: it.sy + hh + gap + bh / 2 },
      { x: it.sx, y: it.sy - hh - gap - bh / 2 },
      { x: it.sx + hw + gap + bw / 2, y: it.sy },
      { x: it.sx - hw - gap - bw / 2, y: it.sy },
    ];
    let placed = null;
    for (const c of cands) {
      const r = { x0: c.x - bw / 2, y0: c.y - bh / 2, x1: c.x + bw / 2, y1: c.y + bh / 2 };
      let clash = false;
      for (const o of occupied) {
        if (r.x0 < o.x1 && r.x1 > o.x0 && r.y0 < o.y1 && r.y1 > o.y0) { clash = true; break; }
      }
      if (!clash) { placed = r; break; }
    }
    if (!placed) {
      const mustShow = n._kind === "identity" || n.id === graphFocalId;
      if (!mustShow && zoom < 1.05) continue;
      const c = cands[0];
      placed = { x0: c.x - bw / 2, y0: c.y - bh / 2, x1: c.x + bw / 2, y1: c.y + bh / 2 };
    }
    occupied.push(placed);

    const alpha = pal.dimNodeAlpha + (1 - pal.dimNodeAlpha) * wt;
    // 胶囊底托：干净隔断穿过文字背后的连线
    ctx.fillStyle = rgbaStr(pal.labelBacking, pal.labelBackingAlpha * alpha);
    traceRoundRect(ctx, placed.x0, placed.y0, placed.x1 - placed.x0, placed.y1 - placed.y0, Math.max(2, 4 * zoom));
    ctx.fill();

    ctx.fillStyle = rgbaStr(pal.textPrimary, alpha);
    ctx.fillText(shown, (placed.x0 + placed.x1) / 2, (placed.y0 + placed.y1) / 2 + 0.4);

    // 副标题：聚焦时强显，否则放大到适配倍率 1.45 才淡入，避免默认视野堆满字
    const subThreshold = graphFitZoom * 1.45;
    const forcedSub = graphFocusedMode && wt > 0.99;
    if ((forcedSub || zoom > subThreshold) && n._subtitle) {
      const fade = forcedSub ? 1 : Math.max(0, Math.min(1, (zoom - subThreshold) / (subThreshold * 0.15)));
      // 先切副标题字号再量宽：底托宽度必须按副标题自己的字号算，否则会短一截
      const mainFont = ctx.font;
      ctx.font = `500 ${(fontPx * 0.72).toFixed(1)}px "Microsoft YaHei UI","PingFang SC",system-ui,sans-serif`;
      const sub = ellipsizeCtx(ctx, n._subtitle, maxW * 1.2);
      const sw = ctx.measureText(sub).width;
      const sh = fontPx * 0.72 * 1.25;
      const subY = placed.y1 + gap * 0.35 + sh / 2;
      ctx.fillStyle = rgbaStr(pal.labelBacking, pal.labelBackingAlpha * alpha * fade);
      traceRoundRect(ctx, (placed.x0 + placed.x1) / 2 - sw / 2 - padH, subY - sh / 2 - padV, sw + padH * 2, sh + padV * 2, Math.max(2, 3.4 * zoom));
      ctx.fill();
      ctx.fillStyle = rgbaStr(pal.textSecondary, alpha * fade);
      ctx.fillText(sub, (placed.x0 + placed.x1) / 2, subY + 0.4);
      ctx.font = mainFont;
    }
  }
}


/* 控件栏（上）、图例与提示（下）、筛选胶囊（左右）占住的安全内框。
   顶部必须按 DOM 实测：窄屏加右侧抽屉时胶囊会折成三行，写死 98px 会让节点钻进按钮底下。 */
function graphSafeInsets(w, h) {
  let ctrlBottom = 64;
  const view = $("#view-graph");
  if (view) {
    const ctrl = view.querySelector(".graph-controls");
    if (ctrl) ctrlBottom = Math.max(ctrlBottom, ctrl.offsetTop + ctrl.offsetHeight);
    const banner = $("#graph-focus-banner");
    if (banner && !banner.hidden) ctrlBottom = Math.max(ctrlBottom, banner.offsetTop + banner.offsetHeight);
  }
  // 底部：图例/提示条约 40px，再给节点下方两行标签留 54px
  const sidePad = Math.min(72, w * 0.12);
  return {
    left: sidePad,
    right: w - sidePad,
    top: Math.min(h * 0.45, ctrlBottom + 28),
    bottom: Math.max(h * 0.55, h - 94),
  };
}

/* 计算从账号首次进入图谱时的默认缩放：按「焦点 + 可见 1 跳邻域」的散布范围自适应，
   落在 [0.52, 0.72]，让用户一进来就能看清周边关系上下文，不必每次手动缩小。 */
function computeInitialFocalScale(nodeId, w, h, s) {
  if (!network || !nodesDS) return 0.72;
  const pos = (network.getPositions([nodeId]) || {})[nodeId];
  if (!pos) return 0.72;
  let connected = [];
  try { connected = network.getConnectedNodes(nodeId) || []; } catch (e) { connected = []; }
  const visibleNeighbors = connected.filter(id => {
    const n = nodesDS.get(id);
    return n && !n.hidden;
  });
  let maxDx = 0;
  let maxDy = 0;
  if (visibleNeighbors.length) {
    let nPos = {};
    try { nPos = network.getPositions(visibleNeighbors) || {}; } catch (e) { nPos = {}; }
    for (const nid of visibleNeighbors) {
      const p = nPos[nid];
      if (!p) continue;
      maxDx = Math.max(maxDx, Math.abs(p.x - pos.x));
      maxDy = Math.max(maxDy, Math.abs(p.y - pos.y));
    }
  }
  if (maxDx <= 1 && maxDy <= 1) return 0.72;
  const availHalfW = Math.max(120, (s.right - s.left) / 2 - 48);
  const targetY = s.top + (s.bottom - s.top) * 0.44;
  const availHalfH = Math.max(100, Math.min(targetY - s.top, s.bottom - targetY) - 36);
  const scaleX = availHalfW / (maxDx * 1.35 + 60);
  const scaleY = availHalfH / (maxDy * 1.35 + 60);
  return Math.max(0.52, Math.min(0.72, Math.min(scaleX, scaleY)));
}

function positionViewportForFocal(nodeId) {
  if (!network || !nodesDS) return;
  const el = $("#graph");
  if (!el) return;
  // 从隐藏视图切回、或 #detail 展开/收起后，先把画布尺寸对齐当前 DOM，
  // 否则会按旧尺寸算偏移，节点被摆到错的位置。
  try { network.setSize("100%", "100%"); } catch (e) {}
  const w = el.clientWidth;
  const h = el.clientHeight;
  if (!w || !h) return;
  const pos = (network.getPositions([nodeId]) || {})[nodeId];
  if (!pos) return;
  const s = graphSafeInsets(w, h);

  if (!graphUserTransformed) {
    // 首次进入：放到无遮挡区的中上位置（offset 是画布像素位移，负值 = 节点上移）
    const targetY = s.top + (s.bottom - s.top) * 0.44;
    const offsetY = Math.round(targetY - h * 0.5);
    network.focus(nodeId, {
      scale: computeInitialFocalScale(nodeId, w, h, s),
      offset: { x: 0, y: offsetY },
      animation: { duration: 350, easingFunction: "easeInOutQuad" },
    });
    return;
  }

  // 已有手动平移/缩放：以用户手动操作时的比例为准，先修掉 setSize 造成的比例漂移
  const wantScale = (graphUserScale && graphUserScale > 0) ? graphUserScale : (network.getScale() || 1);
  if (Math.abs((network.getScale() || 1) - wantScale) > 0.005) {
    network.moveTo({ position: network.getViewPosition(), scale: wantScale, animation: false });
  }
  const view = network.getViewPosition();
  const dom = network.canvasToDOM({ x: pos.x, y: pos.y });
  const cushionX = Math.min(36, w * 0.05);
  const cushionY = Math.min(28, h * 0.04);
  const loX = Math.min(s.left + cushionX, s.right - cushionX);
  const hiX = Math.max(s.left + cushionX, s.right - cushionX);
  const loY = Math.min(s.top + cushionY, s.bottom - cushionY);
  const hiY = Math.max(s.top + cushionY, s.bottom - cushionY);
  const targetX = Math.min(Math.max(dom.x, loX), hiX);
  const targetY = Math.min(Math.max(dom.y, loY), hiY);
  if (Math.abs(targetX - dom.x) < 1 && Math.abs(targetY - dom.y) < 1) {
    requestGraphRedraw();
    return;
  }
  network.moveTo({
    position: { x: view.x + (dom.x - targetX) / wantScale, y: view.y + (dom.y - targetY) / wantScale },
    scale: wantScale,
    animation: { duration: 280, easingFunction: "easeInOutQuad" },
  });
}

/* 消费一次定位请求。力导向没稳定前不消费——那时节点坐标还在乱跑，focus 会被后续 fit 覆盖。 */
function consumePendingGraphLocate() {
  if (!network || !nodesDS || !graphStabilized || !graphPendingLocate) return;
  const { nodeId, pulse } = graphPendingLocate;
  graphPendingLocate = null;
  const n = nodesDS.get(nodeId);
  if (!n) return;
  // 双击聚焦的子图隔离里目标被藏起来时先退出隔离，否则「定位到看不见的节点」
  if (n.hidden && focusNode) {
    focusNode = null;
    nodesDS.update(nodesDS.getIds().map(id => ({ id, hidden: false })));
    edgesDS.update(edgesDS.getIds().map(id => ({ id, hidden: false })));
    renderGraphControlsState();
    syncGraphHiddenFlags();
  }
  graphFocalId = nodeId;
  network.selectNodes([nodeId]);
  applyGraphFilterOrHighlight();
  positionViewportForFocal(nodeId);
  if (pulse) startGraphFocalPulse(nodeId);
  else requestGraphRedraw();
}

function renderGraph() {
  renderGraphControlsState();
  const el = $("#graph");
  const data = buildGraph();
  const topoSig = (state.graphFilter === "reuse" ? "R|" : "N|") + data.nodes.map(n => n.id).join(",") + "|" + data.edges.map(e => e.id).join(",");
  const metaSig = state.theme + "|" + (state.privacyMask ? "1" : "0") + "|" + JSON.stringify(state.maskFields) + "|" + state.dataVersion;

  if (network && topoSig === _graphSig) {
    if (metaSig !== _graphMetaSig) {
      _graphMetaSig = metaSig;
      nodesDS.update(data.nodes.map(n => ({
        id: n.id,
        title: n.title,
        _title: n._title,
        _subtitle: n._subtitle,
        _bannerLabel: n._bannerLabel,
        _searchHay: n._searchHay,
        _reused: n._reused,
        _identKind: n._identKind,
        _other: n._other,
        _category: n._category,
      })));
      rebuildGraphCaches();
      requestGraphRedraw();
    }
    if (!graphFocalId && state.sel) graphFocalId = resolveGraphNodeId(state.sel.type, state.sel.id);
    applyGraphFilterOrHighlight();
    return;
  }

  _graphSig = topoSig;
  _graphMetaSig = metaSig;
  stopGraphFocalPulse();
  stopGraphWeightAnim();
  graphWeights = {};
  graphFocusedMode = false;
  graphHoveredId = null;
  graphFitZoom = 1;
  if (network) { network.destroy(); network = null; }
  focusNode = null;
  graphStabilized = false;
  graphUserTransformed = false;
  graphUserScale = null;

  nodesDS = new vis.DataSet(data.nodes);
  edgesDS = new vis.DataSet(data.edges);
  network = new vis.Network(el, { nodes: nodesDS, edges: edgesDS }, {
    physics: {
      solver: "forceAtlas2Based",
      forceAtlas2Based: {
        gravitationalConstant: -115,
        centralGravity: 0.012,
        springLength: 195,
        springConstant: 0.06,
        damping: 0.52,
        avoidOverlap: 1.0,
      },
      stabilization: { enabled: true, iterations: 360, updateInterval: 25 },
    },
    interaction: { hover: true, tooltipDelay: 180 },
    nodes: { borderWidthSelected: 3 },
    // 连线也全自绘：vis 的 smooth 会把端点算成自己的曲线，与自绘贝塞尔对不上
    edges: { smooth: { enabled: false } },
  });
  rebuildGraphCaches();

  // 焦点环：拿到节点集合后再校验一次，重建图谱后旧焦点不残留
  if (graphPendingLocate) {
    graphFocalId = graphPendingLocate.nodeId;
  } else if (graphFocalId && !nodesDS.get(graphFocalId)) {
    graphFocalId = null;
  }

  // 背景挂 beforeDrawing（先于节点），主场景挂 afterDrawing（后于节点，压住一切）；
  // 两者进来时 ctx 带着 vis 的世界变换，引擎内部会自行复位到 CSS 像素坐标系。
  network.on("beforeDrawing", ctx => drawGraphBackdrop(ctx));
  network.on("afterDrawing", ctx => drawGraphScene(ctx));

  network.on("hoverNode", p => {
    if (graphHoveredId === p.node) return;
    graphHoveredId = p.node;
    requestGraphRedraw();
  });
  network.on("blurNode", () => {
    if (graphHoveredId === null) return;
    graphHoveredId = null;
    requestGraphRedraw();
  });

  network.on("zoom", () => {
    graphUserTransformed = true;
    graphUserScale = network.getScale();
  });

  network.on("dragEnd", params => {
    if (!params.nodes || !params.nodes.length) {
      graphUserTransformed = true;
      graphUserScale = network.getScale();
    }
  });

  network.on("click", params => {
    if (params.nodes.length) {
      const n = nodesDS.get(params.nodes[0]);
      graphFocalId = n.id;
      stopGraphFocalPulse();
      state.sel = { type: n._kind, id: n._id };
      highlightFrom(n);
      renderDetail();
      requestGraphRedraw();
    } else {
      state.sel = null;
      graphFocalId = null;
      stopGraphFocalPulse();
      applyGraphFilterOrHighlight();
      renderDetail();
      requestGraphRedraw();
    }
  });

  network.on("doubleClick", params => {
    if (params.nodes.length) toggleFocus(params.nodes[0]);
  });

  network.once("stabilizationIterationsDone", () => {
    graphStabilized = true;
    network.setOptions({ physics: { enabled: false } });
    if (graphPendingLocate) {
      // 有定位请求就别 fit——fit 会把刚摆好的焦点又冲掉
      consumePendingGraphLocate();
      // 定位入场缩放上界是 0.72（见 computeInitialFocalScale），副标题阈值以此为基准
      graphFitZoom = 0.72;
      return;
    }
    network.fit({ animation: false });
    // 夹一下：小图 fit 会放大到 2.4 倍（节点变巨圆、标签互相压），500 节点又可能缩得看不清
    const sc = network.getScale();
    const clamped = Math.min(0.95, Math.max(0.50, sc));
    if (Math.abs(clamped - sc) > 0.01) {
      network.moveTo({ position: network.getViewPosition(), scale: clamped, animation: false });
    }
    graphFitZoom = clamped;
    applyGraphFilterOrHighlight();
  });
}

function applyGraphFilterOrHighlight() {
  if (!nodesDS) return;
  if (state.query) { highlightByQuery(); return; }

  if (state.graphFilter !== "all") {
    const keep = new Set();
    for (const n of graphNodeCache) {
      let match = false;
      if (state.graphFilter === "email" && n._identKind === "email") match = true;
      else if (state.graphFilter === "phone" && n._kind === "identity" && n._identKind === "phone") match = true;
      else if (state.graphFilter === "other" && n._kind === "identity" && n._other) match = true;
      else if (state.graphFilter === "reuse" && n._kind === "account" && n._reused) match = true;
      if (match) {
        keep.add(n.id);
        const nbrs = graphAllAdj.get(n.id);
        if (nbrs) for (const nb of nbrs) keep.add(nb);
      }
    }
    if (keep.size) {
      // 焦点节点始终保留：筛选把当前账号排除时也不许把它淡掉（其余照筛选走）
      if (graphFocalId && graphNodeMap.has(graphFocalId)) keep.add(graphFocalId);
      applyDim(keep);
      return;
    }
  }

  if (state.sel) {
    const key = resolveGraphNodeId(state.sel.type, state.sel.id);
    const n = nodesDS.get(key);
    if (n) { graphFocalId = key; highlightFrom(n); return; }
  }
  resetHighlight();
}

function neighborsOf(nodeId, hops = state.graphHops) {
  if (!nodesDS || !nodesDS.get(nodeId)) return new Set();
  const visited = new Set([nodeId]);
  let frontier = [nodeId];
  for (let step = 0; step < hops; step++) {
    const next = [];
    for (const cur of frontier) {
      const nbrs = graphAdj.get(cur);
      if (!nbrs) continue;
      for (const nb of nbrs) {
        if (!visited.has(nb)) { visited.add(nb); next.push(nb); }
      }
    }
    frontier = next;
  }
  return visited;
}

function highlightFrom(node) {
  applyDim(neighborsOf(node.id, state.graphHops));
}

function toggleFocus(nodeId) {
  if (!nodesDS) return;
  if (focusNode === nodeId) {
    focusNode = null;
    nodesDS.update(nodesDS.getIds().map(id => ({ id, hidden: false })));
    edgesDS.update(edgesDS.getIds().map(id => ({ id, hidden: false })));
    syncGraphHiddenFlags();
    // 退出隔离后回到当前筛选/选中态，而不是一律全亮（否则筛选被悄悄取消）
    applyGraphFilterOrHighlight();
  } else {
    focusNode = nodeId;
    const keep = neighborsOf(nodeId, state.graphHops);
    nodesDS.update(nodesDS.getIds().map(id => ({ id, hidden: !keep.has(id) })));
    edgesDS.update(edgesDS.getIds().map(id => {
      const e = edgesDS.get(id);
      return { id, hidden: !(keep.has(e.from) && keep.has(e.to)) };
    }));
    syncGraphHiddenFlags();
    // 隔离出的子图必须全亮：清掉进入前那次选中留下的退让权重
    setGraphWeightTarget(null);
  }
  renderGraphControlsState();
  network.fit({ animation: { duration: 350 } });
  network.once("animationFinished", () => {
    if (network) graphFitZoom = network.getScale() || 1;
  });
}

/* 退让不再批量改 DataSet：只把「谁该亮」交给绘制层，由权重插值做 200–260ms 过渡。
   旧实现每次筛选都要 nodesDS.update + edgesDS.update 全量重写 500 条记录，
   既触发 vis 重排重绘，又会把自绘引擎读的 color/width 冲掉。 */
function applyDim(keep) {
  if (!nodesDS) return;
  setGraphWeightTarget(keep);
}

function highlightByQuery() {
  if (!nodesDS) return;
  const q = (state.query || "").trim().toLowerCase();
  if (!q) {
    nodesDS.update(nodesDS.getIds().map(id => ({ id, hidden: false })));
    edgesDS.update(edgesDS.getIds().map(id => ({ id, hidden: false })));
    syncGraphHiddenFlags();
    applyGraphFilterOrHighlight();
    return;
  }
  const keep = new Set();
  const matched = new Set();
  nodesDS.forEach(n => {
    const hay = [n._searchHay, n.title].filter(Boolean).join(" ").toLowerCase();
    if (hay.includes(q)) matched.add(n.id);
  });
  for (const id of matched) {
    keep.add(id);
    const nbrs = graphAllAdj.get(id);
    if (nbrs) for (const nb of nbrs) keep.add(nb);
  }
  if (!matched.size) {
    nodesDS.update(nodesDS.getIds().map(id => ({ id, hidden: false })));
    edgesDS.update(edgesDS.getIds().map(id => ({ id, hidden: false })));
    syncGraphHiddenFlags();
    setGraphWeightTarget(null);
    return;
  }
  // 搜索筛选也不许把当前账号藏掉：它是「我此刻站在哪」的锚点
  if (graphFocalId && nodesDS.get(graphFocalId)) keep.add(graphFocalId);
  nodesDS.update(nodesDS.getIds().map(id => ({ id, hidden: !keep.has(id) })));
  edgesDS.update(edgesDS.getIds().map(id => {
    const e = edgesDS.get(id);
    return { id, hidden: !(keep.has(e.from) && keep.has(e.to)) };
  }));
  syncGraphHiddenFlags();
  setGraphWeightTarget(null);
  network.fit({ animation: { duration: 350 } });
  network.once("animationFinished", () => {
    if (network) graphFitZoom = network.getScale() || 1;
  });
}

function resetHighlight() {
  if (!nodesDS) return;
  setGraphWeightTarget(null);
}

/* 当前账号定位入口：从账号详情 / 列表「看关系」进来走这里。
   设计初心：原来靠 setTimeout 150ms 赌图谱已建好，节点多时渲染慢就会点空；
   改成「记一笔待定位请求（graphPendingLocate），由图谱在真正就绪后自己消费」，
   不管重建与否、物理稳定与否都不丢，也不会把旧高亮的残留留在屏幕上。 */
function locateInGraph(type, id) {
  state.sel = { type, id };
  state.nav = "graph";
  state.graphFilter = "all";
  const mappedId = resolveGraphNodeId(type, id);
  stopGraphFocalPulse();
  graphFocalId = mappedId;
  graphPendingLocate = { nodeId: mappedId, pulse: true };
  render();
  if (graphStabilized && network && nodesDS) {
    requestAnimationFrame(() => consumePendingGraphLocate());
  }
}

/* ---------------- 2FA 验证器 ---------------- */
let verifierTimer = null;
let vfPreviewData = null;
let vfLastRaw = "";
let vfStored = [];
let vfReveal = false;
let vfRefreshBusy = false;
let vfPreviewBusy = false;

function stopVerifierTimer() {
  if (verifierTimer) { clearInterval(verifierTimer); verifierTimer = null; }
}

function splitCode(code) {
  if (!code) return "——— ———";
  const mid = Math.ceil(code.length / 2);
  return code.slice(0, mid) + " " + code.slice(mid);
}

function maskCode(text) {
  return String(text || "").replace(/[0-9]/g, "•");
}

function vfPaintEye() {
  const btn = $("#vf-eye");
  if (!btn) return;
  btn.innerHTML = `${vfReveal ? ICONS.eyeOff : ICONS.eye}<span>${vfReveal ? "遮住验证码" : "显示验证码"}</span>`;
  btn.classList.toggle("on", vfReveal);
  btn.title = vfReveal ? "点一下把所有验证码遮住" : "点一下才显示，默认不露给录屏";
}

function vfPaintClock() {
  const el = $("#vf-clock");
  if (el) el.textContent = new Date().toLocaleTimeString("zh-CN", { hour12: false });
}

function renderVerifierView() {
  stopVerifierTimer();
  vfReveal = false;
  vfStored.forEach(it => { it.revealed = false; });
  const wrap = $("#verifier-wrap");
  const withTotp = state.accounts.filter(a => a.has_totp).length;

  wrap.innerHTML = `
    <div class="vf-head">
      <div>
        <h2>2FA 验证器</h2>
        <p class="muted small">粘贴密钥立刻出码，全程在本机计算；验证码默认遮住，点「显示验证码」才露。</p>
      </div>
      <div class="vf-head-side">
        <button type="button" class="vf-eye" id="vf-eye"></button>
        <div class="vf-clock-box">
          <div class="mono vf-clock" id="vf-clock">--:--:--</div>
          <div class="muted small">本机时钟</div>
        </div>
      </div>
    </div>

    <section class="vf-panel">
      <div class="vf-panel-head">
        <h3>临时验码</h3>
        <span class="muted small">不写进库，关了页面就没</span>
      </div>
      <div class="vf-input-row">
        <input id="vf-secret" class="mono" placeholder="粘 32 位密钥，或 otpauth://totp/... 链接" autocomplete="off" spellcheck="false" value="${escapeAttr(vfLastRaw)}">
        <button type="button" class="primary" id="vf-run">出码</button>
      </div>
      <div class="vf-preview" id="vf-preview" hidden>
        <div class="vf-code-big mono" id="vf-code">——— ———</div>
        <div class="vf-preview-side">
          <div class="vf-preview-name" id="vf-name"></div>
          <div class="vf-bar"><span id="vf-bar"></span></div>
          <div class="vf-preview-foot">
            <span class="muted small" id="vf-remain"></span>
            <span class="vf-ops">
              <button type="button" class="sm" id="vf-copy">复制</button>
              <button type="button" class="sm" id="vf-save">存入密码本</button>
            </span>
          </div>
        </div>
      </div>
      <p class="vf-err err" id="vf-err"></p>
    </section>

    <section class="vf-panel">
      <div class="vf-panel-head">
        <h3>我的 2FA</h3>
        <span class="muted small" id="vf-stored-tip">${withTotp ? `共 ${withTotp} 个账号` : ""}</span>
      </div>
      <div class="vf-grid" id="vf-grid"><div class="vf-empty muted small">正在读取…</div></div>
    </section>`;

  const input = $("#vf-secret");
  let debounce = null;
  input.addEventListener("input", () => {
    vfLastRaw = input.value;
    clearTimeout(debounce);
    if (input.value.trim().length < 16) { vfPreviewData = null; vfPaintPreview(true); $("#vf-err").textContent = ""; return; }
    debounce = setTimeout(() => vfRunPreview(false), 650);
  });
  input.addEventListener("keydown", ev => {
    if (ev.key === "Enter") { clearTimeout(debounce); vfRunPreview(true); }
  });
  input.addEventListener("paste", () => {
    clearTimeout(debounce);
    setTimeout(() => vfRunPreview(false), 60);
  });
  $("#vf-run").onclick = () => vfRunPreview(true);
  $("#vf-eye").onclick = () => {
    vfReveal = !vfReveal;
    vfPaintEye();
    vfPaintPreview(true);
    vfPaintStored(true);
  };
  $("#vf-copy").onclick = () => {
    if (vfPreviewData && vfPreviewData.code) copyText(vfPreviewData.code, "验证码", true);
  };
  $("#vf-save").onclick = () => {
    if (!vfPreviewData || !vfPreviewData.secret) return;
    const raw = vfLastRaw.trim();
    const totp = raw.toLowerCase().startsWith("otpauth://") ? raw : vfPreviewData.secret;
    openAccountModal(null, { totp, platform: vfPreviewData.issuer || "" });
  };

  vfPaintClock();
  vfPaintEye();
  if (vfLastRaw.trim().length >= 16) vfRunPreview(false);
  vfRefreshStored();
  verifierTimer = setInterval(() => {
    if (document.visibilityState !== "visible") return;
    vfTick();
  }, 1000);
}

async function vfRunPreview(showErr, auto) {
  const input = $("#vf-secret");
  const errEl = $("#vf-err");
  if (!input || !errEl || vfPreviewBusy) return;
  const raw = input.value.trim();
  if (!raw) { if (showErr) errEl.textContent = "先粘一串密钥"; return; }
  vfPreviewBusy = true;
  try {
    const r = await api("/api/totp_preview", { secret: raw }, auto);
    if (r.error) {
      vfPreviewData = null;
      vfPaintPreview(true);
      errEl.textContent = showErr ? r.error : "";
      return;
    }
    const rem = Number(r.remaining) || Number(r.period) || 30;
    vfPreviewData = { ...r, remaining: rem, deadlineMs: Date.now() + rem * 1000 };
    errEl.textContent = "";
    vfPaintPreview(true);
  } catch (e) {
    if (showErr) errEl.textContent = "验码失败，可能已锁定";
  } finally {
    vfPreviewBusy = false;
  }
}

function vfPaintPreview(force) {
  const box = $("#vf-preview");
  if (!box) return;
  const d = vfPreviewData;
  if (!d) { box.hidden = true; return; }
  box.hidden = false;

  const codeEl = $("#vf-code");
  const next = vfReveal ? splitCode(d.code || "") : maskCode(splitCode(d.code || ""));
  if (codeEl && (force || codeEl.dataset.code !== next)) {
    codeEl.dataset.code = next;
    codeEl.textContent = next;
    codeEl.classList.remove("pulse");
    void codeEl.offsetWidth;
    codeEl.classList.add("pulse");
  }

  const rem = $("#vf-remain");
  if (rem) rem.textContent = `${d.remaining} 秒后刷新 · ${d.algorithm} · ${d.period} 秒周期`;

  const bar = $("#vf-bar");
  if (bar) {
    bar.style.width = Math.max(0, Math.min(100, (d.remaining / (d.period || 30)) * 100)) + "%";
    bar.className = d.remaining <= 5 ? "urgent" : (d.remaining <= 10 ? "warn" : "");
  }

  const name = $("#vf-name");
  if (name) name.textContent = [d.issuer, d.label].filter(Boolean).join(" · ") || "已解析密钥";
}

async function vfRefreshStored(auto) {
  if (vfRefreshBusy) return;
  vfRefreshBusy = true;
  try {
    const r = await api("/api/totp_all", undefined, auto);
    const prev = new Set(vfStored.filter(x => x.revealed).map(x => String(x.id)));
    const now = Date.now();
    vfStored = (r.items || []).map(it => {
      const period = it.period || 30;
      const rem = it.remaining || period;
      return {
        ...it,
        revealed: prev.has(String(it.id)),
        period,
        remaining: rem,
        deadlineMs: now + rem * 1000,
      };
    });
    vfPaintStored(true);
  } catch (e) { /* 锁定态由 api() 接管 */ }
  finally { vfRefreshBusy = false; }
}

function vfPaintStored(rebuild) {
  const grid = $("#vf-grid");
  if (!grid) return;
  const usable = vfStored.filter(x => !x.error);
  const tip = $("#vf-stored-tip");
  if (tip) tip.textContent = vfStored.length ? `共 ${usable.length} 个账号在出码` : "";

  if (rebuild) {
    if (!vfStored.length) {
      grid.innerHTML = `<div class="vf-empty muted small">库里还没有带 2FA 密钥的账号。上面粘一串密钥就能先出码，想长期留用就点「存入密码本」。</div>`;
      return;
    }
    grid.innerHTML = vfStored.map(it => {
      if (it.error) {
        return `<div class="vf-card bad">
          <div class="vf-card-top">
            <span class="vf-dot" style="background:var(--danger)"></span>
            <span class="vf-platform">${escapeHtml(it.platform || "未命名")}</span>
          </div>
          <div class="vf-card-code err mono">密钥无法解析</div>
          <div class="vf-user muted small">${escapeHtml(it.username || "")}</div>
        </div>`;
      }
      const shown = vfReveal || !!it.revealed;
      return `<div class="vf-card" data-vf-id="${it.id}" title="点一下${shown ? "遮住" : "显示"}这个验证码">
        <div class="vf-card-top">
          <span class="vf-dot" style="background:${catStroke(it.category || it.platform || "")}"></span>
          <span class="vf-platform">${escapeHtml(it.platform || "未命名")}</span>
          <span class="vf-rem" data-vf-rem="${it.id}">${it.remaining}</span>
        </div>
        <div class="vf-card-code mono" data-vf-code="${it.id}">${shown ? splitCode(it.code) : maskCode(splitCode(it.code))}</div>
        <div class="vf-bar small"><span data-vf-bar="${it.id}"></span></div>
        <div class="vf-card-foot">
          <span class="vf-user muted small">${escapeHtml(it.username || it.issuer || "")}</span>
          <button type="button" class="vf-card-eye" data-vf-eye="${it.id}" title="${shown ? "遮住这个验证码" : "显示这个验证码"}">${shown ? ICONS.eyeOff : ICONS.eye}</button>
        </div>
      </div>`;
    }).join("");
    if (!grid.dataset.delegated) {
      grid.dataset.delegated = "1";
      grid.onclick = e => {
        const card = e.target.closest("[data-vf-id]");
        if (!card) return;
        const it = vfStored.find(x => String(x.id) === card.dataset.vfId);
        if (!it || it.error) return;
        if (vfReveal) {
          vfReveal = false;
          vfStored.forEach(x => { x.revealed = false; });
          it.revealed = true;
          vfPaintEye();
          vfPaintStored(true);
        } else {
          it.revealed = !it.revealed;
          const shown = !!it.revealed;
          const codeEl = $(`[data-vf-code="${it.id}"]`, card);
          if (codeEl) codeEl.textContent = shown ? splitCode(it.code) : maskCode(splitCode(it.code));
          const eye = $(`[data-vf-eye="${it.id}"]`, card);
          if (eye) {
            eye.innerHTML = shown ? ICONS.eyeOff : ICONS.eye;
            eye.title = shown ? "遮住这个验证码" : "显示这个验证码";
          }
          card.title = `点一下${shown ? "遮住" : "显示"}这个验证码`;
        }
      };
    }
  }

  vfStored.forEach(it => {
    if (it.error) return;
    const codeEl = $(`[data-vf-code="${it.id}"]`, grid);
    if (codeEl) {
      const t = (vfReveal || it.revealed) ? splitCode(it.code) : maskCode(splitCode(it.code));
      if (codeEl.textContent !== t) codeEl.textContent = t;
    }
    const remEl = $(`[data-vf-rem="${it.id}"]`, grid);
    if (remEl && remEl.textContent !== String(it.remaining)) remEl.textContent = it.remaining;
    const bar = $(`[data-vf-bar="${it.id}"]`, grid);
    if (bar) {
      bar.style.width = Math.max(0, Math.min(100, (it.remaining / it.period) * 100)) + "%";
      bar.className = it.remaining <= 5 ? "urgent" : (it.remaining <= 10 ? "warn" : "");
    }
  });
}

function vfTick() {
  const root = $("#view-verifier");
  if (!root || root.hidden) { stopVerifierTimer(); return; }
  vfPaintClock();

  const now = Date.now();
  let pNeed = false;
  let sNeed = false;

  if (vfPreviewData) {
    vfPreviewData.remaining = Math.max(0, Math.ceil(((vfPreviewData.deadlineMs || now) - now) / 1000));
    if (vfPreviewData.remaining <= 0) pNeed = true;
    else vfPaintPreview(false);
  }

  vfStored.forEach(it => {
    if (it.error) return;
    it.remaining = Math.max(0, Math.ceil(((it.deadlineMs || now) - now) / 1000));
    if (it.remaining <= 0) sNeed = true;
  });

  if (sNeed) vfRefreshStored(true);
  else vfPaintStored(false);
  if (pNeed) vfRunPreview(false, true);
}

/* ---------------- 右侧滑出式详情抽屉 ---------------- */
function stopTotpTimer() {
  totpGen += 1;
  if (totpTimer) { clearInterval(totpTimer); totpTimer = null; }
  detailRefreshHook = null;
}

function renderDetail() {
  stopTotpTimer();
  const myDetailGen = ++detailGen;
  const el = $("#detail");
  if (!state.sel) { el.hidden = true; el.classList.remove("is-masked"); el.innerHTML = ""; return; }
  el.hidden = false;

  if (state.sel.type === "account") {
    const a = state.idx.accById.get(state.sel.id);
    if (!a) { el.hidden = true; el.classList.remove("is-masked"); return; }
    const isMasked = state.privacyMask && !state.revealedAccountIds.has(a.id);
    el.classList.toggle("is-masked", isMasked);
    const { accToIdent } = computeMergedEmailMap();
    const mirroredIdent = accToIdent[a.id];
    const ids = identitiesOf(a.id).filter(i => !mirroredIdent || i.id !== mirroredIdent.id);
    const downstreamAccounts = mirroredIdent ? accountsOf(mirroredIdent.id).filter(x => x.id !== a.id) : [];
    const h = (state.audit.account_health || {})[String(a.id)] || {};
    const catLabel = (a.category && a.category !== "未分类") ? a.category : "";

    el.innerHTML = `
      <div class="detail-head">
        <div class="plat-avatar lg" style="background:${avatarBg(a.platform)}"><span data-priv="platform">${escapeHtml(avatarText(a.platform))}</span></div>
        <div style="min-width:0;flex:1">
          <div class="detail-title" data-priv="platform">${escapeHtml(a.platform)}</div>
          <div class="detail-sub">
            <span${catLabel ? ' data-priv="category"' : ""}>${escapeHtml(a.category || "未分类")}</span>
            ${(h.issues || []).includes("reused") ? `<span class="badge danger">密码共用 ${h.reused_count} 次</span>` : ""}
            ${(h.issues || []).includes("weak") ? `<span class="badge warning">强度偏弱</span>` : ""}
          </div>
        </div>
        <div class="detail-head-actions">
          ${state.privacyMask ? `<button type="button" class="icon-btn priv-peek-btn" id="d-peek" title="${isMasked ? "临时查看此条" : "恢复遮蔽"}">${isMasked ? ICONS.eye : ICONS.eyeOff}</button>` : ""}
          <button type="button" class="icon-btn ${a.pinned ? "active" : ""}" id="d-pin" title="${a.pinned ? "取消置顶" : "收藏置顶"}">${a.pinned ? ICONS.starFill : ICONS.star}</button>
          <button type="button" class="icon-btn" id="d-locate" title="在图谱中定位">${ICONS.graph}</button>
          <button type="button" class="icon-btn" data-close title="关闭">✕</button>
        </div>
      </div>

      <div class="cred-box">
        <div class="cred-row">
          <div class="cred-label"><span>用户名</span></div>
          <div class="cred-val">
            <span class="mono" data-priv="username">${escapeHtml(a.username || "—")}</span>
            ${a.username ? `<div class="cred-ops"><button type="button" class="icon-btn" data-copy-text="${escapeAttr(a.username)}" title="复制用户名">${ICONS.copy}</button></div>` : ""}
          </div>
        </div>

        <div class="cred-row">
          <div class="cred-label">
            <span>密码</span>
            <span style="display:inline-flex;align-items:center;gap:6px">
              ${a.has_password ? strengthBadgeHtml(h.score) : ""}
              <button type="button" class="sm ghost" id="d-update-pw" style="padding:1px 7px;font-size:11px">更新</button>
            </span>
          </div>
          <div class="cred-val" id="d-pw-val">
            ${a.has_password
              ? `<span class="mono muted" style="letter-spacing:2px">••••••••••••</span>
                 <div class="cred-ops">
                   <button type="button" class="icon-btn" id="d-reveal" title="查看明文">${ICONS.eye}</button>
                   <button type="button" class="icon-btn" id="d-copy-pw" title="复制密码（30s清除）">${ICONS.copy}</button>
                 </div>`
              : `<span class="muted">未设置密码</span>`}
          </div>
        </div>

        ${a.has_totp ? `
        <div class="cred-row">
          <div class="cred-label"><span>动态验证码 (2FA)</span><span id="d-totp-period">30s</span></div>
          <div class="totp-box" id="d-totp-box">
            <span class="totp-code masked" id="d-totp-code" title="点眼睛显示">••• •••</span>
            <span class="totp-timer">
              <span id="d-totp-rem">--s</span>
              <button type="button" class="icon-btn" id="d-totp-eye" title="显示验证码">${ICONS.eye}</button>
              <button type="button" class="icon-btn" id="d-totp-copy" title="复制验证码">${ICONS.copy}</button>
            </span>
          </div>
        </div>` : ""}

        ${a.url ? (() => {
          const href = safeHref(a.url);
          return `
        <div class="cred-row">
          <div class="cred-label"><span>网址</span></div>
          <div class="cred-val">
            ${href
              ? `<a href="${escapeAttr(href)}" target="_blank" rel="noreferrer" data-priv="url">${escapeHtml(a.url)}</a>`
              : `<span data-priv="url">${escapeHtml(a.url)}</span>`}
            <div class="cred-ops">
              <button type="button" class="icon-btn" data-copy-text="${escapeAttr(a.url)}" title="复制网址">${ICONS.copy}</button>
            </div>
          </div>
        </div>`;
        })() : ""}
      </div>

      <div id="d-rc-section">
        <div class="sec-title">
          <span>备用验证码 <span id="d-rc-count">${a.recovery_codes_count > 0 ? `(剩余 ${a.recovery_codes_count} 条)` : ""}</span></span>
          <div class="rc-toolbar">
            ${a.has_recovery_codes ? `<button type="button" class="sm ghost" id="d-rc-toggle-all" title="显示/隐藏全部">显示全部</button>` : ""}
            <button type="button" class="sm" id="d-rc-manage">+ 导入/管理</button>
          </div>
        </div>
        <div id="d-rc-wrap">${a.has_recovery_codes ? '<div class="muted small">加载中…</div>' : (a.has_totp ? '<div class="muted small">尚未保存备用验证码，点右上角「+ 导入/管理」直接粘贴即可自动拆串</div>' : "")}</div>
      </div>

      ${a.has_custom_fields ? `
      <div>
        <div class="sec-title">自定义字段</div>
        <div class="cred-box" id="d-custom-fields"><div class="cred-row"><span class="muted small">加载中…</span></div></div>
      </div>` : ""}

      <div>
        <div class="sec-title">
          <span>绑定邮箱 / 手机号 (${ids.length})</span>
          <button type="button" class="sm ghost" id="d-update-ident" style="margin-left:auto">更新/换绑</button>
        </div>
        <div class="rel-list">
          ${ids.map(i => `<div class="rel-item" data-idtype="identity" data-id="${i.id}">
            <span class="grow" data-priv="identities">${escapeHtml(i.label ? `${i.label} · ${i.value}` : i.value)}</span>
            <span class="tag">${i.kind === "phone" ? "手机" : "邮箱"}${i.ownership === "other" ? " · 他人" : ""}</span>
          </div>`).join("") || '<div class="muted small">暂未绑定身份</div>'}
        </div>
      </div>

      ${downstreamAccounts.length ? `
      <div>
        <div class="sec-title">使用此邮箱绑定的平台 (${downstreamAccounts.length})</div>
        <div class="rel-list">
          ${downstreamAccounts.map(da => `<div class="rel-item" data-idtype="account" data-id="${da.id}">
            <span class="plat-avatar sm" style="background:${avatarBg(da.platform)}"><span data-priv="platform">${escapeHtml(avatarText(da.platform))}</span></span>
            <span class="grow" data-priv="platform">${escapeHtml(da.platform)}</span>
            <span class="tag mono" data-priv="username">${escapeHtml(da.username || "")}</span>
          </div>`).join("")}
        </div>
      </div>` : ""}

      ${a.note ? `<div><div class="sec-title">备注</div><div class="note-box">${escapeHtml(a.note)}</div></div>` : ""}

      <div>
        <div class="sec-title">附件 <span class="muted small" id="d-attach-count"></span>
          <button type="button" class="sm ghost" id="d-attach-add" style="margin-left:auto">+ 上传</button></div>
        <div id="d-attach-wrap"><div class="muted small">加载中…</div></div>
        <input type="file" id="d-attach-file" hidden>
      </div>

      ${a.history_count > 0 ? `
      <div>
        <div class="sec-title">账号历史记录 (${a.history_count}) <button type="button" class="sm ghost" id="d-load-hist" style="margin-left:auto">展开查看</button></div>
        <div id="d-hist-wrap"></div>
      </div>` : ""}

      <div class="muted small">
        创建于 ${escapeHtml(a.created_at || "—")}${a.updated_at ? ` · 更新于 ${escapeHtml(a.updated_at.replace("T", " "))}` : ""}
      </div>

      <div class="detail-foot">
        <button type="button" class="danger" id="d-del-acc">删除账号</button>
        <div style="display:flex;gap:6px">
          <button type="button" id="d-update-cred">🔄 更新凭据</button>
          <button type="button" class="primary" id="d-edit-acc">${ICONS.edit} 编辑</button>
        </div>
      </div>
    `;

    const peekBtn = $("#d-peek", el);
    if (peekBtn) {
      peekBtn.onclick = () => {
        if (state.revealedAccountIds.has(a.id)) state.revealedAccountIds.delete(a.id);
        else state.revealedAccountIds.add(a.id);
        renderDetail();
        renderAccountsViewIfActive();
      };
    }
    bindAccountDetailEvents(el, a, myDetailGen);
  } else {
    const i = state.idx.identById.get(state.sel.id);
    if (!i) { el.hidden = true; el.classList.remove("is-masked"); return; }
    const isMasked = state.privacyMask && !state.revealedIdentityIds.has(i.id);
    el.classList.toggle("is-masked", isMasked);
    const accts = accountsOf(i.id);
    const kindText = i.kind === "phone" ? "手机号" : (i.kind === "email" ? "邮箱" : "其他身份");

    el.innerHTML = `
      <div class="detail-head">
        <div class="ident-icon ${i.kind}" style="width:44px;height:44px;font-size:18px">${i.kind === "phone" ? "☎" : (i.kind === "email" ? "@" : "•")}</div>
        <div style="min-width:0;flex:1">
          <div class="detail-title" data-priv="identities">${escapeHtml(i.label || i.value)}</div>
          <div class="detail-sub">${kindText}${i.ownership === "other" ? ` · <span class="badge danger" data-priv="identities">他人：${escapeHtml(i.owner_note || "未注明")}</span>` : ""}</div>
        </div>
        <div class="detail-head-actions">
          ${state.privacyMask ? `<button type="button" class="icon-btn priv-peek-btn" id="d-peek" title="${isMasked ? "临时查看此条" : "恢复遮蔽"}">${isMasked ? ICONS.eye : ICONS.eyeOff}</button>` : ""}
          <button type="button" class="icon-btn" id="d-locate-ident" title="在图谱中定位">${ICONS.graph}</button>
          <button type="button" class="icon-btn" data-close title="关闭">✕</button>
        </div>
      </div>

      <div class="cred-box">
        <div class="cred-row">
          <div class="cred-label"><span>${i.kind === "phone" ? "手机号码" : "地址 / 标识"}</span></div>
          <div class="cred-val">
            <span class="mono" data-priv="identities">${escapeHtml(i.value)}</span>
            <button type="button" class="icon-btn" data-copy-text="${escapeAttr(i.value)}" title="复制">${ICONS.copy}</button>
          </div>
        </div>
      </div>

      <div>
        <div class="sec-title">绑定此身份的平台 (${accts.length})</div>
        <div class="rel-list">
          ${accts.map(a => `<div class="rel-item" data-idtype="account" data-id="${a.id}">
            <span class="plat-avatar sm" style="background:${avatarBg(a.platform)}"><span data-priv="platform">${escapeHtml(avatarText(a.platform))}</span></span>
            <span class="grow" data-priv="platform">${escapeHtml(a.platform)}</span>
            <span class="tag mono" data-priv="username">${escapeHtml(a.username || "")}</span>
          </div>`).join("") || '<div class="muted small">暂未绑定任何账号</div>'}
        </div>
      </div>

      ${i.note ? `<div><div class="sec-title">备注</div><div class="note-box">${escapeHtml(i.note)}</div></div>` : ""}

      <div class="detail-foot">
        <button type="button" class="danger" id="d-del-ident">删除身份</button>
        <button type="button" class="primary" id="d-edit-ident">${ICONS.edit} 编辑</button>
      </div>
    `;

    const peekBtn = $("#d-peek", el);
    if (peekBtn) {
      peekBtn.onclick = () => {
        if (state.revealedIdentityIds.has(i.id)) state.revealedIdentityIds.delete(i.id);
        else state.revealedIdentityIds.add(i.id);
        renderDetail();
        if (state.nav === "identities") renderIdentitiesView();
      };
    }
    $("#d-locate-ident", el).onclick = () => locateInGraph("identity", i.id);
    $("#d-edit-ident", el).onclick = () => openIdentityModal(i.id);
    $("#d-del-ident", el).onclick = async () => {
      if (!(await confirmDialog("删除身份", `确定删除「${i.value}」？所有关联绑定将一并解除。`, "确认删除"))) return;
      await api("/api/identity_delete", { id: i.id });
      state.sel = null;
      toast("身份已删除", "success");
      await loadData();
      broadcastSync("reload");
    };
  }

  el.querySelectorAll("[data-close]").forEach(b => b.onclick = () => {
    state.sel = null;
    graphFocalId = null;
    graphPendingLocate = null;
    stopGraphFocalPulse();
    if (state.nav === "graph") {
      applyGraphFilterOrHighlight();
      requestGraphRedraw();
    }
    render();
  });
  el.querySelectorAll(".rel-item").forEach(item => {
    item.onclick = () => {
      state.sel = { type: item.dataset.idtype, id: Number(item.dataset.id) };
      render();
      if (state.nav === "graph" && network) {
        const key = resolveGraphNodeId(item.dataset.idtype, Number(item.dataset.id));
        if (nodesDS && nodesDS.get(key)) {
          graphFocalId = key;
          graphPendingLocate = { nodeId: key, pulse: true };
          if (graphStabilized) requestAnimationFrame(() => consumePendingGraphLocate());
        }
      }
    };
  });
  el.querySelectorAll("[data-copy-text]").forEach(btn => {
    btn.onclick = e => { e.stopPropagation(); copyText(btn.dataset.copyText, "内容"); };
  });
}

/* ---------------- 账号附件 ---------------- */
/* 设计初心：附件是唯一往库里灌二进制的东西，而 PWV1 每次写入都要全库重新加密落盘，
   所以三条上限都写死并在界面讲清楚：单个 2MB / 每账号 10 个 / 全库 20MB。 */
function formatFileSize(n) {
  const size = Number(n) || 0;
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  return `${(size / 1024 / 1024).toFixed(1)} MB`;
}

async function readFileAsBase64(file) {
  const bytes = new Uint8Array(await file.arrayBuffer());
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

async function loadAttachments(accountId, myDetailGen = detailGen) {
  const wrap = $("#d-attach-wrap");
  if (!wrap) return;
  let r;
  try {
    r = await api("/api/attachment/list?account_id=" + accountId);
  } catch (e) {
    if (myDetailGen !== detailGen) return;
    wrap.innerHTML = '<div class="muted small">附件列表读不到，稍后再试</div>';
    return;
  }
  if (myDetailGen !== detailGen || !wrap.isConnected) return;
  if (r && r.error) {
    wrap.innerHTML = `<div class="muted small">${escapeHtml(r.error)}</div>`;
    return;
  }
  const items = r.items || [];
  const counter = $("#d-attach-count");
  if (counter) counter.textContent = items.length ? `(${items.length})` : "";
  wrap.innerHTML = items.length
    ? items.map(it => `
      <div class="cred-row" style="padding:4px 0">
        <div class="cred-label"><span>${escapeHtml(it.name)}</span></div>
        <div class="cred-val">
          <span class="muted small">${formatFileSize(it.size)}</span>
          <button type="button" class="sm" data-att-down="${it.id}">下载</button>
          <button type="button" class="icon-btn" data-att-del="${it.id}" title="删除附件">${ICONS.trash}</button>
        </div>
      </div>`).join("")
    : `<div class="muted small">还没有附件。可存 TXT、密钥文件之类；单个不超过 2 MB，每个账号最多 10 个。</div>`;

  wrap.querySelectorAll("[data-att-down]").forEach(b => {
    b.onclick = () => {
      window.location.href = `/api/attachment?id=${Number(b.dataset.attDown)}`;
    };
  });
  wrap.querySelectorAll("[data-att-del]").forEach(b => {
    b.onclick = async () => {
      const ok = await confirmDialog("删除附件", "删掉之后要从原文件重新传，确定吗？", "删除");
      if (!ok) return;
      await api("/api/attachment/delete", { id: Number(b.dataset.attDel) });
      toast("附件已删除", "success", 2200);
      loadAttachments(accountId, detailGen);
      broadcastSync("reload");
    };
  });
}

async function uploadAttachment(accountId, file, myDetailGen = detailGen) {
  if (!file) return;
  const limit = 2 * 1024 * 1024;
  if (file.size === 0) return toast("文件是空的", "warn");
  if (file.size > limit) {
    return toast(`单个附件不能超过 2 MB（这个 ${formatFileSize(file.size)}）`, "warn", 4400);
  }
  let dataB64;
  try {
    dataB64 = await readFileAsBase64(file);
  } catch (e) {
    return toast("读不到这个文件或编码异常", "error");
  }
  const r = await api("/api/attachment/upload", {
    account_id: accountId,
    name: file.name,
    mime: file.type || "",
    data: dataB64,
  });
  if (r && r.error) return toast(r.error, "error", 4800);
  toast(`附件已加密保存（${formatFileSize(file.size)}）`, "success", 3000);
  if (myDetailGen === detailGen) loadAttachments(accountId, myDetailGen);
  broadcastSync("reload");
}

function bindAccountDetailEvents(el, a, myDetailGen = detailGen) {
  const attachAdd = $("#d-attach-add", el);
  const attachFile = $("#d-attach-file", el);
  if (attachAdd && attachFile) {
    attachAdd.onclick = () => attachFile.click();
    attachFile.onchange = () => {
      const picked = attachFile.files && attachFile.files[0];
      attachFile.value = "";
      uploadAttachment(a.id, picked, myDetailGen);
    };
    loadAttachments(a.id, myDetailGen);
  }
  $("#d-pin", el).onclick = async () => {
    await api("/api/account_pin", { id: a.id, pinned: !a.pinned });
    await loadData();
    broadcastSync("reload");
  };
  $("#d-locate", el).onclick = () => locateInGraph("account", a.id);
  $("#d-edit-acc", el).onclick = () => openAccountModal(a.id);
  const upPw = $("#d-update-pw", el);
  if (upPw) upPw.onclick = () => openUpdateCredentialModal(a.id, "password");
  const upCred = $("#d-update-cred", el);
  if (upCred) upCred.onclick = () => openUpdateCredentialModal(a.id, "password");
  const upIdent = $("#d-update-ident", el);
  if (upIdent) {
    upIdent.onclick = () => {
      const bound = identitiesOf(a.id);
      const prefer = bound.some(x => x.kind === "email")
        ? "email"
        : (bound.some(x => x.kind === "phone") ? "phone" : "email");
      openUpdateCredentialModal(a.id, prefer);
    };
  }
  const rcManage = $("#d-rc-manage", el);
  if (rcManage) rcManage.onclick = () => openRecoveryCodesModal(a.id);
  $("#d-del-acc", el).onclick = async () => {
    if (!(await confirmDialog("删除账号", `确定删除「${a.platform}」？关联的密码历史、绑定关系与附件也会一并删除（可以从回收站恢复账号本身，但附件不进回收站）。`, "确认删除"))) return;
    await api("/api/account_delete", { id: a.id });
    state.sel = null;
    toast("账号已删除", "success");
    await loadData();
    broadcastSync("reload");
  };

  let revealedPw = null;
  const revBtn = $("#d-reveal", el);
  if (revBtn) {
    revBtn.onclick = async () => {
      const box = $("#d-pw-val", el);
      if (revealedPw !== null) {
        revealedPw = null;
        renderDetail();
        return;
      }
      const r = await api("/api/reveal?id=" + a.id);
      if (r.password != null) {
        revealedPw = r.password;
        box.innerHTML = `${renderColoredPassword(r.password)}
          <div class="cred-ops">
            <button type="button" class="icon-btn" id="d-hide-pw" title="隐藏">${ICONS.eyeOff}</button>
            <button type="button" class="icon-btn" id="d-copy-pw2" title="复制密码">${ICONS.copy}</button>
          </div>`;
        $("#d-hide-pw", box).onclick = () => renderDetail();
        $("#d-copy-pw2", box).onclick = () => copyText(r.password, "密码", true);
      }
    };
  }
  const copyPwBtn = $("#d-copy-pw", el);
  if (copyPwBtn) {
    copyPwBtn.onclick = async () => {
      const r = await api("/api/reveal?id=" + a.id);
      if (r.password != null) copyText(r.password, "密码", true);
    };
  }

  if (a.has_totp) startDetailTotp(el, a.id);
  if (a.has_custom_fields) loadDetailCustomFields(el, a.id, myDetailGen);
  if (a.has_recovery_codes) loadDetailRecoveryCodes(el, a, myDetailGen);

  const histBtn = $("#d-load-hist", el);
  if (histBtn) {
    histBtn.onclick = async () => {
      const wrap = $("#d-hist-wrap", el);
      if (wrap.dataset.loaded === "1") {
        wrap.innerHTML = "";
        wrap.dataset.loaded = "0";
        histBtn.textContent = "展开查看";
        return;
      }
      const renderHistoryItems = list => {
        if (!list.length) {
          wrap.innerHTML = '<div class="muted small">暂无历史记录</div>';
          return;
        }
        wrap.innerHTML = `<div class="history-list">${list.map(it => {
          const kind = it.kind === "email" || it.kind === "phone" ? it.kind : "password";
          const val = it.value != null ? it.value : (it.password || "");
          const kindName = kind === "email" ? "邮箱" : (kind === "phone" ? "手机" : "密码");
          const valHtml = kind === "password"
            ? renderColoredPassword(val)
            : `<span class="mono">${escapeHtml(val)}</span>`;
          const meta = [it.label ? `原标签: ${it.label}` : "", (it.changed_at || "").replace("T", " ")]
            .filter(Boolean).join(" · ");
          return `
            <div class="history-item">
              <div style="min-width:0;flex:1">
                <div><span class="hist-kind ${kind}">${kindName}</span>${valHtml}</div>
                <div class="muted small">${escapeHtml(meta)}</div>
              </div>
              <div class="history-item-ops">
                <button type="button" class="icon-btn" data-copy-hist="${escapeAttr(val)}" data-copy-kind="${kind}" title="复制">${ICONS.copy}</button>
                ${kind === "password" ? `<button type="button" class="icon-btn" data-rollback-hist="${it.id}" title="把密码退回成这一条">↺</button>` : ""}
                <button type="button" class="icon-btn" data-del-hist="${it.id}" title="删除此条历史">${ICONS.trash}</button>
              </div>
            </div>`;
        }).join("")}</div>`;
        wrap.querySelectorAll("[data-copy-hist]").forEach(b => {
          const k = b.dataset.copyKind;
          const lbl = k === "email" ? "历史邮箱" : (k === "phone" ? "历史手机" : "历史密码");
          b.onclick = () => copyText(b.dataset.copyHist, lbl, k === "password");
        });
        wrap.querySelectorAll("[data-del-hist]").forEach(b => {
          b.onclick = async () => {
            const hid = Number(b.dataset.delHist);
            await api("/api/history_delete", { id: hid });
            list = list.filter(x => x.id !== hid);
            renderHistoryItems(list);
            const acc = state.idx.accById.get(a.id);
            if (acc) acc.history_count = list.length;
            toast("已删除历史记录", "success", 1600);
            broadcastSync("reload");
          };
        });
        wrap.querySelectorAll("[data-rollback-hist]").forEach(b => {
          b.onclick = async () => {
            const hid = Number(b.dataset.rollbackHist);
            const ok = await confirmDialog(
              "退回这条密码",
              "当前密码会先存进历史，所以这一步也能再退回来。确定把这串旧密码设回当前密码吗？",
              "退回"
            );
            if (!ok) return;
            const res = await api("/api/history_rollback", { account_id: a.id, history_id: hid });
            if (res && res.error) return toast(res.error, "error", 4200);
            const r2 = await api("/api/history?id=" + a.id);
            list = r2.history || [];
            renderHistoryItems(list);
            const acc = state.accounts.find(x => x.id === a.id);
            if (acc) acc.history_count = list.length;
            toast("已退回，当前密码已换成这一条", "success", 3600);
            await loadData();
          };
        });
      };
      const r = await api("/api/history?id=" + a.id);
      let list = r.history || [];
      wrap.dataset.loaded = "1";
      histBtn.textContent = "收起";
      renderHistoryItems(list);
    };
  }
}

async function startDetailTotp(el, aid) {
  const myGen = totpGen;
  let currentCode = "";
  let remaining = 30;
  let period = 30;
  let deadlineMs = Date.now() + 30000;
  let revealed = false;
  let busy = false;

  const refreshCode = async (auto) => {
    if (busy) return;
    busy = true;
    try {
      const r = await api("/api/totp?id=" + aid, undefined, auto);
      if (myGen !== totpGen || !r || !r.has_totp) return;
      currentCode = r.code || "";
      period = r.period || 30;
      remaining = r.remaining || period;
      deadlineMs = Date.now() + remaining * 1000;
      draw();
    } catch (e) { /* locked */ }
    finally { busy = false; }
  };

  const draw = () => {
    if (myGen !== totpGen) return;
    const codeEl = $("#d-totp-code", el);
    const remEl = $("#d-totp-rem", el);
    const perEl = $("#d-totp-period", el);
    if (!codeEl || !remEl) return;
    const pretty = currentCode ? splitCode(currentCode) : "••• •••";
    codeEl.textContent = revealed ? pretty : (currentCode ? maskCode(pretty) : "••• •••");
    codeEl.classList.toggle("masked", !revealed);
    codeEl.classList.toggle("urgent", remaining <= 5);
    remEl.textContent = `${remaining}s`;
    if (perEl) perEl.textContent = `${period}s 周期`;
  };

  await refreshCode();
  if (myGen !== totpGen) return;
  const codeEl = $("#d-totp-code", el);
  const copyBtn = $("#d-totp-copy", el);
  const eyeBtn = $("#d-totp-eye", el);
  if (codeEl) codeEl.onclick = () => { if (currentCode) copyText(currentCode, "动态验证码", true); };
  if (copyBtn) copyBtn.onclick = () => { if (currentCode) copyText(currentCode, "动态验证码", true); };
  if (eyeBtn) {
    eyeBtn.onclick = () => {
      revealed = !revealed;
      eyeBtn.innerHTML = revealed ? ICONS.eyeOff : ICONS.eye;
      eyeBtn.title = revealed ? "遮住验证码" : "显示验证码";
      draw();
    };
  }

  totpTimer = setInterval(async () => {
    if (myGen !== totpGen) return;
    if (document.visibilityState !== "visible") return;
    remaining = Math.max(0, Math.ceil((deadlineMs - Date.now()) / 1000));
    if (remaining <= 0) await refreshCode(true);
    else draw();
  }, 1000);
  detailRefreshHook = () => { if (myGen === totpGen && totpTimer) refreshCode(false); };
}

async function loadDetailCustomFields(el, aid, myDetailGen = detailGen) {
  const box = $("#d-custom-fields", el);
  if (!box) return;
  try {
    const r = await api("/api/custom_fields?id=" + aid);
    if (myDetailGen !== detailGen || !box.isConnected) return;
    const fields = r.fields || [];
    if (!fields.length) { box.innerHTML = ""; return; }
    box.innerHTML = fields.map((f, idx) => `
      <div class="cred-row">
        <div class="cred-label"><span>${escapeHtml(f.label)}</span></div>
        <div class="cred-val">
          <span class="mono" data-cf-val="${idx}">${f.secret ? "••••••••" : escapeHtml(f.value)}</span>
          <div class="cred-ops">
            ${f.secret ? `<button type="button" class="icon-btn" data-cf-eye="${idx}" title="显示/隐藏">${ICONS.eye}</button>` : ""}
            <button type="button" class="icon-btn" data-cf-copy="${idx}" title="复制">${ICONS.copy}</button>
          </div>
        </div>
      </div>`).join("");
    box.querySelectorAll("[data-cf-eye]").forEach(btn => {
      let shown = false;
      btn.onclick = () => {
        const idx = Number(btn.dataset.cfEye);
        shown = !shown;
        $(`[data-cf-val="${idx}"]`, box).textContent = shown ? fields[idx].value : "••••••••";
        btn.innerHTML = shown ? ICONS.eyeOff : ICONS.eye;
      };
    });
    box.querySelectorAll("[data-cf-copy]").forEach(btn => {
      btn.onclick = () => {
        const f = fields[Number(btn.dataset.cfCopy)];
        copyText(f.value, f.label, !!f.secret);
      };
    });
  } catch (e) { /* ignore */ }
}

/**
 * 2FA 备用验证码本地解析器（口径与后端 vault_db.parse_recovery_codes 完全一致）：
 * - 支持带序号、项目符号、逗号/空格/换行分隔，以及 Google "1234 5678" 格式；
 * - 若粘贴内容无分隔符粘连成一整串，自动尝试 8/10/6/12/9/7 位均分或按连字符组切分，也支持手动指定位宽。
 */
function parseRecoveryCodesLocal(rawText, chunkLen = 0) {
  const text = String(rawText || "").replace(/\r\n/g, "\n").replace(/\r/g, "\n").trim();
  if (!text) return { codes: [], autoChunk: 0 };

  const dedup = arr => {
    const out = [];
    const seen = new Set();
    for (const item of arr) {
      const s = String(item || "").trim().slice(0, 64);
      if (!s || seen.has(s)) continue;
      seen.add(s);
      out.push(s);
      if (out.length >= 200) break;
    }
    return out;
  };

  const req = Number(chunkLen) || 0;
  if (req > 0) {
    const w = Math.max(4, Math.min(32, Math.floor(req)));
    const stripped = text.replace(/[^A-Za-z0-9]/g, "");
    const parts = [];
    for (let i = 0; i < stripped.length; i += w) {
      parts.push(stripped.slice(i, i + w));
    }
    return { codes: dedup(parts), autoChunk: w };
  }

  const linePrefixRe = /^(?:\d{1,2}[.)、:：\]]|[-•*·●▪])\s*/;
  const twoGroupRe = /^([A-Za-z0-9]{3,6})\s+([A-Za-z0-9]{3,6})$/;
  let tokens = [];
  for (const rawLine of text.split("\n")) {
    const line = rawLine.trim().replace(linePrefixRe, "").trim();
    if (!line) continue;
    if (line.replace(/[^A-Za-z0-9]/g, "").length < 4) continue;
    const mTwo = line.match(twoGroupRe);
    if (mTwo) {
      tokens.push(`${mTwo[1]} ${mTwo[2]}`);
      continue;
    }
    for (const seg of line.split(/[,;|，；\s]+/)) {
      let tok = seg.trim().replace(/^[^A-Za-z0-9]+|[^A-Za-z0-9]+$/g, "");
      tok = tok.replace(linePrefixRe, "");
      if (!tok || tok.replace(/[^A-Za-z0-9]/g, "").length < 4) continue;
      tokens.push(tok);
    }
  }

  let autoChunk = 0;
  if (tokens.length === 1 && tokens[0].length >= 16) {
    const single = tokens[0];
    // 只处理「成对连字符组被粘连」的情形（如 abcd-1234 紧跟 efgh-5678 中间没有分隔符），
    // 单条多段连字符恢复码整体保留为一条，绝不拆散。
    for (const pairRe of [/[A-Za-z0-9]{4}-[A-Za-z0-9]{4}/g, /[A-Za-z0-9]{5}-[A-Za-z0-9]{5}/g]) {
      const hyphParts = single.match(pairRe) || [];
      if (hyphParts.length >= 2 && hyphParts.join("") === single) {
        tokens = hyphParts;
        break;
      }
    }
    if (tokens.length === 1 && /^[A-Za-z0-9]+$/.test(single)) {
      const L = single.length;
      for (const k of [8, 10, 6, 12, 9, 7]) {
        if (L % k === 0 && L / k >= 2 && L / k <= 32) {
          tokens = [];
          for (let i = 0; i < L; i += k) tokens.push(single.slice(i, i + k));
          autoChunk = k;
          break;
        }
      }
    }
  }
  return { codes: dedup(tokens), autoChunk };
}

async function loadDetailRecoveryCodes(el, a, myDetailGen = detailGen) {
  const wrap = $("#d-rc-wrap", el);
  if (!wrap) return;
  try {
    const r = await api("/api/recovery_codes?id=" + a.id);
    if (myDetailGen !== detailGen || !wrap.isConnected) return;
    let codes = r.codes || [];
    let allShown = false;
    let folded = true;
    const revealedSet = new Set();

    const syncCountBadge = () => {
      const cntEl = $("#d-rc-count", el);
      if (cntEl) cntEl.textContent = codes.length > 0 ? `(剩余 ${codes.length} 条)` : "";
      const toggleBtn = $("#d-rc-toggle-all", el);
      if (toggleBtn) toggleBtn.hidden = codes.length === 0;
      const acc = state.idx.accById.get(a.id);
      if (acc) {
        acc.has_recovery_codes = codes.length > 0;
        acc.recovery_codes_count = codes.length;
      }
    };

    const drawGrid = () => {
      syncCountBadge();
      if (!codes.length) {
        wrap.innerHTML = '<div class="muted small">备用验证码已全部用完或清空，可点右上角「+ 导入/管理」补充</div>';
        return;
      }
      const foldable = codes.length > 1;
      const shownIdx = (allShown || !foldable || !folded) ? codes.map((_, i) => i) : [0];
      wrap.innerHTML = `<div class="rc-grid">${shownIdx.map(idx => {
        const code = codes[idx];
        const shown = allShown || revealedSet.has(idx);
        const masked = "•".repeat(Math.min(10, Math.max(6, code.length)));
        return `
          <div class="rc-chip" data-rc-idx="${idx}">
            <span class="rc-chip-code ${shown ? "" : "masked"}" data-rc-peek="${idx}" title="点击显示/隐藏">${shown ? escapeHtml(code) : masked}</span>
            <div class="rc-chip-ops">
              <button type="button" class="icon-btn" data-rc-copy="${idx}" title="复制此备用码">${ICONS.copy}</button>
              <button type="button" class="icon-btn" data-rc-del="${idx}" title="已用完，删除">✕</button>
            </div>
          </div>`;
      }).join("")}</div>${foldable ? `<button type="button" class="rc-more" id="d-rc-more">${folded ? `展开全部 ${codes.length} 条` : "收起列表"}</button>` : ""}`;

      wrap.querySelectorAll("[data-rc-peek]").forEach(span => {
        span.onclick = () => {
          const idx = Number(span.dataset.rcPeek);
          if (revealedSet.has(idx)) revealedSet.delete(idx);
          else revealedSet.add(idx);
          drawGrid();
        };
      });
      wrap.querySelectorAll("[data-rc-copy]").forEach(btn => {
        btn.onclick = () => {
          const code = codes[Number(btn.dataset.rcCopy)];
          if (code) copyText(code, "备用验证码", true);
        };
      });
      wrap.querySelectorAll("[data-rc-del]").forEach(btn => {
        let armTimer = null;
        btn.onclick = async () => {
          const idx = Number(btn.dataset.rcDel);
          if (!btn.classList.contains("btn-confirm-del")) {
            btn.classList.add("btn-confirm-del");
            btn.textContent = "确认删";
            armTimer = setTimeout(() => {
              if (btn.isConnected) {
                btn.classList.remove("btn-confirm-del");
                btn.textContent = "✕";
              }
            }, 3000);
            return;
          }
          if (armTimer) clearTimeout(armTimer);
          const next = codes.filter((_, i) => i !== idx);
          const resp = await api("/api/recovery_codes", { account_id: a.id, codes: next });
          if (resp && resp.error) return toast(resp.error, "error");
          codes = resp.codes || next;
          revealedSet.clear();
          drawGrid();
          renderAccountsViewIfActive();
          broadcastSync("reload");
          toast("已删除已用备用验证码", "success", 1600);
        };
      });

      const moreBtn = $("#d-rc-more", el);
      if (moreBtn) {
        moreBtn.onclick = () => {
          folded = !folded;
          drawGrid();
        };
      }
    };

    const toggleAllBtn = $("#d-rc-toggle-all", el);
    if (toggleAllBtn) {
      toggleAllBtn.onclick = () => {
        allShown = !allShown;
        if (allShown) folded = false;
        else revealedSet.clear();
        toggleAllBtn.textContent = allShown ? "隐藏全部" : "显示全部";
        drawGrid();
      };
    }
    drawGrid();
  } catch (e) { /* ignore */ }
}

function renderAccountsViewIfActive() {
  if (state.nav === "all" || state.nav === "pinned") renderAccountsView();
}

function strengthBadgeHtml(score) {
  const map = {
    0: ["neutral", "未设"],
    1: ["danger", "弱"],
    2: ["warning", "一般"],
    3: ["primary", "良好"],
    4: ["success", "极强"],
  };
  const [cls, text] = map[score || 0] || map[0];
  return `<span class="badge ${cls}">${text}</span>`;
}

function renderColoredPassword(pw) {
  let html = "";
  for (const ch of String(pw || "")) {
    if (ch >= "0" && ch <= "9") html += `<span class="pw-c-num">${escapeHtml(ch)}</span>`;
    else if (/[a-zA-Z]/.test(ch)) html += `<span class="pw-c-let">${escapeHtml(ch)}</span>`;
    else html += `<span class="pw-c-sym">${escapeHtml(ch)}</span>`;
  }
  return `<span class="pw-colored">${html}</span>`;
}

/* ---------------- 模态框与账号/身份/生成器/设置编辑器 ---------------- */
let _modalCancelCb = null;
let _modalDownOnBackdrop = false;
function openModal(title, bodyHtml, onSave, opts = {}) {
  $("#modal-title").textContent = title;
  $("#modal-body").innerHTML = bodyHtml;
  enhancePasswordFields($("#modal-body"));
  $("#modal").hidden = false;
  const modalBox = $("#modal-box");
  modalBox.classList.remove("settings-modal");
  modalBox.classList.toggle("wide", !!opts.wide);
  if (opts.extraClass) modalBox.classList.add(opts.extraClass);
  const saveBtn = $("#modal-save");
  saveBtn.hidden = !!opts.hideSave;
  // 同一个保存按钮跨弹窗复用：上一个弹窗禁掉后没恢复，下一个弹窗就会点不动
  saveBtn.disabled = false;
  saveBtn.textContent = opts.saveText || "保存";
  saveBtn.className = opts.dangerSave ? "danger-solid" : "primary";
  let saving = false;
  saveBtn.onclick = async () => {
    if (!onSave) return closeModal();
    if (saving) return;
    saving = true;
    const origText = saveBtn.textContent;
    saveBtn.disabled = true;
    if (opts.busyText) saveBtn.textContent = opts.busyText;
    try {
      await onSave();
    } catch (err) {
      toast((err && err.message) ? err.message : "操作失败", "error");
    } finally {
      saving = false;
      saveBtn.disabled = false;
      if (opts.busyText) saveBtn.textContent = origText;
    }
  };
  _modalCancelCb = opts.onCancel || null;
  const cancelBtn = $("#modal-cancel");
  cancelBtn.textContent = opts.cancelText || "取消";
  cancelBtn.onclick = closeModal;
  $("#modal-x").onclick = closeModal;
}

function openStepupModal({ title = "二次验证", warningText = "", confirmText = "确认", returnTab = "", onConfirm }) {
  openModal(title, `
    ${warningText ? `<div class="notice warn">${escapeHtml(warningText)}</div>` : ""}
    <div class="field">
      <label><span>输入主密码以继续</span></label>
      <input id="stepup-pw" type="password" placeholder="输入主密码" autocomplete="current-password">
    </div>
    <div id="stepup-err" class="notice danger" hidden></div>
  `, async () => {
    const pw = $("#stepup-pw").value;
    const errEl = $("#stepup-err");
    const setErr = msg => {
      errEl.textContent = msg || "验证失败";
      errEl.hidden = false;
    };
    errEl.hidden = true;
    if (!pw) return setErr("请输入主密码");
    await onConfirm(pw, setErr);
  }, {
    saveText: confirmText,
    busyText: "验证中…",
    dangerSave: true,
    onCancel: returnTab ? () => openSettingsModal(returnTab) : null,
  });
  const body = $("#modal-body");
  const inp = $("#stepup-pw", body);
  if (inp) {
    inp.onkeydown = e => { if (e.key === "Enter") $("#modal-save").click(); };
    setTimeout(() => inp.focus(), 40);
  }
}

function renderInlinePwGenHtml(prefix, boxId, withOptions = false) {
  return `
    <div class="gen-inline" id="${boxId}" hidden>
      <div class="row">
        <span class="muted small" style="white-space:nowrap">长度：<strong id="${prefix}-len-v">16</strong></span>
        <input type="range" id="${prefix}-len" min="8" max="40" value="16" style="padding:0">
        <button type="button" class="sm primary" id="${prefix}-roll">换一个并填入</button>
      </div>
      ${withOptions ? `
      <div class="check-row">
        <label><input type="checkbox" id="${prefix}-sym" checked> 含特殊符号</label>
        <label><input type="checkbox" id="${prefix}-seg"> 易读分段口令</label>
        <label><input type="checkbox" id="${prefix}-amb" checked> 排除易混淆 0O1lI</label>
      </div>` : ""}
    </div>`;
}

function mountInlinePwGen(body, prefix, boxId, toggleId, targetInput, withOptions = false) {
  const toggleBtn = $(`#${toggleId}`, body);
  const box = $(`#${boxId}`, body);
  const lenEl = $(`#${prefix}-len`, body);
  const lenVal = $(`#${prefix}-len-v`, body);
  const rollBtn = $(`#${prefix}-roll`, body);
  if (lenEl && lenVal) lenEl.oninput = e => { lenVal.textContent = e.target.value; };
  if (rollBtn) {
    rollBtn.onclick = async () => {
      const r = await api("/api/generate_password", {
        length: Number(lenEl.value),
        symbols: withOptions ? $(`#${prefix}-sym`, body).checked : true,
        mode: (withOptions && $(`#${prefix}-seg`, body).checked) ? "segments" : "random",
        exclude_ambiguous: withOptions ? $(`#${prefix}-amb`, body).checked : true,
      });
      if (r.password) {
        targetInput.value = r.password;
        targetInput.dispatchEvent(new Event("input"));
      }
    };
  }
  if (toggleBtn && box) {
    toggleBtn.onclick = () => {
      box.hidden = !box.hidden;
      if (!box.hidden && !targetInput.value && rollBtn) rollBtn.click();
    };
  }
}

function renderRecoveryCodeEditorHtml(prefix, initText = "", rows = 3, withHeader = true) {
  return `
    ${withHeader ? `
    <div class="row" style="justify-content:space-between">
      <span class="muted small">粘贴 2FA 一次性备用验证码（支持乱序换行、或无分隔符整串自动切分）</span>
      <button type="button" class="sm ghost" id="${prefix}-clear">清空</button>
    </div>` : ""}
    <textarea id="${prefix}-raw" rows="${rows}" class="mono" placeholder="支持多行、逗号空格分隔，或粘连成一串后选下方位宽切分">${escapeHtml(initText)}</textarea>
    <div class="rc-chunk-bar" id="${prefix}-chunks">
      <button type="button" class="sm on" data-rc-chunk="0">自动识别</button>
      <button type="button" class="sm" data-rc-chunk="6">按 6 位</button>
      <button type="button" class="sm" data-rc-chunk="8">按 8 位</button>
      <button type="button" class="sm" data-rc-chunk="10">按 10 位</button>
      <input id="${prefix}-custom-len" type="number" min="4" max="32" placeholder="自定义位宽" style="width:96px;padding:3px 7px;font-size:12px">
    </div>
    <div id="${prefix}-hint" class="muted small"></div>
    <div class="rc-preview-wrap" id="${prefix}-preview"></div>`;
}

function mountRecoveryCodeEditor(body, prefix, initialCodes = [], opts = {}) {
  let working = initialCodes.slice();
  let chunkLen = 0;
  const rawEl = $(`#${prefix}-raw`, body);
  const hintEl = $(`#${prefix}-hint`, body);
  const prevEl = $(`#${prefix}-preview`, body);
  const chunksEl = $(`#${prefix}-chunks`, body);
  const customLenEl = $(`#${prefix}-custom-len`, body);
  const clearBtn = $(`#${prefix}-clear`, body);
  const emptyText = opts.emptyText || "暂无条目，请在上方粘贴或清空后输入";

  const renderPreview = () => {
    if (opts.onCount) opts.onCount(working.length);
    if (!working.length) {
      prevEl.innerHTML = `<span class="muted small">${escapeHtml(emptyText)}</span>`;
      return;
    }
    prevEl.innerHTML = working.map((c, idx) =>
      `<span class="rc-preview-chip"><span>${escapeHtml(c)}</span><button type="button" data-rc-rm="${idx}" title="剔除">✕</button></span>`
    ).join("");
  };

  prevEl.addEventListener("click", e => {
    const b = e.target.closest("[data-rc-rm]");
    if (!b) return;
    working.splice(Number(b.dataset.rcRm), 1);
    rawEl.value = working.join("\n");
    if (opts.onTouched) opts.onTouched();
    renderPreview();
  });

  const reparse = () => {
    if (opts.onTouched) opts.onTouched();
    const { codes, autoChunk } = parseRecoveryCodesLocal(rawEl.value, chunkLen);
    working = codes;
    if (chunkLen > 0) hintEl.textContent = `已按 ${chunkLen} 位定长切分出 ${codes.length} 条`;
    else if (autoChunk > 0) hintEl.textContent = `检测到粘连串，已自动按 ${autoChunk} 位拆出 ${codes.length} 条`;
    else hintEl.textContent = codes.length ? `已识别 ${codes.length} 条备用验证码` : "";
    renderPreview();
  };

  rawEl.oninput = reparse;
  if (clearBtn) {
    clearBtn.onclick = () => {
      rawEl.value = "";
      chunkLen = 0;
      chunksEl.querySelectorAll("button").forEach(x => x.classList.toggle("on", x.dataset.rcChunk === "0"));
      customLenEl.value = "";
      reparse();
    };
  }
  chunksEl.addEventListener("click", e => {
    const btn = e.target.closest("button[data-rc-chunk]");
    if (!btn) return;
    chunkLen = Number(btn.dataset.rcChunk) || 0;
    customLenEl.value = "";
    chunksEl.querySelectorAll("button").forEach(x => x.classList.toggle("on", x === btn));
    reparse();
  });
  customLenEl.oninput = e => {
    const v = Number(e.target.value);
    chunkLen = (v >= 4 && v <= 32) ? Math.floor(v) : 0;
    chunksEl.querySelectorAll("button").forEach(x => x.classList.remove("on"));
    reparse();
  };
  return {
    getCodes: () => working,
    getChunkLen: () => chunkLen,
    renderPreview,
  };
}

function closeModal() {
  _modalDownOnBackdrop = false;
  $("#modal").hidden = true;
  const modalBox = $("#modal-box");
  if (modalBox) modalBox.classList.remove("settings-modal", "wide");
  $("#modal-body").innerHTML = "";
  stopSyncPanelPolling();
  if (_modalCancelCb) {
    const cb = _modalCancelCb;
    _modalCancelCb = null;
    cb();
  }
}

function localEvaluateScore(pw) {
  if (!pw) return 0;
  let kinds = 0;
  if (/[a-z]/.test(pw)) kinds++;
  if (/[A-Z]/.test(pw)) kinds++;
  if (/[0-9]/.test(pw)) kinds++;
  if (/[^a-zA-Z0-9]/.test(pw)) kinds++;
  if (pw.length < 6 || (pw.length < 8 && kinds <= 2)) return 1;
  if (pw.length < 9 || kinds < 2) return 2;
  if (pw.length < 12 || kinds < 3) return 3;
  return 4;
}

async function openAccountModal(id, prefill = {}) {
  if (_openingAccountModal) return;
  _openingAccountModal = true;
  const myEpoch = authEpoch;
  try {
    const a = id
      ? state.idx.accById.get(id)
      : { platform: prefill.platform || "", username: prefill.username || "", url: "", category: prefill.category || "", note: "", pinned: false };
    if (!a) return toast("账号不存在", "warn");
    const bound = id ? identitiesOf(id).map(i => i.id) : [];
    const boundSet = new Set(bound);
    let initTotp = prefill.totp || "";
    let initCustomFields = [];
    let initRecoveryCodes = [];
    let initPw = "";
    let totpLoaded = !(id && a.has_totp);
    let cfLoaded = !(id && a.has_custom_fields);
    let rcLoaded = !(id && a.has_recovery_codes);
    let partialFail = false;

    if (id) {
      await Promise.all([
        a.has_totp ? api(`/api/totp?id=${id}&secret=1`).then(r => { initTotp = r.secret || ""; totpLoaded = true; }).catch(() => { partialFail = true; }) : null,
        a.has_custom_fields ? api(`/api/custom_fields?id=${id}`).then(r => { initCustomFields = r.fields || []; cfLoaded = true; }).catch(() => { partialFail = true; }) : null,
        a.has_recovery_codes ? api(`/api/recovery_codes?id=${id}`).then(r => { initRecoveryCodes = r.codes || []; rcLoaded = true; }).catch(() => { partialFail = true; }) : null,
        a.has_password ? api(`/api/reveal?id=${id}`).then(r => { if (r.password != null) initPw = r.password; }).catch(() => { partialFail = true; }) : null,
      ]);
      if (myEpoch !== authEpoch) return;
      if (partialFail) toast("部分加密字段读取失败，保存时将保留原值", "warn", 3200);
    }

    const existingCats = [...new Set([
      ...(state.categories || []),
      ...state.accounts.map(x => x.category),
    ].filter(c => c && c !== "未分类"))];
    const sortedIdents = state.identities.slice().sort((x, y) => {
      const bx = boundSet.has(x.id) ? 1 : 0, by = boundSet.has(y.id) ? 1 : 0;
      if (bx !== by) return by - bx;
      return accountsOf(y.id).length - accountsOf(x.id).length;
    });

    let rcTouched = false;
    let rcEditor = null;
    openModal(id ? `编辑账号 · ${a.platform}` : "新增账号", `
      <div class="form-grid-2">
        <div class="field"><label>平台 *</label><input id="f-platform" value="${escapeAttr(a.platform)}" placeholder="GitHub / 网易邮箱"></div>
        <div class="field"><label>分类</label><input id="f-category" list="cat-suggestions" value="${escapeAttr(a.category || "")}" placeholder="开发 / 邮箱 / 交易">
          <datalist id="cat-suggestions">${existingCats.map(c => `<option value="${escapeAttr(c)}">`).join("")}</datalist>
        </div>
      </div>

      <div class="form-grid-2">
        <div class="field"><label>用户名</label><input id="f-username" value="${escapeAttr(a.username || "")}" placeholder="登录名或邮箱"></div>
        <div class="field"><label>网址</label><input id="f-url" value="${escapeAttr(a.url || "")}" placeholder="https://"></div>
      </div>

      <div class="field">
        <label>
          <span>密码${initPw ? "（已载入当前密码，改完保存即更新）" : (id && a.has_password ? "（留空表示保留原密码）" : "")}</span>
          <button type="button" class="sm" id="f-toggle-gen">🎲 生成强密码</button>
        </label>
        <input id="f-password" type="password" value="${escapeAttr(initPw)}" placeholder="${initPw ? "已载入当前密码，点右侧眼睛可查看" : (id && a.has_password ? "留空不改；输入新密码可可选保存旧密码到历史" : "输入密码")}" autocomplete="off" spellcheck="false">
        <div class="strength-bar" id="f-pw-bar"><span></span><span></span><span></span><span></span></div>
        ${id && a.has_password ? `
        <div class="check-row" style="margin-top:2px">
          <label><input type="checkbox" id="f-pw-record-hist" checked> 修改密码时将旧密码存入账号历史库</label>
        </div>` : ""}
        ${renderInlinePwGenHtml("fg", "f-gen-box", true)}
      </div>

      <div class="field">
        <label>
          <span>2FA 动态口令密钥（可选，支持 otpauth:// 或 Base32）</span>
          <button type="button" class="sm" id="f-toggle-rc">备用验证码 (<span id="f-rc-count">${initRecoveryCodes.length}</span>)</button>
        </label>
        <input id="f-totp" type="password" class="mono" value="${escapeAttr(initTotp)}" placeholder="例如 JBSWY3DPEHPK3PXP 或 otpauth://totp/..." autocomplete="off" spellcheck="false">
        <div class="gen-inline" id="f-rc-box" hidden>
          ${renderRecoveryCodeEditorHtml("f-rc", initRecoveryCodes.join("\n"), 3, true)}
        </div>
      </div>

      <div class="field">
        <label><span>已有邮箱 / 手机号（勾选绑定）</span></label>
        <input id="f-ident-filter" placeholder="快速过滤已有邮箱或号码…" style="padding:5px 9px;font-size:12.5px">
        <div class="identity-picker" id="f-identities">
          ${sortedIdents.map(i => `
            <label data-search="${escapeAttr((i.label || "") + " " + i.value)}">
              <input type="checkbox" value="${i.id}" ${boundSet.has(i.id) ? "checked" : ""}>
              <span>${escapeHtml(i.label ? `${i.label} · ${i.value}` : i.value)}</span>
              ${i.ownership === "other" ? `<span class="badge danger">他人</span>` : ""}
            </label>`).join("") || '<div class="muted small" style="padding:6px">还没有身份，可在下方直接填或点「+ 邮箱/号码」</div>'}
        </div>
      </div>

      <div class="form-grid-2">
        <div class="field"><label>快速新增并绑定：手机号</label><input id="f-phone" placeholder="13800138000" autocomplete="off"></div>
        <div class="field"><label>快速新增并绑定：邮箱</label><input id="f-email" placeholder="xxx@163.com" autocomplete="off"></div>
      </div>

      <div class="field">
        <label><span>自定义字段（如安全问题、PIN、其他说明）</span><button type="button" class="sm" id="f-add-cf">+ 添加字段</button></label>
        <div id="f-cf-list" style="display:grid;gap:6px"></div>
      </div>

      <div class="field"><label>备注</label><textarea id="f-note" placeholder="可选备注说明">${escapeHtml(a.note || "")}</textarea></div>
    `, async () => {
      const platform = $("#f-platform").value.trim();
      if (!platform) return toast("平台名不能为空", "warn");

      const identity_ids = [...$("#f-identities").querySelectorAll("input:checked")].map(x => Number(x.value));
      const new_identities = [];
      const ph = $("#f-phone").value.trim();
      const em = $("#f-email").value.trim();
      if (ph) new_identities.push({ kind: "phone", value: ph, ownership: "self" });
      if (em) new_identities.push({ kind: "email", value: em, ownership: "self" });

      const custom_fields = [...$("#f-cf-list").querySelectorAll(".cf-editor-row")].map(row => ({
        label: row.querySelector(".cf-lbl").value.trim(),
        value: row.querySelector(".cf-val").value.trim(),
        secret: row.querySelector(".cf-sec").checked,
      }));

      const recHistCb = $("#f-pw-record-hist");
      const payload = {
        id: id || undefined,
        platform,
        username: $("#f-username").value.trim(),
        url: $("#f-url").value.trim(),
        category: $("#f-category").value.trim(),
        note: $("#f-note").value.trim(),
        identity_ids,
        new_identities,
        record_password_history: recHistCb ? recHistCb.checked : true,
      };
      const totpVal = $("#f-totp").value.trim();
      if (totpLoaded || totpVal) payload.totp_secret = totpVal;
      if (cfLoaded || custom_fields.length) payload.custom_fields = custom_fields;
      if (rcLoaded || rcTouched) payload.recovery_codes = rcEditor ? rcEditor.getCodes() : [];
      const pw = $("#f-password").value;
      if (pw) payload.password = pw;

      const r = await api("/api/account", payload);
      if (r.error) return toast(r.error, "error");
      closeModal();
      state.sel = { type: "account", id: r.id };
      toast(id ? "账号已更新" : "账号已添加", "success");
      await loadData();
      broadcastSync("reload");
    }, { wide: true });

    const body = $("#modal-body");
    const rcCountEl = $("#f-rc-count", body);
    rcEditor = mountRecoveryCodeEditor(body, "f-rc", initRecoveryCodes, {
      onCount: n => { rcCountEl.textContent = n; },
      onTouched: () => { rcTouched = true; },
    });
    $("#f-toggle-rc", body).onclick = () => {
      const box = $("#f-rc-box", body);
      box.hidden = !box.hidden;
      if (!box.hidden) rcEditor.renderPreview();
    };

    const pwInput = $("#f-password", body);
    const pwBar = $("#f-pw-bar", body);
    pwInput.oninput = () => {
      const s = localEvaluateScore(pwInput.value);
      pwBar.className = "strength-bar" + (s ? " s" + s : "");
    };
    if (pwInput.value) pwInput.dispatchEvent(new Event("input"));
    mountInlinePwGen(body, "fg", "f-gen-box", "f-toggle-gen", pwInput, true);

    $("#f-ident-filter", body).oninput = e => {
      const q = e.target.value.trim().toLowerCase();
      $("#f-identities", body).querySelectorAll("label").forEach(lbl => {
        lbl.hidden = q && !lbl.dataset.search.toLowerCase().includes(q);
      });
    };

    const cfWrap = $("#f-cf-list", body);
    const appendCfRow = (cf = { label: "", value: "", secret: false }) => {
      const row = document.createElement("div");
      row.className = "cf-editor-row";
      row.innerHTML = `
        <input class="cf-lbl" placeholder="字段名" value="${escapeAttr(cf.label)}">
        <input class="cf-val" placeholder="字段内容" value="${escapeAttr(cf.value)}">
        <label style="display:inline-flex;align-items:center;gap:4px;font-size:12px;white-space:nowrap"><input type="checkbox" class="cf-sec" ${cf.secret ? "checked" : ""} style="width:auto">掩码</label>
        <button type="button" class="icon-btn cf-del" title="移除">✕</button>`;
      row.querySelector(".cf-del").onclick = () => row.remove();
      cfWrap.appendChild(row);
    };
    initCustomFields.forEach(appendCfRow);
    $("#f-add-cf", body).onclick = () => appendCfRow();
  } finally {
    _openingAccountModal = false;
  }
}

/**
 * 2FA 备用验证码管理弹窗：粘贴整段文本 → 本地拆串（粘连串自动/指定位宽切分）→ 追加或替换保存。
 * 与账号编辑弹窗内的内联区块共用 parseRecoveryCodesLocal，口径与后端 vault_db.parse_recovery_codes 一致。
 */
async function openRecoveryCodesModal(accountId) {
  const a = state.idx.accById.get(accountId);
  if (!a) return toast("账号不存在", "warn");
  let existing = [];
  let loadFailed = false;
  try {
    const r = await api(`/api/recovery_codes?id=${accountId}`);
    existing = r.codes || [];
  } catch (e) { loadFailed = true; }
  if (loadFailed) return toast("读取已有备用验证码失败，请重试", "error");

  let rcEditor = null;
  openModal(`2FA 备用验证码 · ${a.platform}`, `
    <div class="field">
      <label>
        <span>粘贴 2FA 一次性备用验证码（支持乱序换行，或无分隔符整串自动切分）</span>
        <button type="button" class="sm ghost" id="rcm-clear">清空</button>
      </label>
      ${renderRecoveryCodeEditorHtml("rcm", "", 4, false)}
    </div>
    ${existing.length ? `
    <div class="field">
      <label><span>账号内已有 ${existing.length} 条备用码</span></label>
      <div class="check-row">
        <label><input type="radio" name="rcm-merge" value="append" checked> 追加到已有（自动去重）</label>
        <label><input type="radio" name="rcm-merge" value="replace"> 替换全部</label>
      </div>
    </div>` : ""}
  `, async () => {
    const mergeEl = document.querySelector('input[name="rcm-merge"]:checked');
    const mergeMode = mergeEl ? mergeEl.value : "replace";
    const { codes } = parseRecoveryCodesLocal($("#rcm-raw").value, rcEditor ? rcEditor.getChunkLen() : 0);
    let finalCodes = codes;
    if (!codes.length) {
      // 「替换全部」且原库有条目时，允许存空列表＝清空；其余情况视为误操作
      if (!(existing.length && mergeMode === "replace")) return toast("没有识别到可保存的备用验证码", "warn");
      finalCodes = [];
    } else if (existing.length && mergeMode === "append") {
      const seen = new Set();
      finalCodes = [];
      for (const c of existing.concat(codes)) {
        if (seen.has(c)) continue;
        seen.add(c);
        finalCodes.push(c);
      }
    }
    const r = await api("/api/recovery_codes", { account_id: accountId, codes: finalCodes });
    if (r.error) return toast(r.error, "error");
    closeModal();
    toast(finalCodes.length ? `已保存 ${finalCodes.length} 条备用验证码` : "备用验证码已清空", "success");
    await loadData();
    broadcastSync("reload");
  }, { wide: true, saveText: "保存备用码" });

  const body = $("#modal-body");
  rcEditor = mountRecoveryCodeEditor(body, "rcm", [], {
    emptyText: "粘贴后这里会显示拆好的验证码，可单条剔除",
  });
  rcEditor.renderPreview();
}

/**
 * 「更新凭据」弹窗：密码 / 邮箱 / 手机三页签，更新后可按勾选把旧值归档到账号历史库。
 * 换绑邮箱/手机时只解除该账号与旧身份的 links，不删除 identities 本体（其他账号可能仍在用）。
 */
async function openUpdateCredentialModal(accountId, initialKind = "password") {
  const a = state.idx.accById.get(accountId);
  if (!a) return toast("账号不存在", "warn");
  let ucKind = ["password", "email", "phone"].includes(initialKind) ? initialKind : "password";
  const bound = identitiesOf(accountId);

  let oldPw = "";
  if (a.has_password) {
    try { const r = await api(`/api/reveal?id=${accountId}`); if (r.password != null) oldPw = r.password; } catch (e) {}
  }

  const boundOf = k => bound.filter(x => x.kind === k);
  const poolOf = k => state.identities.filter(x => x.kind === k && !bound.some(b => b.id === x.id));

  const identPanel = k => {
    const cur = boundOf(k);
    const pool = poolOf(k);
    const kindLabel = k === "email" ? "邮箱" : "手机号";
    const oldOpts = [
      ...cur.map((x, idx) => `<option value="${x.id}" ${idx === 0 ? "selected" : ""}>${escapeHtml(x.label ? `${x.label} · ${x.value}` : x.value)}</option>`),
      `<option value="">不替换旧项，仅新增绑定</option>`,
    ].join("");
    return `
      <div class="field">
        <label><span>当前绑定的${kindLabel}</span></label>
        <select id="uc-${k}-old">${oldOpts}</select>
        ${cur.length ? "" : `<div class="muted small">当前没有绑定${kindLabel}，下面填写后只会新增绑定。</div>`}
      </div>
      <div class="field">
        <label><span>新的${kindLabel}</span></label>
        <input id="uc-${k}-new" list="uc-${k}-list" placeholder="${k === "email" ? "xxx@example.com" : "13800138000"}" autocomplete="off">
        <datalist id="uc-${k}-list">${pool.map(x => `<option value="${escapeAttr(x.value)}">`).join("")}</datalist>
      </div>
      ${pool.length ? `<div class="ident-quick-pills">${pool.map(x => `<button type="button" class="sm ghost" data-uc-pick="${k}" data-uc-val="${escapeAttr(x.value)}">${escapeHtml(x.value)}</button>`).join("")}</div>` : ""}
      <div class="field"><label><span>标签（可选）</span></label><input id="uc-${k}-label" placeholder="例如 主力邮箱 / 备用手机"></div>
      <div class="check-row">
        <label><input type="checkbox" id="uc-${k}-save-hist" checked> 将旧${kindLabel}存入账号历史</label>
      </div>`;
  };

  openModal(`更新凭据 · ${a.platform}`, `
    <div class="tabs" id="uc-tabs">
      <button type="button" data-uc-tab="password" class="${ucKind === "password" ? "on" : ""}">登录密码</button>
      <button type="button" data-uc-tab="email" class="${ucKind === "email" ? "on" : ""}">绑定邮箱</button>
      <button type="button" data-uc-tab="phone" class="${ucKind === "phone" ? "on" : ""}">绑定手机</button>
    </div>
    <div id="uc-panel-password" ${ucKind === "password" ? "" : "hidden"}>
      <div class="field">
        <label><span>当前密码（仅供核对）</span></label>
        <div class="cred-val">
          <span class="mono" id="uc-old-pw">${oldPw ? "••••••••••••" : "未设置密码"}</span>
          ${oldPw ? `<div class="cred-ops"><button type="button" class="icon-btn" id="uc-pw-eye" title="显示原密码">${ICONS.eye}</button></div>` : ""}
        </div>
      </div>
      <div class="field">
        <label><span>新密码</span><button type="button" class="sm" id="uc-toggle-gen">🎲 生成强密码</button></label>
        <input id="uc-new-pw" type="password" placeholder="输入新密码" autocomplete="off" spellcheck="false">
        <div class="strength-bar" id="uc-pw-bar"><span></span><span></span><span></span><span></span></div>
        ${renderInlinePwGenHtml("ucg", "uc-gen-box", false)}
      </div>
      <div class="check-row">
        <label><input type="checkbox" id="uc-pw-save-hist" ${oldPw ? "checked" : "disabled"}> 将旧密码存入账号历史库</label>
      </div>
    </div>
    <div id="uc-panel-email" ${ucKind === "email" ? "" : "hidden"}>${identPanel("email")}</div>
    <div id="uc-panel-phone" ${ucKind === "phone" ? "" : "hidden"}>${identPanel("phone")}</div>
  `, async () => {
    if (ucKind === "password") {
      const pw = $("#uc-new-pw").value;
      if (!pw) return toast("请输入新密码", "warn");
      const histCb = $("#uc-pw-save-hist");
      const r = await api("/api/account_update_credential", {
        account_id: accountId,
        kind: "password",
        new_password: pw,
        save_old_to_history: !!(oldPw && histCb && !histCb.disabled && histCb.checked),
      });
      if (r.error) return toast(r.error, "error");
      closeModal();
      toast("密码已更新" + (r.archived_old ? "，旧密码已存入历史" : ""), "success");
    } else {
      const oldSel = $(`#uc-${ucKind}-old`);
      const newVal = $(`#uc-${ucKind}-new`).value.trim();
      if (!newVal) return toast(ucKind === "email" ? "请输入新邮箱" : "请输入新手机号", "warn");
      const histCb = $(`#uc-${ucKind}-save-hist`);
      const payload = { account_id: accountId, kind: ucKind, new_value: newVal };
      if (oldSel && oldSel.value) payload.old_identity_id = Number(oldSel.value);
      const lbl = $(`#uc-${ucKind}-label`).value.trim();
      if (lbl) payload.new_label = lbl;
      payload.save_old_to_history = !!(oldSel && oldSel.value && histCb && !histCb.disabled && histCb.checked);
      const r = await api("/api/account_update_credential", payload);
      if (r.error) return toast(r.error, "error");
      closeModal();
      toast((ucKind === "email" ? "邮箱" : "手机号") + "已更新" + (r.archived_old ? "，旧值已存入历史" : ""), "success");
    }
    await loadData();
    broadcastSync("reload");
  }, { wide: true, saveText: "确认更新" });

  const body = $("#modal-body");
  const setKind = k => {
    ucKind = k;
    body.querySelectorAll("#uc-tabs button").forEach(b => b.classList.toggle("on", b.dataset.ucTab === k));
    ["password", "email", "phone"].forEach(x => {
      const panel = $(`#uc-panel-${x}`, body);
      if (panel) panel.hidden = x !== k;
    });
  };
  body.querySelectorAll("#uc-tabs button").forEach(b => { b.onclick = () => setKind(b.dataset.ucTab); });

  // 密码页：强度、生成器、原密码显隐
  const pwIn = $("#uc-new-pw", body);
  const pwBar = $("#uc-pw-bar", body);
  pwIn.oninput = () => {
    const s = localEvaluateScore(pwIn.value);
    pwBar.className = "strength-bar" + (s ? " s" + s : "");
  };
  mountInlinePwGen(body, "ucg", "uc-gen-box", "uc-toggle-gen", pwIn, false);
  const eyeBtn = $("#uc-pw-eye", body);
  if (eyeBtn) {
    let shown = false;
    eyeBtn.onclick = () => {
      shown = !shown;
      $("#uc-old-pw", body).textContent = shown ? oldPw : "••••••••••••";
      eyeBtn.innerHTML = shown ? ICONS.eyeOff : ICONS.eye;
    };
  }

  // 邮箱/手机页：旧项选空时禁止勾选「存入历史」
  ["email", "phone"].forEach(k => {
    const sel = $(`#uc-${k}-old`, body);
    const cb = $(`#uc-${k}-save-hist`, body);
    if (sel && cb) {
      const sync = () => {
        const hasOld = !!sel.value;
        if (hasOld && cb.disabled) cb.checked = true;
        cb.disabled = !hasOld;
        if (!hasOld) cb.checked = false;
      };
      sel.onchange = sync;
      sync();
    }
    body.querySelectorAll(`[data-uc-pick="${k}"]`).forEach(btn => {
      btn.onclick = () => {
        const inp = $(`#uc-${k}-new`, body);
        inp.value = btn.dataset.ucVal;
        inp.focus();
      };
    });
  });
}

function openIdentityModal(id) {
  const i = id ? (state.idx.identById.get(id) || { kind: "email", value: "", label: "", ownership: "self", owner_note: "", note: "" }) : { kind: "email", value: "", label: "", ownership: "self", owner_note: "", note: "" };
  openModal(id ? "编辑邮箱 / 手机号" : "新增邮箱 / 手机号", `
    <div class="form-grid-2">
      <div class="field"><label>类型</label>
        <select id="f-kind">
          <option value="email" ${i.kind === "email" ? "selected" : ""}>邮箱</option>
          <option value="phone" ${i.kind === "phone" ? "selected" : ""}>手机号</option>
          <option value="other" ${i.kind === "other" ? "selected" : ""}>其他</option>
        </select>
      </div>
      <div class="field"><label>归属</label>
        <select id="f-ownership">
          <option value="self" ${i.ownership === "self" ? "selected" : ""}>我自己的</option>
          <option value="other" ${i.ownership === "other" ? "selected" : ""}>别人的</option>
        </select>
      </div>
    </div>
    <div class="field"><label>邮箱地址 / 手机号 *</label><input id="f-value" class="mono" value="${escapeAttr(i.value)}" placeholder="xxx@163.com 或 13800138000"></div>
    <div class="form-grid-2">
      <div class="field"><label>显示名（≤6 字可在图谱简写）</label><input id="f-label" value="${escapeAttr(i.label || "")}" placeholder="网易主邮箱 / 手机1"></div>
      <div class="field"><label>是谁的（别人的号才填）</label><input id="f-owner-note" value="${escapeAttr(i.owner_note || "")}" placeholder="家人 / 同事"></div>
    </div>
    <div class="field"><label>备注</label><textarea id="f-note" placeholder="可选">${escapeHtml(i.note || "")}</textarea></div>
  `, async () => {
    const value = $("#f-value").value.trim();
    if (!value) return toast("邮箱或号码不能为空", "warn");
    const r = await api("/api/identity", {
      id: id || undefined,
      kind: $("#f-kind").value,
      value,
      label: $("#f-label").value.trim(),
      ownership: $("#f-ownership").value,
      owner_note: $("#f-owner-note").value.trim(),
      note: $("#f-note").value.trim(),
    });
    if (r.error) return toast(r.error, "error");
    closeModal();
    state.sel = { type: "identity", id: r.id };
    toast(id ? "身份已更新" : "身份已添加", "success");
    await loadData();
    broadcastSync("reload");
  });
}

function openGeneratorModal() {
  openModal("高强度密码生成器", `
    <div class="gen-preview">
      <div id="gen-out" class="pw-colored" style="font-size:16px">生成中…</div>
      <div style="display:flex;gap:4px">
        <button type="button" class="sm" id="gen-reroll">换一个</button>
        <button type="button" class="sm primary" id="gen-copy">复制</button>
      </div>
    </div>
    <div class="field">
      <label><span>长度 / 复杂度</span><span id="gen-meta" class="muted small"></span></label>
      <div class="row">
        <span class="mono" id="gen-len-num" style="min-width:28px">16</span>
        <input type="range" id="gen-len" min="8" max="64" value="16" style="padding:0">
      </div>
    </div>
    <div class="check-row">
      <label><input type="radio" name="gen-mode" value="random" checked> 随机高熵字符</label>
      <label><input type="radio" name="gen-mode" value="segments"> 易读分段口令</label>
    </div>
    <div class="check-row">
      <label><input type="checkbox" id="gen-upper" checked> 大写 A-Z</label>
      <label><input type="checkbox" id="gen-lower" checked> 小写 a-z</label>
      <label><input type="checkbox" id="gen-digits" checked> 数字 0-9</label>
      <label><input type="checkbox" id="gen-sym" checked> 符号 !@#$</label>
      <label><input type="checkbox" id="gen-amb" checked> 排除易混淆 0O1lI</label>
    </div>
  `, null, { hideSave: true });

  const body = $("#modal-body");
  let latestPw = "";
  const roll = async () => {
    const mode = body.querySelector('input[name="gen-mode"]:checked').value;
    const len = Number($("#gen-len", body).value);
    $("#gen-len-num", body).textContent = len;
    const r = await api("/api/generate_password", {
      length: len,
      upper: $("#gen-upper", body).checked,
      lower: $("#gen-lower", body).checked,
      digits: $("#gen-digits", body).checked,
      symbols: $("#gen-sym", body).checked,
      exclude_ambiguous: $("#gen-amb", body).checked,
      mode,
    });
    latestPw = r.password || "";
    $("#gen-out", body).innerHTML = renderColoredPassword(latestPw);
    const ev = r.eval || {};
    $("#gen-meta", body).textContent = `约 ${ev.entropy || 0} bits 熵`;
  };

  body.querySelectorAll("input").forEach(inp => inp.addEventListener("input", roll));
  $("#gen-reroll", body).onclick = roll;
  $("#gen-copy", body).onclick = () => { if (latestPw) copyText(latestPw, "生成的密码", true, { autoClear: false }); };
  roll();
}

function paintEnvState(st) {
  const el = $("#s-env-state");
  if (!el) return;
  if (st.env_changed) {
    el.innerHTML = `<span class="badge danger">环境已变化</span> 简易密码已失效，请用主密码解锁后重设`;
  } else if (st.quick_env_bound) {
    el.innerHTML = `<span class="badge success">已绑定本机</span> 采集到 ${st.env_factors || 0} 项硬件因子，换硬件或重装系统后简易密码自动作废`;
  } else {
    el.innerHTML = `<span class="badge">未绑定</span> 旧库格式，简易密码可单独解开；重设一次即自动绑定`;
  }
}

function quickStrengthInfo(pw) {
  if (!pw) return { text: "", level: "" };
  const len = pw.length;
  let space;
  if (/^\d+$/.test(pw)) space = Math.pow(10, len);
  else if (/^[a-z]+$/.test(pw)) space = Math.pow(26, len);
  else if (/^[a-zA-Z]+$/.test(pw)) space = Math.pow(52, len);
  else if (/^[a-zA-Z0-9]+$/.test(pw)) space = Math.pow(62, len);
  else space = Math.pow(85, len);
  const perSec = 11; // 实测本机单核每秒约 11 次 scrypt
  const secs = space / perSec;
  let human;
  if (secs < 60) human = `${Math.max(1, Math.round(secs))} 秒`;
  else if (secs < 3600) human = `${Math.round(secs / 60)} 分钟`;
  else if (secs < 86400) human = `${(secs / 3600).toFixed(1)} 小时`;
  else if (secs < 86400 * 365) human = `${Math.round(secs / 86400)} 天`;
  else if (secs < 86400 * 365 * 1000) human = `${Math.round(secs / 86400 / 365)} 年`;
  else human = "几百年以上";
  const level = secs < 86400 ? "danger" : (secs < 86400 * 365 ? "warning" : "ok");
  const warn = secs < 86400 ? "，上显卡更快" : "";
  return { text: `单核算穿约 ${human}（8 核快 8 倍${warn}）`, level };
}

function formatSyncTime(iso) {
  if (!iso) return "未记录";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  const p = n => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

function formatSyncSide(info, label) {
  if (!info) return `${label}：暂无备份`;
  if (info.rev === undefined) return `${label}：存在文件（${Math.round((info.file_size || 0) / 1024)} KB）`;
  return `${label}：v${info.rev} · ${formatSyncTime(info.updated_at)} · ${info.accounts} 账号 / ${info.identities} 身份`;
}

function openCloudPasswordPrompt(onSubmit) {
  openModal("输入云端备份主密码", `
    <p class="muted small" style="margin:0 0 10px">云端这份备份使用了与当前库不同的主密码，请输入云端备份当时的主密码以验证并恢复。</p>
    <div class="field"><label>云端备份主密码</label><input id="sync-cloud-pw" type="password" placeholder="输入主密码" autocomplete="new-password"></div>
  `, () => {
    const pw = ($("#sync-cloud-pw") || {}).value || "";
    if (!pw) return toast("请输入主密码", "warn");
    closeModal();
    onSubmit(pw);
  }, { saveText: "验证并恢复" });
  setTimeout(() => { const el = $("#sync-cloud-pw"); if (el) el.focus(); }, 40);
}

// 毫秒时间戳 → MM-DD-YY（旧备份比对钥匙代次用，取本地时区）
function fmtMsDate(ms) {
  const n = Number(ms || 0);
  if (!n) return "未记录";
  const d = new Date(n);
  const p = x => String(x).padStart(2, "0");
  return `${p(d.getMonth() + 1)}-${p(d.getDate())}-${String(d.getFullYear()).slice(2)}`;
}

/* ---------------- 设置页：新版救援密钥（v2）登记清单 ---------------- */
// 备注名进文件名：用户手上有好几把 .key 时，靠文件名就能对上是哪个存放点。
// 只替换 Windows 不允许出现在文件名里的字符，中文原样保留。
function kfFileName(label) {
  const safe = String(label || "").trim().replace(/[\\/:*?"<>|\r\n\t]+/g, "-").slice(0, 32);
  return `密码本-rescue-${safe || "unnamed"}.key`;
}

function kfLabelText(label) {
  const s = String(label || "").trim();
  return s || "未命名";
}

// 「只剩一把还能用的旧版 v1」：改主密码会让它失效，而这种库没有任何新版密钥兜底，
// 所以改密前、列表顶部都要单独提醒（kf_count == 0 等价于 entries 为空）。
function kfV1OnlyActive(kfl) {
  const v1 = (kfl && kfl.v1) || {};
  const entries = (kfl && Array.isArray(kfl.entries)) ? kfl.entries : [];
  return !!v1.present && !v1.stale && entries.length === 0;
}

// 改密失败后退回设置页时，把用户刚填的几个字段回填：否则输错一次当前主密码就得从头再敲一遍
function restoreMasterForm(v) {
  const b = $("#modal-body");
  if (!b || !v) return;
  const set = (sel, val) => { const el = $(sel, b); if (el) el.value = val || ""; };
  set("#s-old", v.old);
  set("#s-new", v.nw);
  set("#s-new2", v.nw2);
  set("#s-quick", v.quick);
  set("#s-hint-text", v.hint);
  // 输入方式也一并回填：否则重开后默认「一个完整密码」，再确认一次就会把助记词方式静默改掉
  if (v.mode) {
    const sw = $("#s-pw-mode", b);
    if (sw) {
      sw.querySelectorAll("button").forEach(x => x.classList.toggle("on", x.dataset.mode === v.mode));
      const row = $("#s-pw-groups-row", b);
      if (row) row.hidden = v.mode !== "words";
    }
  }
  if (v.groups) {
    const g = $("#s-pw-groups", b);
    if (g) g.value = v.groups;
  }
  // 助记词模式下把 N 组原样回填：这部分内容最多，重新敲最痛
  if (v.mode) applySettingsPwMode(v.mode, b);
  if (v.words && Array.isArray(v.words.a) && v.words.a.length) {
    renderSettingsWords(v.words.a.length, b);
    const rows = [...b.querySelectorAll("#s-word-rows .word-row")];
    rows.forEach((row, i) => {
      const a = row.querySelector(".word-a");
      const bb = row.querySelector(".word-b");
      if (a) a.value = v.words.a[i] || "";
      if (bb) bb.value = (v.words.b && v.words.b[i]) || "";
    });
    updSettingsWordsNotice(b);
  }
}

/* 设置页：按「几组助记词」设新主密码 */
// 分组只是把 N 组直接拼成一个字符串（与登录页、建库页的 join("") 一致），
// 所以界面做的是「N 行输入 → 拼成 new」，后端仍只收一个字符串，不需要改接口。
function collectSettingsWords(sel) {
  return collectWordRows("#s-word-rows", sel);
}

function renderSettingsWords(count, scope, preserve) {
  const s = scope || $("#modal-body");
  renderWordRows({
    wrap: $("#s-word-rows", s),
    count,
    preserve,
    onInput: () => updSettingsWordsNotice(s),
  });
  updSettingsWordsNotice(s);
}

function updSettingsWordsNotice(scope) {
  const s = scope || $("#modal-body");
  const el = $("#s-words-notice", s);
  if (!el) return;
  const sw = $("#s-pw-mode", s);
  const onBtn = sw ? sw.querySelector("button.on") : null;
  const words = !!onBtn && onBtn.dataset.mode === "words";
  const n = collectSettingsWords(".word-a").length || 4;
  // 已经真填了新密码，就不存在「只切方式不改密码」的风险，留着这句反而像在质疑用户
  const typed = collectSettingsWords(".word-a").some(Boolean) || collectSettingsWords(".word-b").some(Boolean);
  el.hidden = !words || typed;
  if (!el.hidden) {
    el.textContent = `只切输入方式不改密码时，下次登录要按 ${n} 组输入同一个密码，拼起来必须与原来一字不差。建议同时设一个新密码。`;
  }
}

function applySettingsPwMode(mode, scope) {
  const s = scope || $("#modal-body");
  if (!s) return;
  const words = mode === "words";
  const singleBox = $("#s-new-single", s);
  if (singleBox) singleBox.hidden = words;
  const wordsBox = $("#s-new-words", s);
  if (wordsBox) wordsBox.hidden = !words;
  // 「当前主密码」那行小字只在按组输入时出现：单行输入时提「不加空格」只会让人困惑
  const oldTip = $("#s-old-words-tip", s);
  if (oldTip) oldTip.hidden = !words;
  if (words) {
    const g = Number((($("#s-pw-groups", s) || {}).value) || 4);
    const rows = $("#s-word-rows", s);
    if (rows && !rows.children.length) renderSettingsWords(g, s);
  }
  updSettingsWordsNotice(s);
}

// 拉一次清单并重绘：标题计数、满额禁用、逐行「备注名 + 日期 + 移除」、旧版 v1 单独一行。
async function loadKfSection(body) {
  const listEl = $("#s-kf-list", body);
  if (!listEl) return;
  const r = await api("/api/kf_list", {});
  if (!body.isConnected) return;
  if (r.error) {
    listEl.innerHTML = `<p class="muted small">${escapeHtml(r.error)}</p>`;
    return;
  }
  const entries = Array.isArray(r.entries) ? r.entries : [];
  const max = Number(r.max || 5);
  const titleEl = $("#s-kf-list-title", body);
  if (titleEl) titleEl.textContent = `已登记的救援密钥（${entries.length} / ${max}）`;
  const full = entries.length >= max;
  const newBtn = $("#s-kf-new", body);
  if (newBtn) newBtn.disabled = full;
  const limitTip = $("#s-kf-limit", body);
  if (limitTip) limitTip.hidden = !full;

  if (!entries.length) {
    listEl.innerHTML = `<p class="kf-empty">还没有登记任何救援密钥。新建一把放进 U 盘，忘了主密码时靠它开库。</p>`;
  } else {
    listEl.innerHTML = entries.map(e => `
      <div class="kf-item">
        <span class="kf-name" title="${escapeAttr(kfLabelText(e.label))}">${escapeHtml(kfLabelText(e.label))}</span>
        <span class="kf-date">生成于 ${fmtMsDate(e.created_at)}</span>
        <button type="button" class="sm" data-kf-del="${escapeAttr(e.pub)}">移除</button>
      </div>
    `).join("");
    listEl.querySelectorAll("[data-kf-del]").forEach(btn => {
      btn.onclick = () => {
        const entry = entries.find(e => e.pub === btn.dataset.kfDel);
        if (entry) openKfDeleteModal(entry, entries, max);
      };
    });
  }

  // 旧版 v1 只有一份，且没有文件本体可重封，所以只提示「下次改主密码就失效」，不给重命名之类的假操作
  const v1 = r.v1 || {};
  const v1Wrap = $("#s-kf-v1", body);
  if (v1Wrap) {
    v1Wrap.hidden = !v1.present;
    if (v1.present) {
      const meta = $("#s-kf-v1-meta", body);
      if (meta) {
        // stale = 当前库的主钥匙已换过代：这份旧文件其实已经开不了当前库，文案不能只说「下次改主密码后失效」
        const when = v1.created_at ? `登记于 ${fmtMsDate(v1.created_at)}。` : "";
        meta.textContent = v1.stale
          ? `${when}当前库的主钥匙已经换过代，它只能打开换钥匙之前的旧备份。`
          : when;
      }
    }
  }

  // 顶部引导横幅：只在「一把新版都没有」时提醒旧版 v1 的处境；已经登记了新版就不重复劝
  const banner = $("#s-kf-banner", body);
  if (banner) {
    let tone = "";
    let text = "";
    if (!entries.length && v1.present && !v1.stale) {
      tone = "warn";
      text = "你正在使用旧版救援密钥，下次改主密码后将失效。建议插入 U 盘生成新版（改密自动保持有效）。";
    } else if (!entries.length && v1.present && v1.stale) {
      tone = "danger";
      text = "当前没有有效的救援密钥，旧版密钥仅可用于历史备份。";
    }
    banner.hidden = !text;
    banner.className = "kf-banner" + (tone ? " " + tone : "");
    banner.textContent = text;
  }
}

// 生成：填备注名 + 主密码，成功后单独弹一屏展示文件内容
function openKfCreateModal() {
  openModal("新建救援密钥", `
    <p class="muted small" style="margin:0 0 10px;line-height:1.6">生成只认主密码，不认简易密码：救援密钥等于给库开一道永久后门，被瞄到的 4 位 PIN 换不来这把后门。</p>
    <div class="field">
      <label>备注名（建议写存放位置）</label>
      <input id="kfnew-label" maxlength="40" placeholder="如 书房抽屉 U 盘" autocomplete="off">
    </div>
    <div class="field">
      <label>主密码</label>
      <input id="kfnew-pw" type="password" placeholder="主密码" autocomplete="off">
    </div>
    <div id="kfnew-err" class="err"></div>
  `, async () => {
    const errEl = $("#kfnew-err");
    const label = (($("#kfnew-label") || {}).value || "").trim();
    const pw = (($("#kfnew-pw") || {}).value || "");
    if (!pw.trim()) { if (errEl) errEl.textContent = "请输入主密码"; return; }
    if (errEl) errEl.textContent = "正在生成…";
    const r = await api("/api/kf_create", { password: pw, label });
    if (r.error) {
      if (errEl) errEl.textContent = r.error;
      return;
    }
    // 刷新状态：锁定页的「用密钥文件解锁」入口靠 has_keyfile / kf_count 判断，不刷新就会少露一个入口
    state.status = await api("/api/status");
    // 顺手取一次清单：第一把 v2 生成后旧版 v1 记录可以就地清掉，结果屏给个轻量选项
    let v1Info = null;
    try {
      const kfl = await api("/api/kf_list", {});
      v1Info = kfl.v1 || null;
    } catch (e) { v1Info = null; }
    openKfResultModal(r, pw, v1Info);
  }, { saveText: "生成", cancelText: "取消", onCancel: () => openSettingsModal("key") });
  const inp = $("#kfnew-pw");
  if (inp) {
    inp.onkeydown = e => {
      if (e.key === "Enter") {
        e.preventDefault();
        const btn = $("#modal-save");
        if (btn) btn.click();
      }
    };
    setTimeout(() => inp.focus(), 40);
  }
}

// 结果屏：内容只在这时展示一次，关掉窗口就得靠用户自己存好了
// password 只在「顺手清理旧版记录」时用（keyfile_disable 需主密码），不在界面上回显
function openKfResultModal(r, password, v1Info) {
  const fname = kfFileName(r.label);
  // 只有生成第一把、且库里还留着旧版 v1 记录时才提供清理选项：已经有多把新版时就没必要再劝
  const offerV1Clear = Number(r.count || 1) <= 1 && !!(v1Info && v1Info.present) && !!password;
  openModal("救援密钥已生成", `
    <p class="muted small" style="margin:0 0 10px;line-height:1.6">这是「${escapeHtml(kfLabelText(r.label))}」的密钥文件内容，现在共登记 ${r.count || 1} / ${r.max || 5} 把。把它存进 U 盘，或复制到别的机器上保存。</p>
    <textarea id="kfres-text" class="kf-content" rows="5" readonly>${escapeHtml(r.content)}</textarea>
    <div style="display:flex;gap:8px;flex-wrap:wrap">
      <button type="button" class="sm primary" id="kfres-save">保存为 .key 文件</button>
      <button type="button" class="sm" id="kfres-copy">复制内容</button>
    </div>
    <p class="muted small" style="line-height:1.6">救援密钥拥有与主密码同等的解锁权限，请像保管备用钥匙一样存放。存好后建议删掉本机副本。</p>
    ${offerV1Clear ? `<div class="kf-v1-cleanup">
      <p class="muted small" style="margin:0">是否清理旧版密钥记录？（不影响用旧文件打开历史备份）</p>
      <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
        <button type="button" class="sm" id="kfres-v1-clear">清理旧版密钥记录</button>
        <span class="muted small" id="kfres-v1-state"></span>
      </div>
    </div>` : ""}
  `, null, { hideSave: true, cancelText: "关闭", onCancel: () => openSettingsModal("key") });
  const saveBtn = $("#kfres-save");
  if (saveBtn) {
    saveBtn.onclick = async () => {
      // 系统保存窗必须在点击手势里先弹（前面不能有 await），不支持时退回普通下载
      const pick = await pickSaveTarget(fname, "key");
      if (pick.canceled) return;
      await finishPickedSave(pick, fname, r.content, "text/plain",
        name => `密钥已保存：${name}，请存入 U 盘并删掉本机副本`,
        `密钥文件已保存（${fname}）`, 3500);
    };
  }
  const copyBtn = $("#kfres-copy");
  if (copyBtn) copyBtn.onclick = () => copyText(r.content, "救援密钥内容", true);
  const v1Btn = $("#kfres-v1-clear");
  if (v1Btn) {
    // 清理旧版记录只用已验过的主密码，不再弹第二次输入：用户刚在这一轮填过
    v1Btn.onclick = async () => {
      const stateEl = $("#kfres-v1-state");
      v1Btn.disabled = true;
      if (stateEl) stateEl.textContent = "正在清理…";
      const rr = await api("/api/keyfile_disable", { password });
      if (rr.error) {
        v1Btn.disabled = false;
        if (stateEl) stateEl.textContent = rr.error;
        return;
      }
      state.status = await api("/api/status");
      v1Btn.hidden = true;
      if (stateEl) stateEl.textContent = "已清理，旧版文件仍可打开清理前的历史备份";
      toast("已清理旧版密钥记录", "info");
      // 清掉一把还能开库的旧密钥会顺带换钥匙，快捷密码也随之失效
      if (rr.quick_disabled) toast("快捷密码已重置，请到「安全」里重新设置", "warn", 6000);
    };
  }
}

// 移除：正文写清「移除后这份文件开不了当前库」，末尾再提醒旧备份仍可能被它打开
function openKfDeleteModal(entry, entries, max) {
  // 删到 0 把等于把库变成「只剩主密码一条路」，这种情况必须让用户显式勾一次
  const lastOne = entries.length <= 1;
  openModal("移除救援密钥", `
    <div class="field">
      <label>要移除的密钥</label>
      <p class="muted small" style="margin:0">备注名：<b>${escapeHtml(kfLabelText(entry.label))}</b>　生成日期：${fmtMsDate(entry.created_at)}</p>
    </div>
    <p class="muted small" style="line-height:1.6">移除后，这份密钥文件将无法打开当前密码库及之后的新备份。</p>
    <p class="muted small" style="line-height:1.6">移除会顺便换一次库的钥匙（防止丢失的密钥配旧备份倒开现在的库），所以下次和手机同步时会弹一次「两端主密码不在同一代」，选保留电脑这一端即可。</p>
    <p class="muted small" style="line-height:1.6">移除前已经存放在别处的历史备份文件，仍可能被这份旧密钥打开。如果该 U 盘已丢失或怀疑泄露，请尽快清理旧备份，并更换库内重要账号的密码。</p>
    <p class="muted small" style="line-height:1.6">若开启了快捷密码，移除后需要重新设置。</p>
    ${lastOne ? `<label class="check-row" style="align-items:flex-start"><input type="checkbox" id="kfrm-last"><span>移除后本库将没有任何有效救援密钥</span></label>` : ""}
    <div class="field">
      <label>主密码（移除只认主密码）</label>
      <input id="kfrm-pw" type="password" placeholder="主密码" autocomplete="off">
    </div>
    <div id="kfrm-err" class="err"></div>
  `, async () => {
    const errEl = $("#kfrm-err");
    const lastChk = $("#kfrm-last");
    if (lastChk && !lastChk.checked) {
      if (errEl) errEl.textContent = "请先勾选确认：移除后本库将没有任何有效救援密钥";
      return;
    }
    const pw = (($("#kfrm-pw") || {}).value || "");
    if (!pw.trim()) { if (errEl) errEl.textContent = "请输入主密码"; return; }
    if (errEl) errEl.textContent = "正在移除并重加密全部密码…";
    const r = await api("/api/kf_delete", { password: pw, pub: entry.pub });
    if (r.error) {
      if (errEl) errEl.textContent = r.error;
      return;
    }
    state.status = await api("/api/status");
    // v1 没拿到文件本体无法重封，换盐后它只对旧备份有效，必须当场说清
    if (r.v1_stale) toast("你还有一把旧版密钥文件，本次操作后它只对旧备份有效", "warn", 6500);
    if (r.quick_disabled) {
      closeModal();  // onCancel 会把设置页的「救援密钥」页开回来，清单重新拉一遍
      toast("快捷密码已重置，请到「安全」里重新设置", "warn", 6000);
      return;
    }
    closeModal();  // 关闭时 onCancel 会把设置页开回来，清单重新拉一遍
    toast(`已移除「${kfLabelText(entry.label)}」，重加密 ${r.reencrypted || 0} 条密码`, "success", 3800);
  }, { saveText: "移除", dangerSave: true, cancelText: "取消", onCancel: () => openSettingsModal("key") });
  const inp = $("#kfrm-pw");
  if (inp) setTimeout(() => inp.focus(), 40);
}

// 旧版 v1 记录：清除后本库不再认这份文件，只对清除前的旧备份有效
function openKfV1ClearModal() {
  openModal("清除旧版密钥记录", `
    <p class="muted small" style="margin:0 0 10px;line-height:1.6">清除后，这份旧版密钥文件不再被本库承认，只能用来打开清除之前的旧备份。请先确认新版救援密钥已经登记并放进 U 盘。</p>
    <div class="field">
      <label>主密码</label>
      <input id="kfv1-pw" type="password" placeholder="主密码" autocomplete="off">
    </div>
    <div id="kfv1-err" class="err"></div>
  `, async () => {
    const errEl = $("#kfv1-err");
    const pw = (($("#kfv1-pw") || {}).value || "");
    if (!pw.trim()) { if (errEl) errEl.textContent = "请输入主密码"; return; }
    const r = await api("/api/keyfile_disable", { password: pw });
    if (r.error) {
      if (errEl) errEl.textContent = r.error;
      return;
    }
    state.status = await api("/api/status");
    closeModal();
    toast("已清除旧版密钥记录", "info");
    if (r.quick_disabled) toast("快捷密码已重置，请到「安全」里重新设置", "warn", 6000);
  }, { saveText: "清除", dangerSave: true, cancelText: "取消", onCancel: () => openSettingsModal("key") });
  const inp = $("#kfv1-pw");
  if (inp) setTimeout(() => inp.focus(), 40);
}

/* 用救援密钥重设主密码：忘了主密码时唯一还能走的改密通道 */
// 用 .key 进来的人多半已经忘了主密码，而设置里所有改密入口都要「原主密码」，等于把路堵死。
// 后端 reset_by_keyfile 只认密钥文件本体，所以单独开这条入口，并在主界面顶部常驻提醒。
let _unlockBannerDismissed = false;

function syncUnlockBanner() {
  const el = $("#unlock-banner");
  if (!el) return;
  // 只看 status.unlock_mode：重设成功、或改回用密码解锁后它会变回 master/quick，提示自然消失
  el.hidden = !(state.status && state.status.unlock_mode === "keyfile") || _unlockBannerDismissed;
}

function openResetByKeyfileModal(fromSettings) {
  openModal("用救援密钥重设主密码", `
    <p class="muted small" style="margin:0 0 10px;line-height:1.6">重置后，已登记的救援密钥仍然有效；旧版密钥文件会变成只对旧备份有效。</p>
    <div class="field">
      <label>救援密钥文件</label>
      <input type="file" id="rbk-file" accept=".key,.txt" style="padding:6px">
      <textarea id="rbk-text" rows="3" placeholder="或直接粘贴密钥内容（新版以 pwlink-kf-v2: 开头，旧版是一长串 Base64）" spellcheck="false" autocomplete="off"></textarea>
    </div>
    <div class="field"><label>新主密码（至少 8 位）</label><input id="rbk-master" type="password" placeholder="至少 8 位" autocomplete="new-password"></div>
    <div class="field"><label>再输一遍新主密码</label><input id="rbk-master2" type="password" placeholder="再输一遍" autocomplete="new-password"></div>
    <div class="field"><label>新简易密码（至少 4 位）</label><input id="rbk-quick" type="password" placeholder="至少 4 位，日常解锁用" autocomplete="new-password"></div>
    <div id="rbk-err" class="err"></div>
  `, async () => {
    const errEl = $("#rbk-err");
    // 选文件和粘贴二选一，粘贴优先：用户可能先选了文件又改成粘贴另一份
    let data = (($("#rbk-text") || {}).value || "").trim();
    if (!data) {
      const f = ($("#rbk-file") || {}).files;
      if (f && f[0]) data = (await f[0].text()).trim();
    }
    const m1 = ($("#rbk-master") || {}).value || "";
    const m2 = ($("#rbk-master2") || {}).value || "";
    const q = ($("#rbk-quick") || {}).value || "";
    if (!data) { if (errEl) errEl.textContent = "先选择或粘贴救援密钥内容"; return; }
    if (m1.length < 8) { if (errEl) errEl.textContent = "新主密码至少 8 位"; return; }
    if (m1 !== m2) { if (errEl) errEl.textContent = "两次新主密码不一致"; return; }
    if (q.length < 4) { if (errEl) errEl.textContent = "新简易密码至少 4 位"; return; }
    // 重设是全库重加密，密码多时会有几秒，先把提示摆出来
    if (errEl) errEl.textContent = "正在重新加密全部密码…";
    const r = await api("/api/reset_by_keyfile", { data, new_master: m1, new_quick: q });
    if (r.error) {
      // 410 v1_keyfile_retired、401 密钥不对、密钥未登记这类错误都要原文展示，
      // 吞成一句「重设失败」用户根本判断不出该换文件还是该重新生成
      if (errEl) errEl.textContent = r.error;
      return;
    }
    // 会话密钥换了：内存里的 status（unlock_mode / has_quick）全部过期，必须重拉一次
    state.status = await api("/api/status");
    _modalCancelCb = null;  // 成功后回主界面，不把设置页又弹回来
    closeModal();
    syncUnlockBanner();
    toast("主密码已重设", "success", 3600);
    if (r.quick_disabled) toast("简易密码没能一起设置，请到设置里重设", "warn", 5200);
  }, {
    saveText: "重设主密码",
    dangerSave: true,
    cancelText: "取消",
    onCancel: fromSettings ? () => openSettingsModal("sec") : null,
  });
  const first = $("#rbk-master");
  if (first) setTimeout(() => first.focus(), 40);
}

$("#unlock-banner-close").onclick = () => {
  // 只关本次会话：重锁再解锁会重新出现，避免用户忘掉主密码没验证这件事
  _unlockBannerDismissed = true;
  syncUnlockBanner();
};
$("#unlock-banner-reset").onclick = () => openResetByKeyfileModal(false);

function openSettingsModal(initialTab = "sec") {
  if (typeof initialTab !== "string") initialTab = "sec";
  const st = state.status || {};
  const autoLock = st.auto_lock_minutes ?? 15;

  openModal("设置与数据中心", `
    <div class="settings-layout">
      <nav class="settings-nav" id="set-tabs">
        <button type="button" data-tab="sec" class="${initialTab === "sec" ? "on" : ""}">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>
          <span>安全与锁屏</span>
        </button>
        <button type="button" data-tab="sync" class="${initialTab === "sync" ? "on" : ""}">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="23 4 23 10 17 10"/><polyline points="1 20 1 14 7 14"/><path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"/></svg>
          <span>设备同步</span>
        </button>
        <button type="button" data-tab="backup" class="${initialTab === "backup" ? "on" : ""}">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M19 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11l5 5v11a2 2 0 0 1-2 2z"/><polyline points="17 21 17 13 7 13 7 21"/><polyline points="7 3 7 8 15 8"/></svg>
          <span>备份与回收站</span>
        </button>
        <button type="button" data-tab="import" class="${initialTab === "import" ? "on" : ""}">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>
          <span>导入与迁移</span>
        </button>
        <button type="button" data-tab="key" class="${initialTab === "key" ? "on" : ""}">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 2l-2 2m-7.61 7.61a5.5 5.5 0 1 1-7.778 7.778 5.5 5.5 0 0 1 7.777-7.777zm0 0L15.5 7.5m0 0l3 3L22 7l-3-3m-3.5 3.5L19 4"/></svg>
          <span>U 盘救援密钥</span>
        </button>
        <button type="button" data-tab="about" class="${initialTab === "about" ? "on" : ""}">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="10"/><line x1="12" y1="16" x2="12" y2="12"/><line x1="12" y1="8" x2="12.01" y2="8"/></svg>
          <span>关于与更新</span>
        </button>
      </nav>

      <div class="settings-content">
        <div id="tab-sec" class="gate-section settings-pane" ${initialTab === "sec" ? "" : "hidden"}>
          <div class="settings-card">
            <div class="settings-card-title">基本偏好与防窥策略</div>
            <div class="form-grid-2">
              <div class="field"><label>密码本名称</label><input id="s-name" value="${escapeAttr(st.name || "密码本")}"></div>
              <div class="field"><label>空闲自动锁屏</label>
                <select id="s-autolock">
                  <option value="5" ${autoLock === 5 ? "selected" : ""}>5 分钟无操作</option>
                  <option value="15" ${autoLock === 15 ? "selected" : ""}>15 分钟无操作</option>
                  <option value="30" ${autoLock === 30 ? "selected" : ""}>30 分钟无操作</option>
                  <option value="60" ${autoLock === 60 ? "selected" : ""}>60 分钟无操作</option>
                  <option value="0" ${autoLock === 0 ? "selected" : ""}>不自动锁定</option>
                </select>
              </div>
            </div>
            <div class="field">
              <label>简易密码与本机绑定</label>
              <div class="env-row">
                <span id="s-env-state" class="muted small">检查中…</span>
                <button type="button" class="sm" id="s-env-help">这是什么</button>
              </div>
            </div>
            <div class="field">
              <label>每次开机需主密码</label>
              <label class="check-row" style="gap:8px">
                <input type="checkbox" id="s-bootlock" ${st.boot_lock ? "checked" : ""}>
                <span class="muted small">开机后先用主密码解锁一次，之后本次开机内可用简易密码</span>
              </label>
            </div>
            <div class="field">
              <label>全局隐私防护设置</label>
              <div class="priv-pref-box">
                <label class="check-row" style="gap:8px">
                  <input type="checkbox" id="s-blurguard" ${isBlurGuardEnabled() ? "checked" : ""}>
                  <span class="muted small">切到其他软件、截屏或投屏失焦时自动模糊遮挡整个窗口</span>
                </label>
                <label class="check-row" style="gap:8px">
                  <input type="checkbox" id="s-mask-default" ${state.privacyDefaultOn ? "checked" : ""}>
                  <span class="muted small">每次解锁打开软件时默认开启主视图毛玻璃遮罩</span>
                </label>
                <div class="priv-pref-title">毛玻璃遮蔽范围（平台名与分类默认不遮蔽，按需勾选）</div>
                <div class="priv-field-checks">
                  ${MASK_FIELD_DEFS.map(d => `
                    <label title="${escapeAttr(d.tip)}">
                      <input type="checkbox" data-s-mask-field="${d.key}" ${state.maskFields[d.key] ? "checked" : ""}>
                      <span>${escapeHtml(d.label)}</span>
                    </label>
                  `).join("")}
                </div>
              </div>
            </div>
            <div style="display:flex;justify-content:flex-end">
              <button type="button" class="sm primary" id="s-save-pref">保存偏好设置</button>
            </div>
          </div>

          <div class="settings-card">
            <div class="settings-card-title">修改主密码与日常简易密码</div>
            <div class="field">
              <label>当前主密码（修改密码或提示位需验证）</label>
              <input id="s-old" type="password" placeholder="原主密码" autocomplete="new-password">
              <p class="muted small" id="s-old-words-tip" hidden>按组成的那串词连续输入即可（不加空格）</p>
            </div>
            <div class="form-grid-2" id="s-new-single">
              <div class="field"><label>新主密码（留空表示不改）</label><input id="s-new" type="password" placeholder="至少 8 位" autocomplete="new-password"></div>
              <div class="field"><label>确认新主密码</label><input id="s-new2" type="password" placeholder="再输一遍" autocomplete="new-password"></div>
            </div>
            <div class="field" id="s-new-words" hidden>
              <label>新主密码（几组助记词拼成，全空表示不改）</label>
              <div class="word-rows" id="s-word-rows"></div>
              <p class="muted small">每行两格：左边填这一组，右边再输一遍核对；各组按顺序直接连起来就是主密码。</p>
            </div>
            <div class="field"><label>简易密码（改它会重新绑定到当前环境）</label><input id="s-quick" type="password" placeholder="当前或新的简易密码" autocomplete="new-password"><div id="s-quick-hint" class="quick-hint"></div></div>
            <div class="field"><label>提示词（登录页公开显示）</label><input id="s-hint-text" maxlength="200" value="${escapeAttr(st.hint_text || "")}" placeholder="线索，不是密码本身，支持符号和表情"></div>
            <div class="field">
              <label>主密码输入方式</label>
              <div class="mode-switch" id="s-pw-mode">
                <button type="button" data-mode="single" class="${(st.pw_mode || "single") === "single" ? "on" : ""}">一个完整密码</button>
                <button type="button" data-mode="words" class="${st.pw_mode === "words" ? "on" : ""}">几组助记词</button>
              </div>
              <div class="row" id="s-pw-groups-row" style="align-items:center;gap:8px" ${st.pw_mode === "words" ? "" : "hidden"}>
                <span class="muted small">组数</span>
                <input id="s-pw-groups" type="number" min="2" max="8" value="${escapeAttr(String(st.pw_groups || 4))}" style="width:76px;padding:5px 8px">
              </div>
              <p class="muted small">只改变登录时的输入方式，密码本身不变；切换后下次登录按新方式输入。</p>
              <p class="kf-warn-line" id="s-words-notice" hidden></p>
            </div>
            <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap">
              <span class="muted small">改主密码会原子重加密全部账号、2FA 与历史密码</span>
              <button type="button" class="primary" id="s-save-master">更新主密码 / 提示</button>
            </div>
          </div>

          <div class="cred-box">
            <div class="cred-row">
              <div class="cred-label"><span>用救援密钥重设主密码</span></div>
              <div class="cred-val">
                <span class="muted small">忘记主密码时用；需要你的 .key 文件</span>
                <button type="button" class="sm" id="s-reset-by-keyfile">重设主密码</button>
              </div>
            </div>
          </div>
        </div>

        <div id="tab-key" class="gate-section settings-pane" ${initialTab === "key" ? "" : "hidden"}>
          <div id="s-kf-banner" class="kf-banner" hidden></div>
          <div class="kf-head">
            <span class="kf-title" id="s-kf-list-title">已登记的救援密钥（0 / 5）</span>
            <button type="button" class="sm primary" id="s-kf-new">新建救援密钥</button>
          </div>
          <p class="muted small" id="s-kf-limit" hidden>已达 5 把上限，请先移除不再使用的旧密钥</p>
          <div id="s-kf-list" class="kf-list"><p class="muted small">载入中…</p></div>
          <p class="muted small kf-copy-note">同一份 .key 复制到多个 U 盘时仍只显示为 1 条记录，移除它会令所有副本同时失效；如需分别管理，请为每个存放点单独生成。</p>

          <div id="s-kf-v1" class="kf-v1" hidden>
            <div class="sec-title">旧版密钥（v1）</div>
            <div class="kf-v1-row">
              <span class="badge warning">旧版格式 · 下次改主密码后将失效 · 建议替换为新版</span>
              <button type="button" class="sm" id="s-kf-v1-clear">清除此记录</button>
            </div>
            <p class="muted small" id="s-kf-v1-meta"></p>
          </div>

          <p class="muted small">救援密钥拥有与主密码同等的解锁权限，请像保管备用钥匙一样存放。生成和移除都只认主密码，不认简易密码。</p>
        </div>

        <div id="tab-backup" class="gate-section settings-pane" ${initialTab === "backup" ? "" : "hidden"}>
          <div class="cred-box">
            <div class="cred-row">
              <div class="cred-label"><span>加密原库快照</span></div>
              <div class="cred-val">
                <span class="muted small">日常推荐备份：导出全库单密文容器（PWV1），云端无法窥探任何平台与身份信息</span>
                <button type="button" class="sm primary" id="s-backup-db">下载加密库备份</button>
              </div>
            </div>
            <div class="cred-row">
              <div class="cred-label"><span>回收站</span></div>
              <div class="cred-val">
                <span class="muted small">删掉的账号与身份先放这里，可随时恢复或彻底清除</span>
                <button type="button" class="sm" id="s-trash-btn">查看回收站</button>
              </div>
            </div>
          </div>

          <details class="fold">
            <summary class="fold-head">
              <span class="fold-title">手动同步到云盘目录（Google Drive / OneDrive 等）</span>
              <span class="badge neutral" id="s-sync-pill">未配置</span>
            </summary>
            <div class="fold-body">
              <div class="cred-row">
                <div class="cred-label">
                  <span class="muted small">全库整块加密后只写入单一文件 pwgraph-sync.db（回滚快照留在本机 data/.sync_history），仅手动点击才同步</span>
                </div>
                <div class="cred-val" style="flex-direction:column;align-items:stretch;gap:8px">
                  <div style="display:flex;gap:6px">
                    <input id="s-sync-dir" placeholder="如 G:\\我的云端硬盘\\密码本备份" style="flex:1;min-width:0;padding:6px 9px;font-size:12.5px">
                    <button type="button" class="sm" id="s-sync-pick">选择目录</button>
                    <button type="button" class="sm primary" id="s-sync-save">保存</button>
                  </div>
                  <div id="s-sync-candidates" style="display:flex;gap:6px;flex-wrap:wrap"></div>
                  <div id="s-sync-box" class="note-box" style="font-size:12px;line-height:1.65;width:100%">正在检查本机与云端目录状态…</div>
                  <div style="display:flex;gap:6px;flex-wrap:wrap">
                    <button type="button" class="sm" id="s-sync-refresh">检查新鲜度</button>
                    <button type="button" class="sm primary" id="s-sync-push">上传本机到云端</button>
                    <button type="button" class="sm danger" id="s-sync-pull" style="margin-left:auto">从云端恢复到本机</button>
                  </div>
                </div>
              </div>
            </div>
          </details>

          <details class="fold">
            <summary class="fold-head">
              <span class="fold-title">查看旧库文件的钥匙时间</span>
              <span class="badge neutral">诊断</span>
            </summary>
            <div class="fold-body">
              <p class="muted small" style="margin:0 0 8px">手上有多个旧备份时，比对它们的「钥匙时间」，就知道该翻出哪一把 U 盘密钥。不需要密码。</p>
              <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
                <input type="file" id="s-inspect-file" accept=".db" style="padding:6px;flex:1;min-width:0">
                <button type="button" class="sm" id="s-inspect-btn">读取文件信息</button>
              </div>
              <div id="s-inspect-result" class="note-box" style="font-size:12.5px;line-height:1.75;margin-top:8px;width:100%" hidden></div>
            </div>
          </details>
        </div>

        <div id="tab-import" class="gate-section settings-pane" ${initialTab === "import" ? "" : "hidden"}>
          <p class="muted small" style="margin:0 0 8px">选一个来源，再选文件。已有条目会自动跳过，不会静默覆盖。</p>
          <div class="cred-box" style="padding:12px">
            <div class="src-switch" id="import-src">
              <label><input type="radio" name="import-src" value="other" checked><span>其他密码管理器</span></label>
              <label><input type="radio" name="import-src" value="json"><span>本软件 JSON 备份</span></label>
              <label><input type="radio" name="import-src" value="db"><span>另一个加密库文件</span></label>
            </div>

            <div data-src="other">
              <p class="muted small" style="margin:0 0 8px">支持 Bitwarden / Vaultwarden 的 JSON，以及 Chrome、Edge、Firefox 导出的密码 CSV。先预演再确认，重复的自动跳过。</p>
              <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
                <input type="file" id="s-import-other-file" accept=".json,.csv,.txt" style="padding:6px;flex:1;min-width:0">
                <button type="button" class="sm primary" id="s-import-other-btn">预演导入</button>
              </div>
            </div>

            <div data-src="json" hidden>
              <p class="muted small" style="margin:0 0 8px">导入本软件导出的 JSON 备份，按「平台 + 账号」自动查重合并。</p>
              <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
                <input type="file" id="s-import-file" accept=".json" style="padding:6px;flex:1;min-width:0">
                <button type="button" class="sm" id="s-import-btn">读取并合并导入</button>
              </div>
            </div>

            <div data-src="db" hidden>
              <p class="muted small" style="margin:0 0 8px">把旧备份或手机库里的数据并进来，不会覆盖现有数据。那个库用的是另一把钥匙时，请输入它的主密码。建议先下载一份当前库的加密快照。</p>
              <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
                <input type="file" id="s-merge-file" accept=".db" style="padding:6px;flex:1;min-width:0">
                <input type="password" id="s-merge-password" placeholder="那个库的主密码（与当前相同可留空）" style="padding:6px 9px;font-size:12.5px;width:260px">
                <button type="button" class="sm danger" id="s-merge-btn">读取并合并进来</button>
              </div>
              <div id="s-merge-result" class="note-box" style="font-size:12.5px;line-height:1.75;margin-top:8px;width:100%" hidden></div>
            </div>
          </div>

          <details class="fold fold-danger">
            <summary class="fold-head">
              <span class="fold-title">导出明文 JSON</span>
              <span class="badge danger">高危 · 明文</span>
            </summary>
            <div class="fold-body">
              <div class="note-box" style="font-size:12.5px;line-height:1.7;margin-bottom:8px">导出的是明文 JSON——包含全部账号、密码与 2FA 密钥，任何拿到这个文件的人都能直接读。日常备份请用「备份与恢复」里的加密原库快照。</div>
              <div class="cred-row">
                <div class="cred-label"><span>仅用于迁移，用后请立即销毁</span></div>
                <div class="cred-val">
                  <span class="muted small">需要再次验证 PIN 码或主密码</span>
                  <button type="button" class="sm danger" id="s-export">验证并导出 JSON</button>
                </div>
              </div>
            </div>
          </details>
        </div>

        <div id="tab-sync" class="gate-section settings-pane" ${initialTab === "sync" ? "" : "hidden"}>
          <div id="sync-panel"><p class="muted small">载入中…</p></div>
        </div>

        <div id="tab-about" class="gate-section settings-pane" ${initialTab === "about" ? "" : "hidden"}>
          <div class="settings-card">
            <div class="settings-card-title">版本与更新</div>
            <div class="field">
              <label>当前版本</label>
              <div class="row" style="align-items:center;gap:10px">
                <span id="s-about-version" class="muted small">v${escapeHtml(st.version || "")}</span>
                <button type="button" class="sm" id="s-check-update">检查更新</button>
              </div>
            </div>
            <div id="s-update-result" class="note-box" style="font-size:12.5px;line-height:1.65" hidden></div>
            <p class="muted small">本软件不会自动下载或安装更新，只提示新版本，由你自己决定是否下载。</p>
          </div>
        </div>
      </div>
    </div>
  `, null, { hideSave: true, wide: true, extraClass: "settings-modal" });

  const body = $("#modal-body");
  enhancePasswordFields(body);
  body.querySelectorAll("#set-tabs button").forEach(btn => {
    btn.onclick = () => {
      body.querySelectorAll("#set-tabs button").forEach(x => x.classList.remove("on"));
      btn.classList.add("on");
      const tab = btn.dataset.tab;
      $("#tab-sec", body).hidden = tab !== "sec";
      $("#tab-key", body).hidden = tab !== "key";
      $("#tab-backup", body).hidden = tab !== "backup";
      $("#tab-import", body).hidden = tab !== "import";
      const syncPane = body.querySelector("#tab-sync");
      if (syncPane) syncPane.hidden = tab !== "sync";
      const aboutPane = body.querySelector("#tab-about");
      if (aboutPane) aboutPane.hidden = tab !== "about";
      const sc = body.querySelector(".settings-content");
      if (sc) sc.scrollTop = 0;
      if (tab === "sync") startSyncPanelPolling(); else stopSyncPanelPolling();
    };
  });
  if (initialTab === "sync") startSyncPanelPolling();

  // 导入来源三选一：只切换面板，不自动提交，也不动已选文件（免得把 A 来源的文件误提交给 B）
  const srcRoot = $("#import-src", body);
  if (srcRoot) {
    const syncSrcPanes = () => {
      const checked = srcRoot.querySelector("input[name='import-src']:checked");
      const picked = checked ? checked.value : "other";
      body.querySelectorAll("[data-src]").forEach(pane => {
        pane.hidden = pane.dataset.src !== picked;
      });
      srcRoot.querySelectorAll("label").forEach(label => {
        const input = label.querySelector("input");
        label.classList.toggle("on", !!input && input.checked);
      });
    };
    srcRoot.querySelectorAll("input[name='import-src']").forEach(radio => {
      radio.onchange = syncSrcPanes;
    });
    syncSrcPanes();
  }

  // 关于 → 检查更新（只查版本号，不下载、不安装）
  const updBtn = $("#s-check-update", body);
  const updBox = $("#s-update-result", body);
  if (updBtn && updBox) {
    updBtn.onclick = async () => {
      const label = updBtn.textContent;
      updBtn.disabled = true;
      updBtn.textContent = "检查中…";
      updBox.hidden = false;
      updBox.style.color = "";
      updBox.textContent = "正在查询 GitHub Releases…";
      try {
        const r = await api("/api/update_check", {});
        if (r.error) {
          updBox.style.color = "var(--muted)";
          updBox.textContent = r.error;
        } else if (r.has_update) {
          updBox.style.color = "";
          const relHref = safeHref(r.url || "");
          updBox.innerHTML = `发现新版本 <b>v${escapeHtml(r.latest || "")}</b>`
            + (relHref ? `　<a href="${escapeAttr(relHref)}" target="_blank" rel="noreferrer">打开发布页</a>` : "");
        } else {
          updBox.style.color = "var(--success)";
          updBox.textContent = `已是最新版本（v${r.current || ""}）`;
        }
      } catch (e) {
        updBox.style.color = "var(--muted)";
        updBox.textContent = "检查失败：连不上本机服务";
      } finally {
        updBtn.disabled = false;
        updBtn.textContent = label;
      }
    };
  }

  // 本机绑定状态与开机校验
  paintEnvState(st);
  (async () => {
    try {
      const latest = await api("/api/status");
      state.status = latest;
      paintEnvState(latest);
    } catch (e) { /* 忽略 */ }
  })();

  const pwModeSwitch = $("#s-pw-mode", body);
  if (pwModeSwitch) {
    pwModeSwitch.onclick = (e) => {
      const btn = e.target.closest("button[data-mode]");
      if (!btn) return;
      pwModeSwitch.querySelectorAll("button").forEach(b => b.classList.toggle("on", b === btn));
      const row = $("#s-pw-groups-row", body);
      if (row) row.hidden = btn.dataset.mode !== "words";
      // 切到助记词要换成 N 组输入框，切回来要盖回单行；不重建已有内容
      applySettingsPwMode(btn.dataset.mode, body);
    };
    const onBtn = pwModeSwitch.querySelector("button.on");
    applySettingsPwMode(onBtn ? onBtn.dataset.mode : "single", body);
  }
  const groupsIn = $("#s-pw-groups", body);
  if (groupsIn) {
    groupsIn.onchange = () => {
      // 组数变了就按新组数重排，已填的组保留
      renderSettingsWords(groupsIn.value, body, true);
      updSettingsWordsNotice(body);
    };
  }

  const bootChk = $("#s-bootlock", body);
  if (bootChk) {
    bootChk.onchange = async () => {
      const r = await api("/api/preferences", { boot_lock: bootChk.checked });
      if (r.error) {
        bootChk.checked = !bootChk.checked;
        return toast(r.error, "error");
      }
      toast(bootChk.checked ? "已开启：每次开机先用主密码解锁一次" : "已关闭开机校验", "success");
    };
  }

  const blurChk = $("#s-blurguard", body);
  if (blurChk) {
    blurChk.onchange = () => {
      setBlurGuardEnabled(blurChk.checked);
      if (!blurChk.checked) setPrivacyShield(false);
      toast(blurChk.checked ? "已开启：窗口失焦时自动模糊防窥" : "已关闭窗口失焦防窥遮罩", "info");
    };
  }

  const collectMaskFieldsFromModal = () => {
    const out = {};
    body.querySelectorAll("[data-s-mask-field]").forEach(cb => {
      out[cb.dataset.sMaskField] = !!cb.checked;
    });
    return out;
  };
  const maskDefaultChk = $("#s-mask-default", body);
  if (maskDefaultChk) {
    maskDefaultChk.onchange = async () => {
      const ok = await savePrivacyMaskConfig(maskDefaultChk.checked, collectMaskFieldsFromModal());
      if (!ok) maskDefaultChk.checked = state.privacyDefaultOn;
      else toast(maskDefaultChk.checked ? "已设为解锁默认开启主视图遮罩" : "已设为解锁默认明文展示（仍可随时点小眼睛遮蔽）", "success");
    };
  }
  body.querySelectorAll("[data-s-mask-field]").forEach(cb => {
    cb.onchange = async () => {
      const next = collectMaskFieldsFromModal();
      const ok = await savePrivacyMaskConfig(maskDefaultChk ? maskDefaultChk.checked : state.privacyDefaultOn, next);
      if (!ok) cb.checked = true;
    };
  });

  const envHelp = $("#s-env-help", body);
  if (envHelp) {
    envHelp.onclick = () => {
      toast("简易密码会与本机硬件指纹混在一起算钥匙；换硬件或重装系统后简易密码自动失效，用主密码解锁一次再重设即可。", "info", 8000);
    };
  }

  const inspectBtn = $("#s-inspect-btn", body);
  if (inspectBtn) {
    inspectBtn.onclick = async () => {
      const input = $("#s-inspect-file", body);
      const out = $("#s-inspect-result", body);
      const f = input && input.files && input.files[0];
      if (!f) return toast("先选一个 .db 库文件", "warn");
      const r = await api("/api/inspect_vault_file", { data: await readFileAsBase64(f) });
      out.hidden = false;
      if (r.error) {
        out.textContent = r.error;
        return;
      }
      const kfLine = r.has_keyfile
        ? `有（密钥文件生成于 ${fmtMsDate(r.keyfile_created_at)}）`
        : "无";
      out.innerHTML = `库名：<b>${escapeHtml(r.name || "未命名")}</b><br>`
        + `钥匙时间：<b>${fmtMsDate(r.key_created_at)}</b><br>`
        + `密钥文件：${kfLine}`;
    };
  }

  const mergeBtn = $("#s-merge-btn", body);
  if (mergeBtn) {
    mergeBtn.onclick = async () => {
      const input = $("#s-merge-file", body);
      const pwIn = $("#s-merge-password", body);
      const out = $("#s-merge-result", body);
      const f = input && input.files && input.files[0];
      if (!f) return toast("先选一个 .db 库文件", "warn");
      mergeBtn.disabled = true;
      out.hidden = false;
      out.textContent = "正在合并…";
      try {
        const r = await api("/api/import_vault_merge", {
          data: await readFileAsBase64(f),
          password: (pwIn && pwIn.value ? pwIn.value : "").trim(),
        });
        if (r.error) {
          if (r.error === "locked") {
            lockUI();
            return;
          }
          out.textContent = r.error;
          return;
        }
        const st = r.stats || {};
        out.innerHTML = `合并完成，现在共有 <b>${r.accounts}</b> 个账号<br>`
          + `新增账号 ${st.accounts_added || 0}，合并同名账号 ${st.accounts_merged || 0}<br>`
          + `新增身份 ${st.identities_added || 0}，新增分类 ${st.categories_added || 0}，新增密码历史 ${st.history_added || 0}`;
        await loadData();
        broadcastSync("reload");
        toast("合并完成，现有数据一条没少", "success", 4200);
      } finally {
        mergeBtn.disabled = false;
      }
    };
  }

  const qIn = $("#s-quick", body);
  const qHint = $("#s-quick-hint", body);
  if (qIn && qHint) {
    const upd = () => {
      const info = quickStrengthInfo(qIn.value.trim());
      qHint.textContent = info.text;
      qHint.className = "quick-hint " + info.level;
    };
    qIn.addEventListener("input", upd);
    upd();
  }

  $("#s-save-pref", body).onclick = async () => {
    const maskFields = collectMaskFieldsFromModal();
    if (!Object.values(maskFields).some(Boolean)) {
      return toast("请至少保留一项需要遮蔽的内容", "warn");
    }
    const r = await api("/api/preferences", {
      name: $("#s-name", body).value.trim() || "密码本",
      auto_lock_minutes: Number($("#s-autolock", body).value),
      privacy_mask_config: {
        default_on: maskDefaultChk ? maskDefaultChk.checked : state.privacyDefaultOn,
        fields: maskFields,
      },
    });
    if (r.error) return toast(r.error, "error");
    if (r.privacy_mask_config) {
      state.privacyDefaultOn = !!r.privacy_mask_config.default_on;
      state.maskFields = normalizeMaskFields(r.privacy_mask_config.fields);
      syncMaskAttrsOnApp();
    }
    state.status = await api("/api/status");
    $("#sb-brand").textContent = state.status.name || "密码本";
    render();
    refreshSyncBadge();
    broadcastSync("reload");
    toast("偏好设置已保存", "success");
  };

  $("#s-save-master", body).onclick = async () => {
    const old = $("#s-old", body).value;
    const quick = $("#s-quick", body).value;
    if (!old) return toast("请输入当前主密码", "warn");
    const modeSwitch = $("#s-pw-mode", body);
    const modeBtn = modeSwitch ? modeSwitch.querySelector("button.on") : null;
    const pwMode = modeBtn ? modeBtn.dataset.mode : "single";
    let nw = "";
    let nw2 = "";
    let wordCount = 0;
    let wordsA = null;
    let wordsB = null;
    if (pwMode === "words") {
      const a = collectSettingsWords(".word-a");
      const b = collectSettingsWords(".word-b");
      wordCount = a.length || 4;
      wordsA = a;
      wordsB = b;
      // 全空 = 只切登录方式不改密码；动过任意一格就按「要改密码」严格校验，文案与建库页一致
      if (a.some(Boolean) || b.some(Boolean)) {
        if (a.some(x => !x)) return toast("每一组都要填，空组请删掉", "warn");
        if (a.join("") !== b.join("")) return toast("两遍助记词不一致，请核对", "warn");
        nw = a.join("");
        if (nw.length < 8) return toast("主密码至少 8 位（几组助记词拼起来算总长）", "warn");
      }
    } else {
      nw = $("#s-new", body).value;
      nw2 = $("#s-new2", body).value;
      if (nw && nw !== nw2) return toast("两次新主密码不一致", "warn");
      if (nw && nw.length < 8) return toast("新主密码至少 8 位", "warn");
    }
    if (!quick && nw) return toast("改主密码时请同时输入当前或新的简易密码", "warn");
    const hint = $("#s-hint-text", body).value.trim();
    const payload = {
      old,
      new: nw,
      hint_text: hint,
      pw_mode: pwMode,
    };
    if (quick) payload.quick = quick;
    if (pwMode === "words") {
      // 组数一并写回：登录页按这个数量渲染输入框
      const g = Number(($("#s-pw-groups", body) || {}).value || wordCount || 4);
      payload.pw_groups = Math.max(2, Math.min(8, g || 4));
    }
    // 改密会让旧版 v1 失效：库里一把新版密钥都没有时，这一步等于砍掉唯一的找回手段。
    // 只在真的换主密码时提醒：只改提示词不动钥匙，旧版文件照旧能用，警告就是假警报。
    let kfl = null;
    try { kfl = await api("/api/kf_list", {}); } catch (e) { kfl = null; }
    const warnV1 = !!nw && kfV1OnlyActive(kfl);
    const wordsNote = { words: wordsA ? { a: wordsA, b: wordsB } : null };
    const summary = nw
      ? (pwMode === "words"
          ? `主密码将更新（${wordCount} 组助记词拼成）`
          : "主密码将更新，全部账号、2FA 与历史密码会重新加密")
      : "本次不改主密码，只更新提示词与输入方式";
    openModal(nw ? "确认修改主密码" : "确认更新设置", `
      <p class="muted small" style="margin:0 0 10px;line-height:1.6">${escapeHtml(summary)}。</p>
      ${warnV1 ? `<p class="kf-warn-line">改密后你的旧版救援密钥将无法打开当前库，建议先升级为新版救援密钥再改密。</p>` : ""}
      <div id="s-master-err" class="err"></div>
    `, async () => {
      const errEl = $("#s-master-err");
      if (errEl) errEl.textContent = "正在重新加密…";
      const r = await api("/api/change_master", payload);
      const restoreForm = () => restoreMasterForm({ old, nw, nw2, quick, hint, mode: pwMode, groups: payload.pw_groups, ...wordsNote });
      if (r.corrupted && r.corrupted.length) {
        // 有解不开的坏数据：后端已整批回滚，库一行没改。让用户选「删掉再改」或「先不改」。
        // 静默跳过的后果是那几条带着旧钥匙的密文永久锁死，所以这里必须停下来问一句。
        _modalCancelCb = null;
        closeModal();
        openSettingsModal("sec");
        restoreForm();
        const tableName = { attachments: "附件", trash: "回收站记录", password_history: "历史密码" };
        const rows = r.corrupted
          .map(c => `<li>${escapeHtml(tableName[c.table] || c.table)} #${c.id}：${escapeHtml(c.reason || "")}</li>`)
          .join("");
        openModal("有数据解不开，本次没有改动", `
          <p class="muted small" style="margin:0 0 10px;line-height:1.6">库里有 ${r.corrupted.length} 条数据用现在的钥匙打不开。跳过它们直接改密会让这几条永久失效，所以这次整批取消，库里一行都没动。</p>
          <ul class="muted small" style="margin:0 0 10px;line-height:1.7">${rows}</ul>
          <p class="muted small" style="margin:0;line-height:1.6">它们本来就已经读不出来了。点「删掉后继续」会先清掉它们再改密；拿不准就先不改，库保持原样。</p>
        `, async () => {
          const purge = {};
          for (const c of r.corrupted) {
            (purge[c.table] = purge[c.table] || []).push(c.id);
          }
          const r2 = await api("/api/change_master", { ...payload, purge_corrupted: purge });
          if (r2.error) {
            _modalCancelCb = null;
            closeModal();
            openSettingsModal("sec");
            restoreForm();
            toast(r2.error, "error", 4200);
            return;
          }
          state.status = await api("/api/status");
          _modalCancelCb = null;
          closeModal();
          toast(nw ? `主密码已更新（重新加密 ${r2.reencrypted || 0} 条密码）` : "设置已更新", "success", 4200);
        }, {
          saveText: "删掉后继续",
          dangerSave: true,
          cancelText: "先不改",
          onCancel: () => {
            openSettingsModal("sec");
            restoreForm();
          },
        });
        return;
      }
      if (r.error) {
        // 失败就退回设置页并回填刚填的内容：否则输错一次当前主密码就得从头再输一遍
        _modalCancelCb = null;
        closeModal();
        openSettingsModal("sec");
        restoreMasterForm({ old, nw, nw2, quick, hint, mode: pwMode, groups: payload.pw_groups, ...wordsNote });
        toast(r.error, "error", 4200);
        return;
      }
      state.status = await api("/api/status");
      _modalCancelCb = null;  // 成功后直接回列表，不把设置页再弹回来
      closeModal();
      let msg = nw ? `主密码已更新（重新加密 ${r.reencrypted || 0} 条密码）` : "设置已更新";
      if (pwMode === "words") msg += "，下次登录可按助记词组输入";
      toast(msg, "success", 4200);
    }, {
      saveText: "确认修改",
      dangerSave: !!nw,
      cancelText: "返回",
      onCancel: () => {
        openSettingsModal("sec");
        restoreMasterForm({ old, nw, nw2, quick, hint, mode: pwMode, groups: payload.pw_groups, ...wordsNote });
      },
    });
  };

  // 清单每次打开设置都重新拉一遍：别处删改过就不会留下过期列表
  loadKfSection(body).catch(() => {});

  const kfNewBtn = $("#s-kf-new", body);
  if (kfNewBtn) kfNewBtn.onclick = () => openKfCreateModal();
  const rbkEntry = $("#s-reset-by-keyfile", body);
  if (rbkEntry) rbkEntry.onclick = () => openResetByKeyfileModal(true);
  const kfV1ClearBtn = $("#s-kf-v1-clear", body);
  if (kfV1ClearBtn) kfV1ClearBtn.onclick = () => openKfV1ClearModal();

  $("#s-backup-db", body).onclick = async () => {
    const name = `pwgraph-vault-${localDateStamp()}.db`;
    const pick = await pickSaveTarget(name, "db");
    if (pick.canceled) return;
    const res = await fetch("/api/backup_db", { headers: { "X-PWGraph-Token": state.csrfToken } });
    if (!res.ok) return toast("备份下载失败", "error");
    const blob = await res.blob();
    await finishPickedSave(pick, name, blob, "application/vnd.sqlite3",
      savedName => `备份已保存：${savedName}`, "加密原库备份已下载", 3200);
  };
  $("#s-export", body).onclick = () => {
    openStepupModal({
      title: "二次验证 · 导出明文 JSON",
      warningText: "导出文件包含全部账号密码与 2FA 密钥明文，任何人拿到即可直接读取，仅建议迁移时临时使用并尽快删除。",
      confirmText: "验证并导出",
      returnTab: "import",
      onConfirm: async (password, setErr) => {
        const name = `pwgraph-export-${localDateStamp()}.json`;
        const pick = await pickSaveTarget(name, "json");
        if (pick.canceled) return;
        const r = await api("/api/export", { password });
        if (r.error) return setErr(r.error);
        _modalCancelCb = null;
        closeModal();
        const text = JSON.stringify(r, null, 2);
        await finishPickedSave(pick, name, text, "application/json",
          savedName => `明文 JSON 已保存：${savedName}，用完请及时删除`,
          "明文 JSON 已导出，用完请及时删除", 4400, "warn");
      },
    });
  };
  $("#s-import-btn", body).onclick = async () => {
    const file = $("#s-import-file", body).files[0];
    if (!file) return toast("请先选择 JSON 备份文件", "warn");
    try {
      const parsed = JSON.parse(await file.text());
      const r = await api("/api/import", { data: parsed, mode: "merge" });
      if (r.error) return toast(r.error, "error");
      closeModal();
      await loadData();
      broadcastSync("reload");
      toast(`导入成功：新增账号 ${r.added_accounts}，跳过重复 ${r.skipped_accounts}，新增身份 ${r.added_identities}`, "success", 4200);
    } catch (e) {
      toast("JSON 文件解析失败", "error");
    }
  };

  // 从其他密码管理器导入：先预演再确认，写库仍走 save_account
  $("#s-import-other-btn", body).onclick = async () => {
    const input = $("#s-import-other-file", body);
    const file = input && input.files ? input.files[0] : null;
    if (!file) return toast("请先选择要导入的文件", "warn");
    if (file.size > 16 * 1024 * 1024) return toast("文件超过 16 MB，请拆分后再导", "warn");
    let content = "";
    try {
      content = await file.text();
    } catch (e) {
      return toast("读不到文件内容", "error");
    }
    let preview;
    try {
      preview = await api("/api/import_file/preview", { filename: file.name, content });
    } catch (e) {
      return toast("预演失败，请稍后重试", "error", 4000);
    }
    if (preview && preview.error) return toast(preview.error, "error", 5200);

    const rows = (preview.preview || []).map(it => `
      <div class="cred-row" style="padding:5px 0">
        <div class="cred-label"><span>${escapeHtml(it.platform)}</span></div>
        <div class="cred-val">
          <span class="muted small">${escapeHtml(it.username || "无账号")}${it.has_totp ? " · 带 2FA" : ""}${it.category ? " · " + escapeHtml(it.category) : ""}</span>
        </div>
      </div>`).join("");
    const skippedNote = preview.skipped ? `，跳过 ${preview.skipped} 条（非登录类型或信息不全）` : "";
    const totpNote = preview.with_totp ? `其中 ${preview.with_totp} 条带 2FA 密钥。` : "";
    const moreNote = preview.total > 20 ? `<p class="muted small">下面只列前 20 条，实际会导入 ${preview.total} 条。</p>` : "";

    openModal("确认导入", `
      <p class="muted" style="line-height:1.7">识别为 <strong>${escapeHtml(preview.format)}</strong>，
      共 <strong>${preview.total}</strong> 条登录项${escapeHtml(skippedNote)}。${escapeHtml(totpNote)}</p>
      <div class="note-box" style="max-height:260px;overflow:auto;margin:10px 0">${rows}</div>
      ${moreNote}
      <p class="muted small">库里已存在的（平台 + 账号相同）会自动跳过；邮箱和手机号会顺便建成身份节点挂到关系图谱上。</p>
    `, async () => {
      const saveBtn = $("#modal-save");
      if (saveBtn) {
        saveBtn.disabled = true;
        saveBtn.textContent = "正在导入…";   // 几百条要写几百次盘，不提示就像卡死
      }
      try {
        const r = await api("/api/import_file/apply", { filename: file.name, content });
        if (r && r.error) {
          if (saveBtn) {
            saveBtn.disabled = false;
            saveBtn.textContent = `导入 ${preview.total} 条`;
          }
          return toast(r.error, "error", 5200);
        }
        _modalCancelCb = null;   // 否则 closeModal 会把 onCancel 当「取消」再回调一次
        closeModal();
        await loadData();
        broadcastSync("reload");
        toast(`导入完成：新增 ${r.added} 条，跳过重复 ${r.skipped} 条，新建身份 ${r.added_identities} 个`, "success", 4600);
      } catch (e) {
        if (saveBtn) {
          saveBtn.disabled = false;
          saveBtn.textContent = `导入 ${preview.total} 条`;
        }
        toast("导入失败，请稍后重试", "error", 4200);
      }
    }, { saveText: `导入 ${preview.total} 条` });
  };

  $("#s-trash-btn", body).onclick = () => openTrashPanel();

  // 手动云盘目录同步（Google Drive 桌面版 / OneDrive / 本地文件夹）
  const syncInput = $("#s-sync-dir", body);
  const syncBox = $("#s-sync-box", body);
  const candWrap = $("#s-sync-candidates", body);
  const paintSync = (syncSt) => {
    if (!syncSt || !syncBox) return;
    if (syncInput && !syncInput.matches(":focus")) syncInput.value = syncSt.sync_dir || "";
    state.syncDir = syncSt.sync_dir || "";
    state.syncDirty = !!syncSt.needs_backup;
    const dot = $("#sb-sync-dot");
    if (dot) dot.hidden = !state.syncDirty;

    if (candWrap) {
      const cands = syncSt.candidates || [];
      candWrap.innerHTML = cands.length
        ? `<span class="muted small" style="align-self:center">检测到云盘：</span>` + cands.map(c =>
            `<button type="button" class="sm ghost" data-sync-cand="${escapeAttr(c)}">${escapeHtml(c)}</button>`
          ).join("")
        : "";
      candWrap.querySelectorAll("[data-sync-cand]").forEach(b => {
        b.onclick = () => { if (syncInput) syncInput.value = b.dataset.syncCand; };
      });
    }

    const badgeMap = {
      unconfigured: ["neutral", "未配置同步目录"],
      dir_missing: ["warning", "同步目录不存在"],
      cloud_missing: ["warning", "云端尚无备份，等待首次上传"],
      in_sync: ["success", "已同步（本机与云端一致）"],
      local_newer: ["warning", "本机有新改动（建议上传）"],
      cloud_newer: ["primary", "云端较新（建议恢复）"],
      diverged: ["danger", "版本分叉（两边均有独立修改）"],
      cloud_different_key: ["danger", "云端备份使用了不同主密码"],
      cloud_corrupted: ["danger", "云端备份文件损坏或未同步完成"],
    };
    const [cls, txt] = badgeMap[syncSt.relation] || ["neutral", syncSt.relation || "未知"];
    // 折叠行的徽标：只放短词，完整描述留在展开后的状态框里
    const pill = $("#s-sync-pill", body);
    if (pill) {
      const shortMap = {
        unconfigured: "未配置",
        dir_missing: "目录不存在",
        cloud_missing: "云端无备份",
        in_sync: "已同步",
        local_newer: "本机较新",
        cloud_newer: "云端较新",
        diverged: "版本分叉",
        cloud_different_key: "钥匙不同",
        cloud_corrupted: "云端损坏",
      };
      pill.className = "badge " + (cls || "neutral");
      pill.textContent = shortMap[syncSt.relation] || "状态未知";
    }
    const histLine = syncSt.sync_dir ? ` · 本机回滚快照 ${syncSt.history_count || 0} 份` : "";
    // 没内容的那几行不输出；另外必须拼成一段无空白文本——note-box 是 pre-wrap，
    // 模板里的换行与缩进会被当成真空行渲染出来，直接把框撑成一大块空白
    const localLine = formatSyncSide(syncSt.local, "本机");
    const cloudLine = formatSyncSide(syncSt.cloud, "云端");
    const parts = [`<div><span class="badge ${cls}">${escapeHtml(txt)}</span>${escapeHtml(histLine)}</div>`];
    if (localLine) parts.push(`<div style="margin-top:4px">${escapeHtml(localLine)}</div>`);
    if (cloudLine) parts.push(`<div style="margin-top:2px">${escapeHtml(cloudLine)}</div>`);
    syncBox.innerHTML = parts.join("");
  };

  const loadSyncStatus = async () => {
    try {
      const syncSt = await api("/api/sync/status");
      paintSync(syncSt);
    } catch (e) {
      if (syncBox) syncBox.textContent = "读取同步状态失败";
    }
  };
  loadSyncStatus();

  $("#s-sync-pick", body).onclick = async () => {
    _suppressBlurShield = true;
    try {
      const r = await api("/api/sync/pick_dir", {});
      if (r && r.path && syncInput) syncInput.value = r.path;
    } finally {
      _suppressBlurShield = false;
      setPrivacyShield(!document.hasFocus());
    }
  };
  $("#s-sync-save", body).onclick = async () => {
    const dir = (syncInput ? syncInput.value : "").trim();
    const r = await api("/api/sync/config", { sync_dir: dir });
    if (r.error) return toast(r.error, "error");
    paintSync(r.status);
    toast(dir ? "云盘同步目录已保存" : "已清除同步目录配置", "success");
  };
  $("#s-sync-refresh", body).onclick = () => loadSyncStatus().then(() => toast("新鲜度检查完成", "info", 1600));

  const runPush = async (force = false) => {
    const r = await api("/api/sync/push", { force });
    if (r.code === "freshness_conflict") {
      const st2 = r.status || {};
      const detail = `${r.error}\n\n${formatSyncSide(st2.local, "本机")}\n${formatSyncSide(st2.cloud, "云端")}\n\n覆盖前会自动保留一份云端历史快照到本机 data/.sync_history 目录。确定仍要用本机覆盖云端吗？`;
      if (await confirmDialog("确认覆盖云端备份", detail, "仍要覆盖云端")) {
        await runPush(true);
        openSettingsModal("backup");
      }
      return;
    }
    if (r.error) return toast(r.error, "error");
    paintSync(r.status);
    toast(r.skipped ? (r.message || "已是同一版本") : "已加密上传到云盘同步目录", "success", 3200);
  };
  $("#s-sync-push", body).onclick = () => runPush(false);

  const runPull = async (force = false, cloudPassword = "") => {
    const payload = { force };
    if (cloudPassword) payload.cloud_password = cloudPassword;
    const r = await api("/api/sync/pull", payload);
    if (r.code === "cloud_different_key") {
      openCloudPasswordPrompt(pw => runPull(force, pw));
      return;
    }
    if (r.code === "freshness_conflict") {
      const st2 = r.status || {};
      const detail = `${r.error}\n\n${formatSyncSide(st2.local, "本机")}\n${formatSyncSide(st2.cloud, "云端")}\n\n恢复前会自动将当前本机库先备份到本机 data/.sync_history 目录。确定仍要用云端覆盖本机吗？`;
      if (await confirmDialog("确认覆盖本机密码库", detail, "仍要恢复覆盖")) {
        await runPull(true, cloudPassword);
      }
      return;
    }
    if (r.error) return toast(r.error, "error");
    if (r.skipped) {
      paintSync(r.status);
      return toast(r.message || "本机已是最新", "info");
    }
    closeModal();
    await loadData();
    broadcastSync("reload");
    toast("已从云端备份恢复本地密码库", "success", 3600);
  };
  $("#s-sync-pull", body).onclick = () => runPull(false, "");
}

/* ---------------- 工具函数 ---------------- */
function enhancePasswordFields(root) {
  root.querySelectorAll('input[type="password"]').forEach(inp => {
    if (inp.dataset.enhanced) return;
    inp.dataset.enhanced = "1";
    const wrap = document.createElement("div");
    wrap.className = "pw-wrap";
    inp.parentNode.insertBefore(wrap, inp);
    wrap.appendChild(inp);
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "pw-eye";
    btn.innerHTML = ICONS.eye;
    btn.title = "显示 / 隐藏";
    btn.onclick = () => {
      const showing = inp.type === "text";
      inp.type = showing ? "password" : "text";
      btn.innerHTML = showing ? ICONS.eye : ICONS.eyeOff;
    };
    wrap.appendChild(btn);
  });
}

function escapeHtml(s) {
  return String(s == null ? "" : s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}
function escapeAttr(s) { return escapeHtml(s); }
function shortHost(u) {
  try { return new URL(u.startsWith("http") ? u : "https://" + u).hostname; } catch (e) { return u; }
}
function safeHref(u) {
  const s = String(u == null ? "" : u).trim();
  if (!s || s.startsWith("//") || /[\x00-\x20\x7f]/.test(s)) return "";
  const candidate = /^[a-z][a-z0-9+.-]*:/i.test(s) ? s : "https://" + s;
  try {
    const parsed = new URL(candidate);
    if (parsed.protocol === "http:" || parsed.protocol === "https:") return parsed.href;
  } catch (e) {}
  return "";
}
function sanitizeQrSvg(rawSvg) {
  if (!rawSvg || typeof rawSvg !== "string") return "";
  try {
    const doc = new DOMParser().parseFromString(rawSvg, "image/svg+xml");
    if (doc.querySelector("parsererror")) return "";
    const root = doc.documentElement;
    if (!root || root.tagName.toLowerCase() !== "svg") return "";
    root.querySelectorAll("script, foreignObject, iframe, object, embed").forEach(n => n.remove());
    root.querySelectorAll("*").forEach(el => {
      for (const attr of [...el.attributes]) {
        const name = attr.name.toLowerCase();
        const val = attr.value.trim();
        if (name.startsWith("on") || ((name === "href" || name === "xlink:href") && !val.startsWith("#"))) {
          el.removeAttribute(attr.name);
        }
      }
    });
    return new XMLSerializer().serializeToString(root);
  } catch (e) {
    return "";
  }
}
function downloadText(name, text) {
  fallbackSave(name, text, "text/plain;charset=utf-8");
}

function localDateStamp() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

/* ---------------- 导出文件：先选文件夹再写盘 ---------------- */
const SAVE_KINDS = {
  key: { desc: "pwgraph 密钥文件", mime: "text/plain", ext: [".key", ".txt"] },
  db: { desc: "SQLite 数据库", mime: "application/vnd.sqlite3", ext: [".db"] },
  json: { desc: "JSON 备份", mime: "application/json", ext: [".json"] },
};

// 必须在用户点击的同一个手势里调用（前面不能有 await），否则浏览器会拒绝弹窗
async function pickSaveTarget(suggestedName, kind) {
  if (typeof window.showSaveFilePicker !== "function") {
    return { supported: false, handle: null };
  }
  const meta = SAVE_KINDS[kind] || SAVE_KINDS.json;
  _suppressBlurShield = true;
  try {
    const handle = await window.showSaveFilePicker({
      suggestedName,
      types: [{ description: meta.desc, accept: { [meta.mime]: meta.ext } }],
    });
    return { supported: true, handle };
  } catch (e) {
    if (e && e.name === "AbortError") return { supported: true, handle: null, canceled: true };
    return { supported: false, handle: null, error: e };
  } finally {
    _suppressBlurShield = false;
    setPrivacyShield(!document.hasFocus());
  }
}

async function finishPickedSave(pick, name, data, mime, pickerMsg, fallbackMsg, duration = 3200, fallbackLevel = "success") {
  if (pick.handle) {
    try {
      const savedName = await writeToHandle(pick.handle, data, mime);
      toast(typeof pickerMsg === "function" ? pickerMsg(savedName) : pickerMsg, "success", duration);
      return;
    } catch (e) {
      toast("写入失败，已改为普通下载", "warn", 3600);
    }
  }
  fallbackSave(name, data, mime);
  toast(fallbackMsg, fallbackLevel, duration);
}

async function writeToHandle(handle, data, mime) {
  const w = await handle.createWritable();
  await w.write(data instanceof Blob ? data : new Blob([data], { type: mime || "application/octet-stream" }));
  await w.close();
  return handle.name || "已选文件";
}

function fallbackSave(name, data, mime) {
  const blob = data instanceof Blob ? data : new Blob([data], { type: mime || "application/octet-stream" });
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1200);
}

function renderClipPill() {
  const pill = $("#clip-pill");
  const batchBar = $("#batch-bar");
  if (batchBar) batchBar.classList.toggle("above-clip", clipboardCountdown > 0);
  if (clipboardCountdown <= 0) {
    pill.hidden = true;
    pill.innerHTML = "";
    return;
  }
  pill.hidden = false;
  const tag = clipboardNative ? "敏感内容已安全复制（不入系统历史）" : "敏感内容已复制";
  pill.innerHTML = `<span>📋 ${tag} · <strong>${clipboardCountdown}s</strong> 后自动清空</span><button type="button" class="sm" id="clip-clear-now">立即清空</button>`;
  $("#clip-clear-now").onclick = () => clearClipboardNow();
}

function clearClipboardNow() {
  if (clipboardTimer) { clearInterval(clipboardTimer); clipboardTimer = null; }
  clipboardDeadlineMs = 0;
  clipboardCountdown = 0;
  clipboardNative = false;
  renderClipPill();
  if (state.csrfToken) {
    api("/api/clipboard_clear", {}).catch(() => {});
  }
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText("").catch(() => {});
  }
}

async function copyText(text, label = "内容", sensitive = false, opts = {}) {
  const autoClear = sensitive && opts.autoClear !== false;
  let ok = false;
  let usedNative = false;
  if (sensitive && state.csrfToken && $("#app") && !$("#app").hidden) {
    try {
      const r = await api("/api/clipboard_copy", { text, sensitive: true, ttl: autoClear ? 30 : 0 });
      if (r && r.ok && r.native) {
        ok = true;
        usedNative = true;
      }
    } catch (e) { /* 平滑降级到浏览器剪贴板 */ }
  }
  if (!ok) {
    try {
      await navigator.clipboard.writeText(text);
      ok = true;
    } catch (e) {
      toast("浏览器拒绝写入剪贴板", "warn");
      return;
    }
  }
  clipboardNative = usedNative;
  if (sensitive && !autoClear) {
    toast(usedNative ? `已安全复制${label}（不入历史，不自动清除）` : `已复制${label}（不自动清除）`, "success", 2000);
  } else {
    toast(usedNative ? `已安全复制${label}（不入历史）` : `已复制${label}`, "success", 1800);
  }
  if (autoClear) {
    if (clipboardTimer) clearInterval(clipboardTimer);
    clipboardDeadlineMs = Date.now() + 30000;
    clipboardCountdown = 30;
    renderClipPill();
    clipboardTimer = setInterval(() => {
      const left = Math.max(0, Math.ceil((clipboardDeadlineMs - Date.now()) / 1000));
      if (left <= 0) { clearClipboardNow(); return; }
      if (left !== clipboardCountdown) {
        clipboardCountdown = left;
        renderClipPill();
      }
    }, 500);
  } else if (clipboardTimer) {
    // 若先前复制过普通密码正在倒计时，此时覆写了新内容（如生成的密码），必须取消旧倒计时免得误清
    clearInterval(clipboardTimer);
    clipboardTimer = null;
    clipboardDeadlineMs = 0;
    clipboardCountdown = 0;
    renderClipPill();
  }
}

/* ---------------- 全局事件绑定 ---------------- */
$("#gate-btn").onclick = submitLogin;
$("#gate-pw").onkeydown = e => { if (e.key === "Enter") submitLogin(); };

$("#init-mode-switch").onclick = (e) => {
  const btn = e.target.closest("button[data-mode]");
  if (btn) setInitMode(btn.dataset.mode);
};
$("#init-add-word").onclick = () => renderInitWords(initWordCount + 1);

$("#gate-word-toggle").onclick = () => {
  gateWordMode = !gateWordMode;
  const gatePwWrap = $("#gate-pw").closest(".pw-wrap") || $("#gate-pw");
  if (gateWordMode) {
    renderGateWords((state.status && state.status.pw_groups) || 4);
    $("#gate-words").hidden = false;
    gatePwWrap.hidden = true;
    $("#gate-word-toggle").textContent = "改回输完整密码 / 简易密码";
    setTimeout(() => { const el = $("#gate-words input"); if (el) el.focus(); }, 40);
  } else {
    $("#gate-words").hidden = true;
    gatePwWrap.hidden = false;
    $("#gate-word-toggle").textContent = "改成按助记词组输入主密码";
    setTimeout(() => $("#gate-pw").focus(), 40);
  }
};
$("#init-btn").onclick = submitInit;
["init-master", "init-master2", "init-quick"].forEach(id => {
  $("#" + id).onkeydown = e => { if (e.key === "Enter") submitInit(); };
});
$("#reset-btn").onclick = submitReset;
["reset-master", "reset-quick"].forEach(id => {
  $("#" + id).onkeydown = e => { if (e.key === "Enter") submitReset(); };
});

$("#gate-forgot").onclick = async () => {
  state.status = await api("/api/status");
  showGate("reset");
};
$("#reset-back").onclick = () => showGate("login");
$("#gate-quick").onclick = () => {
  $("#gate-quick-box").hidden = !$("#gate-quick-box").hidden;
  if (!$("#gate-quick-box").hidden) setTimeout(() => $("#q-platform").focus(), 40);
};
$("#gate-unlock-kf").onclick = () => {
  $("#gate-unlock-kf-box").hidden = !$("#gate-unlock-kf-box").hidden;
};
$("#unlock-kf-input").onchange = async e => {
  const f = e.target.files[0];
  if (!f) return;
  // 选文件只负责把内容填进输入框：粘贴与选文件共用同一条提交路径，免得两套解析各自走神。
  const text = (await f.text()).trim();
  const box = $("#unlock-kf-text");
  if (box) box.value = text;
  unlockKeyfileData = text || null;
};
$("#unlock-kf-btn").onclick = async () => {
  const err = $("#gate-err");
  err.textContent = "";
  // 输入框优先：用户可能先选了文件又改成粘贴，以最后动手的那个为准。
  const typed = (($("#unlock-kf-text") || {}).value || "").trim();
  const data = typed || unlockKeyfileData;
  if (!data) { err.textContent = "先粘贴密钥内容或选择密钥文件"; return; }
  const r = await api("/api/unlock_file", { data });
  if (r.error) { err.textContent = r.error; return; }
  enter();
};

$("#q-btn").onclick = async () => {
  const platform = $("#q-platform").value.trim();
  if (!platform) return toast("平台名不能为空", "warn");
  const r = await api("/api/quick_add", {
    platform,
    username: $("#q-username").value.trim(),
    password: $("#q-password").value,
    url: $("#q-url").value.trim(),
    phone: $("#q-phone").value.trim(),
    email: $("#q-email").value.trim(),
    note: $("#q-note").value.trim(),
  });
  if (r.error) return toast(r.error, "error");
  ["q-platform", "q-username", "q-password", "q-url", "q-phone", "q-email", "q-note"].forEach(id => { $("#" + id).value = ""; });
  state.pending = r.pending || 0;
  const banner = $("#gate-pending-banner");
  banner.hidden = false;
  banner.textContent = `⏳ 内存中有 ${state.pending} 条待确认账号，解锁后需要你逐条确认才会入库。`;
  toast(`已暂存「${platform}」，解锁后确认才入库`, "success");
};

$("#gate-keyfile").onclick = () => { $("#gate-keyfile-box").hidden = false; };
$("#keyfile-input").onchange = async e => {
  const f = e.target.files[0];
  keyfileData = f ? (await f.text()).trim() : null;
};
$("#kf-btn").onclick = async () => {
  const err = $("#gate-err");
  err.textContent = "";
  if (!keyfileData) { err.textContent = "先选择密钥文件"; return; }
  const m1 = $("#kf-master").value, m2 = $("#kf-check").value, q = $("#kf-quick").value;
  if (m1 !== m2) { err.textContent = "两次新主密码不一致"; return; }
  if (m1.length < 8) { err.textContent = "新主密码至少 8 位"; return; }
  if (q.length < 4) { err.textContent = "简易密码至少 4 位"; return; }
  const r = await api("/api/reset_by_keyfile", { data: keyfileData, new_master: m1, new_quick: q, positions: $("#kf-pos").value.trim() });
  if (r.error) { err.textContent = r.error; return; }
  toast(`已用密钥重加密 ${r.reencrypted || 0} 条密码，密钥文件继续有效`, "success", 4500);
  enter();
};

let _searchTimer = null;
function applySearchFilter() {
  if (state.nav === "all" || state.nav === "pinned") {
    renderAccountsView();
    if (typeof pruneSelectionToFilter === "function") pruneSelectionToFilter();
  } else if (state.nav === "graph") highlightByQuery();
  else if (state.nav === "identities") renderIdentitiesView();
}
$("#search").oninput = e => {
  state.query = e.target.value.trim();
  $("#search-clear").hidden = !state.query;
  $("#search-kbd").hidden = !!state.query;
  clearTimeout(_searchTimer);
  if (!state.query) applySearchFilter();
  else _searchTimer = setTimeout(applySearchFilter, 100);
};
$("#search-clear").onclick = () => {
  clearTimeout(_searchTimer);
  state.query = "";
  $("#search").value = "";
  $("#search-clear").hidden = true;
  $("#search-kbd").hidden = false;
  applySearchFilter();
};

document.querySelectorAll("#layout-switch button").forEach(b => {
  b.onclick = () => {
    state.layout = normalizeLayoutPref(b.dataset.layout);
    localStorage.setItem("pwgraph_layout", state.layout);
    render();
  };
});

document.querySelectorAll("[data-hops]").forEach(b => {
  b.onclick = () => {
    state.graphHops = Number(b.dataset.hops);
    renderGraphControlsState();
    applyGraphFilterOrHighlight();
  };
});
document.querySelectorAll("[data-gfilter]").forEach(b => {
  b.onclick = () => {
    const prev = state.graphFilter;
    state.graphFilter = b.dataset.gfilter;
    if (prev === "reuse" || state.graphFilter === "reuse") renderGraph();
    else { renderGraphControlsState(); applyGraphFilterOrHighlight(); }
  };
});
$("#btn-graph-fit").onclick = () => {
  graphUserTransformed = false;
  graphUserScale = null;
  if (network) {
    network.fit({ animation: { duration: 350 } });
    // 副标题的淡入阈值以「适配倍率」为基准，必须等动画落地后再记，否则记到的是过程值
    network.once("animationFinished", () => {
      if (network) graphFitZoom = network.getScale() || 1;
    });
  }
};
$("#btn-graph-relayout").onclick = () => {
  graphUserTransformed = false;
  graphUserScale = null;
  graphFitZoom = 1;
  _graphSig = "";
  _graphMetaSig = "";
  renderGraph();
};

$("#btn-add-account").onclick = () => openAccountModal(null);
$("#btn-add-identity").onclick = () => openIdentityModal(null);
$("#btn-gen-tool").onclick = () => { closeMobileSidebar(); openGeneratorModal(); };
$("#btn-verifier").onclick = () => { closeMobileSidebar(); state.nav = "verifier"; render(); };
$("#btn-settings").onclick = () => { closeMobileSidebar(); openSettingsModal("sec"); };
const sbToggleBtn = $("#btn-sb-toggle");
if (sbToggleBtn) sbToggleBtn.onclick = toggleMobileSidebar;
const sbBackdrop = $("#sb-backdrop");
if (sbBackdrop) sbBackdrop.onclick = closeMobileSidebar;
$("#btn-theme").onclick = () => applyTheme(state.theme === "dark" ? "light" : "dark");
$("#gate-theme-btn").onclick = () => applyTheme(state.theme === "dark" ? "light" : "dark");

$("#btn-lock").onclick = async () => {
  try {
    await api("/api/lock", {});
  } finally {
    lockUI();
    toast("已锁定并清除内存密钥", "info");
  }
};

async function performShutdown() {
  let ok = false;
  try {
    const r = await api("/api/shutdown", {});
    if (r && r.error) return toast(r.error, "error");
    ok = true;
  } catch (e) {
    return toast("关闭服务失败，请稍后重试", "error");
  }
  if (!ok) return;
  isShutDown = true;
  state.syncDirty = false;
  stopTotpTimer();
  stopVerifierTimer();
  stopBreachPoll();
  clearClipboardNow();
  stopSyncPanelPolling();
  if (heartbeatTimer) { clearInterval(heartbeatTimer); heartbeatTimer = null; }
  document.body.innerHTML = '<div style="padding:80px;text-align:center;color:var(--muted);font:14px system-ui">密码本服务已安全关闭，可以关闭此窗口。</div>';
}

$("#btn-quit").onclick = async () => {
  const syncSt = await refreshSyncBadge();
  if (syncSt && syncSt.needs_backup) {
    openModal("有未备份的新改动", `
      <p class="muted" style="line-height:1.6;margin:0 0 8px">本地密码库有尚未备份到云盘同步目录（<span class="mono">${escapeHtml(syncSt.sync_dir || "")}</span>）的新修改。</p>
      <p class="muted small" style="margin:0">${escapeHtml(formatSyncSide(syncSt.local, "本机"))}<br>${escapeHtml(formatSyncSide(syncSt.cloud, "云端"))}</p>
    `, async () => {
      const r = await api("/api/sync/push", { force: false });
      if (r.code === "freshness_conflict") {
        closeModal();
        toast(r.error || "存在版本冲突，请在备份页核对", "warn", 4000);
        openSettingsModal("backup");
        return;
      }
      if (r.error) return toast(r.error, "error");
      closeModal();
      await performShutdown();
    }, {
      saveText: "先备份到云端再退出",
      cancelText: "不备份，直接退出",
    });
    const cancelBtn = $("#modal-cancel");
    if (cancelBtn) {
      cancelBtn.onclick = async () => {
        closeModal();
        await performShutdown();
      };
    }
    return;
  }
  if (!(await confirmDialog("关闭后台服务", "数据已加密保存在 data/vault.db。确定要退出后台服务吗？", "退出服务"))) return;
  await performShutdown();
};

// 仅当主按键按下与松开都在遮罩层本身上才关弹窗；避免在输入框内拖选文字滑出弹窗松手时误关丢失编辑内容
$("#modal").addEventListener("pointerdown", e => {
  _modalDownOnBackdrop = (e.button === 0 && e.target.id === "modal");
});
$("#modal").onclick = e => {
  const shouldClose = _modalDownOnBackdrop && e.target.id === "modal";
  _modalDownOnBackdrop = false;
  if (shouldClose) closeModal();
};
document.addEventListener("click", e => {
  const menu = $("#ctx-menu");
  if (menu && !menu.hidden && !e.target.closest("#ctx-menu") && !e.target.closest("#batch-move-btn") && !e.target.closest("[data-cat-more]") && !e.target.closest("[data-open-privacy-menu]")) {
    closeContextMenu();
  }
  if (state.selectedIds.size > 0 && !e.target.closest("[data-aid]") && !e.target.closest("#detail") && !e.target.closest("#batch-bar") && !e.target.closest("#ctx-menu") && !e.target.closest("#modal") && !e.target.closest("button") && !e.target.closest("a") && !e.target.closest("input") && !e.target.closest("select")) {
    state.selectedIds.clear();
    syncMultiSelectionDom();
  }
});
document.addEventListener("scroll", () => {
  const menu = $("#ctx-menu");
  if (menu && !menu.hidden) closeContextMenu();
}, true);
document.addEventListener("keydown", e => {
  if (e.key === "Escape") {
    const menu = $("#ctx-menu");
    if (menu && !menu.hidden) { closeContextMenu(); return; }
    if (!$("#modal").hidden) { closeModal(); return; }
    if ($("#app") && $("#app").classList.contains("sb-open")) { closeMobileSidebar(); return; }
    if (state.selectedIds.size > 0) {
      state.selectedIds.clear();
      syncMultiSelectionDom();
      return;
    }
    if (state.nav === "graph" && focusNode) { toggleFocus(focusNode); return; }
    if (state.sel) { state.sel = null; render(); return; }
  }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k" && !$("#app").hidden) {
    e.preventDefault();
    $("#search").focus();
    $("#search").select();
  }
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "l" && !$("#app").hidden) {
    e.preventDefault();
    $("#btn-lock").click();
  }
});

window.addEventListener("beforeunload", e => {
  if (state.pending > 0 || state.syncDirty) {
    e.preventDefault();
    e.returnValue = state.pending > 0 ? "还有暂存账号没写入库，离开会丢" : "还有新改动未备份到云端目录";
  }
});

// 客户端存活心跳 + 多窗口安全退服 + 统一生命周期监听
function sendHeartbeat() {
  if (isShutDown || !state.csrfToken) return;
  const myEpoch = authEpoch;
  fetch("/api/client_heartbeat", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-PWGraph-Token": state.csrfToken },
    body: JSON.stringify({ cid: CLIENT_ID }),
  }).then(r => (r.ok ? r.json() : null)).then(st => {
    if (isShutDown || myEpoch !== authEpoch) return;
    // 空闲锁定跑在服务端 housekeeper 里，前端收不到广播；不主动比对，
    // 已锁的库还会摆着满屏账号和密码，要点一次编辑撞上 401 才反应过来。
    if (st && st.unlocked === false && $("#app") && !$("#app").hidden) {
      lockUI();
      toast("空闲超时，已自动锁定", "warn", 3200);
    }
  }).catch(() => {});
}
heartbeatTimer = setInterval(sendHeartbeat, 25000);

function handleForegroundResume() {
  if (isShutDown) return;
  if (blurGuardEnabled && document.hasFocus()) setPrivacyShield(false);
  sendHeartbeat();
  if ($("#app") && !$("#app").hidden) {
    if (state.nav === "verifier") vfRefreshStored(true);
    if (detailRefreshHook) detailRefreshHook();
  }
}

document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    if (blurGuardEnabled && !_suppressBlurShield && $("#app") && !$("#app").hidden) setPrivacyShield(true);
  } else {
    handleForegroundResume();
  }
});
window.addEventListener("focus", handleForegroundResume);
window.addEventListener("blur", () => {
  if (blurGuardEnabled && !_suppressBlurShield && $("#app") && !$("#app").hidden) setPrivacyShield(true);
});
window.addEventListener("pagehide", () => {
  if (heartbeatTimer) { clearInterval(heartbeatTimer); heartbeatTimer = null; }
  if (!isShutDown && state.csrfToken) {
    try {
      const q = `cid=${encodeURIComponent(CLIENT_ID)}&token=${encodeURIComponent(state.csrfToken)}`;
      navigator.sendBeacon(`/api/client_leave?${q}`);
    } catch (e) {}
  }
});

const _shieldEl = $("#privacy-shield");
if (_shieldEl) {
  _shieldEl.addEventListener("pointerdown", () => setPrivacyShield(false));
  _shieldEl.addEventListener("click", () => setPrivacyShield(false));
}

if (syncChan) {
  syncChan.onmessage = (ev) => {
    const msg = ev.data || {};
    if (!msg.type || msg.sender === CLIENT_ID) return;
    if (msg.type === "locked" && $("#app") && !$("#app").hidden) {
      lockUI(true);
    } else if (msg.type === "unlocked" && $("#gate") && !$("#gate").hidden) {
      boot();
    } else if (msg.type === "reload" && $("#app") && !$("#app").hidden) {
      loadData().catch(() => {});
    }
  };
}

boot().then(() => sendHeartbeat());

// ---------- 设备同步控制台（四个面板共用一份后端状态） ----------
// 设计要点：页面不存任何会话状态。每次轮询都从 /api/sync/console 现取，
// 用户刷新页面等于重新拉一次，自然回到当前步骤（二维码 / 核对码 / 裁决 / 进度）。
const SYNC_POLL = { timer: null, busy: false };
// 上一次看到的同步阶段：轮询每 600ms 一轮，靠它只弹一次完成提示（首轮不弹，避免打开面板就报喜）
let _lastSyncStage = null;

function noteSyncStage(st) {
  const stage = (st && st.stage) || "";
  const prev = _lastSyncStage;
  _lastSyncStage = stage;
  if (stage !== "done") return;
  if (prev === null || prev === "" || prev === "done") return;
  const detail = ((st && st.stage_detail) || "").trim();
  toast(detail === "两端已一致" ? "两端内容已一致，无需同步" : "同步完成", "success", 4200);
}

function stopSyncPanelPolling() {
  if (SYNC_POLL.timer) {
    clearInterval(SYNC_POLL.timer);
    SYNC_POLL.timer = null;
  }
}

function startSyncPanelPolling() {
  stopSyncPanelPolling();
  refreshSyncPanel();
  SYNC_POLL.timer = setInterval(refreshSyncPanel, 600);
}

async function refreshSyncPanel() {
  const box = document.getElementById("sync-panel");
  if (!box) {
    stopSyncPanelPolling();
    return;
  }
  if (SYNC_POLL.busy) return;
  SYNC_POLL.busy = true;
  try {
    const st = await api("/api/sync/console");
    if (st && !st.error) renderSyncPanel(box, st);
  } catch (_) {
    // 页面关掉或服务停了就自己停轮询，不刷错误
  } finally {
    SYNC_POLL.busy = false;
  }
}

const SYNC_STAGE_TEXT = {
  idle: "未启动",
  listening: "监听中",
  pairing_pending: "等待核对",
  paired: "配对完成",
  connected: "已连接",
  receiving: "接收手机数据",
  waiting_conflicts: "等待裁决",
  waiting_decision: "等待裁决",
  resolved_waiting_phone: "等手机确认",
  waiting_ack: "等待手机落盘",
  decision_done: "裁决已提交",
  done: "已完成",
};

const SYNC_SECRET_FIELDS = new Set(["password", "totp", "custom_fields"]);

function syncMask(value) {
  return value ? "••••••（已隐藏）" : "（空）";
}

function syncFieldLabel(field) {
  return {
    platform: "平台", username: "账号", url: "网址", category: "分组",
    note: "备注", pinned: "置顶", password: "密码", totp: "2FA 密钥",
    custom_fields: "自定义字段", name: "名称", sort_order: "排序", relation: "关系",
  }[field] || field;
}

function syncStageBar(st) {
  const order = ["listening", "connected", "receiving", "waiting_conflicts",
                 "waiting_decision", "waiting_ack", "done"];
  const idx = order.indexOf(st.stage);
  return `<div class="sync-stage-bar">${
    ["监听", "握手", "传数据", "裁决", "下发", "完成"].map((label, i) => {
      const on = idx >= 0 && i <= Math.min(idx, 5);
      return `<span class="sync-stage${on ? " on" : ""}">${label}</span>`;
    }).join("")
  }</div>`;
}

function buildSyncHtml(st) {
  if (!st.unlocked) {
    return `<div class="note-box">密码库处于锁定状态，先解锁才能开启同步。</div>`;
  }
  if (!st.running) {
    return `
      <div class="note-box" style="line-height:1.7">
        ${st.paired
          ? "这台手机已经配对过，启动后进入同步模式（双向证书校验）。"
          : "还没有配对的手机，启动后进入配对模式，用手机扫二维码。"}
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:10px">
        <button type="button" class="primary" id="sync-start">启动同步</button>
        ${st.paired ? `<button type="button" class="sm danger" id="sync-unpair">解除配对</button>` : ""}
      </div>
      <p class="muted small" style="margin-top:10px">
        只在打开期间监听，空闲 5 分钟自动关闭。库身份 ${escapeHtml(st.vault_id || "—")}。
      </p>
      <p class="muted small" style="margin-top:6px;line-height:1.7">
        同步范围：账号、身份、关联与分类。附件与回收站不参与同步——手机上看不到这里的附件，回收站也各算各的。
      </p>`;
  }

  const parts = [];
  parts.push(`<div class="sync-head">
      <span class="sync-dot"></span>
      <b>${escapeHtml(SYNC_STAGE_TEXT[st.stage] || st.stage)}</b>
      <span class="muted small">${escapeHtml(st.stage_detail || "")}</span>
      <span class="muted small" id="sync-countdown"></span>
    </div>`);
  parts.push(syncStageBar(st));
  // done 不能只靠阶段条变色：用户扫完手机常把视线留在手机上，面板里给一条能一眼看到的结论
  if (st.stage === "done") {
    const doneDetail = (st.stage_detail || "").trim();
    const doneText = doneDetail === "两端已一致" ? "两端内容已一致，无需同步" : "同步完成";
    parts.push(`<div class="sync-done-line" id="sync-done-line">✓ ${escapeHtml(doneText)}</div>`);
  }

  if (st.pairing) {
    parts.push(`
      <div class="sync-sas">
        <div class="muted small">手机上显示的六位数字应该和这里一样</div>
        <div class="sync-sas-code">${escapeHtml(st.pairing.sas)}</div>
        <div class="muted small">对端设备 ${escapeHtml(st.pairing.phone_device_id)}</div>
        <div style="display:flex;gap:8px;justify-content:center;margin-top:10px">
          <button type="button" class="primary" id="sync-approve">确认一致，允许配对</button>
          <button type="button" class="sm danger" id="sync-reject">拒绝</button>
        </div>
      </div>`);
  }

  if (st.decision) {
    parts.push(buildDecisionHtml(st));
  } else if ((st.conflicts || []).length) {
    parts.push(buildConflictsHtml(st));
  } else {
    if (st.qr_svg) {
      const safeSvg = sanitizeQrSvg(st.qr_svg);
      if (safeSvg) {
        parts.push(`<div class="sync-qr">${safeSvg}</div>`);
        parts.push(`<div class="muted small" style="text-align:center">
          用手机扫这张码${st.mode === "sync" ? "（重连用，不含配对码）" : ""}</div>`);
      } else {
        parts.push(`<div class="note-box">二维码内容异常，已拦截渲染</div>`);
      }
    } else if (st.qr_error) {
      parts.push(`<div class="note-box">二维码生成失败：${escapeHtml(st.qr_error)}</div>`);
    }
    const ips = (st.qr && st.qr.ips) || [];
    parts.push(`<div class="sync-hint">
      <div>局域网地址：${ips.length ? ips.map(ip => `${escapeHtml(ip)}:${st.port}`).join(" · ") : "没找到可用网卡"}</div>
      ${st.adb_command ? `<div>USB 备用：<code>${escapeHtml(st.adb_command)}</code>
        <button type="button" class="sm" id="sync-copy-adb">复制</button></div>` : ""}
    </div>`);
  }

  parts.push(`<div style="display:flex;gap:8px;margin-top:12px;flex-wrap:wrap">
      <button type="button" class="sm" id="sync-stop">停止监听</button>
      ${st.paired ? `<button type="button" class="sm" id="sync-reconnect-qr">亮出重连二维码</button>` : ""}
    </div>`);

  return parts.join("");
}

function buildDecisionHtml(st) {
  const d = st.decision;
  if (d.kind === "generation") {
    const pc = d.pc || {};
    const ph = d.phone || {};
    const hasKf = !!(state.status && state.status.has_keyfile);
    return `
      <div class="sync-conflict-card">
        <div class="sync-conflict-title">两端主密码不在同一代</div>
        <div class="muted small">电脑第 ${escapeHtml(pc.key_epoch || "?")} 代 · 手机第 ${escapeHtml(ph.key_epoch || "?")} 代。
          选哪一边，另一边就要改成它的密码。程序不会自己去试哪边对。</div>
        <label class="check-row" style="margin-top:8px">
          <input type="radio" name="sync-gen" value="pc" checked>
          <span>保留电脑主密码（电脑已解锁，直接确认）</span>
        </label>
        <label class="check-row">
          <input type="radio" name="sync-gen" value="phone">
          <span>保留手机主密码（需在下面输入手机当前密码）</span>
        </label>
        <input type="password" id="sync-gen-pw" placeholder="手机当前主密码" autocomplete="new-password" hidden>
        ${hasKf ? `
        <p class="muted small" style="margin-top:8px;line-height:1.6">这次裁决会换掉电脑的主钥匙。U 盘密钥文件不受影响，改完后仍能用来解锁。</p>` : ""}
        <div id="sync-gen-err" class="err"></div>
        <div style="display:flex;gap:8px;margin-top:10px">
          <button type="button" class="primary" id="sync-gen-submit">确认并继续</button>
        </div>
      </div>`;
  }
  const pcv = d.pc_vault_id || "";
  const phv = d.phone_vault_id || "";
  return `
    <div class="sync-conflict-card">
      <div class="sync-conflict-title">两台机器上不是同一个密码库</div>
      <div class="muted small">电脑库 ${escapeHtml(pcv.slice(0, 8))} · 手机库 ${escapeHtml(phv.slice(0, 8))}。
        合并只在这一次初始化时做，之后都走正常的增量同步。</div>
      <div class="sync-stats">
        <span>电脑：${st.accounts} 个账号 / ${st.identities} 个身份 / ${st.categories} 个分组</span>
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:10px">
        <button type="button" class="sm" data-cross="pc">以电脑覆盖手机</button>
        <button type="button" class="sm" data-cross="phone">以手机覆盖电脑</button>
        <button type="button" class="primary" data-cross="merge">合并两份密码库</button>
      </div>
    </div>`;
}

function buildConflictsHtml(st) {
  const rows = (st.conflicts || []).map((c, i) => {
    const head = `<div class="sync-conflict-title">第 ${i + 1} 条 · ${
      { account_field: "账号字段被两端各改了一次", identity_field: "身份字段被两端各改了一次",
        field: "字段被两端各改了一次", presence: "一边有一边没有",
        delete_modify: "一边删了、另一边改了", dangling_link: "绑定指向了不存在的对象",
        orphan_category: "账号挂着的分组不见了" }[c.kind] || c.kind
    }</div>`;

    if (c.kind === "presence") {
      const side = c.only_in === "local" ? "电脑" : "手机";
      return `<div class="sync-conflict-card">${head}
        <div class="muted small">「${escapeHtml(c.platform || c.name || c.uid)}」只在${side}上存在。</div>
        <label class="check-row"><input type="radio" name="cf-${i}" value="keep" checked>
          <span>保留它</span></label>
        <label class="check-row"><input type="radio" name="cf-${i}" value="drop">
          <span>丢弃它</span></label>
      </div>`;
    }

    if (c.kind === "delete_modify") {
      return `<div class="sync-conflict-card">${head}
        <div class="muted small">${c.deleted_by === "local" ? "电脑" : "手机"}删了它，
          ${c.modified_by === "local" ? "电脑" : "手机"}又改过它。</div>
        <label class="check-row"><input type="radio" name="cf-${i}" value="confirm_delete" checked>
          <span>确认删除（会记一条删除记录）</span></label>
        <label class="check-row"><input type="radio" name="cf-${i}" value="keep_modified">
          <span>保留修改版（撤销删除记录）</span></label>
      </div>`;
    }

    if (c.kind === "dangling_link") {
      return `<div class="sync-conflict-card">${head}
        <div class="muted small">这条绑定指向的账号或身份已经不存在了。</div>
        <label class="check-row"><input type="radio" name="cf-${i}" value="drop_link" checked>
          <span>删掉这条绑定</span></label>
      </div>`;
    }

    if (c.kind === "orphan_category") {
      return `<div class="sync-conflict-card">${head}
        <div class="muted small">账号「${escapeHtml(c.platform || "")} ${escapeHtml(c.username || "")}」
          原来挂在「${escapeHtml(c.category || "")}」，这个分组现在没了。</div>
        <label class="check-row"><input type="radio" name="cf-${i}" value="clear" checked>
          <span>移回「未分类」</span></label>
        <label class="check-row"><input type="radio" name="cf-${i}" value="map">
          <span>改挂到 <input type="text" id="cf-map-${i}" placeholder="分组名" style="width:120px"></span></label>
      </div>`;
    }

    const fields = c.fields || [c];
    const fieldRows = fields.map((f, j) => {
      const isSecret = SYNC_SECRET_FIELDS.has(f.field);
      const showLocal = isSecret ? syncMask(f.local) : (f.local || "（空）");
      const showRemote = isSecret ? syncMask(f.remote) : (f.remote || "（空）");
      const showBase = isSecret ? "—" : (f.base || "（空）");
      return `<div class="sync-field-row">
        <div class="sync-field-name">${escapeHtml(syncFieldLabel(f.field))}</div>
        <div class="sync-field-choices">
          <label><input type="radio" name="cf-${i}" value="local" checked>
            <span class="sync-val">电脑：${escapeHtml(String(showLocal))}</span></label>
          <label><input type="radio" name="cf-${i}" value="remote">
            <span class="sync-val">手机：${escapeHtml(String(showRemote))}</span></label>
        </div>
        <div class="muted small">上次同步时是：${escapeHtml(String(showBase))}</div>
        ${isSecret && (f.local || f.remote) ? `<button type="button" class="sm" data-reveal="${i}-${j}">显示明文</button>` : ""}
      </div>`;
    }).join("");
    return `<div class="sync-conflict-card">${head}<div class="muted small">
      「${escapeHtml(c.platform || "")} ${escapeHtml(c.username || c.uid)}」</div>${fieldRows}</div>`;
  }).join("");

  return `
    <div class="note-box" style="margin-bottom:8px">
      还有 ${(st.conflicts || []).length} 条没裁决，裁决完才能继续。此刻电脑端密码库只读。
    </div>
    ${rows}
    <div style="display:flex;gap:8px;margin-top:12px;flex-wrap:wrap">
      <button type="button" class="primary" id="sync-resolve-submit">确认并继续同步</button>
      <button type="button" class="sm danger" id="sync-cancel">取消本次同步</button>
    </div>`;
}

function collectSyncChoices(box, st) {
  const choices = {};
  (st.conflicts || []).forEach((c, i) => {
    const picked = box.querySelector(`input[name="cf-${i}"]:checked`);
    if (!picked) return;
    if (c.kind === "orphan_category" && picked.value === "map") {
      const nameEl = box.querySelector(`#cf-map-${i}`);
      choices[String(i)] = { choice: "map_to_existing", category: (nameEl?.value || "").trim() };
    } else {
      choices[String(i)] = picked.value;
    }
  });
  return choices;
}

function bindSyncActions(box, st) {
  box._syncState = st;
  if (box.dataset.delegated) return;
  box.dataset.delegated = "1";

  const SIMPLE_ACT = {
    "sync-start": "/api/sync/start",
    "sync-stop": "/api/sync/stop",
    "sync-approve": "/api/sync/pair_approve",
    "sync-reject": "/api/sync/pair_reject",
    "sync-cancel": "/api/sync/cancel",
  };

  box.addEventListener("click", async e => {
    const curSt = box._syncState || {};
    const btn = e.target.closest("button");
    if (!btn || !box.contains(btn)) return;

    if (SIMPLE_ACT[btn.id]) {
      await api(SIMPLE_ACT[btn.id], {});
      refreshSyncPanel();
      return;
    }
    if (btn.id === "sync-unpair") {
      if (!confirm("解除配对后，这台手机要重新扫码才能同步。手机里的密码库不受影响。确定？")) return;
      await api("/api/sync/unpair", {});
      toast("已解除配对，下次开始同步会重新进入配对流程", "success", 4200);
      refreshSyncPanel();
      return;
    }
    if (btn.id === "sync-copy-adb") {
      try {
        await navigator.clipboard.writeText(curSt.adb_command || "");
        toast("adb 命令已复制");
      } catch (_) {
        toast("复制失败，请手动选中复制", "warn");
      }
      return;
    }
    if (btn.id === "sync-reconnect-qr") { refreshSyncPanel(); return; }
    if (btn.id === "sync-resolve-submit") {
      const choices = collectSyncChoices(box, curSt);
      const missing = (curSt.conflicts || []).length - Object.keys(choices).length;
      if (missing > 0) return toast(`还有 ${missing} 条没选`, "warn");
      await api("/api/sync/resolve", { choices });
      refreshSyncPanel();
      return;
    }
    if (btn.dataset.cross) {
      const choice = btn.dataset.cross;
      if (choice !== "merge") {
        const target = choice === "pc" ? "手机" : "电脑";
        if (!confirm(`确定用另一边的库整个覆盖${target}吗？覆盖后原数据只能在滚动快照里找回。`)) return;
      }
      await api("/api/sync/decide", { kind: "cross_vault", choice });
      refreshSyncPanel();
      return;
    }
    if (btn.id === "sync-gen-submit") {
      const picked = box.querySelector('input[name="sync-gen"]:checked');
      const choice = picked ? picked.value : "pc";
      const pwEl = box.querySelector("#sync-gen-pw");
      const password = choice === "phone" ? (pwEl ? pwEl.value : "") : "";
      const errEl = box.querySelector("#sync-gen-err");
      if (choice === "phone" && !password) {
        if (errEl) errEl.textContent = "请输入手机当前的主密码";
        return;
      }
      const res = await api("/api/sync/decide", { kind: "generation", choice, password });
      if (res && res.error) {
        if (errEl) errEl.textContent = res.error;
        return;
      }
      if (errEl) errEl.textContent = "";
      refreshSyncPanel();
      return;
    }
    if (btn.dataset.reveal) {
      const [i, j] = btn.dataset.reveal.split("-").map(Number);
      const c = (curSt.conflicts || [])[i];
      if (!c) return;
      const f = (c.fields || [c])[j];
      const card = btn.closest(".sync-conflict-card");
      const spans = card.querySelectorAll(".sync-val");
      if (btn.textContent === "显示明文") {
        if (spans[0]) spans[0].textContent = "电脑：" + (f.local || "（空）");
        if (spans[1]) spans[1].textContent = "手机：" + (f.remote || "（空）");
        btn.textContent = "隐藏";
      } else {
        if (spans[0]) spans[0].textContent = "电脑：" + syncMask(f.local);
        if (spans[1]) spans[1].textContent = "手机：" + syncMask(f.remote);
        btn.textContent = "显示明文";
      }
    }
  });

  box.addEventListener("change", e => {
    const radio = e.target.closest('input[name="sync-gen"]');
    if (!radio) return;
    const pw = box.querySelector("#sync-gen-pw");
    if (pw) pw.hidden = radio.value !== "phone" || !radio.checked;
  });
}

function renderSyncPanel(box, st) {
  // 阶段变化先记下来：下面可能因为签名未变直接 return，提示不能跟着被跳过
  noteSyncStage(st);
  const sig = [st.running, st.stage, st.port, (st.conflicts || []).length,
               st.decision ? st.decision.kind : "", st.paired,
               st.pairing ? st.pairing.sas : "", st.unlocked].join("|");
  if (box.dataset.sig === sig && box.dataset.rendered === "1") {
    const t = box.querySelector("#sync-countdown");
    if (t && st.idle_deadline) {
      const left = Math.max(0, Math.round(st.idle_deadline - Date.now() / 1000));
      t.textContent = `（空闲 ${Math.floor(left / 60)}:${String(left % 60).padStart(2, "0")} 后自动关闭）`;
    }
    return;
  }
  box.dataset.sig = sig;
  box.dataset.rendered = "1";
  box.innerHTML = buildSyncHtml(st);
  bindSyncActions(box, st);
  const t = box.querySelector("#sync-countdown");
  if (t && st.idle_deadline) {
    const left = Math.max(0, Math.round(st.idle_deadline - Date.now() / 1000));
    t.textContent = `（空闲 ${Math.floor(left / 60)}:${String(left % 60).padStart(2, "0")} 后自动关闭）`;
  }
}
