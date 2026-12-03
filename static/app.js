"use strict";
/* صاروخ SSS (SSS ROCKET) — واجهة التطبيق. كل النصوص القادمة من الخادم/المواقع تُعرض بـ textContent فقط. */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
function el(tag, props = {}, ...kids) {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (k === "class") n.className = v;
    else if (k === "text") n.textContent = v;
    else if (k.startsWith("on")) n.addEventListener(k.slice(2), v);
    else if (k === "style") n.style.cssText = v;
    else if (v === false || v == null) continue;
    else n.setAttribute(k, v === true ? "" : v);
  }
  for (const c of kids.flat()) if (c != null) n.append(c.nodeType ? c : document.createTextNode(c));
  return n;
}
/** أيقونة من مكتبة الرموز في index.html (<symbol id="i-…">) */
const ic = (name, cls = "ic") => {
  const t = document.createElement("template");
  t.innerHTML = `<svg class="${cls}"><use href="#i-${name}"/></svg>`;
  return t.content.firstChild;
};

async function api(path, opts = {}) {
  const init = { ...opts };
  const timeoutMs = Number(init.timeoutMs) || 0;
  delete init.timeoutMs;
  if (init.body && typeof init.body !== "string") {
    init.body = JSON.stringify(init.body);
    init.headers = { "Content-Type": "application/json" };
  }
  let timer = 0;
  if (timeoutMs > 0 && typeof AbortController !== "undefined") {
    const controller = new AbortController();
    init.signal = controller.signal;
    timer = setTimeout(() => controller.abort(), timeoutMs);
  }
  let r;
  try {
    r = await fetch(path, init);
  } catch (err) {
    if (err && err.name === "AbortError")
      throw new Error("استغرق تحليل الرابط وقتًا أطول من المعتاد. تحقق من الاتصال ثم أعد المحاولة.");
    throw new Error("تعذّر الاتصال بالخادم");
  } finally {
    if (timer) clearTimeout(timer);
  }
  let data = {};
  try { data = await r.json(); } catch { /* غير JSON */ }
  if (!r.ok) { const e = new Error(data.error || `خطأ ${r.status}`); e.detail = data.detail; throw e; }
  return data;
}

/* ───────── أدوات التنسيق ───────── */
const LTR = (s) => "\u2066" + s + "\u2069"; // يمنع انعكاس الأرقام والوحدات داخل نص RTL
const fmtSize = (b) => {
  if (!b) return "";
  if (b >= 1073741824) return LTR((b / 1073741824).toFixed(2) + " GB");
  if (b >= 1048576) return LTR((b / 1048576).toFixed(b >= 104857600 ? 0 : 1) + " MB");
  return LTR(Math.max(1, Math.round(b / 1024)) + " KB");
};
const fmtDur = (s) => {
  if (!s) return "";
  s = Math.round(s);
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), x = s % 60;
  return (h ? h + ":" + String(m).padStart(2, "0") : m) + ":" + String(x).padStart(2, "0");
};
const fmtEta = (s) => (s == null || s < 0 ? "" : LTR(s >= 3600 ? Math.floor(s / 3600) + ":" + String(Math.floor((s % 3600) / 60)).padStart(2, "0") + " س" : s >= 60 ? Math.ceil(s / 60) + " د" : s + " ث"));
const fmtSpeed = (b) => (b ? LTR(fmtSize(b).replace(/[\u2066\u2069]/g, "") + "/s") : "");
const extractUrl = (t) => (String(t || "").match(/https?:\/\/[^\s"'<>]+/i) || [null])[0];
const isUrl = (t) => /^https?:\/\/\S+$/i.test(String(t).trim());

async function copyText(t) {
  try { if (NATIVE) window.GrabitNative.copy(t); else await navigator.clipboard.writeText(t); toast("تم النسخ ✓"); }
  catch { toast("تعذّر النسخ"); }
}
/** صندوق «التفاصيل التقنية» القابل للطي مع زر نسخ؛ حالة الفتح تُحفظ عبر إعادة الرسم. */
function detailEl(text, key) {
  if (!text) return null;
  const open = S.open.has(key);
  const pre = el("pre", { class: "detail", text, dir: "ltr", hidden: !open });
  const cp = el("button", { class: "link", text: "نسخ", hidden: !open, onclick: () => copyText(text) });
  const tg = el("button", { class: "link", text: "التفاصيل التقنية", onclick: () => {
    const o = pre.hidden; pre.hidden = !o; cp.hidden = !o; o ? S.open.add(key) : S.open.delete(key);
  } });
  return el("div", { class: "dbox" }, tg, cp, pre);
}

let toastTimer;
function toast(msg, action) {
  const t = $("#toast");
  t.replaceChildren(msg);
  if (action) t.append(" ", el("a", { href: "#", text: action.label, onclick: (e) => { e.preventDefault(); action.fn(); t.hidden = true; } }));
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.hidden = true), 3800);
}

/* ───────── الحالة ───────── */
const NATIVE = typeof window.GrabitNative !== "undefined"; // داخل تطبيق أندرويد
const QUICK = NATIVE && new URLSearchParams(location.search).get("quick") === "1"; // نافذة تنزيل فوق تطبيق آخر
if (QUICK) document.documentElement.classList.add("quick");

/* ───────── الثيمات ───────── */
const THEME_BG = { neon: "#050507", amoled: "#000000", classic: "#0e0e10" };
function applyTheme(t) {
  if (!THEME_BG[t]) t = "neon";
  document.documentElement.dataset.theme = t;
  const m = document.querySelector('meta[name="theme-color"]');
  if (m) m.content = THEME_BG[t];
  if (NATIVE && window.GrabitNative.setBars) try { window.GrabitNative.setBars(THEME_BG[t]); } catch { /* ok */ }
  document.querySelectorAll("#themes .theme-btn").forEach((b) => b.setAttribute("aria-pressed", String(b.dataset.t === t)));
}
const S = { open: new Set(), _sig: "", settings: null, source: "youtube", filter: "all", files: [], jobs: [], view: "home", lastClip: "" };
try { S.source = localStorage.getItem("src") || "youtube"; S.lastSel = localStorage.getItem("sel") || ""; } catch { /* ok */ }

/* ───────── التنقل ───────── */
const TAB_OF = { cookies: "more", failed: "more" };   // شاشات فرعية تُبقي تبويب «المزيد» مضيئًا
function show(view) {
  S.view = view;
  $$(".view").forEach((v) => v.classList.toggle("active", v.id === "view-" + view));
  $$("#tabbar button").forEach((b) => b.classList.toggle("active", b.dataset.view === (TAB_OF[view] || view)));
  if (view === "library") refreshLibrary();
  if (view === "settings") loadSettingsView();
  if (view === "more" || view === "failed" || view === "library") poll(true);       // حدّث الحالة فورًا (لا تنتظر دورة الاستعلام البطيئة)
  if (view === "more") loadMoreView();
  if (view === "cookies" && window.loadCookies) loadCookies();
  if (view === "failed") renderFailed();
  window.scrollTo(0, 0);
}
$$("#tabbar button").forEach((b) => b.addEventListener("click", () => show(b.dataset.view)));
document.addEventListener("click", (e) => { const g = e.target.closest("[data-go]"); if (g) show(g.dataset.go); });

/* ───────── المواقع الشائعة ───────── */
const GLYPH = {
  YouTube: '<svg viewBox="0 0 24 24"><path d="M21.6 7.2a2.5 2.5 0 0 0-1.8-1.8C18.200 5 12 5 12 5s-6.200 0-7.800.4a2.5 2.5 0 0 0-1.800 1.800C2 8.800 2 12 2 12s0 3.200.4 4.800a2.500 2.500 0 0 0 1.800 1.800C5.800 19 12 19 12 19s6.200 0 7.800-.4a2.500 2.500 0 0 0 1.800-1.800C22 15.200 22 12 22 12s0-3.200-.4-4.800zM10 15V9l5.200 3z"/></svg>',
  Instagram: '<svg viewBox="0 0 24 24"><path d="M7 2h10a5 5 0 0 1 5 5v10a5 5 0 0 1-5 5H7a5 5 0 0 1-5-5V7a5 5 0 0 1 5-5zm0 2a3 3 0 0 0-3 3v10a3 3 0 0 0 3 3h10a3 3 0 0 0 3-3V7a3 3 0 0 0-3-3zm5 3.500A4.500 4.500 0 1 1 7.500 12 4.500 4.500 0 0 1 12 7.500zm0 2A2.500 2.500 0 1 0 14.500 12 2.500 2.500 0 0 0 12 9.500zM17.500 5.800a1.200 1.200 0 1 1-1.200 1.200 1.200 1.200 0 0 1 1.200-1.200z"/></svg>',
  TikTok: '<svg viewBox="0 0 24 24"><path d="M16.600 2h-3.200v13.200a2.800 2.800 0 1 1-2.800-2.800c.3 0 .6 0 .9.100V9.200a6 6 0 1 0 5.100 5.900V8.400a7.200 7.200 0 0 0 4.200 1.300V6.500a4.300 4.300 0 0 1-4.200-4.500z"/></svg>',
  SoundCloud: '<svg viewBox="0 0 24 24"><path d="M2 14.500v3h1.500v-3zm2.800-1.500v4.500h1.500V13zm2.800-1.700v6.200h1.500v-6.200zm2.800-1.300v7.500H12V10zm2.500-.700c-.4 0-.9.100-1.300.300v7.900h8.200A3.300 3.300 0 0 0 22 14.200a3.300 3.300 0 0 0-3.300-3.300c-.4 0-.7.100-1 .200A5.400 5.400 0 0 0 12.900 9.300z"/></svg>',
  Twitch: '<svg viewBox="0 0 24 24"><path d="M4 3 3 7v12h4v3h3l3-3h4l5-5V3zm15 10-3 3h-4.500l-2.500 2.500V16H6V5h13zm-3-5.500h-2v5h2zm-5 0H9v5h2z"/></svg>',
};
const SITES = [
  ["YouTube", "https://www.youtube.com", "linear-gradient(145deg,#ff3d3d,#b80000)", "Y"],
  ["Facebook", "https://www.facebook.com", "linear-gradient(145deg,#3b8bff,#0b4fc7)", "f"],
  ["Instagram", "https://www.instagram.com", "linear-gradient(45deg,#fdc468,#e1306c 45%,#7a2cd0)", "I"],
  ["TikTok", "https://www.tiktok.com", "linear-gradient(145deg,#2a2a2a,#000)", "T"],
  ["X", "https://x.com", "linear-gradient(145deg,#2b2b2b,#050505)", "X"],
  ["SoundCloud", "https://soundcloud.com", "linear-gradient(145deg,#ff8a00,#ff4400)", "S"],
  ["Vimeo", "https://vimeo.com", "linear-gradient(145deg,#2bc4f2,#0c7fb0)", "V"],
  ["Dailymotion", "https://www.dailymotion.com", "linear-gradient(145deg,#1a7dff,#0046a8)", "d"],
  ["Twitch", "https://www.twitch.tv", "linear-gradient(145deg,#9d5cff,#5a1fd0)", "t"],
  ["Reddit", "https://www.reddit.com", "linear-gradient(145deg,#ff6a2c,#d83a00)", "R"],
  ["Pinterest", "https://www.pinterest.com", "linear-gradient(145deg,#ee2a43,#a50019)", "P"],
  ["Bilibili", "https://www.bilibili.com", "linear-gradient(145deg,#27bbe8,#0584ad)", "B"],
];
function glyphEl(name, letter) {
  const b = el("b");
  if (GLYPH[name]) { const t = document.createElement("template"); t.innerHTML = GLYPH[name]; b.append(t.content.firstChild); }
  else b.append(el("span", { text: letter }));
  return b;
}
$("#shortcuts").append(...SITES.map(([n, u, bg, l]) => {
  const b = glyphEl(n, l); b.style.background = bg;
  return el("a", { class: "site", href: u, target: "_blank", rel: "noopener noreferrer",
    onclick: (e) => { if (NATIVE) { e.preventDefault(); window.GrabitNative.openBrowser(u); } } }, b, el("span", { text: n }));
}));

/* ───────── البحث / لصق الرابط ───────── */
$$("#source-chips .chip").forEach((c) => {
  c.classList.toggle("active", c.dataset.src === S.source);
  c.addEventListener("click", () => {
    S.source = c.dataset.src;
    try { localStorage.setItem("src", S.source); } catch { /* ok */ }
    $$("#source-chips .chip").forEach((x) => x.classList.toggle("active", x === c));
    if ($("#q").value.trim() && !isUrl($("#q").value)) $("#search-form").requestSubmit();
  });
});

$("#search-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  const q = $("#q").value.trim();
  if (!q) return;
  $("#q").blur();
  const u = extractUrl(q);
  if (u) return openSheet(u);
  const box = $("#results");
  $("#shortcuts-wrap").hidden = true;
  box.replaceChildren(el("div", { class: "spin" }));
  try {
    const { results } = await api(`/api/search?q=${encodeURIComponent(q)}&source=${S.source}`);
    if (!results.length) return box.replaceChildren(el("div", { class: "empty", text: "لا توجد نتائج" }));
    box.replaceChildren(...results.map((r) => el("div", { class: "item" },
      thumbEl(r.thumbnail, fmtDur(r.duration), () => openSheet(r.url, r)),
      el("div", { class: "meta", onclick: () => openSheet(r.url, r) },
        el("div", { class: "t", text: r.title, dir: "auto" }), el("div", { class: "s", text: r.uploader, dir: "auto" })),
      el("button", { class: "sq-btn", "aria-label": "تنزيل", onclick: () => openSheet(r.url, r) }, ic("dl")))));
  } catch (err) {
    box.replaceChildren(el("div", { class: "empty", text: err.message }));
  }
});
$("#q").addEventListener("input", () => {
  if (!$("#q").value) { $("#results").replaceChildren(); $("#shortcuts-wrap").hidden = false; }
});
$("#paste-btn").addEventListener("click", async () => {
  try {
    const t = await readClip();
    if (t) { $("#q").value = t.trim(); $("#search-form").requestSubmit(); } else toast("الحافظة فارغة");
  } catch { toast("اسمح بالوصول للحافظة أو الصق الرابط يدويًا"); $("#q").focus(); }
});

function thumbEl(url, dur, onclick) {
  const t = el("div", { class: "thumb", onclick });
  if (url) t.style.backgroundImage = `url("${url.replace(/"/g, "%22")}")`;
  else t.append(ic("video"));
  if (dur) t.append(el("i", { text: dur }));
  return t;
}

/* ───────── مراقبة الحافظة + المشاركة من تطبيقات أخرى ───────── */
const readClip = async () => (NATIVE ? window.GrabitNative.clipboard() : navigator.clipboard.readText());
async function checkClipboard() {
  if (document.hidden || S.view !== "home") return;
  try {
    const u = extractUrl(await readClip());
    if (u && u !== S.lastClip && !$("#sheet").offsetParent) {
      S.lastClip = u;
      $("#clip-url").textContent = u;
      $("#clip-banner").hidden = false;
    }
  } catch { /* لا إذن — تجاهل */ }
}
window.addEventListener("focus", checkClipboard);
document.addEventListener("visibilitychange", checkClipboard);
$("#clip-x").onclick = () => ($("#clip-banner").hidden = true);
$("#clip-go").onclick = () => { $("#clip-banner").hidden = true; openSheet(S.lastClip); };

/* ───────── ورقة اختيار الصيغة ───────── */
let sheetToken = 0;
function closeSheet() {
  $("#sheet").hidden = $("#sheet-bg").hidden = true; sheetToken++;
  if (QUICK) window.GrabitNative.finish();
}
$("#sheet-bg").addEventListener("click", closeSheet);
document.addEventListener("keydown", (e) => { if (e.key === "Escape") { closeSheet(); closePlayer(); } });

function pickDefault(opts) {
  if (S.lastSel && opts.some((o) => o.id === S.lastSel)) return S.lastSel;
  const st = S.settings || { default_kind: "video", video_height: 720, audio_format: "mp3:192" };
  if (st.default_kind === "audio") {
    const id = "a:" + st.audio_format;
    if (opts.some((o) => o.id === id)) return id;
  }
  const vids = opts.filter((o) => o.kind === "video");
  if (vids.length) return vids.reduce((a, b) => (Math.abs(+b.id.slice(2) - st.video_height) < Math.abs(+a.id.slice(2) - st.video_height) ? b : a)).id;
  return opts[0]?.id;
}

async function openSheet(url, preview) {
  const my = ++sheetToken;
  const body = $("#sheet-body");
  $("#sheet").hidden = $("#sheet-bg").hidden = false;
  $("#sheet").scrollTop = 0;
  const msg = el("div", { class: "empty", text: "جارٍ قراءة الرابط…", style: "padding-top:0" });
  body.replaceChildren(...[preview ? head(preview) : null, el("div", { class: "spin" }), msg].filter(Boolean));
  const slow = setTimeout(() => { if (my === sheetToken) msg.textContent = "ما زال يعمل… أول استخدام قد يستغرق حتى نصف دقيقة"; }, 8000);
  let info;
  try { info = await api(`/api/info?url=${encodeURIComponent(url)}`, { timeoutMs: 45000 }); }
  catch (err) {
    clearTimeout(slow);
    if (my !== sheetToken) return;
    return body.replaceChildren(...[el("div", { class: "err-box", text: err.message }), detailEl(err.detail, "sheet"),
      el("button", { class: "btn wide", text: "إعادة المحاولة", onclick: () => openSheet(url, preview) }),
      el("button", { class: "btn ghost wide", text: "إغلاق", onclick: closeSheet })].filter(Boolean));
  }
  clearTimeout(slow);
  if (my !== sheetToken) return;
  renderSheet(info);
}

function head(m) {
  return el("div", { class: "sh-head" }, thumbEl(m.thumbnail, fmtDur(m.duration)),
    el("div", {}, el("div", { class: "sh-title", text: m.title || "", dir: "auto" }),
      el("div", { class: "sh-sub", text: [m.uploader, m.site].filter(Boolean).join(" • "), dir: "auto" })));
}

function renderSheet(info) {
  const body = $("#sheet-body");
  let sel = pickDefault(info.options);
  let expanded = false;
  const list = el("div");
  const btn = el("button", { class: "btn big" }, el("span", { text: "تنزيل" }), ic("dl"));

  const row = (o) => el("button", { class: "opt", role: "radio", "aria-checked": String(o.id === sel),
    onclick: () => { sel = o.id; draw(); } },
    el("span", { class: "radio" }),
    el("span", { class: "lbl" }, el("b", { text: o.label }), o.note ? el("small", { text: o.note }) : null),
    o.size ? el("span", { class: "sz", text: "≈ " + fmtSize(o.size) }) : null,
    el("span", { class: "kind" }, ic(o.kind === "audio" ? "music" : "video")));

  function draw() {
    const shown = (o) => expanded || o.primary || o.id === sel;
    const out = [];
    for (const [kind, title] of [["audio", "الموسيقى"], ["video", "فيديو"]]) {
      const os = info.options.filter((o) => o.kind === kind && shown(o));
      if (os.length) out.push(el("div", { class: "group" }, ic(kind === "audio" ? "music" : "video"), title), ...os.map(row));
    }
    const hidden = info.options.filter((o) => !shown(o)).length;
    if (hidden || expanded)
      out.push(el("button", { class: "more", onclick: () => { expanded = !expanded; draw(); } },
        ic("layers"), el("b", { text: expanded ? "عرض أقل" : "المزيد من التنسيقات" }),
        el("span", { text: expanded ? "▲" : `▼ ${hidden}` })));
    list.replaceChildren(...out);
  }
  draw();

  btn.onclick = async () => {
    btn.disabled = true;
    try {
      const res = await api("/api/download", { method: "POST", body: { url: info.url, option: sel } });
      S.lastSel = sel;
      try { localStorage.setItem("sel", sel); } catch { /* ok */ }
      if (QUICK) return quitQuick(dupNote(res, "بدأ التنزيل ✓ — تابعه من إشعار صاروخ SSS"));
      closeSheet();
      toast("بدأ التنزيل", { label: "عرض", fn: () => show("library") });
      poll(true);
    } catch (err) { toast(err.message); btn.disabled = false; }
  };
  body.replaceChildren(...[QUICK ? qHeader(info.site_name) : null, head(info), list,
    el("div", { class: "sh-actions" }, btn)].filter(Boolean));
}

/* ───────── التنزيلات الجارية + المكتبة ───────── */
const LIVE = ["queued", "downloading", "processing", "waiting", "paused"];
const ACTIVE = ["queued", "downloading", "processing", "waiting"];
const post = (path) => api(path, { method: "POST" }).then(() => poll(true)).catch((e) => toast(e.message));
const stat = (icon, text) => el("span", {}, ic(icon), text);

function jobCard(j) {
  const pct = Math.round(j.progress || 0);
  const live = LIVE.includes(j.status);
  const kindName = j.kind === "audio" ? "موسيقى" : "فيديو";
  const sizeTxt = j.total
    ? LTR((j.total_exact ? "" : "≈ ") + fmtSize(j.downloaded || 0) + " / " + fmtSize(j.total))
    : (j.downloaded ? fmtSize(j.downloaded) : "");
  const acts = [];
  if (j.status === "downloading" || j.status === "queued")
    acts.push(el("button", { class: "alt", onclick: () => post(`/api/jobs/${j.id}/pause`) }, ic("pause"), "إيقاف مؤقت"));
  if (j.status === "waiting") {
    acts.push(el("button", { class: "alt", onclick: () => post(`/api/jobs/${j.id}/resume`) }, ic("refresh"), "أعد المحاولة الآن"));
    acts.push(el("button", { onclick: () => post(`/api/jobs/${j.id}/pause`) }, ic("pause"), "إيقاف"));
  }
  if (j.status === "paused")
    acts.push(el("button", { class: "alt", onclick: () => post(`/api/jobs/${j.id}/resume`) }, ic("play"), "استئناف"));
  if (live) acts.push(el("button", { onclick: () => post(`/api/jobs/${j.id}/cancel`) }, ic("x"), "إلغاء"));
  if (j.status === "error" || j.status === "canceled") {
    acts.push(el("button", { class: "alt", onclick: () => post(`/api/jobs/${j.id}/retry`) }, ic(j.resumable ? "play" : "refresh"), j.resumable ? "استئناف" : "إعادة المحاولة"));
    acts.push(el("button", { onclick: () => api(`/api/jobs/${j.id}`, { method: "DELETE" }).then(() => poll(true)) }, ic("trash"), "إزالة"));
  }
  const statusText = { queued: j.note || "في الانتظار…", processing: "جارٍ المعالجة…", paused: j.note || "متوقف مؤقتًا", canceled: "أُلغي",
    error: j.error || "فشل", done: "اكتمل", waiting: j.note || "بانتظار إعادة المحاولة…" }[j.status];
  const pills = [el("span", { class: "pill" }, ic(j.kind === "audio" ? "music" : "video"), kindName), el("span", { class: "pill", text: j.label })];
  if (j.site) pills.push(el("span", { class: "pill" }, ic("globe"), j.site));
  if (j.cookie_state === "used") pills.push(el("span", { class: "pill ck-pill" }, ic("cookie"), j.cookie_label || "Cookies"));
  else if (j.cookie_state === "expired") pills.push(el("span", { class: "pill ck-bad" }, ic("cookie"), "Cookies منتهية"));
  const keep = (j.status === "error" || j.status === "paused" || j.status === "waiting") && j.partial > 0
    ? el("div", { class: "hint-line" }, "محفوظ على الجهاز: ", fmtSize(j.partial), " — يُستأنف من هنا لا من الصفر (إن قبل الخادم، وإلا يُعلَن السبب)") : null;
  return el("div", { class: "job gb" + (j.status === "waiting" ? " wait" : "") },
    el("div", { class: "top" }, thumbEl(j.thumbnail, fmtDur(j.duration)),
      el("div", { class: "meta" }, el("div", { class: "t", text: j.title, dir: "auto" }), el("div", { class: "pills" }, pills))),
    live ? el("div", { class: "prow" },
      el("div", { class: "bar" + (j.status === "processing" ? " proc" : (j.status === "paused" || j.status === "waiting") ? " paused" : "") },
        el("div", { style: `width:${j.status === "processing" ? 100 : pct}%` })),
      el("div", { class: "pct", text: j.status === "processing" ? "…" : pct + "%" })) : null,
    j.status === "downloading" ? el("div", { class: "stats" },
      stat("db", sizeTxt || "—"), el("i", { class: "sp" }),
      stat("gauge", fmtSpeed(j.speed) || "—"), el("i", { class: "sp" }),
      stat("clock", fmtEta(j.eta) || "—")) : null,
    j.status !== "downloading" ? el("div", { class: "st-line" },
      el("span", { class: j.status === "error" ? "err" : "", text: statusText }),
      el("span", { text: live ? sizeTxt : "" })) : null,
    j.status === "downloading" && j.note ? el("div", { class: "hint-line", text: j.note }) : null,
    j.restart_reason && j.status !== "done" ? el("div", { class: "warn-line" }, ic("alert"), j.restart_reason) : null,
    j.status === "error" && j.fail_hint ? el("div", { class: "hint-line", text: j.fail_hint }) : null,
    keep,
    j.status === "error" ? detailEl(j.detail, "job-" + j.id) : null,
    acts.length ? el("div", { class: "actions" }, acts) : null);
}

function renderJobs() {
  const n = S.jobs.filter((j) => LIVE.includes(j.status)).length;
  const b = $("#badge");
  b.hidden = !n;
  b.textContent = n;
  const bad = S.jobs.filter((j) => j.status === "error" || j.status === "paused").length;
  const b2 = $("#badge2");
  b2.hidden = !bad;
  b2.textContent = bad;

  const sig = JSON.stringify(S.jobs) + "|" + [...S.open].join(",");
  if (sig === S._sig) return;       // لا تعد بناء القائمة (يغلق العناصر المفتوحة) إن لم يتغير شيء
  S._sig = sig;
  if (S.view === "failed") renderFailed();
  const live = S.jobs.filter((j) => [...LIVE, "error", "canceled"].includes(j.status));
  $("#active-jobs").replaceChildren(...live.map(jobCard));
}

function fileCard(f) {
  const fresh = S.jobs.some((j) => j.status === "done" && j.filename === f.name);
  const open = () => play(f);
  const thumb = el("div", { class: "thumb", onclick: open, style: f.thumbnail ? `background-image:url("${f.thumbnail.replace(/"/g, "%22")}")` : "" },
    f.thumbnail ? null : ic(f.kind === "audio" ? "music" : "video"));
  const share = NATIVE
    ? el("button", { class: "sq-btn alt", "aria-label": "مشاركة", onclick: () => window.GrabitNative.shareFile(f.name) }, ic("share"))
    : el("a", { class: "sq-btn alt", href: `/files/${encodeURIComponent(f.name)}?dl=1`, download: f.name, "aria-label": "حفظ" }, ic("save"));
  const del = el("button", { class: "sq-btn", "aria-label": "حذف", onclick: async () => {
    if (!confirm("حذف هذا الملف نهائيًا؟")) return;
    try { await api(`/api/files/${encodeURIComponent(f.name)}`, { method: "DELETE" }); refreshLibrary(); } catch (e) { toast(e.message); }
  } }, ic("trash"));
  return el("div", { class: "item gb" }, thumb,
    el("div", { class: "meta", onclick: open }, el("div", { class: "t", text: f.title, dir: "auto" }),
      el("div", { class: "pills" }, el("span", { class: "pill" }, ic(f.kind === "audio" ? "music" : "video"), f.kind === "audio" ? "موسيقى" : "فيديو"),
        f.size ? el("span", { class: "pill" }, ic("db"), fmtSize(f.size)) : null,
        fresh ? ic("check-c", "ic done-mark") : null)),
    el("div", { class: "file-actions" }, share, del));
}

function renderFiles() {
  const fs = S.files.filter((f) => S.filter === "all" || f.kind === S.filter);
  const box = $("#files");
  if (!fs.length) return box.replaceChildren(el("div", { class: "empty", text: "لا توجد ملفات منزّلة بعد" }));
  box.replaceChildren(...fs.map(fileCard));
}
$$("#lib-filter .chip").forEach((c) => c.addEventListener("click", () => {
  S.filter = c.dataset.f;
  $$("#lib-filter .chip").forEach((x) => x.classList.toggle("active", x === c));
  renderFiles();
}));

async function refreshLibrary() {
  try { S.files = (await api("/api/files")).files; renderFiles(); } catch (e) { toast(e.message); }
}

let pollTimer, lastActive = 0;
async function poll(now) {
  clearTimeout(pollTimer);
  try {
    S.jobs = (await api("/api/jobs")).jobs;
    renderJobs();
    if (S.view === "more") { const n = failedJobs().length; $("#mf-badge").hidden = !n; $("#mf-badge").textContent = n; $("#mf-sub").textContent = n ? `${n} تنزيل بانتظار قرارك` : "لا شيء معلّق"; }
    const active = S.jobs.filter((j) => ACTIVE.includes(j.status)).length;
    if (lastActive > active && S.view === "library") refreshLibrary();
    if (lastActive > active) {
      const done = S.jobs.find((j) => j.status === "done");
      if (done && S.view !== "library") toast("اكتمل التنزيل ✓", { label: "عرض", fn: () => show("library") });
    }
    lastActive = active;
  } catch { /* الخادم غير متاح مؤقتًا */ }
  pollTimer = setTimeout(poll, lastActive ? 900 : 4000);
}

/* ───────── المشغّل ───────── */
function play(f) {
  const src = `/files/${encodeURIComponent(f.name)}`;
  $("#player-title").textContent = f.title;
  const box = $("#player-box");
  if (f.kind === "audio") {
    const cover = el("div", { class: "cover" });
    if (f.thumbnail) cover.style.backgroundImage = `url("${f.thumbnail.replace(/"/g, "%22")}")`;
    box.replaceChildren(el("div", { style: "display:grid;place-items:center;width:100%" }, cover,
      el("audio", { src, controls: true, autoplay: true })));
  } else box.replaceChildren(el("video", { src, controls: true, autoplay: true, playsinline: true }));
  $("#player").hidden = false;
}
function closePlayer() {
  $("#player").hidden = true;
  $("#player-box").replaceChildren();
}
$("#player-x").onclick = closePlayer;

/* ───────── الإعدادات ───────── */
async function loadSettingsView() {
  try {
    const [s, st] = await Promise.all([api("/api/settings"), api("/api/status")]);
    S.settings = s;
    $("#s-dir").value = s.download_dir;
    $("#s-dir").disabled = NATIVE; // المجلد ثابت على أندرويد (التنزيلات/Grabit — حفاظًا على ملفاتك القديمة)
    $("#s-kind").value = s.default_kind;
    $("#s-height").value = String(s.video_height);
    $("#s-audio").value = s.audio_format;
    $("#s-par").value = String(s.max_parallel);
    applyTheme(s.theme);
    $("#s-wifi").value = s.wifi_only ? "1" : "0";
    $("#s-limit").value = String(s.limit_kbps || 0);
    $("#s-auto").value = s.auto_resume ? "1" : "0";
    $("#s-retries").value = String(s.max_retries);
    $("#s-share").value = s.share_mode || "sheet";
    $("#st-engine").textContent = st.engine ||
      (st.engine_state === "starting" ? "قيد التهيئة…" : st.engine_state ? "خطأ: " + st.engine_state : "غير مثبت ✗");
    $("#st-ffmpeg").textContent = st.ffmpeg ? "متوفر ✓" : "غير موجود ✗";
    $("#ab-ver").textContent = st.version || "—";
    $("#ab-eng").textContent = st.engine || "—";
    updateNotifRow();
  } catch (e) { toast(e.message); }
}
$$("#themes .theme-btn").forEach((b) => b.addEventListener("click", async () => {
  applyTheme(b.dataset.t);
  try { S.settings = await api("/api/settings", { method: "POST", body: { theme: b.dataset.t } }); } catch (e) { toast(e.message); }
}));
$("#s-save").onclick = async () => {
  try {
    S.settings = await api("/api/settings", { method: "POST", body: {
      ...(NATIVE ? {} : { download_dir: $("#s-dir").value }), default_kind: $("#s-kind").value, video_height: +$("#s-height").value,
      audio_format: $("#s-audio").value, max_parallel: +$("#s-par").value,
      auto_resume: $("#s-auto").value === "1", max_retries: +$("#s-retries").value,
      ...(NATIVE ? { share_mode: $("#s-share").value } : {}),
      ...(NATIVE ? { wifi_only: $("#s-wifi").value === "1", limit_kbps: +$("#s-limit").value } : {}) } });
    S.lastSel = ""; try { localStorage.removeItem("sel"); } catch { /* ok */ }
    toast("تم الحفظ ✓");
  } catch (e) { toast(e.message); }
};
const setBtn = (b, t) => { const sp = b.querySelector("span"); (sp || b).textContent = t; };
function updateNotifRow() {
  if (!NATIVE || !window.GrabitNative.notifEnabled) return;
  const on = window.GrabitNative.notifEnabled();
  $("#st-notif").textContent = on ? "مفعّلة ✓" : "معطّلة";
  $("#s-notif").textContent = on ? "إعدادات" : "تفعيل";
}
$("#s-notif").onclick = () => { try { window.GrabitNative.requestNotifications(); } catch { /* ok */ } };
window.grabitNotifChanged = updateNotifRow;
$("#s-update").onclick = async (e) => {
  const b = e.currentTarget, out = $("#upd-msg");
  b.disabled = true; setBtn(b, "جارٍ التحديث… قد يستغرق دقيقة");
  out.hidden = true; out.replaceChildren();
  try {
    toast((await api("/api/update-engine", { method: "POST" })).message);
    loadSettingsView();
  } catch (err) {
    out.hidden = false;
    out.replaceChildren(err.message, ...[detailEl(err.detail, "upd")].filter(Boolean));
  }
  b.disabled = false; setBtn(b, "تحديث المحرك (يصلح أعطال المواقع)");
};


/* ───────── حوار عام ───────── */
function openDlg(...kids) {
  $("#dlg-body").replaceChildren(...kids.flat().filter(Boolean));
  $("#dlg").hidden = $("#dlg-bg").hidden = false;
  $("#dlg").scrollTop = 0;
}
function closeDlg() { $("#dlg").hidden = $("#dlg-bg").hidden = true; }
$("#dlg-bg").addEventListener("click", closeDlg);

/* ───────── المزيد / غير المكتملة / عرض الاستئناف ───────── */
const failedJobs = () => S.jobs.filter((j) => j.status === "error" || j.status === "paused");
async function loadMoreView() {
  try {
    const c = await api("/api/cookies");
    const on = c.items.filter((i) => i.enabled).length;
    $("#mc-sub").textContent = c.items.length ? `${c.items.length} ملف • ${on} مفعّل${c.enabled ? "" : " • الميزة معطّلة"}` : "لا توجد ملفات بعد";
  } catch { /* ok */ }
  const n = failedJobs().length;
  $("#mf-badge").hidden = !n; $("#mf-badge").textContent = n;
  $("#mf-sub").textContent = n ? `${n} تنزيل بانتظار قرارك` : "لا شيء معلّق";
}
function renderFailed() {
  const l = failedJobs();
  const bytes = l.reduce((a, j) => a + (j.partial || 0), 0);
  $("#fl-sum").textContent = l.length ? `${l.length} تنزيل • ${bytes ? fmtSize(bytes) : "0"} محفوظة` : "لا توجد تنزيلات غير مكتملة";
  $("#fl-all").hidden = !l.length;
  $("#fl-list").replaceChildren(...(l.length ? l.map(jobCard) : [el("div", { class: "empty", text: "كل شيء على ما يرام ✓" })]));
}
$("#fl-back").onclick = () => show("more");
$("#fl-all").onclick = async () => {
  try { const r = await api("/api/jobs/resume-all", { method: "POST" }); toast(`استُؤنف ${r.count} تنزيل`); poll(true); } catch (e) { toast(e.message); }
};
/** عند فتح التطبيق: أخبر المستخدم بما استُؤنف تلقائيًا، واعرض حوار الاستئناف لما بقي متوقفًا. */
function resumeOffer() {
  const auto = S.jobs.filter((j) => ACTIVE.includes(j.status) && /بعد إعادة تشغيل/.test(j.note || "")).length;
  if (auto) toast(`استُؤنف ${auto} تنزيل غير مكتمل تلقائيًا`, { label: "عرض", fn: () => show("library") });
  const l = failedJobs().filter((j) => j.resumable || j.status === "paused");
  try { if (sessionStorage.getItem("resume-ask") === "1") return; sessionStorage.setItem("resume-ask", "1"); } catch { /* ok */ }
  if (!l.length || auto) return;
  const bytes = l.reduce((a, j) => a + (j.partial || 0), 0);
  openDlg(el("h2", { text: "تنزيلات غير مكتملة" }),
    el("p", { class: "sub", text: `لديك ${l.length} تنزيل لم يكتمل${bytes ? " (" + fmtSize(bytes) + " محفوظة على جهازك)" : ""}. الاستئناف يكمل من الجزء المحفوظ إن دعم الموقع ذلك، وإلا يبدأ من جديد ويُعرض لك السبب.` }),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: async () => { closeDlg(); try { const r = await api("/api/jobs/resume-all", { method: "POST" }); toast(`استُؤنف ${r.count} تنزيل`); poll(true); } catch (e) { toast(e.message); } } }, "استئناف الكل"),
      el("button", { class: "btn ghost", onclick: () => { closeDlg(); show("failed"); } }, "عرضها")),
    el("button", { class: "btn ghost wide", onclick: closeDlg }, "لاحقًا"));
}

/* ───────── المشاركة إلى التطبيق + التنزيل السريع ───────── */
const rocketTile = () => { const t = document.createElement("template"); t.innerHTML = '<span class="tile"><svg><use href="#i-rocket"/></svg></span>'; return t.content.firstChild; };
function qHeader(site) {
  return el("div", { class: "qh" }, rocketTile(), el("span", { class: "wordmark" }, el("b", { text: "SSS" }), " ROCKET"),
    site ? el("span", { class: "site-pill" }, ic("globe"), site) : null);
}
const dupNote = (res, okMsg) => (res && res.duplicate ? "هذا التنزيل موجود بالفعل في القائمة" : okMsg);
function quitQuick(msg) {
  sheetToken++; $("#sheet").hidden = $("#sheet-bg").hidden = true;
  if (QUICK) { window.GrabitNative.toast(msg); setTimeout(() => window.GrabitNative.finish(), 350); } else toast(msg);
}
/** الخيار الافتراضي المحفوظ في الإعدادات إن كان متاحًا لهذا الرابط (للفيديو: أقرب جودة أقل أو تساويه)، وإلا null. */
function quickOption(info) {
  const st = S.settings || { default_kind: "video", video_height: 720, audio_format: "mp3:192" };
  if (st.default_kind === "audio") { const id = "a:" + st.audio_format; return info.options.some((o) => o.id === id) ? id : null; }
  const vids = info.options.filter((o) => o.kind === "video" && /^v:\d+$/.test(o.id)).map((o) => ({ id: o.id, h: +o.id.slice(2) }));
  const ok = vids.filter((v) => v.h <= st.video_height).sort((a, b) => b.h - a.h);
  return ok.length ? ok[0].id : null;
}
/** صيغة الإعدادات الافتراضية؛ لا تحتاج إلى تحليل الرابط قبل إضافته لقائمة التنزيلات. */
function defaultShareOption() {
  const st = S.settings || { default_kind: "video", video_height: 720, audio_format: "mp3:192" };
  if (st.default_kind === "audio") {
    const fmt = ["m4a", "mp3:128", "mp3:192", "mp3:320"].includes(st.audio_format) ? st.audio_format : "mp3:192";
    return `a:${fmt}`;
  }
  const h = Number(st.video_height);
  return `v:${Number.isInteger(h) && h >= 144 && h <= 4320 ? h : 720}`;
}
function defaultShareLabel() {
  const option = defaultShareOption();
  if (option.startsWith("a:")) return option === "a:m4a" ? "صوت M4A" : `صوت ${option.split(":")[2]}K`;
  return `فيديو ${option.slice(2)}p`;
}
function sharedSite(url) {
  try {
    const host = new URL(url).hostname.toLowerCase().replace(/^www\./, "");
    const known = [
      [/^(youtube\.com|youtu\.be|youtube-nocookie\.com)$/, "YouTube"],
      [/^(facebook\.com|fb\.watch)$/, "Facebook"],
      [/^instagram\.com$/, "Instagram"],
      [/^tiktok\.com$/, "TikTok"],
      [/^(x\.com|twitter\.com)$/, "X"],
      [/^soundcloud\.com$/, "SoundCloud"],
      [/^vimeo\.com$/, "Vimeo"],
      [/^dailymotion\.com$/, "Dailymotion"],
      [/^twitch\.tv$/, "Twitch"],
      [/^reddit\.com$/, "Reddit"],
      [/^pinterest\.com$/, "Pinterest"],
      [/^bilibili\.com$/, "Bilibili"]
    ];
    return known.find(([re]) => re.test(host))?.[1] || host;
  } catch { return "رابط"; }
}
async function postDownload(url, option) {
  const res = await api("/api/download", { method: "POST", body: { url, option } });
  S.lastSel = option;
  return res;
}
const labelOf = (info, id) => (info.options.find((o) => o.id === id) || {}).label || id;

async function openQuick(url) {
  const my = ++sheetToken;
  const body = $("#sheet-body");
  const site = sharedSite(url);
  const defaultOption = defaultShareOption();
  $("#sheet").hidden = $("#sheet-bg").hidden = false;

  const startDefault = async (btn) => {
    if (btn) btn.disabled = true;
    try {
      const res = await postDownload(url, defaultOption);
      quitQuick(dupNote(res, `بدأ التنزيل ✓ (${defaultShareLabel()}) — تابعه من إشعار صاروخ SSS`));
    } catch (e) {
      if (btn) btn.disabled = false;
      toast(e.message);
    }
  };

  // الوضع السريع لا يحتاج إلى استخراج كل الجودات؛ يضيف المهمة فورًا بالإعدادات المحفوظة.
  if (S.settings && S.settings.share_mode === "quick") {
    body.replaceChildren(qHeader(site), el("div", { class: "hint-line", text: "جارٍ إضافة التنزيل بالإعدادات الافتراضية…" }));
    try {
      const res = await postDownload(url, defaultOption);
      quitQuick(dupNote(res, `بدأ التنزيل ✓ (${defaultShareLabel()}) — تابعه من إشعار صاروخ SSS`));
    } catch (err) {
      if (my !== sheetToken) return;
      body.replaceChildren(qHeader(site), el("div", { class: "err-box", text: err.message }),
        el("button", { class: "btn wide", text: "إعادة المحاولة", onclick: () => openQuick(url) }),
        el("button", { class: "btn ghost wide", text: "إغلاق", onclick: closeSheet }));
    }
    return;
  }

  const fastBtn = el("button", { class: "btn primary", onclick: (e) => startDefault(e.currentTarget) },
    ic("bolt"), `تنزيل الآن بالإعدادات الافتراضية • ${defaultShareLabel()}`);
  const closeBtn = el("button", { class: "btn ghost", onclick: closeSheet }, ic("x"), "إلغاء");
  body.replaceChildren(qHeader(site), el("div", { class: "spin" }),
    el("div", { class: "empty", text: "جارٍ قراءة الرابط واستخراج الجودات…", style: "padding-top:0" }),
    el("div", { class: "qbtns" }, fastBtn, closeBtn));

  let info;
  try { info = await api(`/api/info?url=${encodeURIComponent(url)}`, { timeoutMs: 45000 }); }
  catch (err) {
    if (my !== sheetToken) return;
    return body.replaceChildren(...[qHeader(site), el("div", { class: "err-box", text: err.message }),
      detailEl(err.detail, "sheet"),
      fastBtn,
      el("button", { class: "btn wide", text: "إعادة المحاولة", onclick: () => openQuick(url) }),
      closeBtn].filter(Boolean));
  }
  if (my !== sheetToken) return;

  const opt = quickOption(info);
  const go = async (btn) => {
    if (btn) btn.disabled = true;
    try {
      const res = await postDownload(info.url, opt);
      quitQuick(dupNote(res, `بدأ التنزيل ✓ (${labelOf(info, opt)}) — تابعه من إشعار صاروخ SSS`));
    } catch (e) { toast(e.message); if (btn) btn.disabled = false; }
  };
  const ck = info.cookies || {};
  const note = ck.state === "used" ? el("div", { class: "hint-line" }, ic("cookie", "ic"), " سيُستخدم ملف Cookies: ", LTR(ck.label || ""))
    : ck.state === "expired" ? el("div", { class: "warn-line" }, ic("alert"), "ملف Cookies لهذا الموقع منتهي الصلاحية — حدّثه إن كان المحتوى يتطلب تسجيل الدخول")
    : null;
  const quickBtn = el("button", { class: "btn primary", disabled: !opt, onclick: (e) => go(e.currentTarget) },
    ic("bolt"), el("span", { text: opt ? `تنزيل سريع • ${labelOf(info, opt)}` : "التنزيل الافتراضي غير متاح لهذا الرابط" }));
  body.replaceChildren(...[qHeader(info.site_name), head(info), note,
    !opt ? el("div", { class: "hint-line", text: "الجودة الافتراضية غير متاحة لهذا الرابط — اختر الجودة يدويًا." }) : null,
    el("div", { class: "qbtns" }, quickBtn,
      el("button", { class: "btn ghost", onclick: () => renderSheet(info) }, ic("layers"), "اختيار الجودة"),
      el("button", { class: "btn ghost", onclick: closeSheet }, ic("x"), "إلغاء"))].filter(Boolean));
}

/** عدة روابط: تُعرض للتحديد، ثم تُضاف مباشرة بالإعدادات الافتراضية دون انتظار تحليل كل رابط. */
async function openMulti(links) {
  const my = ++sheetToken;
  const body = $("#sheet-body");
  $("#sheet").hidden = $("#sheet-bg").hidden = false;
  const on = new Set(links.map((l) => l.url));
  const out = el("div", { class: "qres" });
  const run = el("button", { class: "btn primary" }, ic("bolt"), el("span"));
  const list = el("div", { class: "qlist" });
  const draw = () => {
    list.replaceChildren(...links.map((l) => el("div", { class: "ck gb", onclick: () => { on.has(l.url) ? on.delete(l.url) : on.add(l.url); draw(); } },
      el("span", { class: "chk", role: "checkbox", "aria-checked": String(on.has(l.url)) }, on.has(l.url) ? ic("check") : null),
      el("div", { class: "meta" }, el("div", { class: "t", text: l.url, dir: "ltr" }), el("div", { class: "pills" }, el("span", { class: "pill" }, ic("globe"), l.site || "رابط"))))));
    run.querySelector("span").textContent = `تنزيل المحدد بالإعدادات الافتراضية (${on.size})`;
    run.disabled = !on.size;
  };
  draw();
  run.onclick = async () => {
    run.disabled = true; out.replaceChildren();
    let okN = 0, dupN = 0;
    for (const l of links.filter((x) => on.has(x.url))) {
      const line = el("div", { text: `… ${l.site || l.url}` });
      out.append(line);
      try {
        const opt = defaultShareOption();
        const res = await postDownload(l.url, opt);
        if (res.duplicate) { dupN++; line.textContent = `= ${l.site}: موجود بالفعل`; }
        else { okN++; line.className = "ok"; line.textContent = `✓ ${l.site}: ${defaultShareLabel()}`; }
      } catch (e) { line.className = "no"; line.textContent = `✗ ${l.site || l.url}: ${e.message}`; }
    }
    if (my !== sheetToken) return;
    out.append(el("div", { text: `انتهى: بدأ ${okN}${dupN ? "، مكرر " + dupN : ""}` }));
    run.replaceWith(el("button", { class: "btn primary", onclick: () => quitQuick(okN ? `بدأ ${okN} تنزيل ✓` : "لم يبدأ أي تنزيل") }, "تم"));
  };
  body.replaceChildren(qHeader(`${links.length} روابط`), el("div", { class: "sh-label", text: "اختر الروابط المراد تنزيلها" }), list, out,
    el("div", { class: "qbtns" }, run, el("button", { class: "btn ghost", onclick: closeSheet }, ic("x"), "إلغاء")));
}
async function startShare(raw) {
  let links = [];
  if (QUICK) {
    const seen = new Set();
    for (const item of raw) {
      const url = extractUrl(item);
      if (!url || seen.has(url)) continue;
      try {
        const parsed = new URL(url);
        if (!["http:", "https:"].includes(parsed.protocol) || !parsed.hostname) continue;
      } catch { continue; }
      seen.add(url);
      links.push({ url, site: sharedSite(url) });
    }
  } else {
    try { links = (await api("/api/links", { method: "POST", body: { text: raw.join("\n") } })).links; } catch { /* ok */ }
  }
  if (!links.length) { toast("لم أجد رابطًا صالحًا"); if (QUICK) { window.GrabitNative.toast("لا يوجد رابط صالح في ما شاركته"); window.GrabitNative.finish(); } return; }
  if (links.length === 1) return QUICK ? openQuick(links[0].url) : openSheet(links[0].url);
  return openMulti(links);
}
window.grabitShare = (raw) => startShare(String(raw).split("\n"));   // onNewIntent أثناء فتح النافذة

/* ───────── جسر أندرويد ───────── */
window.grabitOpen = (url) => { closePlayer(); show("home"); $("#q").value = url; openSheet(url); };
window.grabitShow = (v) => show(v);
window.grabitPlay = async (name) => {            // يُستدعى من إشعار الاكتمال: افتح المكتبة وشغّل الملف
  closePlayer(); show("library");
  try { S.files = (await api("/api/files")).files; renderFiles(); } catch { return; }
  const f = S.files.find((x) => x.name === name);
  if (f) play(f);
};
window.grabitBack = () => {                       // true = استهلكت الواجهة زر الرجوع
  if (!$("#player").hidden) { closePlayer(); return true; }
  if (!$("#sheet").hidden) { closeSheet(); return true; }
  if (!$("#dlg").hidden) { closeDlg(); return true; }
  if (S.view === "cookies" || S.view === "failed") { show("more"); return true; }
  if (S.view !== "home") { show("home"); return true; }
  if ($("#results").childElementCount || $("#q").value) {
    $("#q").value = ""; $("#results").replaceChildren(); $("#shortcuts-wrap").hidden = false; return true;
  }
  return false;
};

/* ───────── البدء ───────── */
(async function init() {
  try { S.settings = await api("/api/settings"); } catch { /* ok */ }
  const p = new URLSearchParams(location.search);
  const shared = extractUrl([p.get("url"), p.get("text"), p.get("title")].join(" "));
  if (p.has("token") || shared) history.replaceState(null, "", "/");
  applyTheme(S.settings && S.settings.theme || document.documentElement.dataset.theme);
  if (QUICK) {
    $("#splash").remove();
    const go = (u) => (u ? startShare([u]) : (window.GrabitNative.toast("لا يوجد رابط في الحافظة"), window.GrabitNative.finish()));
    if (p.get("urls")) startShare(p.get("urls").split("\n"));
    else if (p.get("url")) go(p.get("url"));
    else {                                  // وضع «الرابط المنسوخ»: الحافظة تُقرأ بعد أن تأخذ النافذة التركيز
      const read = () => extractUrl(window.GrabitNative.clipboard());
      setTimeout(() => go(read()), 350);
    }
    return;
  }
  poll();
  setTimeout(() => $("#splash").classList.add("hide"), 650);
  $$(".native-only").forEach((r) => (r.hidden = !NATIVE));
  if (NATIVE) api("/api/app-update").then((r) => {
    if (!r.available) return;
    $("#app-update").hidden = false;
    $("#app-update-go").onclick = () => window.GrabitNative.openExternal(r.apk || r.url);
  }).catch(() => {});
  if (shared) { $("#q").value = shared; startShare([p.get("url"), p.get("text"), p.get("title")].filter(Boolean)); } else checkClipboard();
  setTimeout(resumeOffer, 1500);
  if (!NATIVE && "serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
})();
