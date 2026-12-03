package org.ppstazio.carrierswitcher;

import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

public class MainActivity extends AppCompatActivity {

    private Button btnAccessibility;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        btnAccessibility = findViewById(R.id.btnAccessibility);

        applyWindowInsets();

        btnAccessibility.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        ((Button) findViewById(R.id.btnForceIT)).setOnClickListener(v ->
                launchSwitch(OperatorSwitcher.Target.VODAFONE_IT));

        ((Button) findViewById(R.id.btnForceCH)).setOnClickListener(v ->
                launchSwitch(OperatorSwitcher.Target.SWISSCOM));

        ((Button) findViewById(R.id.btnManualPick)).setOnClickListener(v ->
                launchSwitch(OperatorSwitcher.Target.MANUAL_PICK));

        ((Button) findViewById(R.id.btnRestoreAuto)).setOnClickListener(v ->
                launchSwitch(OperatorSwitcher.Target.RESTORE_AUTO_ONLY));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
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
        tintByState(btnAccessibility, isAccessibilityEnabled());
    }

    // Il colore della scritta è l'indicatore: verde se il servizio è attivo, rosso se è spento
    private void tintByState(Button b, boolean ok) {
        b.setTextColor(ContextCompat.getColor(this,
                ok ? R.color.permission_on : R.color.permission_off));
    }

    private boolean isAccessibilityEnabled() {
        String svcId = getPackageName() + "/" + NetworkSelectService.class.getCanonicalName();
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        for (String s : enabled.split(":")) if (s.equalsIgnoreCase(svcId)) return true;
        return false;
    }

    private void launchSwitch(OperatorSwitcher.Target target) {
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