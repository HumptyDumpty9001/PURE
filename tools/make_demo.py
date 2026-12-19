"""Sample data for trying the web app without the scraper: real prices of a few products
(tests/fixtures/demo_raw.json, read from medizinfuchs.at on 19.12.2026) plus a made-up history.

    python tools/make_demo.py <out-dir>      # writes <out-dir>/products.json
"""
import json
import os
import sys
from datetime import date, timedelta

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "scraper"))
from build_data import summarize  # noqa: E402
from medizinfuchs import pretty_name, product_id  # noqa: E402

raw = json.load(open(os.path.join(ROOT, "tests", "fixtures", "demo_raw.json"), encoding="utf-8"))
today = date.today()
history, products = {}, []
for i, r in enumerate(raw["prods"]):
    pid = product_id(r["u"])
    best = min(o[1] for o in r["o"])
    # made-up history: slowly falling prices; Magnesiumcitrat was 2 € dearer yesterday
    history[pid] = [[(today - timedelta(days=d)).isoformat(), round(best * (1 + 0.002 * d + 0.01 * ((d + i) % 5)), 2)]
                    for d in range(40, 0, -1)]
    if "magnesium-magnesiumcitrat" in r["u"]:
        history[pid][-1][1] = round(best + 2, 2)
    p = {"id": pid, "ppn": r["ppn"], "pzn": r.get("pzn"), "name": pretty_name(r["n"]), "size": r["s"],
         "unit_count": r["c"], "unit": "Stk.", "uvp": r["uvp"], "image": r.get("img"), "url": r["u"], "offers": r["o"]}
    summarize(p, history, today.isoformat())
    products.append(p)
products.sort(key=lambda p: (p["name"].lower(), p["unit_count"] or 0))
out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "site", "data")
os.makedirs(out, exist_ok=True)
json.dump({"version": "1.0.0", "source": "https://www.medizinfuchs.at", "updated": f"{today.isoformat()}T14:30+00:00",
           "country": "AT", "shops": raw["shops"], "products": products, "errors": [], "stats": {"demo": True}},
          open(os.path.join(out, "products.json"), "w", encoding="utf-8"), ensure_ascii=False)
print(f"{len(products)} Beispielprodukte nach {out}")
