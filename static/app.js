"use strict";
/* Grabit — واجهة التطبيق. كل النصوص القادمة من الخادم/المواقع تُعرض بـ textContent فقط. */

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
const svg = (d, extra = "") => {
  const t = document.createElement("template");
  t.innerHTML = `<svg viewBox="0 0 24 24" ${extra}>${d}</svg>`;
  return t.content.firstChild;
};
const ICON = {
  music: '<path d="M9 18V6l10-2v12"/><circle cx="6.5" cy="18" r="2.5"/><circle cx="16.5" cy="16" r="2.5"/>',
  video: '<rect x="3" y="5" width="18" height="14" rx="3"/><path d="m10 9.5 5 2.5-5 2.5z"/>',
  dl: '<path d="M12 4v11m0 0-4.5-4.5M12 15l4.5-4.5M5 20h14"/>',
  trash: '<path d="M4 7h16M9 7V4h6v3m-8 0 1 13h8l1-13"/>',
  save: '<path d="M12 3v12m0 0-4-4m4 4 4-4M5 21h14"/>',
};

async function api(path, opts = {}) {
  const init = { ...opts };
  if (init.body && typeof init.body !== "string") {
    init.body = JSON.stringify(init.body);
    init.headers = { "Content-Type": "application/json" };
  }
  let r;
  try { r = await fetch(path, init); } catch { throw new Error("تعذّر الاتصال بالخادم"); }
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
const fmtEta = (s) => (s == null || s < 0 ? "" : s >= 60 ? Math.ceil(s / 60) + " د" : s + " ث");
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
  if (action) t.append(" ", el("a", { href: "#", style: "color:#f6b900;font-weight:700", text: action.label, onclick: (e) => { e.preventDefault(); action.fn(); t.hidden = true; } }));
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.hidden = true), 3800);
}

/* ───────── الحالة ───────── */
const NATIVE = typeof window.GrabitNative !== "undefined"; // داخل تطبيق أندرويد
const QUICK = NATIVE && new URLSearchParams(location.search).get("quick") === "1"; // نافذة تنزيل فوق تطبيق آخر
if (QUICK) document.documentElement.classList.add("quick");

/* ───────── الثيمات ───────── */
const THEME_BG = { neon: "#050305", amoled: "#000000", classic: "#0e0e10" };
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
function show(view) {
  S.view = view;
  $$(".view").forEach((v) => v.classList.toggle("active", v.id === "view-" + view));
  $$("#tabbar button").forEach((b) => b.classList.toggle("active", b.dataset.view === view));
  if (view === "library") refreshLibrary();
  if (view === "settings") loadSettingsView();
  window.scrollTo(0, 0);
}
$$("#tabbar button").forEach((b) => b.addEventListener("click", () => show(b.dataset.view)));

/* ───────── المواقع الشائعة ───────── */
const SITES = [
  ["YouTube", "https://www.youtube.com", "#e53935", "Y"], ["Facebook", "https://www.facebook.com", "#1877f2", "f"],
  ["Instagram", "https://www.instagram.com", "#c13584", "I"], ["TikTok", "https://www.tiktok.com", "#222", "T"],
  ["X", "https://x.com", "#111", "X"], ["SoundCloud", "https://soundcloud.com", "#f50", "S"],
  ["Vimeo", "https://vimeo.com", "#1ab7ea", "V"], ["Dailymotion", "https://www.dailymotion.com", "#0066dc", "D"],
  ["Twitch", "https://www.twitch.tv", "#9146ff", "t"], ["Reddit", "https://www.reddit.com", "#ff4500", "R"],
  ["Pinterest", "https://www.pinterest.com", "#e60023", "P"], ["Bilibili", "https://www.bilibili.com", "#00a1d6", "B"],
];
$("#shortcuts").append(...SITES.map(([n, u, c, l]) =>
  el("a", { class: "site", href: u, target: "_blank", rel: "noopener noreferrer",
    onclick: (e) => { if (NATIVE) { e.preventDefault(); window.GrabitNative.openBrowser(u); } } },
    el("b", { style: `background:${c};border:1px solid #333`, text: l }), el("span", { text: n }))));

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
      el("button", { class: "icon-btn", "aria-label": "تنزيل", onclick: () => openSheet(r.url, r) }, svg(ICON.dl)))));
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
  else t.append(svg(ICON.video));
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
  try { info = await api(`/api/info?url=${encodeURIComponent(url)}`); }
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
  const btn = el("button", { class: "btn", text: "تنزيل" });

  const row = (o) => el("button", { class: "opt", role: "radio", "aria-checked": String(o.id === sel),
    onclick: () => { sel = o.id; draw(); } },
    el("span", { class: "radio" }),
    el("span", { class: "lbl" }, el("b", { text: o.label }), o.note ? el("small", { text: o.note }) : null),
    o.size ? el("span", { class: "sz", text: "≈ " + fmtSize(o.size) }) : null,
    svg(o.kind === "audio" ? ICON.music : ICON.video));

  function draw() {
    const shown = (o) => expanded || o.primary || o.id === sel;
    const out = [];
    for (const [kind, title] of [["audio", "الموسيقى"], ["video", "فيديو"]]) {
      const os = info.options.filter((o) => o.kind === kind && shown(o));
      if (os.length) out.push(el("div", { class: "group", text: title }), ...os.map(row));
    }
    const hidden = info.options.filter((o) => !shown(o)).length;
    if (hidden || expanded)
      out.push(el("button", { class: "more", onclick: () => { expanded = !expanded; draw(); } },
        el("b", { text: expanded ? "عرض أقل" : "المزيد من التنسيقات", style: "font-weight:600" }),
        el("span", { text: expanded ? "▲" : `▼ ${hidden}` })));
    list.replaceChildren(...out);
  }
  draw();

  btn.onclick = async () => {
    btn.disabled = true;
    try {
      await api("/api/download", { method: "POST", body: { url: info.url, option: sel } });
      S.lastSel = sel;
      try { localStorage.setItem("sel", sel); } catch { /* ok */ }
      if (QUICK) {                         // نبقى في التطبيق المصدر: إشعار قصير ثم إغلاق النافذة
        sheetToken++; $("#sheet").hidden = $("#sheet-bg").hidden = true;
        window.GrabitNative.toast("بدأ التنزيل ✓ — تابعه من إشعار Grabit");
        setTimeout(() => window.GrabitNative.finish(), 350);
        return;
      }
      closeSheet();
      toast("بدأ التنزيل", { label: "عرض", fn: () => show("library") });
      poll(true);
    } catch (err) { toast(err.message); btn.disabled = false; }
  };
  body.replaceChildren(...[QUICK ? el("div", { class: "sh-label", text: "تنزيل بصيغة" }) : null, head(info), list,
    el("div", { class: "sh-actions" }, btn)].filter(Boolean));
}

/* ───────── التنزيلات الجارية + المكتبة ───────── */
function jobCard(j) {
  const active = j.status === "downloading" || j.status === "processing" || j.status === "queued";
  const pct = Math.round(j.progress || 0);
  const stText = j.note || { queued: "في الانتظار…", processing: "جارٍ المعالجة…", canceled: "أُلغي", error: j.error || "فشل",
    downloading: `${pct}%` }[j.status];
  const acts = [];
  if (active) acts.push(el("button", { text: "إلغاء", onclick: () => api(`/api/jobs/${j.id}/cancel`, { method: "POST" }).then(() => poll(true)) }));
  if (j.status === "error" || j.status === "canceled") {
    acts.push(el("button", { text: "إعادة المحاولة", onclick: () => api(`/api/jobs/${j.id}/retry`, { method: "POST" }).then(() => poll(true)) }));
    acts.push(el("button", { text: "إزالة", onclick: () => api(`/api/jobs/${j.id}`, { method: "DELETE" }).then(() => poll(true)) }));
  }
  return el("div", { class: "job" },
    el("div", { class: "top" }, thumbEl(j.thumbnail),
      el("div", { class: "meta" }, el("div", { class: "t", text: j.title, dir: "auto" }),
        el("div", { class: "s", text: j.label }))),
    active ? el("div", { class: "bar" + (j.status === "processing" ? " proc" : "") }, el("div", { style: `width:${j.status === "processing" ? 100 : pct}%` })) : null,
    el("div", { class: "st" }, el("span", { class: j.status === "error" ? "err" : "", text: stText }),
      el("span", { text: j.status === "downloading" ? [fmtSpeed(j.speed), fmtEta(j.eta)].filter(Boolean).join(" • ") : "" })),
    j.status === "error" ? detailEl(j.detail, "job-" + j.id) : null,
    acts.length ? el("div", { class: "actions" }, acts) : null);
}

function renderJobs() {
  const n = S.jobs.filter((j) => ["queued", "downloading", "processing"].includes(j.status)).length;
  const b = $("#badge");
  b.hidden = !n;
  b.textContent = n;
  const sig = JSON.stringify(S.jobs);
  if (sig === S._sig) return;       // لا تعد بناء القائمة (يغلق العناصر المفتوحة) إن لم يتغير شيء
  S._sig = sig;
  const live = S.jobs.filter((j) => ["queued", "downloading", "processing", "error", "canceled"].includes(j.status));
  $("#active-jobs").replaceChildren(...live.map(jobCard));
}

function renderFiles() {
  const fs = S.files.filter((f) => S.filter === "all" || f.kind === S.filter);
  const box = $("#files");
  if (!fs.length) return box.replaceChildren(el("div", { class: "empty", text: "لا توجد ملفات منزّلة بعد" }));
  box.replaceChildren(...fs.map((f) => el("div", { class: "item" },
    el("div", { class: "thumb", onclick: () => play(f), style: f.thumbnail ? `background-image:url("${f.thumbnail.replace(/"/g, "%22")}")` : "" },
      f.thumbnail ? null : svg(f.kind === "audio" ? ICON.music : ICON.video)),
    el("div", { class: "meta", onclick: () => play(f) }, el("div", { class: "t", text: f.title, dir: "auto" }),
      el("div", { class: "s", text: `${f.kind === "audio" ? "موسيقى" : "فيديو"} • ${fmtSize(f.size)}` })),
    NATIVE ? null : el("a", { class: "icon-btn", href: `/files/${encodeURIComponent(f.name)}?dl=1`, download: f.name, "aria-label": "حفظ" }, svg(ICON.save)),
    el("button", { class: "icon-btn", "aria-label": "حذف", onclick: async () => {
      if (!confirm("حذف هذا الملف نهائيًا؟")) return;
      try { await api(`/api/files/${encodeURIComponent(f.name)}`, { method: "DELETE" }); refreshLibrary(); } catch (e) { toast(e.message); }
    } }, svg(ICON.trash)))));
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
    const active = S.jobs.filter((j) => ["queued", "downloading", "processing"].includes(j.status)).length;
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
    $("#s-dir").disabled = NATIVE; // المجلد ثابت على أندرويد: التنزيلات/Grabit
    $("#s-kind").value = s.default_kind;
    $("#s-height").value = String(s.video_height);
    $("#s-audio").value = s.audio_format;
    $("#s-par").value = String(s.max_parallel);
    applyTheme(s.theme);
    $("#s-wifi").value = s.wifi_only ? "1" : "0";
    $("#s-limit").value = String(s.limit_kbps || 0);
    $("#st-engine").textContent = st.engine ||
      (st.engine_state === "starting" ? "قيد التهيئة…" : st.engine_state ? "خطأ: " + st.engine_state : "غير مثبت ✗");
    $("#st-ffmpeg").textContent = st.ffmpeg ? "متوفر ✓" : "غير موجود ✗";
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
      ...(NATIVE ? { wifi_only: $("#s-wifi").value === "1", limit_kbps: +$("#s-limit").value } : {}) } });
    S.lastSel = ""; try { localStorage.removeItem("sel"); } catch { /* ok */ }
    toast("تم الحفظ ✓");
  } catch (e) { toast(e.message); }
};
$("#s-update").onclick = async (e) => {
  const b = e.currentTarget, out = $("#upd-msg");
  b.disabled = true; b.textContent = "جارٍ التحديث… قد يستغرق دقيقة";
  out.hidden = true; out.replaceChildren();
  try {
    toast((await api("/api/update-engine", { method: "POST" })).message);
    loadSettingsView();
  } catch (err) {
    out.hidden = false;
    out.replaceChildren(err.message, ...[detailEl(err.detail, "upd")].filter(Boolean));
  }
  b.disabled = false; b.textContent = "تحديث المحرك (يصلح أعطال المواقع)";
};

/* ───────── جسر أندرويد ───────── */
window.grabitOpen = (url) => { closePlayer(); show("home"); $("#q").value = url; openSheet(url); };
window.grabitShow = (v) => show(v);
window.grabitBack = () => {                       // true = استهلكت الواجهة زر الرجوع
  if (!$("#player").hidden) { closePlayer(); return true; }
  if (!$("#sheet").hidden) { closeSheet(); return true; }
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
    const go = (u) => (u ? openSheet(u) : (window.GrabitNative.toast("لا يوجد رابط في الحافظة"), window.GrabitNative.finish()));
    if (p.get("url")) go(p.get("url"));
    else {                                  // وضع «الرابط المنسوخ»: الحافظة تُقرأ بعد أن تأخذ النافذة التركيز
      const read = () => extractUrl(window.GrabitNative.clipboard());
      setTimeout(() => go(read()), 350);
    }
    return;
  }
  poll();
  $$(".native-only").forEach((r) => (r.hidden = !NATIVE));
  if (NATIVE) api("/api/app-update").then((r) => {
    if (!r.available) return;
    $("#app-update").hidden = false;
    $("#app-update-go").onclick = () => window.GrabitNative.openExternal(r.apk || r.url);
  }).catch(() => {});
  if (shared) { $("#q").value = shared; openSheet(shared); } else checkClipboard();
  if (!NATIVE && "serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
})();
