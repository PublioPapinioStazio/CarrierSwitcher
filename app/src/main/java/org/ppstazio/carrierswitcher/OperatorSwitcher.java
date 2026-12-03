package org.ppstazio.carrierswitcher;

import android.os.SystemClock;

public final class OperatorSwitcher {
    // plmn: rete su cui il modem risulta registrato quando il target è raggiunto
    public enum Target {
        VODAFONE_IT("22210"), SWISSCOM("22801"), MANUAL_PICK(null), RESTORE_AUTO_ONLY(null);

        public final String plmn;
        Target(String plmn) { this.plmn = plmn; }
    }

    // Le Impostazioni si aprono in un paio di secondi: una richiesta più vecchia di così non
    // viene più da un tasto appena premuto, e usarla farebbe agire il servizio su schermate
    // aperte per altri motivi, dall'utente o da un altro servizio di accessibilità
    private static final long PENDING_TTL_MS = 10_000L;

    private static Target pending = null;
    private static long pendingSince = 0L;

    public static synchronized void setPending(Target t) {
        pending = t;
        pendingSince = SystemClock.elapsedRealtime();
    }

    // La richiesta vale per una sola sessione: chi la prende la cancella, così nessun
    // percorso del servizio può dimenticarsi di farlo
    public static synchronized Target takePending() {
        Target t = pending;
        pending = null;
        if (t == null || SystemClock.elapsedRealtime() - pendingSince > PENDING_TTL_MS) return null;
        return t;
    }

    private OperatorSwitcher() {}
}