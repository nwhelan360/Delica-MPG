package app.delicampg.tracker;

import android.companion.AssociationInfo;
import android.companion.CompanionDeviceService;
import android.companion.DevicePresenceEvent;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

/**
 * Android wakes this service when the car linked in Setup (through Android's companion-device
 * pairing) connects or disconnects, even when the app isn't running.
 */
@RequiresApi(31)
public class CarPresenceService extends CompanionDeviceService {

    // Android 16+
    @RequiresApi(36)
    @Override
    public void onDevicePresenceEvent(@NonNull DevicePresenceEvent event) {
        int e = event.getEvent();
        Log.i(TripService.TAG, "car presence event " + e);
        if (e == DevicePresenceEvent.EVENT_BT_CONNECTED || e == DevicePresenceEvent.EVENT_BLE_APPEARED) TripService.carOn(this);
        else if (e == DevicePresenceEvent.EVENT_BT_DISCONNECTED || e == DevicePresenceEvent.EVENT_BLE_DISAPPEARED) TripService.carOff(this);
    }

    // Android 13 to 15
    @RequiresApi(33)
    @Override
    public void onDeviceAppeared(@NonNull AssociationInfo info) { TripService.carOn(this); }

    @RequiresApi(33)
    @Override
    public void onDeviceDisappeared(@NonNull AssociationInfo info) { TripService.carOff(this); }

    // Android 12
    @SuppressWarnings("deprecation")
    @Override
    public void onDeviceAppeared(@NonNull String address) { TripService.carOn(this); }

    @SuppressWarnings("deprecation")
    @Override
    public void onDeviceDisappeared(@NonNull String address) { TripService.carOff(this); }
}
