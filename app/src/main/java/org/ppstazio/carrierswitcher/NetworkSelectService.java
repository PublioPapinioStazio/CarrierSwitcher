package org.ppstazio.carrierswitcher;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

public class NetworkSelectService extends AccessibilityService {

    private static final String TAG = "NetworkSelectSvc";
    private static final String SETTINGS_PKG = "com.android.settings";

    private static final long POLL_MS           = 600L;
    // Misurati sul Titan 2. Di solito la rete cercata compare in 3-30s, ma subito dopo
    // l'avvio del telefono, col 5G abilitato, la ricerca deve spazzolare anche le bande NR:
    // lì si è misurato **72s**, e una volta si sono visti 90s anche a telefono acceso da
    // tempo. Da qui il margine, che serve anche al caso opposto, quando la rete non è in
    // elenco e la scansione va fino in fondo
    private static final long SCAN_TIMEOUT_MS   = 150_000L;
    // Deve contenere navigazione (fino a ~15s con tutti gli scroll), ricerca e conferma:
    // così il timeout globale non taglia mai una ricerca ancora valida
    private static final long TOTAL_TIMEOUT_MS  = 180_000L;
    private static final long CONFIRM_WINDOW_MS = 5_000L;
    private static final long RESTORE_TIMEOUT_MS = 10_000L;
    private static final long MANUAL_SETTLE_MS  = 1_000L;
    private static final int MAX_SCROLL_ATTEMPTS = 10;
    private static final int MAX_RESTORE_BACK_ATTEMPTS = 2;
    // Per quanto le Impostazioni possono sparire dal primo piano prima di dare l'utente per
    // uscito: copre il passaggio fra due pagine e le finestre che compaiono sopra per un
    // attimo. Stesso valore di Cacheinator, l'altro servizio di accessibilità sul telefono
    private static final long AWAY_TOLERANCE_MS = 4_000L;

    private enum Step { IDLE, FIND_OPERATORS_SCREEN, ENSURE_MANUAL, OPEN_NETWORK_LIST,
        WAIT_SCAN, PICK, CONFIRM, RESTORE_AUTO, FINISHING }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Step step = Step.IDLE;
    private long stepStart = 0L;
    private long sessionStart = 0L;
    private OperatorSwitcher.Target target = null;
    private int openListScrollAttempts = 0;
    private boolean advancedExpanded = false;
    private int findScrollAttempts = 0;
    private int restoreBackAttempts = 0;
    private long lastDiagLog = 0L;
    private long lastSeenSettings = 0L;
    // Istante del tocco che spegne la selezione automatica; 0 finché non c'è stato
    private long manualTapAt = 0L;
    // Finestra invisibile che tiene acceso lo schermo durante la sessione; null se non c'è
    private View keepScreenOnView = null;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkg = event.getPackageName();
        boolean inSettings = pkg != null && SETTINGS_PKG.contentEquals(pkg);

        // packageNames limita già gli eventi alle Impostazioni: il controllo resta per
        // sicurezza. Gli eventi servono solo ad avviare la sessione; l'uscita dell'utente
        // la decide tick, guardando cosa c'è in primo piano
        if (!inSettings) return;
        if (step == Step.IDLE) {
            OperatorSwitcher.Target t = OperatorSwitcher.takePending();
            if (t == null) return;
            target = t;
            sessionStart = System.currentTimeMillis();
            step = Step.FIND_OPERATORS_SCREEN;
            stepStart = sessionStart;
            lastSeenSettings = sessionStart;
            Log.i(TAG, "Avvio sessione target=" + target);
            keepScreenOn(true);
            handler.post(tick);
        }
    }

    @Override public void onInterrupt() { reset("interrupt"); }

    @Override
    public boolean onUnbind(Intent intent) {
        reset("unbind");
        return super.onUnbind(intent);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (step == Step.IDLE || step == Step.FINISHING) return;
            if (step != Step.RESTORE_AUTO
                    && System.currentTimeMillis() - sessionStart > TOTAL_TIMEOUT_MS) {
                abortAndClose("timeout globale");
                return;
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            boolean rootIsSettings = root != null
                    && SETTINGS_PKG.contentEquals(String.valueOf(root.getPackageName()));
            long now = System.currentTimeMillis();
            if (now - lastDiagLog > 2000L) {
                lastDiagLog = now;
                if (root == null) {
                    Log.i(TAG, "diag step=" + step + " root=null");
                } else {
                    boolean a = findContains(root, "automatica") != null
                            || findContains(root, "automaticamente") != null;
                    boolean adv = findContains(root, "Avanzate") != null;
                    boolean choose = findContains(root, "Scegli rete") != null
                            || findContains(root, "Scegli una rete") != null;
                    Log.i(TAG, "diag step=" + step + " pkg=" + root.getPackageName()
                            + " auto=" + a + " adv=" + adv + " choose=" + choose
                            + " advExpanded=" + advancedExpanded
                            + (rootIsSettings ? "" : " [SKIP non-Settings]"));
                }
            }
            if (rootIsSettings) {
                lastSeenSettings = now;
                try {
                    switch (step) {
                        case FIND_OPERATORS_SCREEN: doFindOperatorsScreen(root); break;
                        case ENSURE_MANUAL:         doEnsureManual(root);        break;
                        case OPEN_NETWORK_LIST:     doOpenNetworkList(root);     break;
                        case WAIT_SCAN:             doWaitScan(root);            break;
                        case PICK:                  doPick(root);                break;
                        case CONFIRM:               doConfirm(root);             break;
                        case RESTORE_AUTO:          doRestoreAuto(root);         break;
                        default: break;
                    }
                } catch (Throwable th) {
                    Log.e(TAG, "errore step=" + step, th);
                }
            } else if (now - lastSeenSettings > AWAY_TOLERANCE_MS) {
                reset("uscito da Settings");
                return;
            }
            if (step != Step.IDLE && step != Step.FINISHING) handler.postDelayed(this, POLL_MS);
        }
    };

    private void doFindOperatorsScreen(AccessibilityNodeInfo root) {
        if (findContains(root, "automatica") != null || findContains(root, "automaticamente") != null) {
            if (target == OperatorSwitcher.Target.RESTORE_AUTO_ONLY) {
                step = Step.RESTORE_AUTO;
                restoreBackAttempts = 0;
            } else {
                step = Step.ENSURE_MANUAL;
            }
            stepStart = System.currentTimeMillis();
            return;
        }
        if (!advancedExpanded) {
            AccessibilityNodeInfo adv = findContains(root, "Avanzate");
            if (adv != null) {
                tapClickableAncestor(adv);
                advancedExpanded = true;
                Log.i(TAG, "espando Avanzate");
                return;
            }
        }
        if (findScrollAttempts < MAX_SCROLL_ATTEMPTS) {
            if (scrollForward(root)) {
                findScrollAttempts++;
                Log.i(TAG, "scroll #" + findScrollAttempts + " per cercare 'automatica'");
            }
        }
    }

    private void doEnsureManual(AccessibilityNodeInfo root) {
        // Dopo il tocco si lascia alle Impostazioni un secondo per reagire, senza toccare di
        // nuovo: nel frattempo l'interruttore può risultare ancora acceso, e un secondo tocco
        // riaccenderebbe la selezione automatica
        if (manualTapAt > 0) {
            if (System.currentTimeMillis() - manualTapAt >= MANUAL_SETTLE_MS) enterOpenNetworkList();
            return;
        }
        AccessibilityNodeInfo a = findContains(root, "automatica");
        if (a == null) a = findContains(root, "automaticamente");
        if (a == null) return;

        AccessibilityNodeInfo sw = findSwitchNear(a);
        boolean isOn = sw != null && sw.isChecked();
        if (isOn) {
            tapClickableAncestor(a);
            manualTapAt = System.currentTimeMillis();
            Log.i(TAG, "auto-select disattivato");
        } else {
            enterOpenNetworkList();
        }
    }

    private void enterOpenNetworkList() {
        step = Step.OPEN_NETWORK_LIST;
        stepStart = System.currentTimeMillis();
        openListScrollAttempts = 0;
    }

    private void doOpenNetworkList(AccessibilityNodeInfo root) {
        // Spegnere l'auto-select apre da sé la lista: se ci siamo già, cercare
        // "Scegli rete" troverebbe il titolo della toolbar e ne tapperebbe la
        // freccia indietro invece di aprire alcunché
        if (isOperatorListScreen(root)) {
            Log.i(TAG, "lista operatori già aperta");
            enterScanOrFinish();
            return;
        }
        AccessibilityNodeInfo choose = findContains(root, "Scegli rete");
        if (choose == null) choose = findContains(root, "Scegli una rete");
        if (choose == null) choose = findContains(root, "operatori disponibili");
        if (choose != null) {
            tapClickableAncestor(choose);
            Log.i(TAG, "apertura lista operatori");
            enterScanOrFinish();
            return;
        }
        if (openListScrollAttempts < MAX_SCROLL_ATTEMPTS) {
            if (scrollForward(root)) {
                openListScrollAttempts++;
                Log.i(TAG, "scroll #" + openListScrollAttempts + " per cercare 'Scegli rete'");
            }
        }
    }

    private void enterScanOrFinish() {
        if (target == OperatorSwitcher.Target.MANUAL_PICK) {
            finishManualPick();
        } else {
            step = Step.WAIT_SCAN;
            stepStart = System.currentTimeMillis();
        }
    }

    private void doWaitScan(AccessibilityNodeInfo root) {
        if (System.currentTimeMillis() - stepStart > SCAN_TIMEOUT_MS) {
            logVisibleTexts(root);
            abortAndClose("scan timeout");
            return;
        }
        if (findOperator(root, target) != null) {
            step = Step.PICK;
            stepStart = System.currentTimeMillis();
        }
    }

    private void doPick(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo op = findOperator(root, target);
        if (op == null) return;
        tapClickableAncestor(op);
        Log.i(TAG, "tap operatore " + target);
        step = Step.CONFIRM;
        stepStart = System.currentTimeMillis();
    }

    private void doConfirm(AccessibilityNodeInfo root) {
        if (System.currentTimeMillis() - stepStart > CONFIRM_WINDOW_MS) {
            finishSession();
            return;
        }
        for (String label : new String[]{"OK", "Sì", "Si", "Conferma", "Continua"}) {
            AccessibilityNodeInfo btn = findExact(root, label);
            if (btn != null) {
                tapClickableAncestor(btn);
                Log.i(TAG, "confermato: " + label);
                finishSession();
                return;
            }
        }
    }

    private void doRestoreAuto(AccessibilityNodeInfo root) {
        long elapsed = System.currentTimeMillis() - stepStart;
        if (elapsed > RESTORE_TIMEOUT_MS) {
            Log.w(TAG, "restore-auto timeout, chiudo comunque");
            closeAndIdle();
            return;
        }
        AccessibilityNodeInfo a = findContains(root, "automatica");
        if (a == null) a = findContains(root, "automaticamente");
        if (a != null) {
            AccessibilityNodeInfo sw = findSwitchNear(a);
            boolean isOn = sw != null && sw.isChecked();
            if (isOn) {
                Log.i(TAG, "auto-select già/ora ON, chiudo");
                closeAndIdle();
                return;
            }
            tapClickableAncestor(a);
            Log.i(TAG, "tap per riattivare auto-select");
            return;
        }
        // "automatica" non visibile (siamo su Scegli rete o pagina di transizione):
        // dopo 2s di assenza tento un BACK, max 2 volte
        long threshold = (restoreBackAttempts + 1) * 2000L;
        if (elapsed > threshold && restoreBackAttempts < MAX_RESTORE_BACK_ATTEMPTS) {
            globalActionIfOurs(GLOBAL_ACTION_BACK);
            restoreBackAttempts++;
            Log.i(TAG, "restore: BACK #" + restoreBackAttempts + " per tornare a Operatori");
        }
    }

    private void finishSession() {
        // Non "completata": che l'aggancio sia riuscito lo dirà logSelectionOutcome()
        Log.i(TAG, "operatore tappato, vado a RESTORE_AUTO");
        step = Step.RESTORE_AUTO;
        stepStart = System.currentTimeMillis();
        restoreBackAttempts = 0;
    }

    private void finishManualPick() {
        Log.i(TAG, "manual-pick: lista aperta, esco e lascio all'utente");
        toIdle();
    }

    private void abortAndClose(String reason) {
        Log.w(TAG, "abort: " + reason + ", torno a Operatori e riattivo auto-select");
        step = Step.RESTORE_AUTO;
        stepStart = System.currentTimeMillis();
        restoreBackAttempts = 0;
        // BACK iniziale per uscire da "Scegli rete" (se siamo lì)
        globalActionIfOurs(GLOBAL_ACTION_BACK);
    }

    private void closeAndIdle() {
        step = Step.FINISHING;
        final OperatorSwitcher.Target attempted = target;
        handler.postDelayed(() -> globalActionIfOurs(GLOBAL_ACTION_BACK), 800);
        handler.postDelayed(() -> globalActionIfOurs(GLOBAL_ACTION_BACK), 1400);
        handler.postDelayed(() -> globalActionIfOurs(GLOBAL_ACTION_HOME), 2000);
        handler.postDelayed(() -> {
            logSelectionOutcome(attempted);
            toIdle();
        }, 2800);
        Log.i(TAG, "chiusura");
    }

    private void reset(String reason) {
        if (step != Step.IDLE) Log.w(TAG, "reset: " + reason);
        toIdle();
    }

    // Unico punto di ritorno a IDLE: annulla anche le azioni già programmate (BACK e HOME
    // di closeAndIdle), che altrimenti scatterebbero a sessione finita su schermate altrui
    private void toIdle() {
        handler.removeCallbacksAndMessages(null);
        step = Step.IDLE;
        target = null;
        advancedExpanded = false;
        findScrollAttempts = 0;
        openListScrollAttempts = 0;
        restoreBackAttempts = 0;
        manualTapAt = 0L;
        keepScreenOn(false);
    }

    // Se lo schermo si spegne, la pagina «Scegli rete» va in pausa e interrompe la ricerca, e
    // alla riaccensione c'è la schermata di blocco: la sessione fallirebbe. La ricerca può
    // durare più del timer di spegnimento, quindi finché c'è una sessione una finestra 1×1
    // trasparente, che non riceve tocchi né fuoco e non copre nulla, tiene acceso lo schermo
    // con FLAG_KEEP_SCREEN_ON. Si toglie in toIdle(), da cui passa ogni fine sessione
    private void keepScreenOn(boolean on) {
        WindowManager wm = getSystemService(WindowManager.class);
        if (wm == null) return;
        try {
            if (on && keepScreenOnView == null) {
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        1, 1,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                        PixelFormat.TRANSPARENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                View v = new View(this);
                wm.addView(v, lp);
                keepScreenOnView = v;
                Log.i(TAG, "schermo tenuto acceso");
            } else if (!on && keepScreenOnView != null) {
                View v = keepScreenOnView;
                keepScreenOnView = null;
                wm.removeView(v);
                Log.i(TAG, "schermo di nuovo libero di spegnersi");
            }
        } catch (RuntimeException e) {
            // Senza la finestra la sessione funziona come prima: si rischia solo lo
            // spegnimento dello schermo durante una ricerca lunga
            Log.w(TAG, "finestra per lo schermo acceso non gestita", e);
        }
    }

    // Indietro e Home solo se in primo piano ci sono le Impostazioni o CarrierSwitcher stessa:
    // su qualunque altra app, compresa una che l'utente ha aperto nel frattempo, sarebbero
    // un'azione fuori dal flusso
    private void globalActionIfOurs(int action) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        CharSequence pkg = root != null ? root.getPackageName() : null;
        if (pkg != null && (SETTINGS_PKG.contentEquals(pkg) || getPackageName().contentEquals(pkg))) {
            performGlobalAction(action);
        } else {
            Log.i(TAG, "salto azione globale " + action + ": in primo piano " + pkg);
        }
    }

    // ===== helpers UI =====

    private AccessibilityNodeInfo findContains(AccessibilityNodeInfo root, String needle) {
        List<AccessibilityNodeInfo> hits = root.findAccessibilityNodeInfosByText(needle);
        return (hits == null || hits.isEmpty()) ? null : hits.get(0);
    }

    private AccessibilityNodeInfo findExact(AccessibilityNodeInfo root, String needle) {
        List<AccessibilityNodeInfo> hits = root.findAccessibilityNodeInfosByText(needle);
        if (hits == null) return null;
        for (AccessibilityNodeInfo n : hits) {
            CharSequence t = n.getText();
            if (t != null && t.toString().equalsIgnoreCase(needle)) return n;
        }
        return null;
    }

    private AccessibilityNodeInfo findOperator(AccessibilityNodeInfo root, OperatorSwitcher.Target target) {
        if (target != OperatorSwitcher.Target.VODAFONE_IT && target != OperatorSwitcher.Target.SWISSCOM) return null;
        // Solo sulla lista: nelle Impostazioni il nome di un operatore compare anche
        // nel titolo della toolbar e nel summary di "Scegli rete", e un match lì
        // manderebbe a PICK una riga che non è un operatore
        if (!isOperatorListScreen(root)) return null;

        String[] needles = (target == OperatorSwitcher.Target.VODAFONE_IT)
                ? new String[]{"vodafone IT", "22210"}
                : new String[]{"Swisscom", "22801"};
        for (String needle : needles) {
            List<AccessibilityNodeInfo> hits = root.findAccessibilityNodeInfosByText(needle);
            if (hits == null || hits.isEmpty()) continue;

            List<AccessibilityNodeInfo> exact = new ArrayList<>();
            for (AccessibilityNodeInfo h : hits) {
                CharSequence t = h.getText();
                if (t != null && t.toString().trim().equalsIgnoreCase(needle.trim())) {
                    exact.add(h);
                }
            }
            if (exact.isEmpty()) continue;

            Rect r = new Rect();
            AccessibilityNodeInfo best = null;
            int bestTop = Integer.MAX_VALUE;
            for (AccessibilityNodeInfo h : exact) {
                h.getBoundsInScreen(r);
                if (r.top < bestTop) {
                    bestTop = r.top;
                    best = h;
                }
            }
            Log.i(TAG, "selezionato '" + needle + "' top=" + bestTop +
                    " (" + exact.size() + " occorrenze totali)");
            return best;
        }
        return null;
    }

    // Sulla lista operatori "Scegli rete" è il titolo della toolbar e la voce
    // "Seleziona rete automaticamente" non esiste; nelle Impostazioni convivono
    // entrambe. È la differenza che separa le due schermate
    private boolean isOperatorListScreen(AccessibilityNodeInfo root) {
        boolean choose = findContains(root, "Scegli rete") != null
                || findContains(root, "Scegli una rete") != null;
        boolean auto = findContains(root, "automatica") != null
                || findContains(root, "automaticamente") != null;
        return choose && !auto;
    }

    // Il tap sull'operatore può non attaccare: se il segnale è al limite la rete compare
    // nell'elenco ma la registrazione fallisce, e senza rileggere il PLMN il log direbbe
    // "completata" pur non essendo cambiato nulla. Non è un verdetto definitivo: la
    // registrazione può concludersi qualche secondo dopo questa lettura
    private void logSelectionOutcome(OperatorSwitcher.Target attempted) {
        if (attempted == null || attempted.plmn == null) return;
        TelephonyManager tm = getSystemService(TelephonyManager.class);
        String plmn = tm != null ? tm.getNetworkOperator() : null;
        if (plmn == null) plmn = "";
        Log.i(TAG, "esito: bersaglio " + attempted + " (" + attempted.plmn + "), rete attuale '"
                + plmn + "' → " + (attempted.plmn.equals(plmn) ? "agganciata" : "NON agganciata"));
    }

    // Alla scadenza registra cosa c'era davvero a schermo: senza, un operatore
    // che non compare nella scansione è indistinguibile da uno il cui nome non
    // corrisponde al needle
    private void logVisibleTexts(AccessibilityNodeInfo root) {
        List<String> texts = new ArrayList<>();
        collectTexts(root, texts);
        Log.i(TAG, "a schermo alla scadenza: " + texts);
    }

    private void collectTexts(AccessibilityNodeInfo node, List<String> out) {
        if (node == null) return;
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) out.add(t.toString());
        for (int i = 0; i < node.getChildCount(); i++) {
            collectTexts(node.getChild(i), out);
        }
    }

    private AccessibilityNodeInfo findSwitchNear(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo p = node.getParent();
        for (int i = 0; i < 4 && p != null; i++) {
            AccessibilityNodeInfo sw = walkForClass(p, "switch");
            if (sw != null) return sw;
            p = p.getParent();
        }
        return null;
    }

    private AccessibilityNodeInfo walkForClass(AccessibilityNodeInfo node, String classFragment) {
        if (node == null) return null;
        CharSequence cls = node.getClassName();
        if (cls != null && cls.toString().toLowerCase().contains(classFragment)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            AccessibilityNodeInfo r = walkForClass(c, classFragment);
            if (r != null) return r;
        }
        return null;
    }

    private void tapClickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isClickable()) {
                cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                return;
            }
            cur = cur.getParent();
        }
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private boolean scrollForward(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> scrollables = new ArrayList<>();
        collectScrollables(root, scrollables);
        Log.i(TAG, "scrollable trovati: " + scrollables.size());
        for (AccessibilityNodeInfo s : scrollables) {
            boolean ok = s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            Log.i(TAG, "  ACTION_SCROLL_FORWARD su " + s.getClassName() + " → " + ok);
            if (ok) return true;
        }
        Log.i(TAG, "fallback a dispatchGesture swipe");
        return swipeUp();
    }

    private void collectScrollables(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        if (node == null) return;
        if (node.isScrollable()) out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collectScrollables(node.getChild(i), out);
        }
    }

    private boolean swipeUp() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float cx = dm.widthPixels / 2f;
        float yStart = dm.heightPixels * 0.80f;
        float yEnd   = dm.heightPixels * 0.25f;

        Path p = new Path();
        p.moveTo(cx, yStart);
        p.lineTo(cx, yEnd);

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 300))
                .build();

        return dispatchGesture(gesture, null, null);
    }
}