"""Data file for the PureAlarm web app: every Pure Encapsulations product with the prices of all shops
that ship to Austria (from medizinfuchs.at).

Runs in GitHub Actions twice a day. Browsers cannot read medizinfuchs.at themselves (the site does not
allow it), so the web app only loads the files written here:

    data/products.json   products, offers, UVP, discount, price history summary
    data/history.json    best price per product and day (last 120 days), read again by the next run

    python scraper/build_data.py <out-dir> [<cache-dir>]

Environment:
    PREVIOUS_DATA   URL of the last published data folder (…/data/); used when the cache is empty
    MAX_MINUTES     time budget (default 25); products not reached keep their last prices
    MAX_PRODUCTS    only for trying it out: read at most this many products
"""

from __future__ import annotations

from datetime import date, datetime, timedelta, timezone
import json
import os
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from medizinfuchs import BASE, Blocked, Client, parse_offers, parse_product, pretty_name, product_id  # noqa: E402

VERSION = "1.0.0"
META_DAYS = 7          # product pages (name, UVP, pack sizes) are read again after a week
HISTORY_DAYS = 120


def load_json(path: str, default):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


def save_json(path: str, data, pretty=False):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        if pretty:
            json.dump(data, f, ensure_ascii=False, indent=1)
        else:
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


def summarize(product: dict, history: dict, today: str) -> None:
    """Best price, discount and the price history figures the app uses for its alarms."""
    offers = product.get("offers") or []
    if not offers:
        product.update(best=None, best_shop=None, best_total=None, discount=None)
        return
    best = min(offers, key=lambda o: o[1])
    totals = [o[1] + (o[2] or 0) for o in offers if o[2] is not None]
    product["best"] = best[1]
    product["best_shop"] = best[0]
    product["best_total"] = round(min(totals), 2) if totals else None
    uvp = product.get("uvp")
    product["discount"] = round((uvp - best[1]) / uvp * 100) if uvp and uvp > best[1] else (0 if uvp else None)
    if product.get("unit_count"):
        product["per_unit"] = round(best[1] / product["unit_count"], 4)

    days = history.setdefault(product["id"], [])
    if product.get("stale"):
        pass  # old prices: they are no news for today
    elif days and days[-1][0] == today:
        days[-1][1] = min(days[-1][1], best[1])
    else:
        days.append([today, best[1]])
    cutoff = (date.fromisoformat(today) - timedelta(days=HISTORY_DAYS)).isoformat()
    days[:] = [d for d in days if d[0] >= cutoff]
    before = [p for d, p in days if d < today]
    last60 = [p for d, p in days if d < today and d >= (date.fromisoformat(today) - timedelta(days=60)).isoformat()]
    product["prev_day"] = before[-1] if before else None          # best price of the last day before today
    product["low60"] = min(last60) if last60 else None             # lowest best price of the 60 days before
    product["history"] = [[d, p] for d, p in days[-60:]]


def build(out_dir: str, cache_dir: str) -> dict:
    started = time.monotonic()
    budget = float(os.environ.get("MAX_MINUTES", "25")) * 60
    limit = int(os.environ.get("MAX_PRODUCTS", "0") or 0)
    today = datetime.now(timezone.utc).astimezone().date().isoformat()

    meta_path = os.path.join(cache_dir, "meta.json")
    meta = load_json(meta_path, {})
    history = load_json(os.path.join(cache_dir, "history.json"), None)
    if history is None:
        history = fetch_previous("history.json") or {}
    previous = load_json(os.path.join(cache_dir, "products.json"), None) or fetch_previous("products.json") or {}
    prev_products = {p["id"]: p for p in previous.get("products", [])}
    shops: dict[str, str] = dict(previous.get("shops", {}))

    client = Client()
    errors: list[str] = []
    try:
        entries = client.brand_list()
        print(f"Liste: {len(entries)} Produkte")
    except (Blocked, RuntimeError) as e:
        entries = []
        errors.append(f"Produktliste: {e}")

    queue = [e.url for e in entries] or [p["url"] for p in prev_products.values()]
    seen: set[str] = set()
    infos: list[dict] = []
    blocked = False
    now = time.time()
    while queue:
        url = queue.pop(0)
        if url in seen:
            continue
        seen.add(url)
        if limit and len(infos) >= limit:
            break
        cached = meta.get(url)
        info = cached["info"] if cached and now - cached.get("time", 0) < META_DAYS * 86400 else None
        if info is None and not blocked and time.monotonic() - started < budget * 0.5:
            try:
                try:
                    info = parse_product(client.get(url), url).as_dict()
                except ValueError:
                    # a page without product data now and then: medizinfuchs.at slows us down; wait and try once more
                    time.sleep(20)
                    info = parse_product(client.get(url), url).as_dict()
                meta[url] = {"time": now, "info": info}
            except Blocked as e:
                blocked = True
                errors.append(str(e))
            except (RuntimeError, ValueError) as e:
                errors.append(f"{url}: {e}")
        if info is None and cached:
            info = cached["info"]  # older than a week, still better than nothing
        if info is None:
            continue
        infos.append(info)
        queue.extend(r for r in info.get("related", []) if r not in seen)

    products = []
    fresh = 0
    for info in infos:
        pid = product_id(info["url"])
        prod = {
            "id": pid, "ppn": info["ppn"], "pzn": info.get("pzn"), "gtin": info.get("gtin"),
            "name": pretty_name(info["name"]), "size": info.get("size") or "",
            "unit_count": info.get("unit_count"), "unit": info.get("unit"),
            "uvp": info.get("uvp"), "image": info.get("image"), "url": info["url"],
            "category": info.get("category"),
        }
        offers = None
        if not blocked and time.monotonic() - started < budget and info.get("ppn"):
            try:
                found = parse_offers(client.offers(info["ppn"]))
                offers = [o.as_list() for o in found]
                for o in found:
                    shops[o.shop_id] = o.shop
                fresh += 1
            except Blocked as e:
                blocked = True
                errors.append(str(e))
            except RuntimeError as e:
                errors.append(f"Angebote {prod['name']}: {e}")
        if offers is None:
            old = prev_products.get(pid)
            offers = old.get("offers", []) if old else []
            prod["stale"] = True
        prod["offers"] = offers
        summarize(prod, history, today)
        products.append(prod)

    # products of the same name side by side, smallest pack first
    products.sort(key=lambda p: (p["name"].lower(), p.get("unit_count") or 0))
    data = {
        "version": VERSION,
        "source": BASE,
        "updated": datetime.now(timezone.utc).isoformat(timespec="minutes"),
        "country": "AT",
        "shops": shops,
        "products": products,
        "errors": errors[:20],
        "stats": {"products": len(products), "fresh": fresh, "requests": client.requests,
                  "seconds": round(time.monotonic() - started)},
    }
    if not products:
        raise SystemExit("Keine Produkte gelesen: " + "; ".join(errors[:5]))
    known = {p["id"] for p in products}
    history = {k: v for k, v in history.items() if k in known}

    save_json(os.path.join(out_dir, "products.json"), data)
    save_json(os.path.join(out_dir, "history.json"), history)
    save_json(meta_path, meta)
    save_json(os.path.join(cache_dir, "history.json"), history)
    save_json(os.path.join(cache_dir, "products.json"), data)
    print(f"{len(products)} Produkte, {fresh} mit neuen Preisen, {len(shops)} Shops, "
          f"{client.requests} Anfragen, {data['stats']['seconds']} s, Fehler: {len(errors)}")
    for e in errors[:10]:
        print("  -", e)
    return data


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "..", "site", "data")
    cache = sys.argv[2] if len(sys.argv) > 2 else os.path.join(HERE, "..", ".cache")
    build(out, cache)
