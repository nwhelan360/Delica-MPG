package app.delicampg.tracker.car;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.Pane;
import androidx.car.app.model.PaneTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import app.delicampg.tracker.TripService;
import java.util.Locale;
import org.json.JSONObject;

/**
 * The one screen on the car display. Its layout never changes (same four rows, same two buttons) so
 * Android Auto treats every update as a refresh rather than a new screen, which it limits.
 */
public class TripScreen extends Screen implements DefaultLifecycleObserver {

    private static final long REFRESH_MS = 5_000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastInvalidate;
    private boolean pendingInvalidate;
    private double mph = -1;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (TripService.prefs(getCarContext()).getBoolean("active", false)) refresh();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    TripScreen(@NonNull CarContext c) {
        super(c);
        getLifecycle().addObserver(this);
    }

    @Override
    public void onStart(@NonNull LifecycleOwner owner) {
        TripService.carListener = st -> handler.post(() -> { mph = st.optDouble("mph", -1); refresh(); });
        handler.post(tick);
    }

    @Override
    public void onStop(@NonNull LifecycleOwner owner) {
        TripService.carListener = null;
        handler.removeCallbacksAndMessages(null);
        pendingInvalidate = false;
    }

    /** At most one redraw every few seconds. */
    private void refresh() {
        long wait = lastInvalidate + REFRESH_MS - System.currentTimeMillis();
        if (wait <= 0) { lastInvalidate = System.currentTimeMillis(); invalidate(); return; }
        if (pendingInvalidate) return;
        pendingInvalidate = true;
        handler.postDelayed(() -> { pendingInvalidate = false; lastInvalidate = System.currentTimeMillis(); invalidate(); }, wait);
    }

    private static Row row(String title, String text) {
        return new Row.Builder().setTitle(title).addText(text == null || text.isEmpty() ? "–" : text).build();
    }

    @NonNull
    @Override
    public Template onGetTemplate() {
        CarContext c = getCarContext();
        SharedPreferences p = TripService.prefs(c);
        JSONObject st = TripService.status(c, mph);
        boolean active = st.optBoolean("active", false);
        double miles = st.optDouble("miles", 0), hwy = st.optDouble("hwy", 0);

        String trip;
        if (active) {
            long mins = Math.max(0, (System.currentTimeMillis() - st.optLong("start", System.currentTimeMillis())) / 60_000);
            trip = String.format(Locale.US, "%.1f mi · %d:%02d", miles, mins / 60, mins % 60) + (mph >= 0 ? String.format(Locale.US, " · %d mph", Math.round(mph)) : "");
        } else {
            trip = "Not running";
        }
        String mix = active && miles >= 0.1
            ? String.format(Locale.US, "%d%% highway · %d%% city", Math.round(100 * Math.min(1, hwy / miles)), 100 - Math.round(100 * Math.min(1, hwy / miles)))
            : "Shown once the trip is going";
        String avg = p.getString("sumAvg", ""), last = p.getString("sumLast", "");
        String fuel = avg.isEmpty() ? "Log two full tanks in the app" : "Average " + avg + " MPG" + (last.isEmpty() ? "" : " · last tank " + last);

        Pane pane = new Pane.Builder()
            .addRow(row(active ? "Trip running" : "Trip", trip))
            .addRow(row("Highway / city", mix))
            .addRow(row("Fuel economy", fuel))
            .addRow(row("Next service", p.getString("sumNext", "")))
            .addAction(new Action.Builder().setTitle("Start trip").setOnClickListener(this::start).build())
            .addAction(new Action.Builder().setTitle("Stop & save").setOnClickListener(this::stop).build())
            .build();
        return new PaneTemplate.Builder(pane).setTitle("Delica MPG").setHeaderAction(Action.APP_ICON).build();
    }

    private void start() {
        CarContext c = getCarContext();
        if (TripService.prefs(c).getBoolean("active", false)) { toast("A trip is already running"); return; }
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            toast("Open Delica MPG on your phone once to allow location");
            return;
        }
        // Started from the car: ends by itself once the phone leaves the car, like an automatic trip.
        TripService.carOn(c, TripService.VIA_SCREEN);
        toast("Trip started");
        handler.postDelayed(this::refresh, 1500);
    }

    private void stop() {
        CarContext c = getCarContext();
        JSONObject t = TripService.endTrip(c);
        c.stopService(new Intent(c, TripService.class));
        if (t == null) toast("No trip running");
        else if (t.optDouble("miles", 0) < 0.05) toast("Trip too short to save");
        else toast(String.format(Locale.US, "Trip saved: %.1f mi", t.optDouble("miles", 0)));
        refresh();
    }

    private void toast(String s) { CarToast.makeText(getCarContext(), s, CarToast.LENGTH_LONG).show(); }
}
