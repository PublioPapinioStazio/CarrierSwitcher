package org.ppstazio.carrierswitcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;

import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private static final long LOCATION_POLL_MS = 3000L;

    private TextView statusLocation;
    private Button btnFine, btnBg, btnAccessibility;
    private BorderResolver borderResolver;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private CancellationTokenSource currentCts;

    // FINE va chiesto insieme a COARSE: dalla 12 in poi il sistema ignora la
    // richiesta della sola ACCESS_FINE_LOCATION e il dialog non compare
    private final ActivityResultLauncher<String[]> reqFine =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), g -> refresh());

    private final ActivityResultLauncher<String> reqBg =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), g -> refresh());

    // Serve solo alla notifica transitoria che BootSwitchService mostra all'avvio
    // del telefono; senza, lo switch avviene lo stesso ma in silenzio assoluto
    private final ActivityResultLauncher<String> reqNotif =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), g -> refresh());

    private final Runnable locationPoller = new Runnable() {
        @Override public void run() {
            updateLocationDisplay();
            handler.postDelayed(this, LOCATION_POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusLocation   = findViewById(R.id.statusLocation);
        btnFine          = findViewById(R.id.btnFine);
        btnBg            = findViewById(R.id.btnBg);
        btnAccessibility = findViewById(R.id.btnAccessibility);
        borderResolver = new BorderResolver(this);

        applyWindowInsets();

        btnFine.setOnClickListener(v ->
                reqFine.launch(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}));

        btnBg.setOnClickListener(v -> {
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                reqBg.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
            } else {
                openAppSettings();
            }
        });

        btnAccessibility.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        if (!granted(Manifest.permission.POST_NOTIFICATIONS)) {
            reqNotif.launch(Manifest.permission.POST_NOTIFICATIONS);
        }

        ((Button) findViewById(R.id.btnForceIT)).setOnClickListener(v ->
                launchTestSwitch(OperatorSwitcher.Target.VODAFONE_IT));

        ((Button) findViewById(R.id.btnForceCH)).setOnClickListener(v ->
                launchTestSwitch(OperatorSwitcher.Target.SWISSCOM));

        ((Button) findViewById(R.id.btnManualPick)).setOnClickListener(v ->
                launchTestSwitch(OperatorSwitcher.Target.MANUAL_PICK));

        ((Button) findViewById(R.id.btnRestoreAuto)).setOnClickListener(v ->
                launchTestSwitch(OperatorSwitcher.Target.RESTORE_AUTO_ONLY));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        handler.post(locationPoller);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(locationPoller);
        if (currentCts != null) currentCts.cancel();
    }

    // Con targetSdk 36 la finestra si estende sotto le barre di sistema e sotto il ritaglio
    // della fotocamera: gli inset vanno SOMMATI al padding del layout, non sostituiti, o si
    // perde il margine grafico. Il padding di base si legge una volta sola, perché il
    // callback viene richiamato più volte e rileggerlo ogni volta lo farebbe accumulare
    private void applyWindowInsets() {
        View root = findViewById(R.id.root);
        final int base = root.getPaddingTop();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, windowInsets) -> {
            Insets in = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(base + in.left, base + in.top, base + in.right, base + in.bottom);
            return windowInsets;
        });
    }

    private void refresh() {
        tintByState(btnFine, granted(Manifest.permission.ACCESS_FINE_LOCATION));
        tintByState(btnBg, granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION));
        tintByState(btnAccessibility, isAccessibilityEnabled());
    }

    // Il colore della scritta è l'indicatore: verde se il permesso c'è, rosso se manca
    private void tintByState(Button b, boolean ok) {
        b.setTextColor(ContextCompat.getColor(this,
                ok ? R.color.permission_on : R.color.permission_off));
    }

    @SuppressLint("MissingPermission")
    private void updateLocationDisplay() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            statusLocation.setText("Posizione: permesso non concesso");
            return;
        }
        if (currentCts != null) currentCts.cancel();
        currentCts = new CancellationTokenSource();
        FusedLocationProviderClient client = LocationServices.getFusedLocationProviderClient(this);
        client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, currentCts.getToken())
                .addOnSuccessListener(loc -> {
                    if (statusLocation == null) return;
                    if (loc == null) {
                        statusLocation.setText("Posizione: in attesa di fix…");
                        return;
                    }
                    String country = borderResolver.resolve(loc.getLatitude(), loc.getLongitude());
                    renderLocation(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), country);
                })
                .addOnFailureListener(e -> {
                    if (statusLocation == null) return;
                    statusLocation.setText("Posizione: errore (" + e.getMessage() + ")");
                });
    }

    private void renderLocation(double lat, double lon, Float acc, String country) {
        String countryStr = country != null ? country : "fuori area";
        String accStr = acc != null ? String.format(Locale.US, " ±%.0fm", acc) : "";
        statusLocation.setText(String.format(Locale.US,
                "GPS: %.5f, %.5f%s → %s",
                lat, lon, accStr, countryStr));
    }

    private boolean granted(String perm) {
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isAccessibilityEnabled() {
        String svcId = getPackageName() + "/" + NetworkSelectService.class.getCanonicalName();
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        for (String s : enabled.split(":")) if (s.equalsIgnoreCase(svcId)) return true;
        return false;
    }

    private void openAppSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
    }

    private void launchTestSwitch(OperatorSwitcher.Target target) {
        if (!isAccessibilityEnabled()) {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        OperatorSwitcher.setPending(target);
        Intent i = new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }
}