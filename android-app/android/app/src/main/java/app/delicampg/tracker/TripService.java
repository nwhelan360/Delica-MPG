package app.delicampg.tracker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Records a trip's distance with GPS as a foreground service, so it keeps going with the screen off,
 * with the app closed, and when it was started automatically by the car connecting.
 * State lives in SharedPreferences so a trip survives the process being restarted.
 * Finished trips wait in a "pending" list until the web app collects them (TripPlugin.takeTrips).
 */
public class TripService extends Service implements LocationListener {

    static final String TAG = "DelicaTrip";
    static final String ACTION_START = "app.delicampg.tracker.START";
    static final String ACTION_STOP = "app.delicampg.tracker.STOP";
    static final String ACTION_CAR_ON = "app.delicampg.tracker.CAR_ON";
    static final String ACTION_CAR_OFF = "app.delicampg.tracker.CAR_OFF";
    static final String PREFS = "delica_trip";
    static final String CHANNEL = "trip";
    static final int NOTIFICATION_ID = 4021;
    /** How long the car may be disconnected before an automatic trip is ended. */
    static final long CAR_OFF_GRACE_MS = 90_000;
    static final double MIN_STEP_MI = 0.004; // ~6.4 m: ignore GPS jitter while parked
    static final double MAX_MPH = 110; // ignore impossible jumps
    static final float MAX_ACCURACY_M = 50;

    interface Listener { void onUpdate(JSONObject status); }
    static volatile Listener listener;
    static volatile TripService running;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autoStop = () -> { Log.i(TAG, "car stayed disconnected; ending trip"); endAndStop(); };
    private LocationManager locationManager;
    private boolean listening;
    private double lastMph = -1;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static double getD(SharedPreferences p, String k, double def) {
        try { return Double.parseDouble(p.getString(k, String.valueOf(def))); } catch (Exception e) { return def; }
    }

    // ---- entry points used by the plugin and the car-connection hooks ----

    static void startManual(Context c) {
        Intent i = new Intent(c, TripService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    /** The car connected. Starts (or keeps) a trip if auto-start is on. */
    static void carOn(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("autoStart", false)) return;
        TripService s = running;
        if (s != null) { s.handler.removeCallbacks(s.autoStop); s.updateNotification(); return; }
        try {
            Intent i = new Intent(c, TripService.class).setAction(ACTION_CAR_ON);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception e) {
            Log.w(TAG, "could not start the trip service from the background", e);
        }
    }

    /** The car disconnected. Ends an automatic trip after a grace period. */
    static void carOff(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("active", false) || !"auto".equals(p.getString("source", ""))) return;
        TripService s = running;
        if (s != null) {
            s.handler.removeCallbacks(s.autoStop);
            s.handler.postDelayed(s.autoStop, CAR_OFF_GRACE_MS);
            s.updateNotification("Car disconnected. Ending the trip in 90 seconds unless it reconnects.");
        } else {
            endTrip(c); // service is gone; save what was recorded
        }
    }

    /** Ends the current trip (if any), saves it to the pending list and returns it. */
    static synchronized JSONObject endTrip(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("active", false)) return null;
        JSONObject t = new JSONObject();
        try {
            double miles = getD(p, "miles", 0);
            t.put("start", p.getLong("start", System.currentTimeMillis()));
            t.put("end", System.currentTimeMillis());
            t.put("miles", Math.round(miles * 100) / 100.0);
            t.put("source", p.getString("source", "manual"));
            if (miles >= 0.05) {
                JSONArray pending = new JSONArray(p.getString("pending", "[]"));
                pending.put(t);
                p.edit().putString("pending", pending.toString()).apply();
            }
        } catch (JSONException e) {
            Log.w(TAG, "could not save trip", e);
        }
        p.edit().putBoolean("active", false).remove("miles").remove("lat").remove("lon").remove("time").remove("source").apply();
        notifyListener(c, -1);
        return t;
    }

    static synchronized JSONArray takePending(Context c) {
        SharedPreferences p = prefs(c);
        JSONArray a;
        try { a = new JSONArray(p.getString("pending", "[]")); } catch (JSONException e) { a = new JSONArray(); }
        p.edit().putString("pending", "[]").apply();
        return a;
    }

    static JSONObject status(Context c, double mph) {
        SharedPreferences p = prefs(c);
        JSONObject o = new JSONObject();
        try {
            o.put("active", p.getBoolean("active", false));
            o.put("start", p.getLong("start", 0));
            o.put("miles", getD(p, "miles", 0));
            o.put("source", p.getString("source", ""));
            o.put("mph", mph);
            o.put("pending", new JSONArray(p.getString("pending", "[]")).length());
        } catch (JSONException ignored) {}
        return o;
    }

    static void notifyListener(Context c, double mph) {
        Listener l = listener;
        if (l != null) l.onUpdate(status(c, mph));
    }

    // ---- service ----

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Trip tracking", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while a trip is being recorded");
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        SharedPreferences p = prefs(this);

        if (ACTION_STOP.equals(action)) {
            goForeground(null);
            endAndStop();
            return START_NOT_STICKY;
        }
        if (ACTION_CAR_OFF.equals(action)) {
            goForeground(null);
            carOff(this);
            return START_STICKY;
        }
        if (ACTION_CAR_ON.equals(action)) handler.removeCallbacks(autoStop);

        if (!p.getBoolean("active", false)) {
            if (action == null) { stopSelf(); return START_NOT_STICKY; } // restarted with nothing to do
            p.edit().putBoolean("active", true)
                .putLong("start", System.currentTimeMillis())
                .putString("miles", "0")
                .putString("source", ACTION_CAR_ON.equals(action) ? "auto" : "manual")
                .remove("lat").remove("lon").remove("time")
                .apply();
        }
        if (!goForeground(null)) {
            // Not allowed to track (usually location permission is missing). Don't leave a phantom trip.
            p.edit().putBoolean("active", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        startLocation();
        notifyListener(this, lastMph);
        return START_STICKY;
    }

    private boolean goForeground(String text) {
        try {
            Notification n = buildNotification(text);
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            else startForeground(NOTIFICATION_ID, n);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "could not start in the foreground", e);
            return false;
        }
    }

    private Notification buildNotification(String text) {
        SharedPreferences p = prefs(this);
        double miles = getD(p, "miles", 0);
        boolean auto = "auto".equals(p.getString("source", ""));
        if (text == null) text = String.format(java.util.Locale.US, "%.1f mi so far%s", miles, auto ? " · started when the car connected" : "");
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (open == null) open = new Intent(this, MainActivity.class);
        open.setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open, flags);
        PendingIntent stopPi = PendingIntent.getService(this, 1, new Intent(this, TripService.class).setAction(ACTION_STOP), flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_tracking)
            .setContentTitle("Delica MPG: trip running")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(p.getLong("start", System.currentTimeMillis()))
            .setUsesChronometer(true)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, "Stop & save", stopPi).build());
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    void updateNotification() { updateNotification(null); }

    void updateNotification(String text) {
        try { getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification(text)); }
        catch (Exception e) { Log.w(TAG, "notification update failed", e); }
    }

    private void startLocation() {
        if (listening) return;
        locationManager = getSystemService(LocationManager.class);
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000, 5, this, Looper.getMainLooper());
            listening = true;
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "location updates refused", e);
        }
    }

    private void endAndStop() {
        handler.removeCallbacks(autoStop);
        endTrip(this);
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        stopSelf();
    }

    @Override
    public void onLocationChanged(Location l) {
        SharedPreferences p = prefs(this);
        if (!p.getBoolean("active", false)) return;
        lastMph = l.hasSpeed() ? l.getSpeed() * 2.23694 : -1;
        if (l.hasAccuracy() && l.getAccuracy() > MAX_ACCURACY_M) { notifyListener(this, lastMph); return; }
        long time = l.getTime() > 0 ? l.getTime() : System.currentTimeMillis();
        if (!p.contains("lat")) {
            p.edit().putString("lat", String.valueOf(l.getLatitude())).putString("lon", String.valueOf(l.getLongitude())).putLong("time", time).apply();
            notifyListener(this, lastMph);
            return;
        }
        double d = haversineMiles(getD(p, "lat", 0), getD(p, "lon", 0), l.getLatitude(), l.getLongitude());
        if (d < MIN_STEP_MI) { notifyListener(this, lastMph); return; }
        double hours = Math.max((time - p.getLong("time", time)) / 3.6e6, 1 / 3600.0);
        double miles = getD(p, "miles", 0);
        double before = miles;
        if (d / hours < MAX_MPH) miles += d;
        p.edit().putString("miles", String.valueOf(miles))
            .putString("lat", String.valueOf(l.getLatitude())).putString("lon", String.valueOf(l.getLongitude())).putLong("time", time).apply();
        if (Math.floor(miles * 10) != Math.floor(before * 10)) updateNotification();
        notifyListener(this, lastMph);
    }

    // Older Android versions require these to be implemented.
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}

    static double haversineMiles(double lat1, double lon1, double lat2, double lon2) {
        double r = Math.PI / 180, dLa = (lat2 - lat1) * r, dLo = (lon2 - lon1) * r;
        double h = Math.pow(Math.sin(dLa / 2), 2) + Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.pow(Math.sin(dLo / 2), 2);
        return 2 * 3958.8 * Math.asin(Math.sqrt(h));
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(autoStop);
        if (listening && locationManager != null) locationManager.removeUpdates(this);
        listening = false;
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
