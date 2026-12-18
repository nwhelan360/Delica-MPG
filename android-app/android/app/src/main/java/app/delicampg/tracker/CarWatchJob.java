package app.delicampg.tracker;

import android.app.UiModeManager;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.BatteryManager;
import android.util.Log;

/**
 * Starts a trip when the phone is on Android Auto over a USB cable.
 *
 * Android gives apps no wake-up for "Android Auto connected", so this job runs whenever the phone is
 * charging (plugging the cable into the car starts charging) and asks Android Auto whether it is
 * connected to a car. While the phone stays on charge it checks again every so often: quickly at
 * first (Android Auto takes a few seconds to connect after the cable goes in), then less often.
 */
public class CarWatchJob extends JobService {

    static final int JOB_A = 4023, JOB_B = 4024;
    /** Android Auto publishes its connection state here (the same source the androidx.car.app library uses). */
    static final Uri CAR_CONNECTION = Uri.parse("content://androidx.car.app.connection");
    static final String CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";
    static final long FAST_MS = 30_000, SLOW_MS = 5 * 60_000;
    static final int FAST_RUNS = 10; // ~5 minutes of quick checks after the phone starts charging

    /** True while the phone is connected to Android Auto (or the phone is in car mode). */
    static boolean androidAuto(Context c) {
        try (Cursor cur = c.getContentResolver().query(CAR_CONNECTION, new String[] { "CarConnectionState" }, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                int i = cur.getColumnIndex("CarConnectionState");
                if (i >= 0 && cur.getInt(i) != 0) return true;
            }
        } catch (Exception e) {
            Log.d(TripService.TAG, "Android Auto state unavailable: " + e);
        }
        try {
            UiModeManager u = c.getSystemService(UiModeManager.class);
            if (u != null && u.getCurrentModeType() == Configuration.UI_MODE_TYPE_CAR) return true;
        } catch (Exception ignored) {}
        return false;
    }

    /** True while the phone is plugged in to power. */
    static boolean pluggedIn(Context c) {
        try {
            Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            return b != null && b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Starts a trip if Android Auto is connected and USB auto-start is on. Safe to call any time. */
    static void check(Context c) {
        SharedPreferences p = TripService.prefs(c);
        if (!androidAuto(c)) {
            // Disconnected: the next connection may start a trip again.
            if (p.getBoolean("aaHold", false)) p.edit().remove("aaHold").apply();
            return;
        }
        if (!p.getBoolean("usbStart", false)) return;
        if (p.getBoolean("aaHold", false)) return; // a trip already ended during this connection
        TripService.carOn(c, TripService.VIA_USB);
    }

    /** (Re)arms the watch, or cancels it when USB auto-start is off. */
    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        js.cancel(JOB_B);
        if (!TripService.prefs(c).getBoolean("usbStart", false)) { js.cancel(JOB_A); return; }
        submit(c, JOB_A, 0);
    }

    private static void submit(Context c, int id, long delay) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        JobInfo.Builder b = new JobInfo.Builder(id, new ComponentName(c, CarWatchJob.class))
            .setRequiresCharging(true)
            .setPersisted(true);
        if (delay > 0) b.setMinimumLatency(delay);
        try { js.schedule(b.build()); } catch (Exception e) { Log.w(TripService.TAG, "could not schedule the Android Auto check", e); }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        SharedPreferences p = TripService.prefs(this);
        long now = System.currentTimeMillis();
        long last = p.getLong("watchLast", 0), gap = p.getLong("watchGap", 0);
        int runs = p.getInt("watchRuns", 0);
        // A long gap since the last check means the phone was off charge in between: start over with quick checks.
        if (now - last > gap + 2 * 60_000) runs = 0;
        try { check(this); } catch (Exception e) { Log.w(TripService.TAG, "Android Auto check failed", e); }
        runs++;
        long next = runs < FAST_RUNS ? FAST_MS : SLOW_MS;
        p.edit().putLong("watchLast", now).putLong("watchGap", next).putInt("watchRuns", runs).apply();
        // Alternate between two job ids so scheduling the next check doesn't cancel this one.
        if (p.getBoolean("usbStart", false)) submit(this, params.getJobId() == JOB_A ? JOB_B : JOB_A, next);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return false; }
}
