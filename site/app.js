/* PureAlarm web app: Pure Encapsulations prices of all shops that ship to Austria.
 *
 * The prices come as data/products.json from GitHub Actions (scraper/build_data.py), read from
 * medizinfuchs.at twice a day. Settings (your products, discount limit) stay in this browser.
 * Alarms: a product of yours is cheaper than the day before or at its lowest price in 60 days,
 * or a product's discount against the UVP reaches your limit.
 */
"use strict";

const STORE_KEY = "purealarm";
const MF = "https://www.medizinfuchs.at";
const DEFAULT_FAVS = ["Curcumin", "Magnesium Citrat", "Calcium Citrat", "L-Lysin", "B-Complex plus"];
const OLD_DEFAULT_FAVS = [["Curcumin", "Magnesium", "Calcium", "L-Lysin", "B-Complex plus"]];  // replaced by the new default

const $ = (id) => document.getElementById(id);
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
const eur = (v) => (v == null ? "–" : v.toLocaleString("de-AT", { style: "currency", currency: "EUR" }));
const eur4 = (v) => (v == null ? "–" : v.toLocaleString("de-AT", { minimumFractionDigits: 2, maximumFractionDigits: 3 }) + " €");

// ------------------------------------------------------------------ settings
const defaults = {
  favTerms: DEFAULT_FAVS, favIds: [], minDiscount: 35, alarmAll: false, alarmDrop: true, withShip: true,
  sort: "discount", shop: "", scope: "fav", q: "", notified: [], open: [],
};
function load() {
  let saved = {};
  try { saved = JSON.parse(localStorage.getItem(STORE_KEY) || "{}") || {}; } catch (e) { /* none */ }
  const s = { ...defaults, ...saved };
  if (OLD_DEFAULT_FAVS.some((old) => JSON.stringify(old) === JSON.stringify(s.favTerms))) s.favTerms = DEFAULT_FAVS.slice();
  // since 1.1 prices are always incl. shipping, so the old default limit of 40 % became 35 %;
  // "migrated" marks settings that went through this (v alone came from the defaults in 1.1.0)
  if (!saved.migrated) {
    if (s.minDiscount === 40) s.minDiscount = 35;
    s.migrated = 2;
  }
  s.withShip = true;  // always incl. shipping
  return s;
}
// in the Android app: the settings also go to the app, which checks the prices in the background
const APP = window.PureAlarmApp || null;
function save() {
  try { localStorage.setItem(STORE_KEY, JSON.stringify(S)); } catch (e) { /* private mode */ }
  if (APP) {
    const { favTerms, favIds, minDiscount, alarmAll, alarmDrop, withShip, shop } = S;
    try { APP.saveSettings(JSON.stringify({ favTerms, favIds, minDiscount, alarmAll, alarmDrop, withShip, shop })); } catch (e) { /* old app */ }
  }
}
const S = load();
let DATA = null;

// ------------------------------------------------------------- matching
const norm = (t) => String(t || "").toLowerCase().replace(/ß/g, "ss").replace(/ae/g, "ä").replace(/oe/g, "ö").replace(/ue/g, "ü")
  .normalize("NFKD").replace(/[\u0300-\u036f]/g, "").replace(/[-/()]/g, " ");
function termMatch(p, term) {
  const hay = norm(`${p.name} ${p.size}`);
  const words = norm(term).split(/\s+/).filter(Boolean);
  return words.length > 0 && words.every((w) => hay.includes(w));
}
const isFav = (p) => S.favIds.includes(p.id) || S.favTerms.some((t) => termMatch(p, t));

// Shipping for one pack: free from the shop's "frei ab" value. Same rule as total() in build_data.py.
const shipOf = (o) => (o[2] == null || (o[3] != null && o[1] >= o[3]) ? 0 : o[2]);
const cost = (o) => Math.round((o[1] + shipOf(o)) * 100) / 100;

// The price the app shows: cheapest offer incl. shipping (of the chosen shop).
function view(p) {
  let offers = p.offers || [];
  if (S.shop) offers = offers.filter((o) => o[0] === S.shop);
  if (!offers.length) return null;
  const best = offers.reduce((a, b) => (cost(b) < cost(a) ? b : a));
  const c = cost(best);
  return {
    offer: best, price: best[1], cost: c, shop: best[0],
    discount: p.uvp && p.uvp > c ? Math.round(((p.uvp - c) / p.uvp) * 100) : p.uvp ? 0 : null,
    perUnit: p.unit_count ? c / p.unit_count : null,
  };
}

// Why a product rings the alarm (empty list: it does not).
function reasons(p) {
  const v = view(p);
  if (!v) return [];
  const out = [];
  const fav = isFav(p);
  if (v.discount != null && v.discount >= S.minDiscount && (fav || S.alarmAll)) out.push({ kind: "disc", text: `−${v.discount} % unter UVP` });
  const now = p.best_total;  // the history holds prices incl. shipping
  if (fav && S.alarmDrop && !S.shop && now != null && !p.stale) {
    // small moves of a few cents are noise: a drop counts from 2 %
    if (p.prev_day != null && now <= p.prev_day * 0.98) out.push({ kind: "drop", text: `${eur(p.prev_day - now)} billiger als gestern` });
    else if (p.low60 != null && now <= p.low60 * 0.99) out.push({ kind: "drop", text: "tiefster Preis seit 60 Tagen" });
  }
  return out;
}

// ---------------------------------------------------------------- data
async function loadData(force) {
  try {
    const resp = await fetch(`data/products.json${force ? `?t=${Date.now()}` : ""}`, { cache: force ? "no-store" : "no-cache" });
    if (resp.status === 404 && APP && !DATA) {
      status("Erster Start: PureAlarm liest jetzt alle Preise von medizinfuchs.at (ca. 10–15 Minuten, am besten im WLAN). Du kannst die App solange schließen.");
      watchScan();
      return;
    }
    if (!resp.ok) throw new Error(resp.status);
    DATA = await resp.json();
    const st = DATA.stats || {};
    const current = DATA.products.filter((p) => p.offers.length && !p.stale).length;
    const known = Math.max(st.known || 0, DATA.products.length);
    if (current < known) status(`${current} von ${known} Packungen mit aktuellen Preisen; der Rest wird in den nächsten Stunden gelesen.`);
    else if (DATA.errors && DATA.errors.length) status(`Beim letzten Lesen gab es Probleme (${DATA.errors.length}); manche Preise sind älter.`);
    else status("");
  } catch (e) {
    status(DATA ? "Offline: zeige die zuletzt geladenen Preise." : "Preise konnten nicht geladen werden.");
  }
}
function status(text) { $("status").textContent = text || ""; }

// Android app: the app reads the prices itself; show how far it got and load the result
let polling = null;
function watchScan() {
  if (!APP || polling) return;
  const since = Date.now();
  const tick = async () => {
    let p = {};
    try { p = JSON.parse(APP.progress()); } catch (e) { /* old app */ }
    if (p.running || p.pending) {
      status(p.total ? `Lese Preise von medizinfuchs.at … ${p.done} von ${p.total} Produkten` : "Lese die Produktliste von medizinfuchs.at …");
      return;
    }
    if (Date.now() - since < 10e3) return;  // the scan has not started yet
    clearInterval(polling);
    polling = null;
    await loadData(true);
    render();
    if (p.lastError) status(`Preise lesen hat nicht geklappt: ${p.lastError}`);
  };
  polling = setInterval(tick, 2000);
  tick();
}

// ------------------------------------------------------------ rendering
function shopName(id) { return (DATA && DATA.shops[id]) || `Shop ${id}`; }
function shipText(o) {
  if (o[2] == null) return "Versand unbekannt";
  if (shipOf(o) === 0) return "versandkostenfrei";
  return `${eur(o[1])} + ${eur(o[2])} Versand${o[3] ? ` (frei ab ${eur(o[3])})` : ""}`;
}

function spark(history) {
  if (!history || history.length < 2) return "";
  const vals = history.map((h) => h[1]);
  const min = Math.min(...vals), max = Math.max(...vals), w = 300, h = 46, pad = 4;
  const x = (i) => pad + (i / (vals.length - 1)) * (w - 2 * pad);
  const y = (v) => (max === min ? h / 2 : pad + (1 - (v - min) / (max - min)) * (h - 2 * pad));
  const d = vals.map((v, i) => `${i ? "L" : "M"}${x(i).toFixed(1)},${y(v).toFixed(1)}`).join("");
  return `<svg class="spark" viewBox="0 0 ${w} ${h}" preserveAspectRatio="none" aria-label="Preisverlauf">
    <path d="${d}" fill="none" stroke="var(--accent)" stroke-width="2" vector-effect="non-scaling-stroke"/></svg>
    <div class="small muted">Bestpreis der letzten ${history.length} Tage: ${eur(min)} – ${eur(max)}</div>`;
}

function card(p, v, why) {
  const fav = isFav(p);
  const starOn = S.favIds.includes(p.id);
  const unit = p.unit === "Stk." ? "Stück" : p.unit || "Einheit";
  const tags = [];
  if (fav) tags.push(`<span class="tag">⭐ meins</span>`);
  why.forEach((r) => tags.push(`<span class="tag ${r.kind}">${r.kind === "drop" ? "📉 " : "🏷️ "}${esc(r.text)}</span>`));
  if (p.stale) tags.push(`<span class="tag stale">Preis nicht aktuell</span>`);
  const offers = (p.offers || []).filter((o) => !S.shop || o[0] === S.shop).slice().sort((a, b) => cost(a) - cost(b));
  const rows = offers.map((o) => `<tr class="${o === v.offer ? "best" : ""}">
      <td><a href="${MF}/redirect/id/${encodeURIComponent(o[0])}/ppn/${encodeURIComponent(p.ppn)}" target="_blank" rel="noopener nofollow">${esc(shopName(o[0]))}</a>
        <div class="small muted">${esc(shipText(o))}${o[4] ? ` · ${esc(o[4])}` : ""}</div></td>
      <td class="r">${eur(cost(o))}<div class="small muted">inkl. Versand</div></td></tr>`).join("");
  return `<article class="card ${why.length ? "hit" : ""} ${S.open.includes(p.id) ? "open" : ""}" data-id="${esc(p.id)}">
    <div class="top">
      <div class="pic">${p.image ? `<img src="${esc(p.image)}" alt="" loading="lazy" referrerpolicy="no-referrer">` : "💊"}</div>
      <div class="info">
        <div class="name">${esc(p.name)}</div>
        <div class="sub">${esc(p.size)}${v.perUnit ? ` · ${eur4(v.perUnit)} pro ${unit}` : ""}</div>
        <div class="sub">bei ${esc(shopName(v.shop))} · ${esc(shipText(v.offer))}</div>
        <div class="tags">${tags.join("")}</div>
      </div>
      <div class="price">
        <button class="star ${starOn ? "on" : ""}" data-star="${esc(p.id)}" title="Dieses Produkt merken" aria-label="merken">${starOn ? "★" : "☆"}</button>
        <div class="now">${eur(v.cost)}</div><div class="small muted">inkl. Versand</div>
        ${p.uvp ? `<div class="uvp">UVP ${eur(p.uvp)}</div>` : ""}
        ${v.discount ? `<div class="pct">−${v.discount} %</div>` : ""}
      </div>
    </div>
    <div class="offers">
      ${spark(p.history)}
      <table>${rows}</table>
      <div class="small muted" style="margin-top:6px">${offers.length} Shops mit Versand nach Österreich ·
        <a href="${MF}${esc(p.url)}" target="_blank" rel="noopener">auf medizinfuchs.at</a>${p.pzn ? ` · PZN ${esc(p.pzn)}` : ""}</div>
    </div>
  </article>`;
}

function render() {
  if (!DATA) { $("list").innerHTML = `<div class="empty">Lade Preise …</div>`; return; }
  const upd = new Date(DATA.updated);
  $("updated").innerHTML = `${DATA.products.length} Produkte<br>Stand ${upd.toLocaleString("de-AT", { weekday: "short", hour: "2-digit", minute: "2-digit" })}`;
  $("version").textContent = `Version ${DATA.version}`;

  // shop menu
  const shops = Object.entries(DATA.shops).sort((a, b) => a[1].localeCompare(b[1], "de"));
  const sel = $("shop");
  const want = `<option value="">Alle Shops</option>` + shops.map(([id, n]) => `<option value="${esc(id)}">${esc(n)}</option>`).join("");
  if (sel.dataset.sig !== String(shops.length)) { sel.innerHTML = want; sel.dataset.sig = String(shops.length); }
  sel.value = S.shop;

  // settings panel
  $("favs").innerHTML = S.favTerms.map((t, i) => `<span class="chip">${esc(t)}<button data-unfav="${i}" aria-label="entfernen">×</button></span>`).join("")
    + S.favIds.map((id) => { const p = DATA.products.find((x) => x.id === id); return p ? `<span class="chip">★ ${esc(p.name)} ${esc(p.size)}<button data-unstar="${esc(id)}" aria-label="entfernen">×</button></span>` : ""; }).join("");
  $("mindisc").textContent = `${S.minDiscount} %`;
  $("alarmAll").checked = S.alarmAll;
  $("alarmDrop").checked = S.alarmDrop;

  // alarms
  const hits = [];
  for (const p of DATA.products) {
    const why = reasons(p);
    if (why.length) hits.push({ p, v: view(p), why });
  }
  hits.sort((a, b) => (b.why.some((r) => r.kind === "drop") - a.why.some((r) => r.kind === "drop")) || (b.v.discount ?? 0) - (a.v.discount ?? 0));
  const box = $("alarms");
  box.hidden = hits.length === 0;
  box.innerHTML = `<h2>🔔 Im Angebot <span class="count">${hits.length}</span></h2>` + hits.slice(0, 12).map(({ p, v, why }) =>
    `<div class="alarm-item" data-goto="${esc(p.id)}">
       ${p.image ? `<img src="${esc(p.image)}" alt="" loading="lazy" referrerpolicy="no-referrer">` : ""}
       <div><div>${esc(p.name)} <span class="muted small">${esc(p.size)}</span></div><div class="why">${esc(why.map((r) => r.text).join(" · "))}</div></div>
       <div class="p">${eur(v.cost)}<div class="small muted">${esc(shopName(v.shop))}</div></div>
     </div>`).join("") + (hits.length > 12 ? `<div class="small muted">… und ${hits.length - 12} weitere</div>` : "");

  // list
  const q = norm(S.q).trim();
  let items = DATA.products.map((p) => ({ p, v: view(p) })).filter(({ p, v }) => v
    && (S.scope === "all" || q || isFav(p))
    && (!q || q.split(/\s+/).every((w) => norm(`${p.name} ${p.size} ${p.pzn || ""}`).includes(w))));
  const by = {
    discount: (a, b) => (b.v.discount ?? -1) - (a.v.discount ?? -1) || a.v.cost - b.v.cost,
    price: (a, b) => a.v.cost - b.v.cost,
    unit: (a, b) => (a.v.perUnit ?? 1e9) - (b.v.perUnit ?? 1e9),
    name: (a, b) => a.p.name.localeCompare(b.p.name, "de") || (a.p.unit_count || 0) - (b.p.unit_count || 0),
  }[S.sort];
  items.sort(by);
  $("list").innerHTML = items.length
    ? items.map(({ p, v }) => card(p, v, reasons(p))).join("")
    : `<div class="empty">${S.scope === "fav" && !q ? "Keins deiner Produkte gefunden. Oben „Alle Produkte“ wählen oder unter „Alarm einstellen“ Produkte hinzufügen." : "Nichts gefunden."}</div>`;
  notify(hits);
}

// ------------------------------------------------------------ notifications
async function notify(hits) {
  const keys = hits.map(({ p, v }) => `${p.id}:${v.cost}`);
  if (APP) {  // the app notifies by itself; what is on screen now needs no notification
    try { APP.seen(JSON.stringify(keys)); } catch (e) { /* old app */ }
    return;
  }
  const fresh = hits.filter((h, i) => !S.notified.includes(keys[i]));
  S.notified = keys.concat(S.notified.filter((k) => !keys.includes(k))).slice(0, 400);
  save();
  if (!fresh.length || !("Notification" in window) || Notification.permission !== "granted") return;
  const reg = await navigator.serviceWorker?.getRegistration?.();
  const first = fresh[0];
  const title = fresh.length === 1 ? `${first.p.name} im Angebot` : `${fresh.length} Pure-Produkte im Angebot`;
  const body = fresh.slice(0, 4).map(({ p, v, why }) => `${p.name} ${p.size}: ${eur(v.cost)} (${why[0].text})`).join("\n");
  const opts = { body, icon: "icons/icon-192.png", badge: "icons/icon-192.png", tag: "purealarm" };
  try { reg ? await reg.showNotification(title, opts) : new Notification(title, opts); } catch (e) { /* not allowed here */ }
}

// ------------------------------------------------------------------ events
function bind() {
  $("q").value = S.q; $("sort").value = S.sort; $("scope").value = S.scope;
  $("q").addEventListener("input", (e) => { S.q = e.target.value; save(); render(); });
  $("sort").addEventListener("change", (e) => { S.sort = e.target.value; save(); render(); });
  $("shop").addEventListener("change", (e) => { S.shop = e.target.value; save(); render(); });
  $("scope").addEventListener("change", (e) => { S.scope = e.target.value; save(); render(); });
  $("minus").addEventListener("click", () => { S.minDiscount = Math.max(0, S.minDiscount - 5); save(); render(); });
  $("plus").addEventListener("click", () => { S.minDiscount = Math.min(90, S.minDiscount + 5); save(); render(); });
  for (const k of ["alarmAll", "alarmDrop"]) $(k).addEventListener("change", (e) => { S[k] = e.target.checked; save(); render(); });
  $("addfav").addEventListener("submit", (e) => {
    e.preventDefault();
    const t = $("newfav").value.trim();
    if (t && !S.favTerms.some((x) => norm(x) === norm(t))) S.favTerms.push(t);
    $("newfav").value = ""; save(); render();
  });
  document.addEventListener("click", (e) => {
    const t = e.target.closest("[data-unfav],[data-unstar],[data-star],[data-goto],.card .top");
    if (!t) return;
    if (t.dataset.unfav != null) { S.favTerms.splice(+t.dataset.unfav, 1); }
    else if (t.dataset.unstar != null) { S.favIds = S.favIds.filter((x) => x !== t.dataset.unstar); }
    else if (t.dataset.star != null) {
      e.stopPropagation();
      const id = t.dataset.star;
      S.favIds = S.favIds.includes(id) ? S.favIds.filter((x) => x !== id) : S.favIds.concat(id);
    } else if (t.dataset.goto != null) {
      const id = t.dataset.goto;
      if (!S.open.includes(id)) S.open.push(id);
      const p = DATA.products.find((x) => x.id === id);
      if (p && !isFav(p) && S.scope === "fav") S.scope = "all", ($("scope").value = "all");
      save(); render();
      document.querySelector(`.card[data-id="${CSS.escape(id)}"]`)?.scrollIntoView({ behavior: "smooth", block: "start" });
      return;
    } else {
      const id = t.closest(".card").dataset.id;
      S.open = S.open.includes(id) ? S.open.filter((x) => x !== id) : S.open.concat(id).slice(-20);
      t.closest(".card").classList.toggle("open");
      save();
      return;
    }
    save(); render();
  });
  $("reload").addEventListener("click", async () => {
    if (APP) { APP.refresh(); status("Lese Preise neu …"); watchScan(); return; } $("reload").disabled = true; await loadData(true); render(); $("reload").disabled = false; });
  $("bell").addEventListener("click", async () => {
    if (APP) {
      APP.enableNotifications();
      status(APP.notificationsAllowed() ? "Benachrichtigungen sind an: die App prüft alle 6 Stunden im Hintergrund." : "");
      return;
    }
    if (!("Notification" in window)) { alert("Dieser Browser kann keine Benachrichtigungen zeigen. Am iPhone: zuerst „Zum Home-Bildschirm“, dann aus der App heraus erlauben."); return; }
    const res = await Notification.requestPermission();
    if (res === "granted") { S.notified = []; save(); render(); }
    else alert("Benachrichtigungen sind in diesem Browser nicht erlaubt.");
  });
  document.addEventListener("visibilitychange", async () => {
    if (document.visibilityState === "visible" && DATA && Date.now() - new Date(DATA.updated) > 3 * 3600e3) { await loadData(true); render(); }
  });
}

// a product picture that does not load leaves the capsule symbol
document.addEventListener("error", (e) => {
  const img = e.target;
  if (img && img.tagName === "IMG") { const box = img.closest(".pic"); img.remove(); if (box) box.textContent = "💊"; }
}, true);

(async function start() {
  bind();
  save();  // hands the settings to the Android app
  render();
  if (!APP && "serviceWorker" in navigator) navigator.serviceWorker.register("sw.js").catch(() => {});
  if (APP) {
    try { const p = JSON.parse(APP.progress()); if (p.running || p.pending) watchScan(); } catch (e) { /* old app */ }
  }
  await loadData(false);
  render();
})();
