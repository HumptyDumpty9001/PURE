import json
import os
import sys

import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "scraper"))

import build_data  # noqa: E402
from medizinfuchs import (euro, list_has_next, parse_list, parse_offers, parse_product,  # noqa: E402
                          pretty_name, product_id)

FIX = os.path.join(ROOT, "tests", "fixtures")


def fixture(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return f.read()


def test_euro():
    assert euro("1.736,67 €") == 1736.67
    assert euro(" 26,05 € ") == 26.05
    assert euro("versandkostenfrei") is None


@pytest.mark.parametrize("raw, nice", [
    ("PURE ENCAPSULATIONS GRUENER TEE EXTRAKT", "Gruener Tee Extrakt"),
    ("PURE ENCAPSULATIONS B-COMPLEX PLUS", "B-Complex plus"),
    ("pure encapsulations Hyaluronsäure", "Hyaluronsäure"),
    ("Pure encapsulations Kapseln Kupfer Citrat", "Kupfer Citrat"),
    ("PURE ENCAPSULATIONS EPA/DHA ESSENTIALS 1000MG", "EPA/DHA Essentials 1000 mg"),
    ("Pure Encapsulations® L-Lysin", "L-Lysin"),
    ("PURE ENCAPSULATIONS CALCIUM (MCHA)", "Calcium (MCHA)"),
    ("Pure Encapsulations B-Complex Plus Kapseln", "B-Complex Plus"),
])
def test_pretty_name(raw, nice):
    assert pretty_name(raw) == nice


def test_product_id():
    assert product_id("/preisvergleich/pure-encapsulations-hyaluronsaeure-60-stk.-pro-medico-gmbh-pzn-3559937.html") == "3559937"
    assert product_id("/preisvergleich/pure-encapsulations-kapseln-kupfer-citrat-60-stk.-16-3015982.html") == "16-3015982"


def test_list():
    page = fixture("list.html")
    entries = parse_list(page)
    assert [e.ppn for e in entries] == ["1105134633", "1103559937", "1603015982"]
    assert entries[0].name == "PURE ENCAPSULATIONS GRUENER TEE EXTRAKT"
    assert entries[0].price == 26.05
    assert entries[1].url.endswith("pzn-3559937.html")
    assert list_has_next(page, 1) and not list_has_next(page, 2)


def test_product():
    url = "/preisvergleich/pure-encapsulations-hyaluronsaeure-60-stk.-pro-medico-gmbh-pzn-3559937.html"
    p = parse_product(fixture("product.html"), url)
    assert p.ppn == "1103559937"
    assert p.name == "pure encapsulations Hyaluronsäure"
    assert p.size == "60 Stk."
    assert (p.unit_count, p.unit) == (60.0, "Stk.")
    assert p.uvp == 64.30
    assert p.pzn == "03559937" and p.gtin == "0766298114859"
    assert p.image.endswith("03559937.jpg")
    # the other pack size, once, and not the page itself
    assert p.related == ["/preisvergleich/pure-encapsulations-hyaluronsaeure-30-stk.-pro-medico-gmbh-pzn-10756420.html"]


def test_offers():
    offers = parse_offers(fixture("offers.html"))
    assert [o.shop for o in offers] == ["Shop-Apotheke.at", "Paul Pille – Deine Online-Apotheke", "Pharmeo AT",
                                        "Meine Apotheke. Marienbrunn.", "berni24.de"]
    sa, pp, ph, ma, be = offers
    assert (sa.shop_id, sa.price, sa.shipping, sa.free_from) == ("51935", 40.44, 0.0, None)
    assert sa.updated == "19.12.26 12:33"
    assert (pp.shop_id, pp.shipping) == ("222", 12.0)
    assert (ph.shipping, ph.free_from, ph.delivery) == (4.99, 59.99, "sofort lieferbar")
    assert (ma.shop_id, ma.shipping, ma.free_from) == ("1234", 10.90, None)  # "frei ab 9999 €" = never free
    assert (be.shop_id, be.price, be.shipping) == ("26", 56.58, 14.95)  # id from the base64 link


class FakeClient:
    """Serves the fixtures instead of medizinfuchs.at."""

    requests = 0

    def __init__(self, *a, **k):
        pass

    def brand_list(self):
        return parse_list(fixture("list.html"))[1:2]  # Hyaluronsäure 60 Stk.

    def get(self, url):
        FakeClient.requests += 1
        if "pzn-3559937" in url:
            return fixture("product.html")
        page = fixture("product.html")  # the 30 Stk. pack: same page with other ids
        return (page.replace('"sku":1103559937', '"sku":1110756420').replace("DE-03559937", "DE-10756420")
                .replace('"value":"60 Stk."', '"value":"30 Stk."').replace('"value":"60"', '"value":"30"')
                .replace("64,30 €", "39,39 €"))

    def offers(self, ppn):
        FakeClient.requests += 1
        return fixture("offers.html")


def test_build(tmp_path, monkeypatch):
    monkeypatch.setattr(build_data, "Client", FakeClient)
    monkeypatch.delenv("PREVIOUS_DATA", raising=False)
    out, cache = tmp_path / "out", tmp_path / "cache"
    cache.mkdir()
    # an old price: dropped after 120 days
    (cache / "history.json").write_text(json.dumps({"3559937": [["2020-01-01", 50.0]]}))
    data = build_data.build(str(out), str(cache))
    names = [(p["name"], p["size"]) for p in data["products"]]
    assert names == [("Hyaluronsäure", "30 Stk."), ("Hyaluronsäure", "60 Stk.")]
    p60 = data["products"][1]
    assert p60["best"] == 40.44 and p60["best_shop"] == "51935"
    assert p60["best_total"] == 40.44 and p60["best_total_shop"] == "51935"  # free shipping
    assert p60["discount"] == round((64.30 - 40.44) / 64.30 * 100)
    assert p60["per_unit"] == round(40.44 / 60, 4)
    assert data["shops"]["222"] == "Paul Pille – Deine Online-Apotheke"
    assert p60["offers"][0] == ["51935", 40.44, 0.0, None, None]
    saved = json.loads((out / "products.json").read_text())
    assert saved["stats"]["products"] == 2
    assert p60["checked"] > 0 and not p60.get("stale")
    hist = json.loads((out / "history.json").read_text())
    assert hist["_basis"] == build_data.HISTORY_BASIS
    assert hist["3559937"][-1][1] == 40.44
    assert "2020-01-01" not in [d for d, _ in hist["3559937"]]  # older than 120 days

    # second run: product pages come from the cache, only the offers are read again
    FakeClient.requests = 0
    build_data.build(str(out), str(cache))
    assert FakeClient.requests == 2


def test_total_with_shipping():
    assert build_data.total(["1", 20.0, 4.99, None, None]) == 24.99
    assert build_data.total(["1", 60.0, 4.99, 59.99, None]) == 60.0   # "frei ab 59,99 €"
    assert build_data.total(["1", 20.0, 0.0, None, None]) == 20.0
    assert build_data.total(["1", 20.0, None, None, None]) == 20.0


def test_matches_priority():
    assert build_data.matches("Magnesium Magnesiumcitrat", ["Magnesium Citrat"])
    assert not build_data.matches("Magnesium (Magnesiumglycinat)", ["Magnesium Citrat"])
    assert build_data.matches("B-Complex plus", ["B-Complex plus"])


def test_request_limit_keeps_old_prices(tmp_path, monkeypatch):
    monkeypatch.setattr(build_data, "Client", FakeClient)
    monkeypatch.delenv("PREVIOUS_DATA", raising=False)
    out, cache = tmp_path / "out", tmp_path / "cache"
    cache.mkdir()
    build_data.build(str(out), str(cache))
    # next run may read one page only: one product fresh, the other keeps its last prices
    monkeypatch.setenv("MAX_REQUESTS", "1")
    FakeClient.requests = 0
    data = build_data.build(str(out), str(cache))
    assert data["stats"]["fresh"] == 1 and len(data["products"]) == 2
