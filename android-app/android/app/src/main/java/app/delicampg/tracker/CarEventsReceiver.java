package app.delicampg.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Re-arms the Android Auto watch after a reboot or an app update, and reacts to Android Auto's own announcements. */
public class CarEventsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent.getAction();
        if (CarWatchJob.CAR_CONNECTION_UPDATED.equals(a)) {
            CarWatchJob.check(context);
            TripService.carSignalsChanged();
        } else if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            CarWatchJob.schedule(context);
        }
    }
}
