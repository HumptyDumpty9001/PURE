"""Data file for the PureAlarm web app: every Pure Encapsulations product with the prices of all shops
that ship to Austria (from medizinfuchs.at).

Runs in GitHub Actions every 3 hours. medizinfuchs.at turns a visitor away after a few hundred quick
requests, so one run reads at most MAX_REQUESTS pages: your products (priority.txt) every time, then
the products checked longest ago. Within a day every product has fresh prices.

All prices count shipping for one pack ("frei ab" included): best price, discount, history.

    data/products.json   products, offers, UVP, discount, price history summary
    data/history.json    best price incl. shipping per product and day (last 120 days)

    python scraper/build_data.py <out-dir> [<cache-dir>]

Environment:
    PREVIOUS_DATA   URL of the last published data folder (…/data/); used when the cache is empty
    MAX_REQUESTS    pages to read per run (default 180)
    MAX_MINUTES     time budget (default 35)
"""

from __future__ import annotations

from datetime import date, datetime, timedelta, timezone
import json
import os
import random
import re
import sys
import time
import unicodedata
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from medizinfuchs import BASE, Blocked, Client, parse_offers, parse_product, pretty_name, product_id  # noqa: E402

VERSION = "1.1.0"
META_DAYS = 7          # product pages (name, UVP, pack sizes) are read again after about a week
HISTORY_DAYS = 120
HISTORY_BASIS = "total-1"  # history holds prices incl. shipping; older files are dropped
STALE_HOURS = 36


def load_json(path: str, default):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


def save_json(path: str, data):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, path)


def fetch_previous(name: str):
    base = os.environ.get("PREVIOUS_DATA", "").rstrip("/")
    if not base:
        return None
    try:
        with urllib.request.urlopen(f"{base}/{name}", timeout=30) as r:
            return json.loads(r.read().decode("utf-8"))
    except Exception as e:  # noqa: BLE001 - only a fallback
        print(f"  (vorherige {name} nicht geladen: {e})")
        return None


# ----------------------------------------------------------------- matching (like app.js)
def norm(text: str) -> str:
    t = (text or "").lower().replace("ß", "ss").replace("ae", "ä").replace("oe", "ö").replace("ue", "ü")
    t = "".join(c for c in unicodedata.normalize("NFKD", t) if not unicodedata.combining(c))
    return re.sub(r"[-/()]", " ", t)


def matches(name: str, terms: list[str]) -> bool:
    hay = norm(name)
    for term in terms:
        words = norm(term).split()
        if words and all(w in hay for w in words):
            return True
    return False


def priority_terms() -> list[str]:
    path = os.path.join(HERE, "..", "priority.txt")
    try:
        with open(path, encoding="utf-8") as f:
            return [l.strip() for l in f if l.strip() and not l.startswith("#")]
    except OSError:
        return []


# ------------------------------------------------------------------ prices
def total(offer: list) -> float:
    """Price of one pack incl. shipping; shipping is free from the shop's 'frei ab' value."""
    price, ship, free_from = offer[1], offer[2], offer[3]
    if ship is None or (free_from is not None and price >= free_from):
        ship = 0.0
    return round(price + ship, 2)


def summarize(product: dict, history: dict, today: str, fresh: bool) -> None:
    """Best price incl. shipping, discount and the history figures the app uses for its alarms."""
    offers = product.get("offers") or []
    if not offers:
        product.update(best=None, best_shop=None, best_total=None, best_total_shop=None, discount=None)
        return
    cheapest = min(offers, key=lambda o: o[1])
    best = min(offers, key=total)
    cost = total(best)
    product["best"] = cheapest[1]                 # article price alone
    product["best_shop"] = cheapest[0]
    product["best_total"] = cost                  # incl. shipping: what the app shows and compares
    product["best_total_shop"] = best[0]
    uvp = product.get("uvp")
    product["discount"] = round((uvp - cost) / uvp * 100) if uvp and uvp > cost else (0 if uvp else None)
    if product.get("unit_count"):
        product["per_unit"] = round(cost / product["unit_count"], 4)

    days = history.setdefault(product["id"], [])
    if fresh:
        if days and days[-1][0] == today:
            days[-1][1] = min(days[-1][1], cost)
        else:
            days.append([today, cost])
    t = date.fromisoformat(today)
    days[:] = [d for d in days if d[0] >= (t - timedelta(days=HISTORY_DAYS)).isoformat()]
    before = [p for d, p in days if d < today]
    last60 = [p for d, p in days if (t - timedelta(days=60)).isoformat() <= d < today]
    product["prev_day"] = before[-1] if before else None   # best price incl. shipping on the last day before today
    product["low60"] = min(last60) if last60 else None      # lowest of the 60 days before
    product["history"] = [[d, p] for d, p in days[-60:]]


# ------------------------------------------------------------------- build
def build(out_dir: str, cache_dir: str) -> dict:
    started = time.monotonic()
    budget = float(os.environ.get("MAX_MINUTES", "35")) * 60
    max_requests = int(os.environ.get("MAX_REQUESTS", "180") or 180)
    now = time.time()
    today = datetime.now(timezone.utc).astimezone().date().isoformat()

    meta = load_json(os.path.join(cache_dir, "meta.json"), {})
    history = load_json(os.path.join(cache_dir, "history.json"), None)
    if history is None:
        history = fetch_previous("history.json") or {}
    if history.get("_basis") != HISTORY_BASIS:
        history = {}
    previous = load_json(os.path.join(cache_dir, "products.json"), None) or fetch_previous("products.json") or {}
    prev_products = {p["url"]: p for p in previous.get("products", [])}
    shops: dict[str, str] = dict(previous.get("shops", {}))
    terms = priority_terms()

    client = Client()
    errors: list[str] = []
    blocked = False
    try:
        entries = client.brand_list()
        print(f"Liste: {len(entries)} Produkte")
    except (Blocked, RuntimeError) as e:
        entries = []
        errors.append(f"Produktliste: {e}")
        blocked = isinstance(e, Blocked)

    # every product we know of: the list, the last data, the other pack sizes
    urls: list[str] = list(dict.fromkeys(
        [e.url for e in entries] + list(prev_products) +
        [r for m in meta.values() for r in m.get("info", {}).get("related", [])]))
    names = {e.url: e.name for e in entries}

    def info_of(url):
        m = meta.get(url)
        return m["info"] if m and now - m.get("time", 0) < m.get("days", META_DAYS) * 86400 else None

    def known_name(url):
        m = meta.get(url)
        return (m or {}).get("info", {}).get("name") or names.get(url) or (prev_products.get(url) or {}).get("name", "")

    def order(url):
        fav = matches(known_name(url), terms)
        checked = (prev_products.get(url) or {}).get("checked", 0)
        return (0 if fav else 1, checked)

    work = sorted(urls, key=order)
    done: dict[str, dict] = {}   # url -> fresh product
    requests_before = client.requests
    for url in work:
        if blocked or client.requests - requests_before >= max_requests or time.monotonic() - started > budget:
            break
        info = info_of(url)
        try:
            if info is None:
                try:
                    info = parse_product(client.get(url), url).as_dict()
                except ValueError:
                    time.sleep(20)   # a page without product data: medizinfuchs.at slows us down; once more
                    info = parse_product(client.get(url), url).as_dict()
                # spread the weekly re-reads over several days
                meta[url] = {"time": now, "days": META_DAYS + random.random() * 3, "info": info}
                for r in info.get("related", []):
                    if r not in urls:
                        urls.append(r)
                        work.append(r)
            if not info.get("ppn"):
                continue
            found = parse_offers(client.offers(info["ppn"]))
        except Blocked:
            blocked = True   # the planned pause: medizinfuchs.at wants a break, the next run goes on
            break
        except (RuntimeError, ValueError) as e:
            errors.append(f"{url}: {e}")
            continue
        for o in found:
            shops[o.shop_id] = o.shop
        done[url] = {
            "id": product_id(url), "ppn": info["ppn"], "pzn": info.get("pzn"), "gtin": info.get("gtin"),
            "name": pretty_name(info["name"]), "size": info.get("size") or "",
            "unit_count": info.get("unit_count"), "unit": info.get("unit"),
            "uvp": info.get("uvp"), "image": info.get("image"), "url": url,
            "category": info.get("category"), "offers": [o.as_list() for o in found], "checked": int(now),
        }

    products = []
    for url in urls:
        if url in done:
            prod, fresh = done[url], True
        elif url in prev_products:
            prod, fresh = dict(prev_products[url]), False
        else:
            continue  # never read yet: comes in a later run
        prod.pop("stale", None)
        if now - prod.get("checked", 0) > STALE_HOURS * 3600:
            prod["stale"] = True
        summarize(prod, history, today, fresh)
        products.append(prod)

    products.sort(key=lambda p: (p["name"].lower(), p.get("unit_count") or 0))
    data = {
        "version": VERSION,
        "source": BASE,
        "updated": datetime.now(timezone.utc).isoformat(timespec="minutes"),
        "country": "AT",
        "shipping_included": True,
        "shops": shops,
        "products": products,
        "errors": errors[:20],
        "stats": {"products": len(products), "fresh": len(done), "requests": client.requests, "known": len(urls),
                  "current": sum(1 for p in products if p.get("offers") and not p.get("stale")),
                  "seconds": round(time.monotonic() - started), "blocked": blocked},
    }
    if not products:
        raise SystemExit("Keine Produkte gelesen: " + "; ".join(errors[:5]))
    known = {p["id"] for p in products}
    history = {k: v for k, v in history.items() if k in known}
    history["_basis"] = HISTORY_BASIS

    save_json(os.path.join(out_dir, "products.json"), data)
    save_json(os.path.join(out_dir, "history.json"), history)
    save_json(os.path.join(cache_dir, "meta.json"), meta)
    save_json(os.path.join(cache_dir, "history.json"), history)
    save_json(os.path.join(cache_dir, "products.json"), data)
    print(f"{len(products)} Produkte, {len(done)} mit neuen Preisen, {len(shops)} Shops, "
          f"{client.requests} Anfragen, {data['stats']['seconds']} s, Fehler: {len(errors)}")
    for e in errors[:10]:
        print("  -", e)
    return data


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "..", "site", "data")
    cache = sys.argv[2] if len(sys.argv) > 2 else os.path.join(HERE, "..", ".cache")
    build(out, cache)
