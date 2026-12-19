package io.github.purealarm;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads the prices in the background and notifies about offers. Every 6 hours: on Wi-Fi all
 * products (about once a day), on mobile data only your products. A scan that takes longer than
 * Android allows goes on in the next run.
 */
public class CheckJob extends JobService {
    private static final int PERIODIC = 1, ONCE = 2;
    private static final long EVERY = 6 * 60 * 60 * 1000L;
    private static final long RUN_FOR = 8 * 60 * 1000L;  // Android stops a job after 10 minutes
    private static final Object LOCK = new Object();
    private final AtomicBoolean stop = new AtomicBoolean(false);

    static void schedule(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == PERIODIC) return;
        js.schedule(new JobInfo.Builder(PERIODIC, new ComponentName(c, CheckJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(EVERY)
            .setPersisted(true)
            .build());
    }

    /** Read all prices now (refresh button, first start). */
    static void runNow(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        js.schedule(new JobInfo.Builder(ONCE, new ComponentName(c, CheckJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setBackoffCriteria(15_000L, JobInfo.BACKOFF_POLICY_LINEAR)
            .setOverrideDeadline(2_000L)
            .build());
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        stop.set(false);
        new Thread(new Runnable() {
            @Override public void run() { work(params); }
        }, "purealarm-scan").start();
        return true;
    }

    private void work(JobParameters params) {
        Context c = getApplicationContext();
        SharedPreferences prefs = Alarms.prefs(c);
        boolean again = false;
        synchronized (LOCK) {
            try {
                Scraper s = new Scraper(c.getFilesDir(), new Net(), 1300);
                long now = System.currentTimeMillis();
                boolean pending = s.scanPending();
                boolean full;
                List<String> only = null;
                if (pending) {
                    full = s.pendingFull();
                } else if (params.getJobId() == ONCE || !s.productsFile().exists()) {
                    full = true;
                } else {
                    long lastFull = prefs.getLong("lastFull", 0);
                    ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
                    boolean wifi = cm != null && !cm.isActiveNetworkMetered();
                    full = (wifi && now - lastFull > 20 * 3600_000L) || now - lastFull > 3 * 86400_000L;
                    if (!full) only = favoriteUrls(c, s);
                }
                if (!pending && !full && (only == null || only.isEmpty())) {
                    jobFinished(params, false);
                    return;
                }
                boolean complete = s.run(full ? null : only, !pending, now + RUN_FOR, stop);
                if (complete) {
                    SharedPreferences.Editor e = prefs.edit().putLong("lastScan", System.currentTimeMillis()).remove("lastError");
                    if (full) e.putLong("lastFull", System.currentTimeMillis());
                    e.apply();
                    Alarms.notifyOffers(c, s.productsFile());
                } else {
                    again = !stop.get();
                }
            } catch (Exception e) {
                prefs.edit().putString("lastError", String.valueOf(e.getMessage())).apply();
            }
        }
        jobFinished(params, again);
    }

    /** URLs of your products, from the last data. */
    private static List<String> favoriteUrls(Context c, Scraper s) {
        List<String> out = new ArrayList<>();
        JSONObject data = Scraper.readJson(s.productsFile());
        if (data == null) return out;
        JSONArray products = data.optJSONArray("products");
        Alarms.Settings settings = Alarms.Settings.load(c);
        if (products != null) for (int i = 0; i < products.length(); i++) {
            JSONObject p = products.optJSONObject(i);
            if (p != null && Alarms.isFav(p, settings)) out.add(p.optString("url"));
        }
        return out;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stop.set(true);  // the scan saves its place and goes on next time
        return true;
    }
}
