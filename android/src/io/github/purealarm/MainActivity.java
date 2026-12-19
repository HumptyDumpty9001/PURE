package io.github.purealarm;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * The web app (site/, packed into the APK) in a WebView. Its data file comes from the prices the
 * app reads itself (Scraper); the page hands its settings to the app through window.PureAlarmApp.
 */
public class MainActivity extends Activity {
    /** Android's reserved address for an app's own files: never reaches the internet. */
    static final String HOST = "appassets.androidplatform.net";
    static final String START = "https://" + HOST + "/index.html";
    private static final String NOTIFY_PERMISSION = "android.permission.POST_NOTIFICATIONS";
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Window w = getWindow();
        w.setStatusBarColor(Color.rgb(15, 23, 20));
        w.setNavigationBarColor(Color.rgb(15, 23, 20));

        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(15, 23, 20));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.addJavascriptInterface(new Bridge(), "PureAlarmApp");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri uri = req.getUrl();
                if (HOST.equals(uri.getHost())) return false;
                // shops, medizinfuchs.at: in the browser
                try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) { }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri uri = req.getUrl();
                if (!HOST.equals(uri.getHost())) return null;  // product pictures from the internet
                return serve(uri.getPath());
            }
        });
        setContentView(web);
        if (state != null) web.restoreState(state);
        else web.loadUrl(START);

        CheckJob.schedule(this);
        if (!new File(getFilesDir(), "products.json").exists()) CheckJob.runNow(this);  // first start
        askForNotifications();
    }

    private WebResourceResponse serve(String path) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        try {
            if (path == null || path.equals("/")) path = "/index.html";
            if (path.equals("/data/products.json")) {
                File f = new File(getFilesDir(), "products.json");
                if (!f.exists()) return new WebResourceResponse("application/json", "UTF-8", 404, "Not Found", headers,
                    new ByteArrayInputStream(new byte[0]));
                return new WebResourceResponse("application/json", "UTF-8", 200, "OK", headers, new FileInputStream(f));
            }
            if (path.contains("..")) throw new IOException(path);
            InputStream in = getAssets().open("site" + path);
            return new WebResourceResponse(mime(path), "UTF-8", 200, "OK", headers, in);
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers, new ByteArrayInputStream(new byte[0]));
        }
    }

    private static String mime(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "application/javascript";
        if (path.endsWith(".json") || path.endsWith(".webmanifest")) return "application/json";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".css")) return "text/css";
        return "application/octet-stream";
    }

    private void askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(NOTIFY_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{NOTIFY_PERMISSION}, 1);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    /** Called from app.js. */
    class Bridge {
        @JavascriptInterface
        public void saveSettings(String json) {
            Alarms.saveSettings(MainActivity.this, json);
        }

        @JavascriptInterface
        public void seen(String keysJson) {
            Alarms.markSeen(MainActivity.this, keysJson);
        }

        @JavascriptInterface
        public void enableNotifications() {
            runOnUiThread(new Runnable() {
                @Override public void run() { askForNotifications(); }
            });
        }

        @JavascriptInterface
        public boolean notificationsAllowed() {
            return Build.VERSION.SDK_INT < 33 || checkSelfPermission(NOTIFY_PERMISSION) == PackageManager.PERMISSION_GRANTED;
        }

        @JavascriptInterface
        public void refresh() {
            CheckJob.runNow(MainActivity.this);
        }

        /** {running, done, total, phase, pending, lastScan, lastError} */
        @JavascriptInterface
        public String progress() {
            SharedPreferences p = Alarms.prefs(MainActivity.this);
            try {
                return new JSONObject()
                    .put("running", Scraper.running)
                    .put("done", Scraper.done)
                    .put("total", Scraper.total)
                    .put("phase", Scraper.phase)
                    .put("pending", new File(getFilesDir(), "scan_state.json").exists())
                    .put("lastScan", p.getLong("lastScan", 0))
                    .put("lastError", p.getString("lastError", ""))
                    .toString();
            } catch (JSONException e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public String version() {
            return Config.VERSION;
        }
    }
}
