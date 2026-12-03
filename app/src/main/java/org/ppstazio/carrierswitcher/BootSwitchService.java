package org.ppstazio.carrierswitcher;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import com.google.android.gms.tasks.CancellationTokenSource;

import java.util.Locale;

// Allinea UNA sola volta l'operatore al paese in cui si trova il telefono, poi si
// spegne: una lettura di posizione, nessun ascolto continuo, niente che resti vivo.
public class BootSwitchService extends Service {

    private static final String TAG = "BootSwitch";
    private static final String CHANNEL_ID = "boot_switch";
    private static final String OLD_CHANNEL_ID = "border_monitor";
    private static final int NOTIF_ID = 1;
    private static final long FIX_TIMEOUT_MS = 90_000L;
    // Il servizio resta vivo qualche secondo dopo aver aperto le Impostazioni, così
    // l'activity fa in tempo a salire; poi NetworkSelectService prosegue da solo
    private static final long HANDOVER_MS = 3_000L;
    // Appena riavviato il modem può non essersi ancora registrato: gli si concede
    // questo tempo prima di rinunciare, invece di agire su un PLMN ancora vuoto
    private static final long PLMN_RETRY_MS = 4_000L;
    private static final int PLMN_MAX_ATTEMPTS = 5;

    private final Handler main = new Handler(Looper.getMainLooper());
    private CancellationTokenSource cts;
    private boolean finished = false;

    private final Runnable onTimeout = new Runnable() {
        @Override public void run() {
            finish("nessun fix entro " + (FIX_TIMEOUT_MS / 1000) + "s");
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "ACCESS_FINE_LOCATION mancante, stop");
            stopSelf();
            return;
        }
        startForeground(NOTIF_ID, buildNotification());
        requestSingleFix();
    }

    // START_NOT_STICKY: se il sistema lo uccide non va ripescato, altrimenti
    // tornerebbe a comportarsi come il vecchio monitor sempre attivo
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(onTimeout);
        if (cts != null) cts.cancel();
        super.onDestroy();
    }

    @Nullable @Override
    public IBinder onBind(Intent intent) { return null; }

    private void requestSingleFix() {
        cts = new CancellationTokenSource();
        main.postDelayed(onTimeout, FIX_TIMEOUT_MS);
        try {
            LocationServices.getFusedLocationProviderClient(this)
                    .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.getToken())
                    .addOnSuccessListener(this::onFix)
                    .addOnFailureListener(e -> finish("posizione non disponibile: " + e.getMessage()));
        } catch (SecurityException e) {
            finish("permesso posizione negato");
        }
    }

    private void onFix(@Nullable Location loc) {
        main.removeCallbacks(onTimeout);
        if (loc == null) {
            finish("nessuna posizione disponibile");
            return;
        }
        String country = new BorderResolver(this).resolve(loc.getLatitude(), loc.getLongitude());
        Log.i(TAG, String.format(Locale.US, "fix %.5f, %.5f ±%.0fm → %s",
                loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), country));

        OperatorSwitcher.Target target;
        if ("IT".equals(country)) {
            target = OperatorSwitcher.Target.VODAFONE_IT;
        } else if ("CH".equals(country)) {
            target = OperatorSwitcher.Target.SWISSCOM;
        } else {
            finish("paese non risolto, non tocco niente");
            return;
        }

        decide(target, 1);
    }

    // Un PLMN vuoto significa "modem non ancora registrato", non "operatore sbagliato":
    // prenderlo per una discordanza farebbe aprire le Impostazioni a ogni avvio lento.
    // Nel caso più comune invece l'operatore è già quello giusto e qui finisce tutto,
    // senza disturbare l'utente
    private void decide(OperatorSwitcher.Target target, int attempt) {
        if (finished) return;
        String current = currentPlmn();

        if (current.isEmpty()) {
            if (attempt < PLMN_MAX_ATTEMPTS) {
                Log.i(TAG, "modem non ancora registrato, riprovo (" + attempt
                        + "/" + PLMN_MAX_ATTEMPTS + ")");
                main.postDelayed(() -> decide(target, attempt + 1), PLMN_RETRY_MS);
            } else {
                finish("modem senza rete dopo "
                        + (PLMN_MAX_ATTEMPTS * PLMN_RETRY_MS / 1000) + "s, non intervengo");
            }
            return;
        }

        if (target.plmn.equals(current)) {
            finish("già agganciato a " + target + " (" + current + ")");
            return;
        }

        OperatorSwitcher.setPending(target);
        Intent i = new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
            Log.i(TAG, "da " + current + " a " + target + ": apro le Impostazioni");
            main.postDelayed(() -> finish(null), HANDOVER_MS);
        } catch (Exception e) {
            Log.e(TAG, "apertura Impostazioni KO", e);
            OperatorSwitcher.clearPending();
            finish("impossibile aprire le Impostazioni");
        }
    }

    // PLMN della rete su cui il modem è registrato, es. "22210". Non richiede permessi
    private String currentPlmn() {
        TelephonyManager tm = getSystemService(TelephonyManager.class);
        String plmn = tm != null ? tm.getNetworkOperator() : null;
        return plmn == null ? "" : plmn;
    }

    private void finish(@Nullable String reason) {
        if (finished) return;
        finished = true;
        if (reason != null) Log.i(TAG, "fine: " + reason);
        main.removeCallbacksAndMessages(null);
        if (cts != null) cts.cancel();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.deleteNotificationChannel(OLD_CHANNEL_ID);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Allineamento operatore", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.enableLights(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(ch);
        }
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("CarrierSwitcher")
                .setContentText("Allineo l'operatore…")
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setSilent(true)
                .build();
    }
}
