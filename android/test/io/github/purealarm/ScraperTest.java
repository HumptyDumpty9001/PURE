package io.github.purealarm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/**
 * Runs the Java scraper on the test pages in tests/fixtures (the same as the Python tests), on a
 * computer: android/test/run.sh
 */
public class ScraperTest {
    static int failed = 0;

    static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.toString().equals(String.valueOf(got))) {
            failed++;
            System.out.println("FAIL " + what + ": erwartet " + want + ", bekommen " + got);
        } else {
            System.out.println("ok   " + what);
        }
    }

    static String fixture(String name) throws Exception {
        return new String(Files.readAllBytes(Paths.get(System.getProperty("fixtures"), name)), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        eq(1736.67, Scraper.euro("1.736,67 €"), "euro");
        eq("Gruener Tee Extrakt", Scraper.prettyName("PURE ENCAPSULATIONS GRUENER TEE EXTRAKT"), "Name 1");
        eq("B-Complex plus", Scraper.prettyName("PURE ENCAPSULATIONS B-COMPLEX PLUS"), "Name 2");
        eq("Hyaluronsäure", Scraper.prettyName("pure encapsulations Hyaluronsäure"), "Name 3");
        eq("Kupfer Citrat", Scraper.prettyName("Pure encapsulations Kapseln Kupfer Citrat"), "Name 4");
        eq("EPA/DHA Essentials 1000 mg", Scraper.prettyName("PURE ENCAPSULATIONS EPA/DHA ESSENTIALS 1000MG"), "Name 5");
        eq("L-Lysin", Scraper.prettyName("Pure Encapsulations® L-Lysin"), "Name 6");
        eq("Calcium (MCHA)", Scraper.prettyName("PURE ENCAPSULATIONS CALCIUM (MCHA)"), "Name 7");
        eq("B-Complex Plus", Scraper.prettyName("Pure Encapsulations B-Complex Plus Kapseln"), "Name 8");
        eq("16-3015982", Scraper.productId("/preisvergleich/pure-encapsulations-kapseln-kupfer-citrat-60-stk.-16-3015982.html"), "id");

        List<String> list = Scraper.parseList(fixture("list.html"));
        eq(3, list.size(), "Liste: Anzahl");
        eq(true, Scraper.listHasNext(fixture("list.html"), 1), "Liste: weiter");

        String url = "/preisvergleich/pure-encapsulations-hyaluronsaeure-60-stk.-pro-medico-gmbh-pzn-3559937.html";
        JSONObject p = Scraper.parseProduct(fixture("product.html"), url);
        eq("1103559937", p.get("ppn"), "Produkt: ppn");
        eq("60 Stk.", p.get("size"), "Produkt: Größe");
        eq(60.0, p.get("unit_count"), "Produkt: Stück");
        eq(64.3, p.get("uvp"), "Produkt: UVP");
        eq("03559937", p.get("pzn"), "Produkt: PZN");
        eq(1, p.getJSONArray("related").length(), "Produkt: andere Größe");

        List<Scraper.Offer> offers = Scraper.parseOffers(fixture("offers.html"));
        eq(5, offers.size(), "Angebote: Anzahl");
        eq("51935", offers.get(0).shopId, "Angebot 1: Shop");
        eq(0.0, offers.get(0).shipping, "Angebot 1: Versand");
        eq("Paul Pille – Deine Online-Apotheke", offers.get(1).shop, "Angebot 2: Name");
        eq(59.99, offers.get(2).freeFrom, "Angebot 3: frei ab");
        eq("sofort lieferbar", offers.get(2).delivery, "Angebot 3: Lieferzeit");
        eq("1234", offers.get(3).shopId, "Angebot 4: Shop aus Base64");
        eq(null, offers.get(3).freeFrom, "Angebot 4: frei ab 9999");
        eq("26", offers.get(4).shopId, "Angebot 5: Shop");

        // a whole scan against the test pages
        File dir = Files.createTempDirectory("scan").toFile();
        final String product = fixture("product.html"), offersHtml = fixture("offers.html"), listHtml = fixture("list.html");
        final int[] requests = {0};
        Scraper.Http http = new Scraper.Http() {
            public String get(String u) {
                requests[0]++;
                if (u.contains("offset%5D=1")) return listHtml.replace("params%5Boffset%5D=2", "");
                if (u.contains("pzn-3559937")) return product;
                if (u.contains("pzn-10756420")) return product.replace("\"sku\":1103559937", "\"sku\":1110756420")
                    .replace("\"value\":\"60 Stk.\"", "\"value\":\"30 Stk.\"").replace("\"value\":\"60\"", "\"value\":\"30\"")
                    .replace("64,30 €", "39,39 €");
                return "";  // the other products: not found
            }
            public String post(String u, String form) { requests[0]++; return offersHtml; }
        };
        Scraper s = new Scraper(dir, http, 0);
        boolean complete = s.run(null, true, System.currentTimeMillis() + 60_000, null);
        eq(true, complete, "Scan fertig");
        JSONObject data = Scraper.readJson(s.productsFile());
        JSONArray products = data.getJSONArray("products");
        eq(2, products.length(), "Scan: Produkte");
        JSONObject p30 = products.getJSONObject(0), p60 = products.getJSONObject(1);
        eq("Hyaluronsäure 30 Stk.", p30.getString("name") + " " + p30.getString("size"), "Scan: Reihenfolge");
        eq(40.44, p60.get("best"), "Scan: Bestpreis");
        eq(37, p60.get("discount"), "Scan: Rabatt");
        eq(40.44, p60.get("best_total"), "Scan: inkl. Versand");
        eq(24.99, Scraper.total(new JSONArray("[\"1\",20,4.99,null,null]")), "Versand dazu");
        eq(60.0, Scraper.total(new JSONArray("[\"1\",60,4.99,59.99,null]")), "Versand frei ab");
        eq("Paul Pille – Deine Online-Apotheke", data.getJSONObject("shops").get("222"), "Scan: Shopname");
        eq(2, data.getJSONArray("errors").length(), "Scan: Fehler für fehlende Seiten");
        eq(false, s.scanPending(), "Scan: kein offener Stand");

        // a scan cut off at once keeps its place and goes on
        Scraper s2 = new Scraper(Files.createTempDirectory("scan2").toFile(), http, 0);
        eq(false, s2.run(null, true, 0, null), "Abbruch: nicht fertig");
        eq(true, s2.scanPending(), "Abbruch: Stand gespeichert");
        eq(true, s2.run(null, false, System.currentTimeMillis() + 60_000, null), "Abbruch: weitergemacht");

        // favourites only: the others keep their prices
        requests[0] = 0;
        boolean ok = s.run(java.util.Collections.singletonList(url), true, System.currentTimeMillis() + 60_000, null);
        eq(true, ok, "Nur meine Produkte: fertig");
        eq(1, requests[0], "Nur meine Produkte: 1 Anfrage (Produktseite aus dem Speicher)");
        eq(2, Scraper.readJson(s.productsFile()).getJSONArray("products").length(), "Nur meine Produkte: andere bleiben");

        System.out.println(failed == 0 ? "ALLES OK" : failed + " FEHLER");
        System.exit(failed == 0 ? 0 : 1);
    }
}
