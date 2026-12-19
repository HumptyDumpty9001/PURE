package io.github.purealarm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.Normalizer;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The alarm rules of app.js, for the background check: same settings, same reasons.
 * Keep both in step: reasons() here and reasons() in site/app.js.
 */
final class Alarms {
    static final String PREFS = "purealarm";
    private static final String CHANNEL = "offers";

    private Alarms() { }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void saveSettings(Context c, String json) {
        try {
            new JSONObject(json);  // only valid JSON
            prefs(c).edit().putString("settings", json).apply();
        } catch (JSONException ignored) { }
    }

    /** Keys ("id:price") the page has already shown: no notification for them. */
    static void markSeen(Context c, String keysJson) {
        try {
            JSONArray a = new JSONArray(keysJson);
            Set<String> seen = new HashSet<>(prefs(c).getStringSet("notified", new HashSet<String>()));
            for (int i = 0; i < a.length(); i++) seen.add(a.getString(i));
            prefs(c).edit().putStringSet("notified", trim(seen)).apply();
        } catch (JSONException ignored) { }
    }

    private static Set<String> trim(Set<String> s) {
        if (s.size() <= 600) return s;
        List<String> l = new ArrayList<>(s);
        return new HashSet<>(l.subList(l.size() - 600, l.size()));
    }

    // ------------------------------------------------------------- settings
    static final class Settings {
        List<String> favTerms = new ArrayList<>();
        Set<String> favIds = new HashSet<>();
        double minDiscount = 40;
        boolean alarmAll = false, alarmDrop = true, withShip = false;
        String shop = "";

        static Settings load(Context c) {
            Settings s = new Settings();
            String raw = prefs(c).getString("settings", null);
            if (raw == null) {
                for (String t : new String[]{"Curcumin", "Magnesium Citrat", "Calcium Citrat", "L-Lysin", "B-Complex plus"}) s.favTerms.add(t);
                return s;
            }
            try {
                JSONObject o = new JSONObject(raw);
                JSONArray t = o.optJSONArray("favTerms");
                if (t != null) for (int i = 0; i < t.length(); i++) s.favTerms.add(t.getString(i));
                JSONArray ids = o.optJSONArray("favIds");
                if (ids != null) for (int i = 0; i < ids.length(); i++) s.favIds.add(ids.getString(i));
                s.minDiscount = o.optDouble("minDiscount", 40);
                s.alarmAll = o.optBoolean("alarmAll", false);
                s.alarmDrop = o.optBoolean("alarmDrop", true);
                s.withShip = o.optBoolean("withShip", false);
                s.shop = o.optString("shop", "");
            } catch (JSONException ignored) { }
            return s;
        }
    }

    // ------------------------------------------------------------- matching
    static String norm(String t) {
        String s = (t == null ? "" : t).toLowerCase(Locale.GERMAN).replace("ß", "ss")
                .replace("ae", "ä").replace("oe", "ö").replace("ue", "ü");
        s = Normalizer.normalize(s, Normalizer.Form.NFKD).replaceAll("[\\u0300-\\u036f]", "");
        return s.replaceAll("[-/()]", " ");
    }

    static boolean isFav(JSONObject p, Settings s) {
        if (s.favIds.contains(p.optString("id"))) return true;
        String hay = norm(p.optString("name") + " " + p.optString("size"));
        for (String term : s.favTerms) {
            String[] words = norm(term).trim().split("\\s+");
            boolean all = words.length > 0 && !words[0].isEmpty();
            for (String w : words) if (!hay.contains(w)) { all = false; break; }
            if (all) return true;
        }
        return false;
    }

    static final class Hit {
        String key, name, size, shop, why;
        double cost;
    }

    /** The cheapest offer (of the chosen shop) and why it rings the alarm, or null. */
    static Hit check(JSONObject p, Settings s, JSONObject shops) {
        JSONArray offers = p.optJSONArray("offers");
        if (offers == null) return null;
        JSONArray best = null;
        double bestCost = Double.MAX_VALUE;
        for (int i = 0; i < offers.length(); i++) {
            JSONArray o = offers.optJSONArray(i);
            if (o == null) continue;
            if (!s.shop.isEmpty() && !s.shop.equals(o.optString(0))) continue;
            double cost = o.optDouble(1) + (s.withShip && !o.isNull(2) ? o.optDouble(2, 0) : 0);
            if (cost < bestCost) { bestCost = cost; best = o; }
        }
        if (best == null) return null;
        double price = best.optDouble(1);
        double uvp = p.optDouble("uvp", 0);
        boolean fav = isFav(p, s);
        List<String> why = new ArrayList<>();
        if (uvp > 0) {
            long discount = uvp > price ? Math.round((uvp - price) / uvp * 100) : 0;
            if (discount >= s.minDiscount && (fav || s.alarmAll)) why.add("−" + discount + " % unter UVP");
        }
        if (fav && s.alarmDrop && s.shop.isEmpty() && !p.isNull("best")) {
            double b = p.optDouble("best");
            if (!p.isNull("prev_day") && b <= p.optDouble("prev_day") * 0.98) {
                why.add(eur(p.optDouble("prev_day") - b) + " billiger als gestern");
            } else if (!p.isNull("low60") && b <= p.optDouble("low60") * 0.99) {
                why.add("tiefster Preis seit 60 Tagen");
            }
        }
        if (why.isEmpty()) return null;
        Hit h = new Hit();
        h.key = p.optString("id") + ":" + num(price);
        h.name = p.optString("name");
        h.size = p.optString("size");
        h.shop = shops != null ? shops.optString(best.optString(0), "") : "";
        h.cost = bestCost;
        h.why = android.text.TextUtils.join(" · ", why);
        return h;
    }

    /** The same text as JavaScript's String(number): 34.25 -> "34.25", 13 -> "13". */
    static String num(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    static String eur(double v) {
        NumberFormat f = NumberFormat.getCurrencyInstance(new Locale("de", "AT"));
        return f.format(v);
    }

    // ------------------------------------------------------------- the check
    /** Notifies about offers in the freshly read data that were not notified before. */
    static int notifyOffers(Context c, java.io.File productsFile) throws JSONException {
        JSONObject data = Scraper.readJson(productsFile);
        if (data == null) return 0;
        JSONArray products = data.optJSONArray("products");
        JSONObject shops = data.optJSONObject("shops");
        if (products == null) return 0;
        Settings s = Settings.load(c);
        Set<String> seen = new HashSet<>(prefs(c).getStringSet("notified", new HashSet<String>()));
        List<Hit> fresh = new ArrayList<>();
        for (int i = 0; i < products.length(); i++) {
            Hit h = check(products.getJSONObject(i), s, shops);
            if (h != null && !seen.contains(h.key)) fresh.add(h);
        }
        for (Hit h : fresh) seen.add(h.key);
        prefs(c).edit().putStringSet("notified", trim(seen)).apply();
        if (!fresh.isEmpty()) notify(c, fresh);
        return fresh.size();
    }

    static void notify(Context c, List<Hit> hits) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Angebote", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Pure-Encapsulations-Produkte im Angebot");
            nm.createNotificationChannel(ch);
        }
        Hit first = hits.get(0);
        String title = hits.size() == 1 ? first.name + " im Angebot" : hits.size() + " Pure-Produkte im Angebot";
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < Math.min(hits.size(), 6); i++) {
            Hit h = hits.get(i);
            if (body.length() > 0) body.append('\n');
            body.append(h.name).append(' ').append(h.size).append(": ").append(eur(h.cost))
                .append(h.shop.isEmpty() ? "" : " bei " + h.shop).append(" (").append(h.why).append(')');
        }
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(body.toString().split("\n")[0])
            .setStyle(new Notification.BigTextStyle().bigText(body.toString()))
            .setContentIntent(pi)
            .setAutoCancel(true);
        try {
            nm.notify(1, b.build());
        } catch (SecurityException ignored) {
            // notifications not allowed
        }
    }
}
