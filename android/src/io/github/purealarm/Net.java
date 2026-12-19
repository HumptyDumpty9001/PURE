package io.github.purealarm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** HTTP for the scraper (Android unpacks gzip by itself). */
final class Net implements Scraper.Http {
    private static final String UA = "Mozilla/5.0 (Linux; Android) PureAlarm/" + Config.VERSION;

    @Override
    public String get(String url) throws IOException {
        return send(url, null);
    }

    @Override
    public String post(String url, String form) throws IOException {
        return send(url, form);
    }

    private String send(String url, String form) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
            con.setConnectTimeout(20000);
            con.setReadTimeout(30000);
            con.setRequestProperty("User-Agent", UA);
            con.setRequestProperty("Accept", "text/html");
            con.setRequestProperty("Accept-Language", "de-AT,de;q=0.9");
            try {
                if (form != null) {
                    con.setRequestMethod("POST");
                    con.setDoOutput(true);
                    con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    con.setRequestProperty("X-Requested-With", "XMLHttpRequest");
                    try (OutputStream out = con.getOutputStream()) {
                        out.write(form.getBytes(StandardCharsets.UTF_8));
                    }
                }
                int code = con.getResponseCode();
                if (code == 404) return "";
                if (code == 403) throw new Scraper.Blocked("HTTP 403 von medizinfuchs.at");
                if (code == 429 || code == 503) {  // too many requests: pause, then go on
                    if (attempt == 2) throw new Scraper.Blocked("HTTP " + code + " von medizinfuchs.at");
                    try { Thread.sleep(60_000L * (attempt + 1)); } catch (InterruptedException ie) { break; }
                    continue;
                }
                if (code >= 400) throw new IOException("HTTP " + code);
                try (InputStream in = con.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    return out.toString("UTF-8");
                }
            } catch (Scraper.Blocked b) {
                throw b;
            } catch (IOException e) {
                last = e;
                try { Thread.sleep(2000L * (attempt + 1)); } catch (InterruptedException ie) { break; }
            } finally {
                con.disconnect();
            }
        }
        throw last != null ? last : new IOException(url);
    }
}
