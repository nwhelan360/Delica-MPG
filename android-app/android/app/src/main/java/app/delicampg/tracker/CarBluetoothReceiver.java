package app.delicampg.tracker;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Backup trigger: Android announces Bluetooth connections to the linked car here
 * (needs the "Nearby devices" permission). Both triggers are safe to fire together.
 */
public class CarBluetoothReceiver extends BroadcastReceiver {
    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        String car = TripService.prefs(context).getString("carMac", null);
        if (car == null) return;
        BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        String mac;
        try { mac = d == null ? null : d.getAddress(); } catch (SecurityException e) { return; }
        if (mac == null || !mac.equalsIgnoreCase(car)) return;
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(intent.getAction())) TripService.carOn(context);
        else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(intent.getAction())) TripService.carOff(context);
    }
}
