"use strict";
/* شاشة «ملفات تعريف الارتباط»: قائمة المواقع، الإضافة (ملف/حافظة/يدوي/تسجيل دخول داخل التطبيق)،
   التفاصيل، الاستبدال، التصدير. القيم لا تُعرض أبدًا: الخادم لا يُرسل إلا أسماء الـCookies وأعدادها.
   يعتمد على أدوات app.js (el, ic, api, toast, openDlg, closeDlg, copyText, readClip, NATIVE, show). */

const CK = { items: [], enabled: true, sel: new Set(), selMode: false };
const CK_STATE = { valid: "صالح", partial: "منتهي جزئيًا", expired: "منتهي الصلاحية", unreadable: "تعذّرت القراءة" };
const CK_SRC = { file: "ملف من الجهاز", clipboard: "الحافظة", manual: "إدخال يدوي", webview: "تسجيل دخول داخل التطبيق" };
const CK_COLORS = ["#ff3d3d,#b80000", "#3b8bff,#0b4fc7", "#a020f0,#5a1fd0", "#ff8a00,#ff4400", "#2bc4f2,#0c7fb0", "#2ee59d,#0a8f5d", "#e0208a,#8f0f55"];
const ckColor = (site) => `linear-gradient(145deg,${CK_COLORS[[...site].reduce((a, c) => a + c.charCodeAt(0), 0) % CK_COLORS.length]})`;
const ckDate = (sec) => (sec ? new Date(sec * 1000).toLocaleDateString("ar", { year: "numeric", month: "short", day: "numeric" }) : "—");
const ckDateTime = (sec) => (sec ? new Date(sec * 1000).toLocaleString("ar", { dateStyle: "medium", timeStyle: "short" }) : "—");
const ckTitle = (it) => (it.label && it.label !== it.site ? it.label : it.site);

async function loadCookies() {
  try {
    const r = await api("/api/cookies");
    CK.items = r.items; CK.enabled = r.enabled;
    const ids = new Set(CK.items.map((i) => i.id));
    CK.sel = new Set([...CK.sel].filter((i) => ids.has(i)));
    renderCookies();
  } catch (e) { toast(e.message); }
}
window.grabitCookiesChanged = () => { if (S.view === "cookies") loadCookies(); else toast("تم حفظ الجلسة ✓"); };

function glyph(site) {
  const g = el("span", { class: "gl", style: `background:${ckColor(site)}` });
  g.append(el("span", { text: (site[0] || "?").toUpperCase() }));
  return g;
}

function renderCookies() {
  const g = $("#ck-global");
  g.setAttribute("aria-checked", String(CK.enabled));
  $("#ck-global-sub").textContent = CK.enabled ? "عند التنزيل يُمرَّر لكل موقع ملفه فقط" : "معطّلة: لن يُستخدم أي ملف عند التنزيل";
  $("#ck-selbar").hidden = !CK.selMode;
  $("#ck-selcount").textContent = CK.sel.size;
  const box = $("#ck-list");
  if (!CK.items.length) {
    return box.replaceChildren(el("div", { class: "empty" }, ic("cookie", "ic"), el("div", { text: "لا توجد ملفات Cookies بعد" }),
      el("div", { class: "hint-line", text: "أضف جلسة موقع تسجّل فيه الدخول (يوتيوب، إنستغرام…) لتنزيل ما يتطلب حسابك." })));
  }
  box.replaceChildren(...CK.items.map(cookieCard));
}

function stPill(it) {
  const cls = it.state === "valid" ? "valid" : it.state === "partial" ? "partial" : "expired";
  return el("span", { class: "st " + cls }, CK_STATE[it.state] || it.state);
}

function cookieCard(it) {
  const checked = CK.sel.has(it.id);
  const open = () => {
    if (CK.selMode) { checked ? CK.sel.delete(it.id) : CK.sel.add(it.id); renderCookies(); } else cookieDetails(it.id);
  };
  const sw = el("button", { class: "toggle", role: "switch", "aria-checked": String(it.enabled), "aria-label": "تفعيل لهذا الموقع",
    onclick: async (e) => {
      e.stopPropagation();
      try { await api(`/api/cookies/${it.id}/toggle`, { method: "POST", body: { enabled: !it.enabled } }); loadCookies(); } catch (er) { toast(er.message); }
    } }, el("i"));
  return el("div", { class: "ck gb" + (it.enabled && CK.enabled ? "" : " off"), "data-id": it.id },
    CK.selMode ? el("span", { class: "chk", role: "checkbox", "aria-checked": String(checked), onclick: open }, checked ? ic("check") : null) : null,
    glyph(it.site),
    el("div", { class: "meta", onclick: open },
      el("div", { class: "t", text: ckTitle(it), dir: "auto" }),
      el("div", { class: "s", text: `${it.site} • ${it.count} Cookie`, dir: "auto" }),
      el("div", { class: "pills" }, stPill(it), it.private ? el("span", { class: "st mute" }, ic("lock", "ic"), "جلسة خاصة") : null,
        it.expired && it.state !== "expired" ? el("span", { class: "st warn", text: `${it.expired} منتهٍ` }) : null)),
    CK.selMode ? null : sw);
}

$("#ck-back").onclick = () => show("more");
$("#ck-global").onclick = async () => {
  try { CK.enabled = (await api("/api/cookies/enabled", { method: "POST", body: { enabled: !CK.enabled } })).enabled; renderCookies(); } catch (e) { toast(e.message); }
};
$("#ck-add").onclick = () => addDialog();
$("#ck-sel-x").onclick = () => { CK.selMode = false; CK.sel.clear(); renderCookies(); };
$("#ck-sel-del").onclick = () => deleteIds([...CK.sel]);
$("#ck-sel-export").onclick = () => exportDialog([...CK.sel]);

/* ───────── قراءة ملف / حافظة ───────── */
function pickFile() {
  return new Promise((resolve) => {
    const inp = $("#ck-file");
    inp.value = "";
    inp.onchange = async () => {
      const f = inp.files && inp.files[0];
      if (!f) return resolve(null);
      if (f.size > 1_000_000) { toast("الملف كبير جدًا (الحد 1 MB)"); return resolve(null); }
      try { resolve({ text: await f.text(), name: f.name }); } catch { toast("تعذّرت قراءة الملف"); resolve(null); }
    };
    inp.click();
  });
}
async function clipText() {
  try { const t = await readClip(); if (t && t.trim()) return t; toast("الحافظة فارغة"); } catch { toast("اسمح بالوصول للحافظة أو استخدم الإدخال اليدوي"); }
  return null;
}
function importSummary(r) {
  const parts = [`أُضيف ${r.sites ? r.sites.length : 1} موقع (${r.count} Cookie)`];
  if (r.skipped) parts.push(`تُخطّي ${r.skipped} سطرًا غير صالح`);
  if (r.expired) parts.push(`${r.expired} منتهية`);
  return parts.join(" • ");
}
async function doImport(body) {
  try {
    const r = await api("/api/cookies", { method: "POST", body });
    closeDlg(); toast(importSummary(r)); loadCookies();
    return r;
  } catch (e) { toast(e.message); return null; }
}

/* ───────── حوار الإضافة ───────── */
function choice(icon, title, sub, fn, disabled) {
  return el("button", { class: "choice", disabled: !!disabled, onclick: fn },
    el("span", { class: "ri" }, ic(icon)), el("span", { class: "rl" }, el("b", { text: title }), el("small", { text: sub })));
}
function addDialog() {
  openDlg(el("h2", { text: "إضافة ملف Cookies" }),
    el("p", { class: "sub", text: "يُحفظ لكل موقع ملفه المنفصل ولا يُستخدم مع موقع آخر. صيغة الملف: Netscape HTTP Cookie File." }),
    choice("folder", "استيراد ملف من الجهاز", "ملف cookies.txt يُصدَّر من متصفحك", async () => {
      const f = await pickFile();
      if (f) doImport({ text: f.text, source: "file" });
    }),
    choice("clipboard", "لصق من الحافظة", "يُتحقَّق من الصيغة قبل الحفظ", async () => {
      const t = await clipText();
      if (t) doImport({ text: t, source: "clipboard" });
    }),
    choice("edit", "إدخال يدوي", "عنوان الموقع + بيانات الـCookies", manualDialog),
    choice("globe", "تسجيل الدخول داخل التطبيق", NATIVE ? "افتح الموقع، سجّل دخولك، ثم احفظ الجلسة" : "متاح في تطبيق أندرويد فقط", loginDialog, !NATIVE));
}

function manualDialog() {
  const url = el("input", { type: "url", placeholder: "https://www.example.com", dir: "ltr", autocomplete: "off" });
  const text = el("textarea", { placeholder: "# Netscape HTTP Cookie File\n.example.com\tTRUE\t/\tTRUE\t0\tname\tvalue\n\nأو بصيغة الترويسة:\nsessionid=abc123; csrftoken=xyz", spellcheck: "false" });
  const label = el("input", { type: "text", placeholder: "مثال: حسابي الشخصي" });
  openDlg(el("h2", { text: "إدخال يدوي" }),
    el("p", { class: "sub", text: "الصق نص ملف Netscape كاملًا، أو سلسلة Cookie مثل: a=1; b=2 (وفي هذه الحالة أدخل عنوان الموقع)." }),
    el("label", { class: "fld" }, el("span", { text: "عنوان الموقع" }), url),
    el("label", { class: "fld" }, el("span", { text: "بيانات الـCookies" }), text),
    el("label", { class: "fld label" }, el("span", { text: "اسم للحساب (اختياري)" }), label),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: () => doImport({ mode: "manual", url: url.value.trim(), text: text.value, label: label.value.trim() }) }, "حفظ"),
      el("button", { class: "btn ghost", onclick: addDialog }, "رجوع")));
}

function loginDialog() {
  const url = el("input", { type: "url", value: "https://", dir: "ltr", autocomplete: "off" });
  const priv = el("input", { type: "checkbox" });
  openDlg(el("h2", { text: "تسجيل الدخول داخل التطبيق" }),
    el("p", { class: "sub", text: "يُفتح متصفح التطبيق الداخلي؛ سجّل دخولك ثم اضغط «حفظ الجلسة». يُقرأ فقط ما في جلسة هذا المتصفح، ولا يُلمَس أي تطبيق آخر ولا حسابات الجهاز." }),
    el("label", { class: "fld" }, el("span", { text: "عنوان صفحة تسجيل الدخول" }), url),
    el("label", { class: "chk-row" }, priv, el("span", {}, el("b", { text: "جلسة خاصة منفصلة" }), " — للمواقع التي تحتاج حسابًا مختلفًا: تُمسح كوكيز المتصفح الداخلي قبل البدء وبعد الحفظ.")),
    el("div", { class: "warnbox" }, ic("alert"), "الجلسة الخاصة لا تضمن إخفاء هويتك، ولا تمحو سجلات الموقع على خوادمه أو ما يعرفه عنك أصلًا. هي تفصل جلسات الدخول داخل التطبيق فقط."),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: () => {
        const u = url.value.trim();
        if (!/^https?:\/\/[^\s/]+\.[^\s/]+/i.test(u)) return toast("أدخل عنوانًا صحيحًا يبدأ بـ https://");
        closeDlg();
        window.GrabitNative.cookieLogin(u, priv.checked);
      } }, "فتح المتصفح"),
      el("button", { class: "btn ghost", onclick: addDialog }, "رجوع")));
}

/* ───────── التفاصيل / الاستبدال ───────── */
async function cookieDetails(id) {
  let d;
  try { d = await api(`/api/cookies/${id}`); } catch (e) { return toast(e.message); }
  const fact = (k, v) => el("div", { class: "fact" }, el("small", { text: k }), el("b", { text: String(v), dir: "auto" }));
  const title = el("div", { class: "sh-head" }, glyph(d.site), el("div", { class: "grow" }, el("div", { class: "sh-title", text: ckTitle(d), dir: "auto" }), el("div", { class: "sh-sub", text: d.site })));
  const sw = el("button", { class: "toggle", role: "switch", "aria-checked": String(d.enabled), onclick: async () => {
    try { await api(`/api/cookies/${id}/toggle`, { method: "POST", body: { enabled: !d.enabled } }); loadCookies(); cookieDetails(id); } catch (e) { toast(e.message); }
  } }, el("i"));
  openDlg(title,
    el("div", { class: "row" }, el("span", { class: "rl" }, el("b", { text: "مفعّل لهذا الموقع" }), el("small", { text: "حساب واحد فقط يعمل لكل موقع" })), sw),
    d.state === "expired" || d.state === "partial" ? el("div", { class: "warnbox" }, ic("alert"), d.state === "expired"
      ? "كل الـCookies منتهية الصلاحية؛ لن تُمرَّر للتنزيل. سجّل دخولك من جديد ثم استبدل الملف."
      : "بعض الـCookies منتهية؛ إن فشل تنزيل محتوى خاص فاستبدل الملف.") : null,
    el("div", { class: "facts" },
      fact("الحالة", CK_STATE[d.state] || d.state), fact("عدد Cookies", d.count),
      fact("المنتهية", d.expired), fact("أقرب انتهاء", ckDate(d.next_expiry)),
      fact("Secure", d.secure ?? "—"), fact("HttpOnly", d.http_only ?? "—"),
      fact("المصدر", CK_SRC[d.source] || d.source), fact("آخر تحديث", ckDateTime(d.updated)),
      fact("النوع", d.private ? "جلسة خاصة" : "عادي"), fact("جلسة (بلا انتهاء)", d.session ?? "—")),
    el("div", { class: "h3", text: "النطاقات" }), el("div", { class: "tags" }, d.domains.map((x) => el("span", { class: "tag", text: x }))),
    el("div", { class: "h3", text: "أسماء الـCookies (القيم مخفية دائمًا)" }),
    el("div", { class: "tags" }, (d.names || []).map((x) => el("span", { class: "tag", text: x }))),
    el("div", { class: "btns" },
      el("button", { class: "btn ghost", onclick: () => renameDialog(d) }, ic("edit"), "تسمية"),
      el("button", { class: "btn ghost", onclick: () => replaceDialog(d) }, ic("refresh"), "استبدال")),
    el("div", { class: "btns" },
      el("button", { class: "btn ghost", onclick: () => exportDialog([id]) }, ic("upload"), "تصدير"),
      el("button", { class: "btn ghost", onclick: () => deleteIds([id]) }, ic("trash"), "حذف")));
}

function renameDialog(d) {
  const inp = el("input", { type: "text", value: ckTitle(d) });
  openDlg(el("h2", { text: "تسمية الحساب" }), el("label", { class: "fld label" }, el("span", { text: "الاسم" }), inp),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: async () => {
        try { await api(`/api/cookies/${d.id}/rename`, { method: "POST", body: { label: inp.value } }); loadCookies(); cookieDetails(d.id); } catch (e) { toast(e.message); }
      } }, "حفظ"),
      el("button", { class: "btn ghost", onclick: () => cookieDetails(d.id) }, "رجوع")));
}

function replaceDialog(d) {
  const send = async (text) => {
    try {
      const r = await api(`/api/cookies/${d.id}/replace`, { method: "POST", body: { text } });
      toast(`تم تحديث الملف (${r.count} Cookie)${r.skipped ? " • تُخطّي " + r.skipped : ""}`); loadCookies(); cookieDetails(d.id);
    } catch (e) { toast(e.message); }
  };
  openDlg(el("h2", { text: "استبدال ملف " + d.site }),
    el("p", { class: "sub", text: "يُقبل فقط ملف يخص نفس الموقع؛ ملف موقع آخر يُرفض ولا يُستخدم." }),
    choice("folder", "من ملف على الجهاز", "cookies.txt بصيغة Netscape", async () => { const f = await pickFile(); if (f) send(f.text); }),
    choice("clipboard", "من الحافظة", "الصق نص الملف", async () => { const t = await clipText(); if (t) send(t); }),
    el("button", { class: "btn ghost wide", onclick: () => cookieDetails(d.id) }, "رجوع"));
}

/* ───────── الحذف ───────── */
function deleteIds(ids) {
  if (!ids.length) return toast("لم تحدد شيئًا");
  openDlg(el("h2", { text: ids.length === 1 ? "حذف ملف Cookies؟" : `حذف ${ids.length} ملفات؟` }),
    el("p", { class: "sub", text: "سيتم حذف الجلسة المحفوظة نهائيًا من هذا الجهاز. ستحتاج لتسجيل الدخول من جديد لاستعادتها." }),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: async () => {
        try { await api("/api/cookies/delete", { method: "POST", body: { ids } }); CK.sel.clear(); CK.selMode = false; closeDlg(); toast("تم الحذف"); loadCookies(); } catch (e) { toast(e.message); }
      } }, "حذف"),
      el("button", { class: "btn ghost", onclick: closeDlg }, "إلغاء")));
}
function deleteAllDialog() {
  if (!CK.items.length) return toast("لا توجد ملفات");
  openDlg(el("h2", { text: "حذف كل الملفات؟" }),
    el("p", { class: "sub", text: `سيتم حذف ${CK.items.length} ملف نهائيًا.` }),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: async () => {
        try { await api("/api/cookies", { method: "DELETE" }); CK.sel.clear(); CK.selMode = false; closeDlg(); toast("تم حذف الكل"); loadCookies(); } catch (e) { toast(e.message); }
      } }, "حذف الكل"),
      el("button", { class: "btn ghost", onclick: closeDlg }, "إلغاء")));
}

/* ───────── التصدير (بطلب صريح فقط) ───────── */
function exportDialog(ids) {
  if (!ids.length) return toast("لم تحدد شيئًا");
  const fetchText = async () => (await api("/api/cookies/export", { method: "POST", body: { ids } })).text;
  openDlg(el("h2", { text: "تصدير Cookies" }),
    el("div", { class: "warnbox" }, ic("alert"), "الملف يحتوي جلسة تسجيل دخولك: من يملكه يستطيع دخول حسابك. احتفظ به لنفسك ولا ترسله لأحد. لا يُصدَّر شيء تلقائيًا."),
    choice("save", "حفظ كملف", NATIVE ? "في التنزيلات ← Grabit" : "تنزيل ملف sss-cookies.txt", async () => {
      try {
        const t = await fetchText();
        if (NATIVE) { window.GrabitNative.saveText("sss-cookies.txt", t) ? toast("حُفظ في التنزيلات/Grabit/sss-cookies.txt") : toast("تعذّر الحفظ"); }
        else {
          const a = el("a", { href: URL.createObjectURL(new Blob([t], { type: "text/plain" })), download: "sss-cookies.txt" });
          document.body.append(a); a.click(); a.remove(); toast("تم تنزيل الملف");
        }
        closeDlg();
      } catch (e) { toast(e.message); }
    }),
    choice("copy", "نسخ إلى الحافظة", "قد تقرأها تطبيقات أخرى؛ امسحها بعد الاستخدام", async () => {
      try { await copyText(await fetchText()); closeDlg(); } catch (e) { toast(e.message); }
    }),
    el("button", { class: "btn ghost wide", onclick: closeDlg }, "إلغاء"));
}

/* ───────── قائمة ⋮ ───────── */
$("#ck-more").onclick = () => {
  const item = (icon, t, fn, cls = "") => el("button", { class: "choice " + cls, onclick: () => { closeDlg(); fn(); } },
    el("span", { class: "ri" }, ic(icon)), el("span", { class: "rl" }, el("b", { text: t })));
  const one = CK.sel.size === 1 ? [...CK.sel][0] : null;
  const ids = CK.sel.size ? [...CK.sel] : CK.items.map((i) => i.id);
  openDlg(el("div", { class: "menu-pop" },
    el("h2", { text: "المزيد" }),
    item("check-c", CK.selMode ? "إنهاء التحديد" : "تحديد عدة ملفات", () => { CK.selMode = !CK.selMode; if (!CK.selMode) CK.sel.clear(); renderCookies(); }),
    item("clipboard", "استيراد من الحافظة", async () => { const t = await clipText(); if (t) doImport({ text: t, source: "clipboard" }); }),
    item("copy", CK.sel.size ? "نسخ المحدد إلى الحافظة" : "نسخ الكل إلى الحافظة", () => exportCopy(ids)),
    item("upload", CK.sel.size ? "تصدير المحدد كملف" : "تصدير الكل كملف", () => exportDialog(ids)),
    item("refresh", "تحديث / استبدال ملف", () => (one ? replaceDialog(CK.items.find((i) => i.id === one)) : toast("حدّد ملفًا واحدًا أولًا (تحديد عدة ملفات)"))),
    item("play", "تفعيل الكل", async () => { try { await api("/api/cookies/all-enabled", { method: "POST", body: { enabled: true } }); loadCookies(); } catch (e) { toast(e.message); } }),
    item("pause", "تعطيل الكل", async () => { try { await api("/api/cookies/all-enabled", { method: "POST", body: { enabled: false } }); loadCookies(); } catch (e) { toast(e.message); } }),
    item("trash", "حذف المحدد", () => deleteIds([...CK.sel]), "danger"),
    item("trash", "حذف الكل", deleteAllDialog, "danger")));
};
function exportCopy(ids) {
  if (!ids.length) return toast("لا توجد ملفات");
  openDlg(el("h2", { text: "نسخ Cookies إلى الحافظة؟" }),
    el("div", { class: "warnbox" }, ic("alert"), "ستحتوي الحافظة على جلسات تسجيل دخول حساسة، وقد تقرأها تطبيقات أخرى. امسحها بعد الاستخدام."),
    el("div", { class: "btns" },
      el("button", { class: "btn", onclick: async () => {
        try { const r = await api("/api/cookies/export", { method: "POST", body: { ids } }); await copyText(r.text); closeDlg(); } catch (e) { toast(e.message); }
      } }, "نسخ"),
      el("button", { class: "btn ghost", onclick: closeDlg }, "إلغاء")));
}
