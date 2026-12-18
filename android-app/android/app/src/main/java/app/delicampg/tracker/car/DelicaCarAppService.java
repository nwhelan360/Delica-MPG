package app.delicampg.tracker.car;

import android.content.Intent;
import androidx.annotation.NonNull;
import androidx.car.app.CarAppService;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.validation.HostValidator;

/** Puts Delica MPG on the Android Auto screen: trip meter, highway/city split, fuel figures, start/stop. */
public class DelicaCarAppService extends CarAppService {

    @NonNull
    @Override
    public HostValidator createHostValidator() {
        // Installed from GitHub rather than Play, so accept any Android Auto host the user enabled.
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
    }

    @NonNull
    @Override
    public Session onCreateSession() {
        return new Session() {
            @NonNull
            @Override
            public Screen onCreateScreen(@NonNull Intent intent) { return new TripScreen(getCarContext()); }
        };
    }
}
