package org.ppstazio.carrierswitcher;

public final class OperatorSwitcher {
    // plmn: rete su cui il modem risulta registrato quando il target è raggiunto
    public enum Target {
        VODAFONE_IT("22210"), SWISSCOM("22801"), MANUAL_PICK(null), RESTORE_AUTO_ONLY(null);

        public final String plmn;
        Target(String plmn) { this.plmn = plmn; }
    }

    private static volatile Target pending = null;

    public static synchronized void setPending(Target t) { pending = t; }
    public static synchronized Target getPending() { return pending; }
    public static synchronized void clearPending() { pending = null; }

    private OperatorSwitcher() {}
}