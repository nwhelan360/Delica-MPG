package app.delicampg.tracker;

import android.os.Bundle;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(TripPlugin.class); // trip recording + auto-start with the car
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
    }
}
