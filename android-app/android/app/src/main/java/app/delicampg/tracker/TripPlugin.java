package app.delicampg.tracker;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.companion.ObservingDevicePresenceRequest;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.net.MacAddress;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.Locale;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/** JavaScript side: Capacitor.registerPlugin('Trip'). Starts/stops trips and links the car for auto-start. */
@CapacitorPlugin(
    name = "Trip",
    permissions = {
        @Permission(alias = "location", strings = { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }),
        @Permission(alias = "background", strings = { Manifest.permission.ACCESS_BACKGROUND_LOCATION }),
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }),
        @Permission(alias = "bluetooth", strings = { Manifest.permission.BLUETOOTH_CONNECT })
    }
)
public class TripPlugin extends Plugin {

    private static final int LINK_REQUEST = 4022;

    @Override
    public void load() {
        TripService.listener = s -> {
            try { notifyListeners("update", JSObject.fromJSONObject(s)); } catch (JSONException ignored) {}
        };
        CarWatchJob.schedule(getContext());
    }

    private SharedPreferences prefs() { return TripService.prefs(getContext()); }

    private boolean granted(String alias) { return getPermissionState(alias) == PermissionState.GRANTED; }

    private String state(String alias) {
        if ("notifications".equals(alias) && Build.VERSION.SDK_INT < 33) return "granted";
        if ("bluetooth".equals(alias) && Build.VERSION.SDK_INT < 31) return "granted";
        if ("background".equals(alias) && Build.VERSION.SDK_INT < 29) return state("location");
        PermissionState s = getPermissionState(alias);
        return s == null ? "prompt" : s.toString();
    }

    @PluginMethod
    public void status(PluginCall call) {
        try {
            JSObject o = JSObject.fromJSONObject(TripService.status(getContext(), -1));
            SharedPreferences p = prefs();
            o.put("carName", p.getString("carName", null));
            o.put("carLinked", p.contains("carMac"));
            o.put("autoStart", p.getBoolean("autoStart", false));
            o.put("canLink", Build.VERSION.SDK_INT >= 33);
            o.put("usbStart", p.getBoolean("usbStart", false));
            o.put("androidAuto", CarWatchJob.androidAuto(getContext()));
            PowerManager pm = getContext().getSystemService(PowerManager.class);
            o.put("unrestricted", pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName()));
            o.put("location", state("location"));
            o.put("background", state("background"));
            o.put("bluetooth", state("bluetooth"));
            o.put("notifications", state("notifications"));
            call.resolve(o);
        } catch (JSONException e) {
            call.reject(e.getMessage());
        }
    }

    // ---- manual trips ----

    @PluginMethod
    public void start(PluginCall call) {
        if (!granted("location")) { requestPermissionForAlias("location", call, "afterLocationForStart"); return; }
        notificationsThenStart(call);
    }

    @PermissionCallback
    private void afterLocationForStart(PluginCall call) {
        if (!granted("location")) { call.reject("Location permission is needed to track trips", "NO_LOCATION"); return; }
        notificationsThenStart(call);
    }

    private void notificationsThenStart(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && !granted("notifications")) { requestPermissionForAlias("notifications", call, "afterNotificationsForStart"); return; }
        doStart(call);
    }

    @PermissionCallback
    private void afterNotificationsForStart(PluginCall call) { doStart(call); }

    private void doStart(PluginCall call) {
        try { TripService.startManual(getContext()); call.resolve(); }
        catch (Exception e) { call.reject("Couldn't start tracking: " + e.getMessage()); }
    }

    @PluginMethod
    public void stop(PluginCall call) {
        JSONObject t = TripService.endTrip(getContext());
        getContext().stopService(new Intent(getContext(), TripService.class));
        JSObject r = new JSObject();
        try { if (t != null) r.put("trip", JSObject.fromJSONObject(t)); } catch (JSONException ignored) {}
        call.resolve(r);
    }

    /** Finished trips (manual and automatic) that the web app hasn't saved yet. Clears the list. */
    @PluginMethod
    public void takeTrips(PluginCall call) {
        try {
            JSObject r = new JSObject();
            r.put("trips", new JSArray(TripService.takePending(getContext()).toString()));
            call.resolve(r);
        } catch (JSONException e) {
            call.reject(e.getMessage());
        }
    }

    // ---- auto-start with the car ----

    /** The Bluetooth devices already paired with the phone, with the names shown in Bluetooth settings. */
    @PluginMethod
    public void pairedDevices(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 31 && !granted("bluetooth")) { requestPermissionForAlias("bluetooth", call, "afterBluetoothForList"); return; }
        listPaired(call);
    }

    @PermissionCallback
    private void afterBluetoothForList(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 31 && !granted("bluetooth")) { call.reject("The Nearby devices permission is needed to see your car's Bluetooth", "NO_BLUETOOTH"); return; }
        listPaired(call);
    }

    @SuppressWarnings("MissingPermission")
    private void listPaired(PluginCall call) {
        BluetoothManager bm = getContext().getSystemService(BluetoothManager.class);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null) { call.reject("This phone has no Bluetooth", "NO_BT"); return; }
        if (!ad.isEnabled()) { call.reject("Turn on Bluetooth first", "BT_OFF"); return; }
        JSArray list = new JSArray();
        try {
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            if (bonded != null) for (BluetoothDevice d : bonded) {
                String name = null;
                if (Build.VERSION.SDK_INT >= 30) name = d.getAlias();
                if (name == null) name = d.getName();
                BluetoothClass c = d.getBluetoothClass();
                int dev = c == null ? 0 : c.getDeviceClass();
                int major = c == null ? 0 : c.getMajorDeviceClass();
                JSObject o = new JSObject();
                o.put("address", d.getAddress());
                o.put("name", name);
                o.put("car", dev == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO || dev == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE);
                o.put("audio", major == BluetoothClass.Device.Major.AUDIO_VIDEO);
                list.put(o);
            }
        } catch (SecurityException e) {
            call.reject("The Nearby devices permission is needed to see your car's Bluetooth", "NO_BLUETOOTH");
            return;
        }
        JSObject r = new JSObject();
        r.put("devices", list);
        call.resolve(r);
    }

    @PluginMethod
    public void linkCar(PluginCall call) {
        if (Build.VERSION.SDK_INT < 33) { call.reject("Linking a car needs Android 13 or newer", "UNSUPPORTED"); return; }
        linkStep(call);
    }

    /** Asks for each permission in turn (each only once per attempt), then shows Android's device picker. */
    @PermissionCallback
    private void linkStep(PluginCall call) {
        JSObject d = call.getData();
        if (!granted("location")) {
            if (d.has("_loc")) { call.reject("Location permission is needed to track trips", "NO_LOCATION"); return; }
            d.put("_loc", true);
            requestPermissionForAlias("location", call, "linkStep");
            return;
        }
        if (!granted("background") && !d.has("_bg")) { d.put("_bg", true); requestPermissionForAlias("background", call, "linkStep"); return; }
        if (Build.VERSION.SDK_INT >= 33 && !granted("notifications") && !d.has("_n")) { d.put("_n", true); requestPermissionForAlias("notifications", call, "linkStep"); return; }
        if (d.has("_usb")) { enableUsb(call); return; }
        if (!granted("bluetooth") && !d.has("_bt")) { d.put("_bt", true); requestPermissionForAlias("bluetooth", call, "linkStep"); return; }
        if (Build.VERSION.SDK_INT >= 33) associate(call);
    }

    @RequiresApi(33)
    private void associate(PluginCall call) {
        CompanionDeviceManager cdm = getContext().getSystemService(CompanionDeviceManager.class);
        if (cdm == null) { call.reject("This phone doesn't support linking devices", "UNSUPPORTED"); return; }
        // With an address (picked from the paired list in the app) Android only asks to confirm that device.
        String address = call.getString("address");
        BluetoothDeviceFilter.Builder f = new BluetoothDeviceFilter.Builder();
        if (address != null) f.setAddress(address);
        AssociationRequest req = new AssociationRequest.Builder()
            .addDeviceFilter(f.build())
            .setSingleDevice(address != null)
            .build();
        cdm.associate(req, getContext().getMainExecutor(), new CompanionDeviceManager.Callback() {
            @Override
            public void onAssociationPending(@NonNull IntentSender chooser) { showChooser(chooser, call); }

            @Override
            @SuppressWarnings("deprecation")
            public void onDeviceFound(@NonNull IntentSender chooser) { showChooser(chooser, call); }

            @Override
            public void onAssociationCreated(@NonNull AssociationInfo info) { saveCar(cdm, info, call); }

            @Override
            public void onFailure(@Nullable CharSequence error) {
                call.reject(error == null ? "Linking was cancelled" : error.toString(), "CANCELLED");
            }
        });
    }

    private void showChooser(IntentSender chooser, PluginCall call) {
        try { getActivity().startIntentSenderForResult(chooser, LINK_REQUEST, null, 0, 0, 0); }
        catch (Exception e) { call.reject("Couldn't open the device picker: " + e.getMessage()); }
    }

    @RequiresApi(33)
    private void saveCar(CompanionDeviceManager cdm, AssociationInfo info, PluginCall call) {
        MacAddress m = info.getDeviceMacAddress();
        String mac = m == null ? call.getString("address") : m.toString();
        if (mac != null) mac = mac.toUpperCase(Locale.US);
        String picked = call.getString("name");
        CharSequence dn = info.getDisplayName();
        String name = picked != null ? picked : dn != null ? dn.toString() : (mac != null ? mac : "your car");
        SharedPreferences p = prefs();
        int old = p.getInt("assocId", -1);
        if (old != -1 && old != info.getId()) forget(cdm, old, p.getString("carMac", null));
        p.edit().putString("carMac", mac).putString("carName", name).putInt("assocId", info.getId()).putBoolean("autoStart", true).apply();
        try {
            if (Build.VERSION.SDK_INT >= 36) {
                cdm.startObservingDevicePresence(new ObservingDevicePresenceRequest.Builder().setAssociationId(info.getId()).build());
            } else if (mac != null) {
                startObservingLegacy(cdm, mac);
            }
        } catch (Exception e) {
            Log.w(TripService.TAG, "could not watch for the car", e);
        }
        JSObject r = new JSObject();
        r.put("name", name);
        r.put("background", state("background"));
        r.put("bluetooth", state("bluetooth"));
        call.resolve(r);
    }

    @SuppressWarnings("deprecation")
    @RequiresApi(31)
    private static void startObservingLegacy(CompanionDeviceManager cdm, String mac) throws Exception {
        cdm.startObservingDevicePresence(mac);
    }

    @SuppressWarnings("deprecation")
    private static void forget(CompanionDeviceManager cdm, int id, String mac) {
        try {
            if (Build.VERSION.SDK_INT >= 36) cdm.stopObservingDevicePresence(new ObservingDevicePresenceRequest.Builder().setAssociationId(id).build());
            else if (Build.VERSION.SDK_INT >= 31 && mac != null) cdm.stopObservingDevicePresence(mac);
        } catch (Exception e) { Log.w(TripService.TAG, "stop observing failed", e); }
        try { if (Build.VERSION.SDK_INT >= 33) cdm.disassociate(id); } catch (Exception e) { Log.w(TripService.TAG, "disassociate failed", e); }
    }

    @PluginMethod
    public void unlinkCar(PluginCall call) {
        SharedPreferences p = prefs();
        CompanionDeviceManager cdm = Build.VERSION.SDK_INT >= 26 ? getContext().getSystemService(CompanionDeviceManager.class) : null;
        if (cdm != null && p.getInt("assocId", -1) != -1) forget(cdm, p.getInt("assocId", -1), p.getString("carMac", null));
        p.edit().remove("carMac").remove("carName").remove("assocId").putBoolean("autoStart", false).apply();
        call.resolve();
    }

    @PluginMethod
    public void setAutoStart(PluginCall call) {
        prefs().edit().putBoolean("autoStart", Boolean.TRUE.equals(call.getBoolean("on", true))).apply();
        call.resolve();
    }

    /** Turns starting trips on Android Auto by USB on or off. Turning it on asks for the permissions it needs. */
    @PluginMethod
    public void setUsbStart(PluginCall call) {
        if (!Boolean.TRUE.equals(call.getBoolean("on", true))) {
            prefs().edit().putBoolean("usbStart", false).apply();
            CarWatchJob.schedule(getContext());
            call.resolve();
            return;
        }
        call.getData().put("_usb", true);
        linkStep(call);
    }

    private void enableUsb(PluginCall call) {
        prefs().edit().putBoolean("usbStart", true).remove("aaHold").apply();
        CarWatchJob.schedule(getContext());
        CarWatchJob.check(getContext()); // already plugged in to the car? start now
        JSObject r = new JSObject();
        r.put("background", state("background"));
        call.resolve(r);
    }

    /** Fuel figures from the web app, shown on the Android Auto screen. */
    @PluginMethod
    public void setSummary(PluginCall call) {
        prefs().edit()
            .putString("sumAvg", call.getString("avgMpg", ""))
            .putString("sumLast", call.getString("lastMpg", ""))
            .putString("sumNext", call.getString("next", ""))
            .apply();
        call.resolve();
    }

    /** Opens this app's page in Android Settings (permissions, battery). */
    @PluginMethod
    public void openSettings(PluginCall call) {
        Context c = getContext();
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", c.getPackageName(), null));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
        call.resolve();
    }
}
