"""Reads Pure Encapsulations prices from medizinfuchs.at, the Austrian price comparison for pharmacies.

medizinfuchs.at lists the online pharmacies and shops that ship to Austria. Three kinds of pages are read:

* the brand list  /pure-encapsulations.html?params[offset]=N  (about 50 products per page)
* a product page  /preisvergleich/...-pzn-NNN.html             (name, pack size, UVP, other pack sizes)
* the offers      POST /ajax_apotheken                          (every shop with price and shipping,
                                                                  filtered to "Versand nach Österreich")

Only the standard library is used, so the scraper runs anywhere Python 3.10+ runs.
"""

from __future__ import annotations

import base64
import html
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field

BASE = "https://www.medizinfuchs.at"
BRAND_LIST = "/pure-encapsulations.html"
AUSTRIA = "28"  # medizinfuchs country id for "Versand nach Österreich"
USER_AGENT = "PureAlarm/1.0 (+https://github.com/) Preisalarm fuer den Eigenbedarf"


# ------------------------------------------------------------------ helpers
def euro(text: str | None) -> float | None:
    """'1.736,67 €' -> 1736.67"""
    if not text:
        return None
    m = re.search(r"(\d{1,3}(?:\.\d{3})*|\d+),(\d{2})", text)
    if not m:
        return None
    return float(m.group(1).replace(".", "") + "." + m.group(2))


def clean(text: str | None) -> str:
    """HTML fragment -> plain text on one line."""
    text = re.sub(r"<[^>]+>", " ", text or "")
    return re.sub(r"\s+", " ", html.unescape(text)).strip()


_SMALL = {"und", "mit", "plus", "für", "von", "in", "aus"}


def pretty_name(name: str) -> str:
    """'PURE ENCAPSULATIONS B-COMPLEX PLUS' -> 'B-Complex plus'; mixed case names stay as they are."""
    name = re.sub(r"^\s*pure\s+encapsulations?\s*(®|\(r\))?\s*", "", name, flags=re.I)
    name = re.sub(r"^kapseln\s+|\s+kapseln$", "", name, flags=re.I).strip(" ,-")
    letters = [c for c in name if c.isalpha()]
    if letters and sum(c.isupper() for c in letters) / len(letters) > 0.8:
        words = []
        for i, w in enumerate(name.lower().split(" ")):
            if i and w in _SMALL:
                words.append(w)
            else:
                words.append(re.sub(r"(^|[-/(])(\w)", lambda m: m.group(1) + m.group(2).upper(), w))
        name = " ".join(words)
        name = re.sub(r"\b(Epa|Dha|Dgl|Same|Nac|Mct|Igg|Coq10|Dhea|P5p|Mcha|Msm|Ala|Gaba)\b", lambda m: m.group(1).upper(), name)
        name = re.sub(r"\b(\d+)(mg|ug|µg|ie)\b", lambda m: m.group(1) + " " + m.group(2).replace("ie", "I.E."), name, flags=re.I)
    return name or "Pure Encapsulations"


def product_id(url: str) -> str:
    """Stable id from the product URL ('...-pzn-5134633.html' -> '5134633')."""
    m = re.search(r"-(?:pzn-)?([\d-]+)\.html$", url)
    return m.group(1) if m else url


# --------------------------------------------------------------- list pages
@dataclass
class ListEntry:
    url: str
    ppn: str
    name: str
    price: float | None


def parse_list(page: str) -> list[ListEntry]:
    """Products on one page of the brand list (ads and newsletter boxes are skipped)."""
    out = []
    # entries hold nested lists (thumbnails), so cut the page at each entry instead of matching </li>
    parts = re.split(r'(?=<li data-jaeco-ppn=")', page)[1:]
    for part in parts:
        head = re.match(r'<li data-jaeco-ppn="(\d+)"([^>]*)>', part)
        if not head:
            continue
        ppn, body = head.group(1), part
        pm = re.search(r'data-jaeco-price="([\d.]+)"', head.group(2))
        price = pm.group(1) if pm else None
        a = re.search(r'<h2>\s*<a[^>]*href="(/preisvergleich/[^"]+)"[^>]*>(.*?)</a>', body, re.S)
        if not a:
            continue
        out.append(ListEntry(url=a.group(1), ppn=ppn, name=clean(a.group(2)), price=float(price) if price else None))
    return out


def list_has_next(page: str, current: int) -> bool:
    return f"params%5Boffset%5D={current + 1}" in page or f"params[offset]={current + 1}" in page


# ------------------------------------------------------------- product page
@dataclass
class ProductInfo:
    url: str
    ppn: str
    name: str
    size: str
    unit_count: float | None
    unit: str | None
    uvp: float | None
    image: str | None
    gtin: str | None
    pzn: str | None
    category: str | None
    related: list[str] = field(default_factory=list)  # other pack sizes (URLs on medizinfuchs.at)

    def as_dict(self) -> dict:
        return self.__dict__.copy()


def _ld_product(page: str) -> dict:
    for m in re.finditer(r'<script type="application/ld\+json">(.*?)</script>', page, re.S):
        try:
            data = json.loads(m.group(1))
        except ValueError:
            continue
        if isinstance(data, dict) and data.get("@type") == "Product":
            return data
    return {}


def parse_product(page: str, url: str) -> ProductInfo:
    ld = _ld_product(page)
    if not ld:
        raise ValueError(f"keine Produktdaten auf {url}")
    size = ""
    for prop in ld.get("additionalProperty") or []:
        if prop.get("name") == "Packungsgröße":
            size = str(prop.get("value") or "").strip()
            break
    meas = ld.get("hasMeasurement") or {}
    try:
        count = float(str(meas.get("value", "")).replace(",", "."))
    except ValueError:
        count = None
    unit = {"st": "Stk.", "g": "g", "ml": "ml"}.get(str(meas.get("unitText", "")).lower())

    uvp = None
    m = re.search(r'<div class="maxprice">.*?<span>(.*?)</span>', page, re.S)
    if m:
        uvp = euro(clean(m.group(1)))

    related = []
    pk = re.search(r'<div class="ProductPackages">(.*?)</div>', page, re.S)
    if pk:
        related += re.findall(r'href="(/preisvergleich/[^"]+\.html)"', pk.group(1))
    for rel in ld.get("isRelatedTo") or []:
        u = rel.get("url") or ""
        if u.startswith(BASE):
            related.append(u[len(BASE):])
    own = url if not url.startswith(BASE) else url[len(BASE):]
    related = list(dict.fromkeys(r for r in related if r != own))

    images = ld.get("image") or []
    pid = str(ld.get("productID") or "")
    return ProductInfo(
        url=own,
        ppn=str(ld.get("sku") or ""),
        name=clean(ld.get("name") or ""),
        size=size,
        unit_count=count,
        unit=unit,
        uvp=uvp,
        image=images[0] if images else None,
        gtin=ld.get("gtin") or None,
        pzn=pid.split("-", 1)[-1] if pid else None,
        category=clean(ld.get("category") or "") or None,
        related=related,
    )


# ------------------------------------------------------------------- offers
@dataclass
class Offer:
    shop_id: str
    shop: str
    price: float
    shipping: float | None      # None: unknown
    free_from: float | None     # shipping free from this order value
    delivery: str | None        # 'sofort lieferbar', '1-3 Tage' ...
    updated: str | None         # 'Daten vom 19.12.26 15:02'

    def as_list(self) -> list:
        return [self.shop_id, self.price, self.shipping, self.free_from, self.delivery]


def parse_offers(fragment: str) -> list[Offer]:
    """Rows of the PharmacyList (answer of /ajax_apotheken or the product page)."""
    m = re.search(r'<ol class="PharmacyList">(.*)</ol>', fragment, re.S)
    body = m.group(1) if m else fragment
    rows = re.split(r"<li>\s*<header>", body)[1:]
    out = []
    for row in rows:
        name = re.search(r'<div class="col-name">.*?<strong>(.*?)</strong>', row, re.S)
        price = re.search(r'<div class="col-price">(.*?)</div>', row, re.S)
        if not name or not price or euro(clean(price.group(1))) is None:
            continue
        shop_id = None
        link = re.search(r'/redirect/id/(\d+)/ppn/', row)
        if link:
            shop_id = link.group(1)
        else:
            seo = re.search(r'data-seo-href="([A-Za-z0-9+/=]+)"', row)
            if seo:
                try:
                    dec = base64.b64decode(seo.group(1)).decode("ascii", "ignore")
                    m2 = re.search(r"/id/(\d+)/", dec)
                    shop_id = m2.group(1) if m2 else None
                except ValueError:
                    pass
        if not shop_id:
            prof = re.search(r'/apotheken-profil/[^"]*-(\d+)\.html', row)
            shop_id = prof.group(1) if prof else clean(name.group(1))
        ship_html = re.search(r'<div class="shipping">(.*?)</div>', row, re.S)
        ship_text = clean(ship_html.group(1)) if ship_html else ""
        if re.search(r"versandkostenfrei", ship_text, re.I):
            shipping, free_from = 0.0, None
        else:
            shipping = euro(re.sub(r"frei ab.*", "", ship_text)) if ship_text else None
            fm = re.search(r"frei ab\s*([\d.,]+)", ship_text)
            free_from = euro(fm.group(1)) if fm else None
            if free_from is not None and free_from >= 1000:  # "frei ab 9999,00 €" means never
                free_from = None
        deliv = re.search(r'Lieferzeit:\s*([^<]+)', row)
        upd = re.search(r"Daten vom\s*([\d.: ]+)", row)
        out.append(Offer(
            shop_id=str(shop_id),
            shop=clean(name.group(1)),
            price=euro(clean(price.group(1))),
            shipping=shipping,
            free_from=free_from,
            delivery=clean(deliv.group(1)) if deliv else None,
            updated=upd.group(1).strip() if upd else None,
        ))
    out.sort(key=lambda o: o.price)
    return out


# --------------------------------------------------------------- the client
class Blocked(RuntimeError):
    """medizinfuchs.at refused us (HTTP 403/429)."""


class Client:
    def __init__(self, delay: float = 1.3, timeout: float = 30, retries: int = 3):
        self.delay, self.timeout, self.retries = delay, timeout, retries
        self._last = 0.0
        self.requests = 0

    def _wait(self):
        pause = self.delay - (time.monotonic() - self._last)
        if pause > 0:
            time.sleep(pause)
        self._last = time.monotonic()

    def _open(self, req: urllib.request.Request) -> str:
        err: Exception | None = None
        for attempt in range(self.retries + 1):
            self._wait()
            self.requests += 1
            try:
                with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                    return resp.read().decode("utf-8", "replace")
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    return ""
                if e.code == 403:
                    raise Blocked(f"HTTP {e.code} von medizinfuchs.at") from e
                if e.code in (429, 503):  # too many requests: pause, then go on
                    if attempt == self.retries:
                        raise Blocked(f"HTTP {e.code} von medizinfuchs.at") from e
                    try:
                        wait = min(int(e.headers.get("Retry-After", "")), 300)
                    except ValueError:
                        wait = 60 * (attempt + 1)
                    print(f"  (HTTP {e.code}, warte {wait} s)")
                    time.sleep(wait)
                    continue
                err = e
            except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
                err = e
            time.sleep(2 * (attempt + 1))
        raise RuntimeError(f"{req.full_url}: {err}")

    def get(self, path: str) -> str:
        url = path if path.startswith("http") else BASE + path
        return self._open(urllib.request.Request(url, headers={
            "User-Agent": USER_AGENT, "Accept": "text/html", "Accept-Language": "de-AT,de;q=0.9"}))

    def offers(self, ppn: str) -> str:
        body = urllib.parse.urlencode({
            "params[search]": ppn, "params[entry_order]": "single_asc", "params[filter][send]": "1",
            "params[filter][rating]": "", "params[filter][country]": AUSTRIA, "params[limit]": "300",
        }).encode()
        return self._open(urllib.request.Request(BASE + "/ajax_apotheken", data=body, headers={
            "User-Agent": USER_AGENT, "Accept": "text/html", "Accept-Language": "de-AT,de;q=0.9",
            "Content-Type": "application/x-www-form-urlencoded", "X-Requested-With": "XMLHttpRequest"}))

    def brand_list(self, max_pages: int = 20) -> list[ListEntry]:
        entries: dict[str, ListEntry] = {}
        for n in range(1, max_pages + 1):
            page = self.get(f"{BRAND_LIST}?params%5Boffset%5D={n}")
            found = parse_list(page)
            if not found:
                break
            for e in found:
                entries.setdefault(e.url, e)
            if not list_has_next(page, n):
                break
        return list(entries.values())
