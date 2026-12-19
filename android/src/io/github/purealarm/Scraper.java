package io.github.purealarm;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the Pure Encapsulations prices of all shops that ship to Austria from medizinfuchs.at,
 * directly on the phone. The same reader as scraper/medizinfuchs.py and scraper/build_data.py,
 * and the same data file (products.json), which the web app in the WebView shows.
 *
 * A scan can take longer than Android lets a background job run, so it keeps its progress in
 * scan_state.json and goes on in the next run.
 *
 * Plain Java and org.json only (no Android classes), so it can be tested on a computer.
 */
public final class Scraper {
    public static final String BASE = "https://www.medizinfuchs.at";
    static final String BRAND_LIST = "/pure-encapsulations.html";
    static final String AUSTRIA = "28";
    static final long META_MS = 7L * 86400_000L;
    static final int HISTORY_DAYS = 120;

    /** Network access, replaceable in tests. */
    public interface Http {
        String get(String url) throws IOException;            // "" for 404
        String post(String url, String form) throws IOException;
    }

    public static class Blocked extends IOException {
        Blocked(String m) { super(m); }
    }

    // ---------------------------------------------------------- progress (read by the web app)
    public static volatile boolean running;
    public static volatile int done, total;
    public static volatile String phase = "";

    private final File dir;
    private final Http http;
    private final long delayMs;

    public Scraper(File dir, Http http, long delayMs) {
        this.dir = dir;
        this.http = http;
        this.delayMs = delayMs;
    }

    // =================================================================== parsing
    private static final Pattern EURO = Pattern.compile("(\\d{1,3}(?:\\.\\d{3})*|\\d+),(\\d{2})");

    static Double euro(String text) {
        if (text == null) return null;
        Matcher m = EURO.matcher(text);
        if (!m.find()) return null;
        return Double.parseDouble(m.group(1).replace(".", "") + "." + m.group(2));
    }

    static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        Matcher m = Pattern.compile("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);").matcher(s);
        int last = 0;
        while (m.find()) {
            out.append(s, last, m.start());
            String e = m.group(1);
            String r;
            try {
                if (e.startsWith("#x") || e.startsWith("#X")) r = new String(Character.toChars(Integer.parseInt(e.substring(2), 16)));
                else if (e.startsWith("#")) r = new String(Character.toChars(Integer.parseInt(e.substring(1))));
                else r = ENTITIES.get(e);
            } catch (IllegalArgumentException ex) {
                r = null;
            }
            out.append(r != null ? r : m.group());
            last = m.end();
        }
        return out.append(s.substring(last)).toString();
    }

    private static final Map<String, String> ENTITIES = new HashMap<>();
    static {
        String[][] e = {{"amp", "&"}, {"lt", "<"}, {"gt", ">"}, {"quot", "\""}, {"apos", "'"}, {"nbsp", " "},
            {"ndash", "–"}, {"mdash", "—"}, {"auml", "ä"}, {"ouml", "ö"}, {"uuml", "ü"}, {"Auml", "Ä"},
            {"Ouml", "Ö"}, {"Uuml", "Ü"}, {"szlig", "ß"}, {"reg", "®"}, {"euro", "€"}, {"shy", ""}};
        for (String[] p : e) ENTITIES.put(p[0], p[1]);
    }

    static String clean(String html) {
        if (html == null) return "";
        String t = html.replaceAll("<[^>]+>", " ");
        return unescape(t).replaceAll("\\s+", " ").trim();
    }

    private static final Set<String> SMALL = new HashSet<>(java.util.Arrays.asList("und", "mit", "plus", "für", "von", "in", "aus"));

    /** 'PURE ENCAPSULATIONS B-COMPLEX PLUS' -> 'B-Complex plus' (like pretty_name in medizinfuchs.py). */
    static String prettyName(String name) {
        String n = name.replaceFirst("(?iu)^\\s*pure\\s+encapsulations?\\s*(®|\\(r\\))?\\s*", "");
        n = n.replaceAll("(?iu)^kapseln\\s+|\\s+kapseln$", "");
        n = n.replaceAll("^[ ,\\-]+|[ ,\\-]+$", "");
        int letters = 0, upper = 0;
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isLetter(c)) { letters++; if (Character.isUpperCase(c)) upper++; }
        }
        if (letters > 0 && upper / (double) letters > 0.8) {
            String[] words = n.toLowerCase(Locale.GERMAN).split(" ", -1);
            StringBuilder sb = new StringBuilder();
            Pattern start = Pattern.compile("(?U)(^|[-/(])(\\w)");
            for (int i = 0; i < words.length; i++) {
                String w = words[i];
                if (i > 0) sb.append(' ');
                if (i > 0 && SMALL.contains(w)) { sb.append(w); continue; }
                Matcher m = start.matcher(w);
                StringBuffer b = new StringBuffer();
                while (m.find()) m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + m.group(2).toUpperCase(Locale.GERMAN)));
                m.appendTail(b);
                sb.append(b);
            }
            n = sb.toString();
            Matcher m = Pattern.compile("\\b(Epa|Dha|Dgl|Same|Nac|Mct|Igg|Coq10|Dhea|P5p|Mcha|Msm|Ala|Gaba)\\b").matcher(n);
            StringBuffer b = new StringBuffer();
            while (m.find()) m.appendReplacement(b, m.group(1).toUpperCase(Locale.ROOT));
            m.appendTail(b);
            n = b.toString();
            m = Pattern.compile("(?i)\\b(\\d+)(mg|ug|µg|ie)\\b").matcher(n);
            b = new StringBuffer();
            while (m.find()) m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + " " + m.group(2).replace("ie", "I.E.")));
            m.appendTail(b);
            n = b.toString();
        }
        return n.isEmpty() ? "Pure Encapsulations" : n;
    }

    static String productId(String url) {
        Matcher m = Pattern.compile("-(?:pzn-)?([\\d-]+)\\.html$").matcher(url);
        return m.find() ? m.group(1) : url;
    }

    /** Product URLs on one page of the brand list. */
    static List<String> parseList(String page) {
        List<String> out = new ArrayList<>();
        String[] parts = page.split("(?=<li data-jaeco-ppn=\")");
        Pattern a = Pattern.compile("<h2>\\s*<a[^>]*href=\"(/preisvergleich/[^\"]+)\"", Pattern.DOTALL);
        for (int i = 1; i < parts.length; i++) {
            Matcher m = a.matcher(parts[i]);
            if (m.find()) out.add(m.group(1));
        }
        return out;
    }

    static boolean listHasNext(String page, int current) {
        return page.contains("params%5Boffset%5D=" + (current + 1)) || page.contains("params[offset]=" + (current + 1));
    }

    /** Name, size, UVP, picture, other pack sizes. */
    static JSONObject parseProduct(String page, String url) throws JSONException {
        JSONObject ld = null;
        Matcher sm = Pattern.compile("<script type=\"application/ld\\+json\">(.*?)</script>", Pattern.DOTALL).matcher(page);
        while (sm.find()) {
            try {
                JSONObject o = new JSONObject(sm.group(1));
                if ("Product".equals(o.optString("@type"))) { ld = o; break; }
            } catch (JSONException ignored) { }
        }
        if (ld == null) throw new JSONException("keine Produktdaten auf " + url);
        String size = "";
        JSONArray props = ld.optJSONArray("additionalProperty");
        if (props != null) for (int i = 0; i < props.length(); i++) {
            JSONObject p = props.optJSONObject(i);
            if (p != null && "Packungsgröße".equals(p.optString("name"))) { size = p.optString("value").trim(); break; }
        }
        JSONObject meas = ld.optJSONObject("hasMeasurement");
        Double count = null;
        String unit = null;
        if (meas != null) {
            try { count = Double.parseDouble(meas.optString("value").replace(",", ".")); } catch (NumberFormatException ignored) { }
            String u = meas.optString("unitText").toLowerCase(Locale.ROOT);
            unit = u.equals("st") ? "Stk." : u.equals("g") ? "g" : u.equals("ml") ? "ml" : null;
        }
        Double uvp = null;
        Matcher um = Pattern.compile("<div class=\"maxprice\">.*?<span>(.*?)</span>", Pattern.DOTALL).matcher(page);
        if (um.find()) uvp = euro(clean(um.group(1)));

        String own = url.startsWith(BASE) ? url.substring(BASE.length()) : url;
        Set<String> related = new LinkedHashSet<>();
        Matcher pk = Pattern.compile("<div class=\"ProductPackages\">(.*?)</div>", Pattern.DOTALL).matcher(page);
        if (pk.find()) {
            Matcher h = Pattern.compile("href=\"(/preisvergleich/[^\"]+\\.html)\"").matcher(pk.group(1));
            while (h.find()) related.add(h.group(1));
        }
        JSONArray rel = ld.optJSONArray("isRelatedTo");
        if (rel != null) for (int i = 0; i < rel.length(); i++) {
            JSONObject r = rel.optJSONObject(i);
            String u = r == null ? "" : r.optString("url");
            if (u.startsWith(BASE)) related.add(u.substring(BASE.length()));
        }
        related.remove(own);

        JSONArray images = ld.optJSONArray("image");
        String pid = ld.optString("productID");
        JSONObject info = new JSONObject();
        info.put("url", own);
        info.put("ppn", ld.has("sku") ? String.valueOf(ld.opt("sku")) : "");
        info.put("name", clean(ld.optString("name")));
        info.put("size", size);
        info.put("unit_count", count == null ? JSONObject.NULL : count);
        info.put("unit", unit == null ? JSONObject.NULL : unit);
        info.put("uvp", uvp == null ? JSONObject.NULL : uvp);
        info.put("image", images != null && images.length() > 0 ? images.optString(0) : JSONObject.NULL);
        info.put("gtin", ld.has("gtin") ? ld.optString("gtin") : JSONObject.NULL);
        info.put("pzn", pid.isEmpty() ? JSONObject.NULL : pid.substring(pid.indexOf('-') + 1));
        String cat = clean(ld.optString("category"));
        info.put("category", cat.isEmpty() ? JSONObject.NULL : cat);
        info.put("related", new JSONArray(related));
        return info;
    }

    /** One offer: [shop_id, price, shipping|null, free_from|null, delivery|null], plus the shop's name. */
    static final class Offer {
        String shopId, shop, delivery;
        double price;
        Double shipping, freeFrom;

        JSONArray asList() throws JSONException {
            JSONArray a = new JSONArray();
            a.put(shopId);
            a.put(price);
            a.put(shipping == null ? JSONObject.NULL : shipping);
            a.put(freeFrom == null ? JSONObject.NULL : freeFrom);
            a.put(delivery == null ? JSONObject.NULL : delivery);
            return a;
        }
    }

    static List<Offer> parseOffers(String fragment) {
        Matcher ol = Pattern.compile("<ol class=\"PharmacyList\">(.*)</ol>", Pattern.DOTALL).matcher(fragment);
        String body = ol.find() ? ol.group(1) : fragment;
        String[] rows = body.split("<li>\\s*<header>");
        List<Offer> out = new ArrayList<>();
        Pattern pName = Pattern.compile("<div class=\"col-name\">.*?<strong>(.*?)</strong>", Pattern.DOTALL);
        Pattern pPrice = Pattern.compile("<div class=\"col-price\">(.*?)</div>", Pattern.DOTALL);
        Pattern pLink = Pattern.compile("/redirect/id/(\\d+)/ppn/");
        Pattern pSeo = Pattern.compile("data-seo-href=\"([A-Za-z0-9+/=]+)\"");
        Pattern pProf = Pattern.compile("/apotheken-profil/[^\"]*-(\\d+)\\.html");
        Pattern pShip = Pattern.compile("<div class=\"shipping\">(.*?)</div>", Pattern.DOTALL);
        Pattern pFree = Pattern.compile("frei ab\\s*([\\d.,]+)");
        Pattern pDeliv = Pattern.compile("Lieferzeit:\\s*([^<]+)");
        for (int i = 1; i < rows.length; i++) {
            String row = rows[i];
            Matcher n = pName.matcher(row), p = pPrice.matcher(row);
            if (!n.find() || !p.find()) continue;
            Double price = euro(clean(p.group(1)));
            if (price == null) continue;
            Offer o = new Offer();
            o.shop = clean(n.group(1));
            o.price = price;
            Matcher l = pLink.matcher(row);
            if (l.find()) o.shopId = l.group(1);
            if (o.shopId == null) {
                Matcher s = pSeo.matcher(row);
                if (s.find()) {
                    try {
                        String dec = new String(base64(s.group(1)), StandardCharsets.US_ASCII);
                        Matcher id = Pattern.compile("/id/(\\d+)/").matcher(dec);
                        if (id.find()) o.shopId = id.group(1);
                    } catch (IllegalArgumentException ignored) { }
                }
            }
            if (o.shopId == null) {
                Matcher pr = pProf.matcher(row);
                o.shopId = pr.find() ? pr.group(1) : o.shop;
            }
            Matcher sh = pShip.matcher(row);
            String shipText = sh.find() ? clean(sh.group(1)) : "";
            if (shipText.toLowerCase(Locale.ROOT).contains("versandkostenfrei")) {
                o.shipping = 0.0;
            } else if (!shipText.isEmpty()) {
                o.shipping = euro(shipText.replaceAll("frei ab.*", ""));
                Matcher f = pFree.matcher(shipText);
                if (f.find()) {
                    Double ff = euro(f.group(1));
                    o.freeFrom = ff != null && ff < 1000 ? ff : null;  // "frei ab 9999 €" means never
                }
            }
            Matcher d = pDeliv.matcher(row);
            if (d.find()) o.delivery = clean(d.group(1));
            out.add(o);
        }
        Collections.sort(out, new Comparator<Offer>() {
            @Override public int compare(Offer a, Offer b) { return Double.compare(a.price, b.price); }
        });
        return out;
    }

    /** Base64 (java.util.Base64 needs Android 8). */
    static byte[] base64(String s) {
        String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (char c : s.toCharArray()) {
            int v = abc.indexOf(c);
            if (v < 0) {
                if (c == '=') break;
                throw new IllegalArgumentException("kein Base64");
            }
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) { bits -= 8; out.write((buf >> bits) & 0xff); }
        }
        return out.toByteArray();
    }

    static String offersForm(String ppn) {
        return "params%5Bsearch%5D=" + ppn + "&params%5Bentry_order%5D=single_asc&params%5Bfilter%5D%5Bsend%5D=1"
            + "&params%5Bfilter%5D%5Brating%5D=&params%5Bfilter%5D%5Bcountry%5D=" + AUSTRIA + "&params%5Blimit%5D=300";
    }

    // ================================================================= files
    static JSONObject readJson(File f) {
        if (!f.exists()) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            return new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    static void writeJson(File f, JSONObject o) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new IOException("kann " + f + " nicht schreiben");
    }

    public File productsFile() { return new File(dir, "products.json"); }
    File stateFile() { return new File(dir, "scan_state.json"); }
    File metaFile() { return new File(dir, "meta.json"); }
    File historyFile() { return new File(dir, "history.json"); }

    public boolean scanPending() { return stateFile().exists(); }

    public boolean pendingFull() {
        JSONObject st = readJson(stateFile());
        return st == null || st.optBoolean("full");
    }

    // ================================================================= the scan
    private long lastRequest;

    private void pause() {
        long wait = delayMs - (System.currentTimeMillis() - lastRequest);
        if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        lastRequest = System.currentTimeMillis();
    }

    private String get(String path) throws IOException { pause(); return http.get(BASE + path); }
    private String post(String path, String form) throws IOException { pause(); return http.post(BASE + path, form); }

    /**
     * Starts a scan (full: every product; otherwise only the given product URLs) or goes on with the
     * one in scan_state.json. Returns true when the scan is complete and products.json written,
     * false when the time ran out or stop was asked for (call again later).
     *
     * @param onlyUrls  null for a full scan
     * @param deadline  System.currentTimeMillis() at which to stop
     */
    public boolean run(List<String> onlyUrls, boolean fresh, long deadline, java.util.concurrent.atomic.AtomicBoolean stop)
            throws IOException, JSONException {
        running = true;
        try {
            JSONObject state = fresh ? null : readJson(stateFile());
            if (state == null) {
                state = new JSONObject();
                state.put("started", System.currentTimeMillis());
                state.put("full", onlyUrls == null);
                state.put("queue", new JSONArray());
                state.put("seen", new JSONArray());
                state.put("products", new JSONObject());
                state.put("shops", new JSONObject());
                state.put("errors", new JSONArray());
                state.put("requests", 0);
                if (onlyUrls == null) {
                    phase = "Produktliste";
                    List<String> urls = new ArrayList<>();
                    for (int n = 1; n <= 20; n++) {
                        String page = get(BRAND_LIST + "?params%5Boffset%5D=" + n);
                        state.put("requests", state.optInt("requests") + 1);
                        List<String> found = parseList(page);
                        if (found.isEmpty()) break;
                        for (String u : found) if (!urls.contains(u)) urls.add(u);
                        if (!listHasNext(page, n)) break;
                    }
                    if (urls.isEmpty()) throw new IOException("Produktliste leer");
                    for (String u : urls) state.getJSONArray("queue").put(u);
                } else {
                    for (String u : onlyUrls) state.getJSONArray("queue").put(u);
                }
                writeJson(stateFile(), state);
            }
            JSONObject meta = readJson(metaFile());
            if (meta == null) meta = new JSONObject();
            JSONArray queue = state.getJSONArray("queue");
            Set<String> seen = new HashSet<>();
            JSONArray seenArr = state.getJSONArray("seen");
            for (int i = 0; i < seenArr.length(); i++) seen.add(seenArr.getString(i));
            JSONObject products = state.getJSONObject("products");
            JSONObject shops = state.getJSONObject("shops");
            boolean full = state.optBoolean("full");
            phase = "Preise";
            int sinceSave = 0;
            while (queue.length() > 0) {
                total = seen.size() + queue.length();
                done = seen.size();
                if (System.currentTimeMillis() > deadline || (stop != null && stop.get())) {
                    writeJson(metaFile(), meta);
                    writeJson(stateFile(), state);
                    return false;
                }
                String url = queue.getString(0);
                if (seen.contains(url)) { queue.remove(0); continue; }
                JSONObject cached = meta.optJSONObject(url);
                JSONObject info = cached != null && System.currentTimeMillis() - cached.optLong("time") < META_MS
                    ? cached.getJSONObject("info") : null;
                try {
                    if (info == null) {
                        String page = get(url);
                        state.put("requests", state.optInt("requests") + 1);
                        if (page.isEmpty()) throw new IOException("nicht gefunden");
                        try {
                            info = parseProduct(page, url);
                        } catch (JSONException noData) {
                            // a page without product data now and then: medizinfuchs.at slows us down; wait and try once more
                            try { Thread.sleep(delayMs > 0 ? 20_000L : 0); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                            info = parseProduct(get(url), url);
                        }
                        meta.put(url, new JSONObject().put("time", System.currentTimeMillis()).put("info", info));
                    }
                    if (full) {
                        JSONArray rel = info.optJSONArray("related");
                        if (rel != null) for (int i = 0; i < rel.length(); i++) {
                            String r = rel.getString(i);
                            if (!seen.contains(r)) queue.put(r);
                        }
                    }
                    JSONArray offers = new JSONArray();
                    if (!info.optString("ppn").isEmpty()) {
                        String frag = post("/ajax_apotheken", offersForm(info.optString("ppn")));
                        state.put("requests", state.optInt("requests") + 1);
                        for (Offer o : parseOffers(frag)) {
                            offers.put(o.asList());
                            shops.put(o.shopId, o.shop);
                        }
                    }
                    products.put(productId(url), new JSONObject().put("info", info).put("offers", offers));
                } catch (Blocked b) {
                    state.getJSONArray("errors").put(b.getMessage());
                    break;  // finish with what there is; the rest keeps its last prices
                } catch (IOException | JSONException e) {
                    JSONArray errs = state.getJSONArray("errors");
                    if (errs.length() < 20) errs.put(url + ": " + e.getMessage());
                }
                queue.remove(0);
                seen.add(url);
                seenArr.put(url);
                if (++sinceSave >= 10) {
                    sinceSave = 0;
                    writeJson(metaFile(), meta);
                    writeJson(stateFile(), state);
                }
            }
            writeJson(metaFile(), meta);
            phase = "Speichern";
            finish(state, meta);
            //noinspection ResultOfMethodCallIgnored
            stateFile().delete();
            return true;
        } finally {
            running = false;
        }
    }

    /** Merges the scan with the last data, computes best price, discount and history, writes products.json. */
    void finish(JSONObject state, JSONObject meta) throws IOException, JSONException {
        String today = today();
        JSONObject previous = readJson(productsFile());
        Map<String, JSONObject> prev = new HashMap<>();
        JSONObject shops = new JSONObject();
        if (previous != null) {
            JSONArray pp = previous.optJSONArray("products");
            if (pp != null) for (int i = 0; i < pp.length(); i++) prev.put(pp.getJSONObject(i).optString("id"), pp.getJSONObject(i));
            JSONObject ps = previous.optJSONObject("shops");
            if (ps != null) for (java.util.Iterator<String> it = ps.keys(); it.hasNext(); ) { String k = it.next(); shops.put(k, ps.get(k)); }
        }
        JSONObject ns = state.getJSONObject("shops");
        for (java.util.Iterator<String> it = ns.keys(); it.hasNext(); ) { String k = it.next(); shops.put(k, ns.get(k)); }
        JSONObject history = readJson(historyFile());
        if (history == null || !HISTORY_BASIS.equals(history.optString("_basis"))) history = new JSONObject();

        JSONObject scanned = state.getJSONObject("products");
        boolean full = state.optBoolean("full");
        List<JSONObject> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int fresh = 0;
        for (java.util.Iterator<String> it = scanned.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject s = scanned.getJSONObject(id);
            out.add(product(id, s.getJSONObject("info"), s.getJSONArray("offers"), false, history, today));
            ids.add(id);
            fresh++;
        }
        // a full scan that was cut short, or a scan of a few products: the others keep their last prices
        for (Map.Entry<String, JSONObject> e : prev.entrySet()) {
            if (ids.contains(e.getKey())) continue;
            if (full && state.getJSONArray("errors").length() == 0) continue;  // gone from the list
            JSONObject p = e.getValue();
            p.put("stale", full);
            out.add(p);
            ids.add(e.getKey());
        }
        Collections.sort(out, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                int c = a.optString("name").toLowerCase(Locale.GERMAN).compareTo(b.optString("name").toLowerCase(Locale.GERMAN));
                return c != 0 ? c : Double.compare(a.optDouble("unit_count", 0), b.optDouble("unit_count", 0));
            }
        });
        JSONObject keepHistory = new JSONObject();
        for (String id : ids) if (history.has(id)) keepHistory.put(id, history.get(id));
        keepHistory.put("_basis", HISTORY_BASIS);

        JSONObject data = new JSONObject();
        data.put("version", Config.VERSION);
        data.put("source", BASE);
        data.put("updated", isoNow());
        data.put("country", "AT");
        data.put("shipping_included", true);
        data.put("shops", shops);
        data.put("products", new JSONArray(out));
        data.put("errors", state.getJSONArray("errors"));
        data.put("stats", new JSONObject().put("products", out.size()).put("fresh", fresh)
            .put("requests", state.optInt("requests")).put("full", full));
        if (out.isEmpty()) throw new IOException("keine Produkte gelesen");
        writeJson(productsFile(), data);
        writeJson(historyFile(), keepHistory);
    }

    static JSONObject product(String id, JSONObject info, JSONArray offers, boolean stale, JSONObject history, String today)
            throws JSONException {
        JSONObject p = new JSONObject();
        p.put("id", id);
        for (String k : new String[]{"ppn", "pzn", "gtin", "size", "unit_count", "unit", "uvp", "image", "url", "category"}) {
            p.put(k, info.has(k) ? info.get(k) : JSONObject.NULL);
        }
        p.put("name", prettyName(info.optString("name")));
        p.put("offers", offers);
        if (stale) p.put("stale", true);
        summarize(p, history, today);
        return p;
    }

    static final String HISTORY_BASIS = "total-1";  // history holds prices incl. shipping

    /** Price of one pack incl. shipping; shipping is free from the shop's "frei ab" value (like total() in build_data.py). */
    static double total(JSONArray o) {
        double price = o.optDouble(1);
        double ship = o.isNull(2) ? 0 : o.optDouble(2, 0);
        if (!o.isNull(3) && price >= o.optDouble(3)) ship = 0;
        return Math.round((price + ship) * 100) / 100.0;
    }

    /** Best price incl. shipping, discount and the history figures for the alarms (like summarize in build_data.py). */
    static void summarize(JSONObject p, JSONObject history, String today) throws JSONException {
        JSONArray offers = p.getJSONArray("offers");
        if (offers.length() == 0) {
            p.put("best", JSONObject.NULL).put("best_shop", JSONObject.NULL).put("best_total", JSONObject.NULL)
                .put("best_total_shop", JSONObject.NULL).put("discount", JSONObject.NULL);
            return;
        }
        JSONArray cheapest = null, best = null;
        for (int i = 0; i < offers.length(); i++) {
            JSONArray o = offers.getJSONArray(i);
            if (cheapest == null || o.getDouble(1) < cheapest.getDouble(1)) cheapest = o;
            if (best == null || total(o) < total(best)) best = o;
        }
        double price = total(best);
        p.put("best", cheapest.getDouble(1));
        p.put("best_shop", cheapest.getString(0));
        p.put("best_total", price);
        p.put("best_total_shop", best.getString(0));
        if (p.isNull("uvp")) p.put("discount", JSONObject.NULL);
        else {
            double uvp = p.getDouble("uvp");
            p.put("discount", uvp > price ? Math.round((uvp - price) / uvp * 100) : 0);
        }
        if (!p.isNull("unit_count") && p.getDouble("unit_count") > 0) {
            p.put("per_unit", Math.round(price / p.getDouble("unit_count") * 10000) / 10000.0);
        }
        String id = p.getString("id");
        JSONArray days = history.optJSONArray(id);
        if (days == null) { days = new JSONArray(); history.put(id, days); }
        if (!p.optBoolean("stale")) {
            JSONArray last = days.length() > 0 ? days.getJSONArray(days.length() - 1) : null;
            if (last != null && today.equals(last.getString(0))) last.put(1, Math.min(last.getDouble(1), price));
            else days.put(new JSONArray().put(today).put(price));
        }
        String cutoff = addDays(today, -HISTORY_DAYS), from60 = addDays(today, -60);
        JSONArray kept = new JSONArray();
        Double prevDay = null, low60 = null;
        for (int i = 0; i < days.length(); i++) {
            JSONArray d = days.getJSONArray(i);
            String date = d.getString(0);
            if (date.compareTo(cutoff) < 0) continue;
            kept.put(d);
            if (date.compareTo(today) < 0) {
                prevDay = d.getDouble(1);
                if (date.compareTo(from60) >= 0) low60 = low60 == null ? d.getDouble(1) : Math.min(low60, d.getDouble(1));
            }
        }
        history.put(id, kept);
        p.put("prev_day", prevDay == null ? JSONObject.NULL : prevDay);
        p.put("low60", low60 == null ? JSONObject.NULL : low60);
        JSONArray last60 = new JSONArray();
        for (int i = Math.max(0, kept.length() - 60); i < kept.length(); i++) last60.put(kept.get(i));
        p.put("history", last60);
    }

    static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
    }

    static String addDays(String day, int n) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
            Calendar c = Calendar.getInstance();
            c.setTime(f.parse(day));
            c.add(Calendar.DAY_OF_MONTH, n);
            return f.format(c.getTime());
        } catch (java.text.ParseException e) {
            return day;
        }
    }

    static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'+00:00'", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }
}
