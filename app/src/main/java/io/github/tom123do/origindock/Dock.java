package io.github.tom123do.origindock;

import android.app.KeyguardManager;
import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import de.robv.android.xposed.XposedBridge;

/**
 * State and the polling loop. Everything here runs on the SystemUI main thread.
 *
 * <p>No OriginOS class names are compiled in: the notification stack is found by its resource
 * id, rows by their StatusBarNotification accessor, and the clock by its on-screen text and
 * resource id. That keeps the module loadable across SystemUI builds and makes the probe log
 * the only thing needed when a build moves something.
 */
final class Dock {
    private static final String TAG = Contract.TAG;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long TICK_MS = 300;

    private static final Runnable LOOP = new Runnable() {
        @Override
        public void run() {
            scheduled = false;
            try {
                step();
            } catch (Throwable e) {
                fail("loop", e);
            }
            schedule(TICK_MS);
        }
    };

    /**
     * One-shot tick used while the shade is opening: the grid geometry has to be locked and the
     * icons shown on the very first animation frames, not up to a full {@link #TICK_MS} later.
     */
    private static final Runnable QUICK = new Runnable() {
        @Override
        public void run() {
            try {
                step();
            } catch (Throwable e) {
                fail("quick", e);
            }
        }
    };
    private static int quickLeft;

    private static boolean scheduled;
    private static boolean started;

    private static Context context;
    private static KeyguardManager keyguard;
    private static SharedPreferences store;
    private static boolean enabled = true;
    private static boolean probe;
    private static int mode = Contract.DEF_MODE;
    private static int columns = Contract.DEF_COLS;
    private static int rowCount = Contract.DEF_ROWS;
    private static int sizePct = Contract.DEF_SIZE;
    private static int gapDp = Contract.DEF_GAP;
    private static int topDp = Contract.DEF_TOP;
    private static Set<String> targets = new HashSet<>(Contract.DEFAULT_TARGETS);

    private static final List<WeakReference<ViewGroup>> roots = new ArrayList<>();
    private static DockBar bar;

    private static int capacity;
    private static final Set<String> slots = new LinkedHashSet<>();
    private static final Set<String> opened = new HashSet<>();
    private static final Map<String, StatusBarNotification> present = new LinkedHashMap<>();
    private static final IdentityHashMap<View, Integer> hidden = new IdentityHashMap<>();
    private static boolean active;
    private static boolean wasVisible;
    private static View lastClock;
    private static int lastRows;
    private static boolean lastDateFound;
    private static boolean lastButtonFound;
    private static String lastDateDesc = "none";
    private static String lastButtonDesc = "none";
    private static String lastError = "none";
    private static long lastPrefsAt;
    private static long probeAt;

    // Shade expansion signal (ShadeExpansionStateManager hook); panelSeen=false means no hook.
    private static volatile float panelFraction = -1f;
    private static volatile boolean panelExpanded;
    private static volatile boolean panelTracking;
    private static volatile boolean panelSeen;
    private static boolean panelWasOpen;
    private static boolean lastSettled;
    private static boolean lastLockState;

    private static final Pattern TIME_TEXT = Pattern.compile("^\\s*\\d{1,2}[:：]\\d{2}\\s*$");
    private static final Pattern DATE_TEXT = Pattern.compile(
            ".*(\\d{1,2}\\s*月|月\\s*\\d{1,2}|星期|周[一二三四五六日天]|\\d{1,2}/\\d{1,2}"
                    + "|Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec"
                    + "|Mon|Tue|Wed|Thu|Fri|Sat|Sun).*");

    private Dock() {}

    static void log(String message) {
        XposedBridge.log(TAG + " " + message);
    }

    static void trace(String message) {
        XposedBridge.log(TAG + " trace " + message);
    }

    static void fail(String where, Throwable e) {
        lastError = where + ": " + e.getClass().getSimpleName();
        try {
            Log.w(TAG, lastError, e);
        } catch (Throwable ignored) {
            XposedBridge.log(TAG + " " + lastError);
        }
    }

    // ---------------------------------------------------------------- roots and startup

    static void addRoot(final ViewGroup root) {
        if (root == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> addRoot(root));
            return;
        }
        try {
            start(root.getContext());
            boolean known = false;
            for (Iterator<WeakReference<ViewGroup>> it = roots.iterator(); it.hasNext(); ) {
                ViewGroup r = it.next().get();
                if (r == null) it.remove();
                else if (r == root) known = true;
            }
            if (!known) roots.add(new WeakReference<>(root));
            schedule(120);
        } catch (Throwable e) {
            fail("root", e);
        }
    }

    private static void start(Context c) {
        if (started) return;
        started = true;
        context = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        keyguard = context.getSystemService(KeyguardManager.class);
        reloadPrefs();

        IntentFilter screen = new IntentFilter();
        screen.addAction(Intent.ACTION_USER_PRESENT);
        screen.addAction(Intent.ACTION_SCREEN_ON);
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context x, Intent intent) {
                schedule(0);
            }
        }, screen, Context.RECEIVER_NOT_EXPORTED);

        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context x, Intent intent) {
                syncReceiver(this, intent);
            }
        }, new IntentFilter(Contract.ACTION_SYNC), Contract.PERMISSION, MAIN, Context.RECEIVER_EXPORTED);

        log("started " + Contract.VERSION);
    }

    private static void schedule(long delay) {
        if (scheduled) return;
        scheduled = true;
        MAIN.postDelayed(LOOP, delay);
    }

    private static void reloadPrefs() {
        try {
            if (store == null) {
                Context dpc = context.createDeviceProtectedStorageContext();
                store = dpc.getSharedPreferences(Contract.PACKAGE, Context.MODE_PRIVATE);
            }
            enabled = store.getBoolean(Contract.KEY_ENABLED, true);
            Set<String> saved = store.getStringSet(Contract.KEY_TARGETS, Contract.DEFAULT_TARGETS);
            targets = saved == null ? new HashSet<>(Contract.DEFAULT_TARGETS) : new HashSet<>(saved);
            probe = store.getBoolean(Contract.KEY_PROBE, false);
            mode = Contract.clamp(store.getInt(Contract.KEY_MODE, Contract.DEF_MODE),
                    Contract.MODE_OFF, Contract.MODE_HIDE);
            columns = Contract.clamp(store.getInt(Contract.KEY_COLS, Contract.DEF_COLS),
                    Contract.MIN_COLS, Contract.MAX_COLS);
            rowCount = Contract.clamp(store.getInt(Contract.KEY_ROWS, Contract.DEF_ROWS),
                    Contract.MIN_ROWS, Contract.MAX_ROWS);
            sizePct = Contract.clamp(store.getInt(Contract.KEY_SIZE, Contract.DEF_SIZE),
                    Contract.MIN_SIZE, Contract.MAX_SIZE);
            gapDp = Contract.clamp(store.getInt(Contract.KEY_GAP, Contract.DEF_GAP),
                    Contract.MIN_GAP, Contract.MAX_GAP);
            topDp = Contract.clamp(store.getInt(Contract.KEY_TOP, Contract.DEF_TOP),
                    Contract.MIN_TOP, Contract.MAX_TOP);
        } catch (Throwable e) {
            fail("prefs", e);
        }
    }

    private static void syncReceiver(BroadcastReceiver receiver, Intent intent) {
        try {
            boolean on = intent.getBooleanExtra(Contract.KEY_ENABLED, enabled);
            ArrayList<String> list = intent.getStringArrayListExtra(Contract.KEY_TARGETS);
            Set<String> chosen = list == null ? new HashSet<>(targets) : new HashSet<>(list);
            boolean probeOn = intent.getBooleanExtra(Contract.KEY_PROBE, probe);
            int m = Contract.clamp(intent.getIntExtra(Contract.KEY_MODE, mode),
                    Contract.MODE_OFF, Contract.MODE_HIDE);
            int c = Contract.clamp(intent.getIntExtra(Contract.KEY_COLS, columns),
                    Contract.MIN_COLS, Contract.MAX_COLS);
            int rn = Contract.clamp(intent.getIntExtra(Contract.KEY_ROWS, rowCount),
                    Contract.MIN_ROWS, Contract.MAX_ROWS);
            int sz = Contract.clamp(intent.getIntExtra(Contract.KEY_SIZE, sizePct),
                    Contract.MIN_SIZE, Contract.MAX_SIZE);
            int gp = Contract.clamp(intent.getIntExtra(Contract.KEY_GAP, gapDp),
                    Contract.MIN_GAP, Contract.MAX_GAP);
            int tp = Contract.clamp(intent.getIntExtra(Contract.KEY_TOP, topDp),
                    Contract.MIN_TOP, Contract.MAX_TOP);
            enabled = on;
            targets = chosen;
            probe = probeOn;
            mode = m;
            columns = c;
            rowCount = rn;
            sizePct = sz;
            gapDp = gp;
            topDp = tp;
            if (store != null) {
                store.edit()
                        .putBoolean(Contract.KEY_ENABLED, on)
                        .putStringSet(Contract.KEY_TARGETS, new HashSet<>(chosen))
                        .putBoolean(Contract.KEY_PROBE, probeOn)
                        .putInt(Contract.KEY_MODE, m)
                        .putInt(Contract.KEY_COLS, c)
                        .putInt(Contract.KEY_ROWS, rn)
                        .putInt(Contract.KEY_SIZE, sz)
                        .putInt(Contract.KEY_GAP, gp)
                        .putInt(Contract.KEY_TOP, tp)
                        .apply();
            }
            step();
        } catch (Throwable e) {
            fail("sync", e);
        }
        if (!receiver.isOrderedBroadcast()) return;
        try {
            ArrayList<String> keys = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
            for (Map.Entry<String, StatusBarNotification> e : present.entrySet()) {
                keys.add(e.getKey());
                labels.add(label(e.getKey()));
            }
            Bundle reply = new Bundle();
            reply.putString(Contract.REPLY_VERSION, Contract.VERSION);
            reply.putStringArrayList(Contract.REPLY_KEYS, keys);
            reply.putStringArrayList(Contract.REPLY_LABELS, labels);
            reply.putString(Contract.REPLY_STATE, state());
            receiver.setResultExtras(reply);
            receiver.setResultData(state());
        } catch (Throwable e) {
            fail("reply", e);
        }
    }

    private static String state() {
        boolean locked = keyguard != null && keyguard.isKeyguardLocked();
        return "enabled=" + enabled + " mode=" + mode + " active=" + active + " locked=" + locked
                + " capacity=" + capacity + " slots=" + slots.size() + " opened=" + opened.size()
                + " rows=" + lastRows + " cols=" + columns + " grid=" + rowCount
                + " size=" + sizePct + " gap=" + gapDp + " top=" + topDp
                + " clock=" + (lastClock == null ? "none" : "found")
                + " date=" + lastDateFound + " button=" + lastButtonFound
                + " dateView=" + lastDateDesc + " buttonView=" + lastButtonDesc
                + " x=" + (bar == null ? 0 : bar.anchor()) + " room=" + (bar == null ? 0 : bar.room())
                + " geo=" + (bar == null ? "none" : bar.geo()) + " panel=" + panelState()
                + " error=" + lastError;
    }

    // ---------------------------------------------------------------- shade expansion signal

    /**
     * Fed by the optional ShadeExpansionStateManager hook. Drives the dock fade (0..1 with the
     * shade's own expansion) and tells the tick when the panel and header are settled.
     */
    static void onPanelExpansion(float fraction, boolean expanded, boolean tracking) {
        if (Float.isNaN(fraction)) fraction = 0f;
        float f = Math.max(0f, Math.min(1f, fraction));
        panelSeen = true;
        panelFraction = f;
        panelExpanded = expanded;
        panelTracking = tracking;
        boolean open = f > 0.0001f;
        if (!open) {
            if (panelWasOpen) shadeClosed();
            panelWasOpen = false;
            quickLeft = 0;
            MAIN.removeCallbacks(QUICK);
        } else {
            if (!panelWasOpen) {
                // Shade just started to open: tick immediately so the grid is locked and the
                // icons start fading in with the animation instead of popping in afterwards.
                panelWasOpen = true;
                quickLeft = 8;
                MAIN.post(QUICK);
            }
            if (expanded && !tracking && f >= 0.999f) {
                MAIN.post(() -> {
                    try {
                        step();
                    } catch (Throwable e) {
                        fail("settle", e);
                    }
                });
            }
        }
    }

    /** 0..1 fade for the icon row; 1 when the shade signal is unavailable (clock alpha is used). */
    static float panelFade() {
        if (!panelSeen) return 1f;
        return panelFraction < 0f ? 1f : panelFraction;
    }

    static boolean panelSettled() {
        return panelSeen && panelExpanded && !panelTracking && panelFraction >= 0.999f;
    }

    static String panelState() {
        if (!panelSeen) return "none";
        return String.format(Locale.ROOT, "%.3f,exp=%b,trk=%b", panelFraction, panelExpanded,
                panelTracking);
    }

    // ---------------------------------------------------------------- the tick

    private static void step() {
        if (!started) return;
        long now = SystemClock.uptimeMillis();
        if (lastPrefsAt == 0 || now - lastPrefsAt >= 2000) {
            lastPrefsAt = now;
            reloadPrefs();
        }

        List<ViewGroup> live = liveRoots();
        if (live.isEmpty()) {
            clearState();
            return;
        }

        ViewGroup stack = findStack(live);
        List<Row> rows = discoverRows(stack != null ? Collections.singletonList(stack) : live);
        lastRows = rows.size();

        final Set<View> rowSet = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Row r : rows) rowSet.add(r.view);

        Map<View, String> targetOf = classify(rows);

        // Nearest ancestor row inside the row set: gives the summary -> child relation.
        Map<View, View> parentRow = new IdentityHashMap<>();
        for (Row r : rows) {
            ViewParent p = r.view.getParent();
            int guard = 0;
            while (p instanceof View && guard++ < 64 && !rowSet.contains(p)) {
                p = p.getParent();
            }
            if (p instanceof View && p != r.view) parentRow.put(r.view, (View) p);
        }
        final Map<View, List<View>> children = new LinkedHashMap<>();
        for (Row r : rows) {
            View p = parentRow.get(r.view);
            if (p != null) children.computeIfAbsent(p, k -> new ArrayList<>()).add(r.view);
        }

        // Targets currently present, in stack order (top of the list first).
        present.clear();
        for (Row r : rows) {
            Notification n = r.sbn.getNotification();
            if ((n.flags & Rules.GROUP_SUMMARY) != 0 && children.containsKey(r.view)) continue;
            String t = targetOf.get(r.view);
            if (t != null) present.putIfAbsent(t, r.sbn);
        }

        View clock = findClock(live, rows);
        lastClock = clock;
        boolean locked = keyguard != null && keyguard.isKeyguardLocked();
        if (locked) opened.clear();

        float clockAlpha = clock == null ? 0f : chainAlpha(clock, null);
        boolean visible = clock != null && clockAlpha > 0.01f;
        if (wasVisible && !visible) opened.clear();
        wasVisible = visible;

        if (clock != null) {
            View rootView = clock.getRootView();
            if (rootView instanceof ViewGroup) {
                if (bar == null) bar = new DockBar(context);
                bar.attachTo((ViewGroup) rootView);
                bar.setClock(clock);
            }
        }
        if (bar != null) {
            bar.setConfig(columns, rowCount, sizePct, gapDp, topDp);
            bar.setAllowed(enabled && !locked && clock != null);
        }

        capacity = 0;
        // Geometry is locked once the shade and header are settled. Before that (opening / closing
        // / dragging) the previous lock is kept, so the icons never resize during the animation.
        // The panel can report expanded (fraction 1) while the header (clock/date) is still
        // invisible for a frame or two; locking then would measure without a date anchor and
        // produce an oversized grid. Require the clock chain to be fully visible as well.
        boolean settled = visible && clockAlpha >= 0.99f
                && (panelSeen
                ? (panelExpanded && !panelTracking && panelFraction >= 0.999f)
                : true);
        // The header becomes visible a moment before it is fully opaque while the shade opens.
        // Locking on the first visible frames lets the icons fade in together with the animation
        // instead of popping in after the shade has settled.
        boolean observable = visible && clockAlpha >= 0.05f;
        boolean lockState = bar != null && bar.isLocked();
        if (settled != lastSettled || lockState != lastLockState) {
            lastSettled = settled;
            lastLockState = lockState;
            trace("settled=" + settled + " locked=" + lockState + " visible=" + visible
                    + " clockAlpha=" + clockAlpha + " panel=" + panelState() + " cap=" + capacity);
        }
        if (bar != null && clock != null && !locked) {
            View dateAnchor = findDateAnchor(live, clock);
            View rightButton = findRightButton(live, clock);
            lastDateFound = dateAnchor != null;
            lastButtonFound = rightButton != null;
            lastDateDesc = describeAt(dateAnchor);
            lastButtonDesc = describeAt(rightButton);
            bar.setAnchors(dateAnchor, rightButton);
            bar.measureNow(dateAnchor, rightButton, observable, settled);
            capacity = bar.capacity();
        } else {
            lastDateFound = false;
            lastButtonFound = false;
            lastDateDesc = "none";
            lastButtonDesc = "none";
        }

        boolean iconsOn = enabled && !locked && mode != Contract.MODE_OFF;
        int cap = capacity > 0 ? capacity : columns * rowCount;
        active = iconsOn && visible;

        slots.clear();
        if (iconsOn) {
            for (Map.Entry<String, StatusBarNotification> e : present.entrySet()) {
                String t = e.getKey();
                if (!targets.contains(t)) continue;
                if (slots.size() >= cap) break;
                slots.add(t);
            }
            opened.retainAll(slots);
        } else {
            opened.clear();
        }

        List<DockBar.Item> items = new ArrayList<>();
        if (iconsOn) {
            for (String t : slots) {
                StatusBarNotification s = present.get(t);
                if (s != null) items.add(new DockBar.Item(t, s, opened.contains(t)));
            }
        }
        if (bar != null) bar.show(items);

        // Hidden whenever the feature is on, not only while the shade is visible: the rows are
        // already GONE before the shade opens, so they can never flash on screen.
        boolean hideOn = enabled && !locked && mode == Contract.MODE_HIDE;
        Set<View> desired = Collections.newSetFromMap(new IdentityHashMap<>());
        if (hideOn) {
            if (stack != null) {
                computeStackHidden(stack, rowSet, parentRow, children, targetOf, desired);
            } else {
                for (Row r : rows) {
                    if (eligible(r.view, targetOf)) desired.add(r.view);
                }
            }
        }
        applyHidden(desired);

        if (probe && now - probeAt >= 5000) {
            probeAt = now;
            probeLog(live, stack, rows, clock, targetOf, parentRow, children);
        }
        // While the shade is opening but the grid is not locked yet, keep ticking quickly so the
        // geometry gets locked and the fade starts right at the first frames of the animation.
        if (!(bar != null && bar.isLocked()) && quickLeft > 0 && !locked && clock != null) {
            quickLeft--;
            MAIN.removeCallbacks(QUICK);
            MAIN.postDelayed(QUICK, 120);
        }
    }

    private static boolean eligible(View v, Map<View, String> targetOf) {
        String t = targetOf.get(v);
        return t != null && targets.contains(t) && slots.contains(t) && !opened.contains(t);
    }

    /**
     * Decides which views of the notification stack must be GONE this tick.
     *
     * <ul>
     *   <li>single rows are hidden on their own,</li>
     *   <li>a group whose children are all tucked is hidden as a whole (the summary and the
     *       child container go away together, so nothing is left behind),</li>
     *   <li>in a mixed group only the tucked children are hidden,</li>
     *   <li>a section header is hidden when nothing visible is left below it.</li>
     * </ul>
     */
    private static void computeStackHidden(ViewGroup stack, Set<View> rowSet,
                                           Map<View, View> parentRow, Map<View, List<View>> children,
                                           Map<View, String> targetOf, Set<View> desired) {
        int n = stack.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = stack.getChildAt(i);
            if (c == bar || !rowSet.contains(c) || parentRow.get(c) != null) continue;
            List<View> kids = children.get(c);
            if (kids != null && !kids.isEmpty()) {
                boolean all = true;
                for (View k : kids) {
                    if (!eligible(k, targetOf)) {
                        all = false;
                        break;
                    }
                }
                if (all) {
                    desired.add(c);
                    continue;
                }
                for (View k : kids) {
                    if (eligible(k, targetOf)) desired.add(k);
                }
            } else if (eligible(c, targetOf)) {
                desired.add(c);
            }
        }
        for (int i = 0; i < n; i++) {
            View c = stack.getChildAt(i);
            if (c == bar || !isSectionHeader(c)) continue;
            boolean anyVisible = false;
            for (int j = i + 1; j < n; j++) {
                View d = stack.getChildAt(j);
                if (isSectionHeader(d)) break;
                if (rowSet.contains(d) && parentRow.get(d) == null
                        && !desired.contains(d) && d.getVisibility() != View.GONE) {
                    anyVisible = true;
                    break;
                }
            }
            if (!anyVisible) desired.add(c);
        }
    }

    private static boolean isSectionHeader(View v) {
        String cn = v.getClass().getName();
        if (cn.contains("SectionHeader")) return true;
        String idn = idName(v);
        return idn != null && idn.toLowerCase(Locale.ROOT).contains("section_header");
    }

    private static void applyHidden(Set<View> desired) {
        for (View v : desired) hideRow(v);
        for (View v : new ArrayList<>(hidden.keySet())) {
            if (!desired.contains(v)) restoreRow(v);
        }
    }

    private static void clearState() {
        restoreAll();
        opened.clear();
        slots.clear();
        present.clear();
        lastClock = null;
        lastRows = 0;
        capacity = 0;
        lastDateFound = false;
        lastButtonFound = false;
        lastDateDesc = "none";
        lastButtonDesc = "none";
        active = false;
        wasVisible = false;
        if (bar != null) {
            bar.setAllowed(false);
            bar.show(Collections.emptyList());
        }
    }

    private static List<ViewGroup> liveRoots() {
        List<ViewGroup> live = new ArrayList<>();
        for (Iterator<WeakReference<ViewGroup>> it = roots.iterator(); it.hasNext(); ) {
            ViewGroup r = it.next().get();
            if (r == null || !r.isAttachedToWindow()) it.remove();
            else live.add(r);
        }
        // Drop roots already contained in another live root so rows are not discovered twice.
        List<ViewGroup> out = new ArrayList<>();
        for (ViewGroup r : live) {
            boolean nested = false;
            for (ViewGroup other : live) {
                if (other != r && isAncestor(other, r)) {
                    nested = true;
                    break;
                }
            }
            if (!nested) out.add(r);
        }
        return out;
    }

    private static boolean isAncestor(View ancestor, View descendant) {
        ViewParent p = descendant.getParent();
        int guard = 0;
        while (p instanceof View && guard++ < 64) {
            if (p == ancestor) return true;
            p = p.getParent();
        }
        return false;
    }

    // ---------------------------------------------------------------- discovery

    private static final class Row {
        final View view;
        final StatusBarNotification sbn;

        Row(View view, StatusBarNotification sbn) {
            this.view = view;
            this.sbn = sbn;
        }
    }

    private static List<Row> discoverRows(List<ViewGroup> live) {
        final List<Row> out = new ArrayList<>();
        final Set<View> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ViewGroup root : live) {
            walk(root, 0, v -> {
                if (v == bar || seen.contains(v)) return;
                if (!looksLikeRow(v)) return;
                SbnAccessor accessor = SbnAccessor.of(v.getClass());
                if (accessor == null) return;
                StatusBarNotification sbn = accessor.read(v);
                if (sbn == null || !v.isAttachedToWindow()) return;
                seen.add(v);
                out.add(new Row(v, sbn));
            });
        }
        return out;
    }

    /** Only real rows: the NotificationContentView children also carry the SBN and must be left alone. */
    private static boolean looksLikeRow(View v) {
        String cn = v.getClass().getName();
        if (cn.contains("NotificationContentView") || cn.contains("MediaContainerView")) return false;
        if (cn.contains("NotificationRow")) return true;
        return "expandableNotificationRow".equals(idName(v));
    }

    private static Map<View, String> classify(List<Row> rows) {
        Map<View, String> out = new IdentityHashMap<>();
        for (Row r : rows) {
            Notification n = r.sbn.getNotification();
            String t = Rules.target(r.sbn.getPackageName(), r.sbn.getId(), n.getChannelId(),
                    n.flags, false, mustStay(n));
            out.put(r.view, t);
        }
        return out;
    }

    private static boolean mustStay(Notification n) {
        if (n == null) return true;
        if (n.fullScreenIntent != null) return true;
        if (Notification.CATEGORY_CALL.equals(n.category)) return true;
        return n.extras != null && n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION);
    }

    // ---------------------------------------------------------------- clock

    private static View findClock(List<ViewGroup> live, List<Row> rows) {
        final Set<View> rowViews = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Row r : rows) rowViews.add(r.view);

        final View[] best = {null};
        final float[] bestScore = {0f};

        for (ViewGroup root : live) {
            final float density = root.getResources().getDisplayMetrics().density;
            final View rootRef = root;
            walk(root, 0, v -> {
                if (v == bar || v == rootRef) return;
                if (!v.isAttachedToWindow()) return;
                if (insideRow(v, rowViews)) return;

                boolean textClock = false;
                float base = 0f;
                if (v instanceof TextView) {
                    CharSequence text = ((TextView) v).getText();
                    float textSize = ((TextView) v).getTextSize();
                    if (text != null && textSize >= 20 * density && TIME_TEXT.matcher(text).matches()) {
                        textClock = true;
                        base = textSize;
                    }
                }
                if (!textClock) {
                    if (v instanceof ViewGroup) return;
                    String idn = idName(v);
                    String cn = v.getClass().getName().toLowerCase(Locale.ROOT);
                    boolean named = (idn != null && idn.toLowerCase(Locale.ROOT).contains("clock"))
                            || cn.contains("clock");
                    if (!named) return;
                    if (v.getWidth() < dp(density, 28) || v.getHeight() < dp(density, 28)) return;
                    base = Math.min(v.getWidth(), v.getHeight()) * 0.9f;
                }
                if (v.getWidth() < dp(density, 16) || v.getHeight() < dp(density, 16)) return;

                float alpha = chainAlpha(v, null);
                if (alpha <= 0.02f) return;
                float score = base * alpha;
                if (score > bestScore[0]) {
                    bestScore[0] = score;
                    best[0] = v;
                }
            });
        }
        return best[0];
    }

    private static boolean insideRow(View v, Set<View> rowViews) {
        View x = v;
        for (int i = 0; i < 8 && x != null; i++) {
            if (rowViews.contains(x)) return true;
            ViewParent p = x.getParent();
            x = p instanceof View ? (View) p : null;
        }
        return false;
    }

    static String idName(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return null;
        try {
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable e) {
            return null;
        }
    }

    static float chainAlpha(View v, View stop) {
        float alpha = 1f;
        View x = v;
        while (x != null) {
            if (x.getVisibility() != View.VISIBLE) return 0f;
            alpha *= x.getAlpha();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) alpha *= x.getTransitionAlpha();
            if (x == stop) break;
            ViewParent p = x.getParent();
            if (!(p instanceof View)) break;
            x = (View) p;
        }
        return alpha;
    }

    // ---------------------------------------------------------------- header anchors

    /**
     * The right-most visible text beside the clock (the date / weekday block). The dock starts
     * right after it, so the clock's own width never matters on OriginOS 7.
     */
    private static View findDateAnchor(List<ViewGroup> live, View clock) {
        if (clock == null) return null;
        final float density = clock.getResources().getDisplayMetrics().density;
        final int[] cl = new int[2];
        clock.getLocationInWindow(cl);
        float[] cs = scaleOf(clock, null);
        final int top = cl[1] - Math.round(dp(density, 10));
        final int bottom = cl[1] + Math.round(clock.getHeight() * cs[1] + dp(density, 10));
        final int screenW = clock.getRootView().getWidth();
        final View[] best = {null};
        final View[] weak = {null};
        final int[] bestRight = {Integer.MIN_VALUE};
        final int[] weakRight = {Integer.MIN_VALUE};
        for (ViewGroup root : live) {
            final View rootRef = root;
            walk(root, 0, v -> {
                if (v == bar || !(v instanceof TextView) || !v.isAttachedToWindow()) return;
                if (v.getWidth() <= 0 || v.getHeight() <= 0) return;
                TextView t = (TextView) v;
                CharSequence text = t.getText();
                if (text == null || text.length() == 0) return;
                if (TIME_TEXT.matcher(text).matches()) return;
                String idn = idName(v);
                if (idn != null && idn.toLowerCase(Locale.ROOT).contains("clock")) return;
                float alpha = chainAlpha(v, rootRef);
                if (alpha <= 0.5f) return;
                int[] loc = new int[2];
                v.getLocationInWindow(loc);
                if (loc[1] < top || loc[1] > bottom) return;
                if (loc[0] >= screenW * 0.72f) return;   // right-hand header buttons are not the date
                float[] s = scaleOf(v, rootRef);
                int right = loc[0] + Math.round(v.getWidth() * s[0]);
                boolean strong = DATE_TEXT.matcher(text).matches();
                if (strong && right > bestRight[0]) {
                    bestRight[0] = right;
                    best[0] = v;
                } else if (!strong && right > weakRight[0]) {
                    weakRight[0] = right;
                    weak[0] = v;
                }
            });
        }
        return best[0] != null ? best[0] : weak[0];
    }

    /**
     * The header button on the right of the clock row. Any visible view in the clock's band that
     * sits in the right quarter of the screen and is small enough not to be a container qualifies;
     * the left-most candidate is used so the dock never reaches under it.
     */
    private static View findRightButton(List<ViewGroup> live, View clock) {
        if (clock == null) return null;
        final float density = clock.getResources().getDisplayMetrics().density;
        final int[] cl = new int[2];
        clock.getLocationInWindow(cl);
        float[] cs = scaleOf(clock, null);
        final int top = cl[1] - Math.round(dp(density, 12));
        final int bottom = cl[1] + Math.round(clock.getHeight() * cs[1] + dp(density, 12));
        final int screenW = clock.getRootView().getWidth();
        final float minSide = dp(density, 16);
        final float maxSide = dp(density, 80);
        final View[] best = {null};
        final int[] bestLeft = {Integer.MAX_VALUE};
        for (ViewGroup root : live) {
            final View rootRef = root;
            walk(root, 0, v -> {
                if (v == bar || v == clock || v == rootRef || !v.isAttachedToWindow()) return;
                if (v.getParent() == null) return;
                if (v.getWidth() < minSide || v.getWidth() > maxSide) return;
                if (v.getHeight() < minSide || v.getHeight() > maxSide) return;
                float alpha = chainAlpha(v, rootRef);
                if (alpha <= 0.5f) return;
                int[] loc = new int[2];
                v.getLocationInWindow(loc);
                if (loc[1] < top || loc[1] > bottom) return;
                if (loc[0] < screenW * 0.72f || loc[0] + v.getWidth() < screenW * 0.85f) return;
                if (loc[0] < bestLeft[0]) {
                    bestLeft[0] = loc[0];
                    best[0] = v;
                }
            });
        }
        return best[0];
    }

    private static String describeAt(View v) {
        if (v == null) return "none";
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        String idn = idName(v);
        String name = idn != null ? idn : v.getClass().getSimpleName();
        CharSequence text = v instanceof TextView ? ((TextView) v).getText() : null;
        String t = "";
        if (text != null && text.length() > 0) {
            t = " ref=" + text.subSequence(0, Math.min(12, text.length()));
        }
        return name + "@" + loc[0] + "," + loc[1] + " " + v.getWidth() + "x" + v.getHeight()
                + t;
    }

    private static float[] scaleOf(View v, View stop) {
        float sx = 1f, sy = 1f;
        View x = v;
        int guard = 0;
        while (x != null && x != stop && guard++ < 64) {
            sx *= x.getScaleX();
            sy *= x.getScaleY();
            ViewParent p = x.getParent();
            x = p instanceof View ? (View) p : null;
        }
        return new float[]{sx, sy};
    }

    // ---------------------------------------------------------------- hiding rows

    private static void hideRow(View v) {
        if (!v.isAttachedToWindow()) return;
        if (!hidden.containsKey(v)) hidden.put(v, v.getVisibility());
        if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
    }

    private static void restoreRow(View v) {
        Integer old = hidden.remove(v);
        if (old != null && v.getVisibility() == View.GONE) v.setVisibility(old);
    }

    private static void restoreAll() {
        for (View v : new ArrayList<>(hidden.keySet())) restoreRow(v);
    }

    static void reassertHidden() {
        if (hidden.isEmpty()) return;
        for (View v : hidden.keySet()) {
            if (v.isAttachedToWindow() && v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
        }
    }

    // ---------------------------------------------------------------- actions

    static void toggle(String target) {
        if (!opened.remove(target)) opened.add(target);
        MAIN.post(() -> {
            try {
                step();
            } catch (Throwable e) {
                fail("toggle", e);
            }
        });
    }

    /** Called by the optional shade hook; the clock's disappearance is the fallback signal. */
    static void shadeClosed() {
        if (opened.isEmpty()) return;
        MAIN.post(() -> {
            try {
                opened.clear();
                step();
            } catch (Throwable e) {
                fail("shade", e);
            }
        });
    }

    static String label(String target) {
        String special = Contract.specialLabel(target);
        if (special != null) return special;
        try {
            PackageManager pm = context.getPackageManager();
            return pm.getApplicationInfo(target, 0).loadLabel(pm).toString();
        } catch (Throwable e) {
            return target;
        }
    }

    static Drawable appIcon(String target) {
        if (context == null) return null;
        if (Contract.USB.equals(target)) return null;
        try {
            if (Contract.LSPOSED.equals(target)) {
                return context.getPackageManager().getApplicationIcon(Contract.LSPOSED_MANAGER);
            }
            return context.getPackageManager().getApplicationIcon(target);
        } catch (Throwable e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- traversal and probe

    private static float dp(float density, float value) {
        return value * density;
    }

    private static void walk(View v, int depth, Consumer<View> visit) {
        if (depth > 48) return;
        visit.accept(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) walk(g.getChildAt(i), depth + 1, visit);
        }
    }

    private static String describe(View v) {
        if (v == null) return "none";
        return v.getClass().getName() + " id=" + idName(v) + " " + v.getWidth() + "x" + v.getHeight();
    }

    private static String at(View v) {
        if (v == null) return "none";
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        return loc[0] + "," + loc[1];
    }

    /** The notification list container: id notification_stack_scroller, found structurally otherwise. */
    private static ViewGroup findStack(List<ViewGroup> live) {
        final ViewGroup[] found = {null};
        final ViewGroup[] byClass = {null};
        for (ViewGroup root : live) {
            walk(root, 0, v -> {
                if (found[0] != null || !(v instanceof ViewGroup)) return;
                String idn = idName(v);
                if ("notification_stack_scroller".equals(idn)) found[0] = (ViewGroup) v;
                else if (byClass[0] == null && v.getClass().getName().contains("NotificationStackScrollLayout")) {
                    byClass[0] = (ViewGroup) v;
                }
            });
        }
        return found[0] != null ? found[0] : byClass[0];
    }

    private static int rowCountUnder(View v, List<Row> rows) {
        int n = 0;
        for (Row r : rows) {
            if (r.view == v || isAncestor(v, r.view)) n++;
        }
        return n;
    }

    private static void probeLog(List<ViewGroup> live, ViewGroup stack, List<Row> rows, View clock,
                                 Map<View, String> targetOf, Map<View, View> parentRow,
                                 Map<View, List<View>> children) {
        log("probe roots=" + live.size() + " rows=" + rows.size() + " clock=" + describe(clock)
                + " alpha=" + String.format(Locale.ROOT, "%.2f", clock == null ? 0f : chainAlpha(clock, null))
                + " mode=" + mode + " cap=" + capacity + " active=" + active + " slots=" + slots.size()
                + " opened=" + opened.size() + " hidden=" + hidden.size()
                + " dateAnchor=" + lastDateFound + " button=" + lastButtonFound
                + " dateView=" + lastDateDesc + " buttonView=" + lastButtonDesc
                + " x=" + (bar == null ? 0 : bar.anchor()) + " room=" + (bar == null ? 0 : bar.room())
                + " geo=" + (bar == null ? "none" : bar.geo())
                + " panel=" + panelState()
                + " err=" + lastError);
        log("probe stack " + describe(stack) + (stack != null ? " kids=" + stack.getChildCount() : ""));
        if (stack != null) {
            for (int i = 0; i < Math.min(stack.getChildCount(), 14); i++) {
                View c = stack.getChildAt(i);
                log("probe top" + i + " " + c.getClass().getName() + " id=" + idName(c)
                        + " " + c.getWidth() + "x" + c.getHeight()
                        + " at=" + at(c) + " vis=" + c.getVisibility()
                        + " rows=" + rowCountUnder(c, rows) + " hid=" + hidden.containsKey(c));
            }
        }
        int budget = 30;
        for (Row r : rows) {
            if (budget-- <= 0) break;
            View p = r.view.getParent() instanceof View ? (View) r.view.getParent() : null;
            log("probe r " + r.view.getClass().getName() + " id=" + idName(r.view)
                    + " " + r.view.getWidth() + "x" + r.view.getHeight()
                    + " at=" + at(r.view) + " vis=" + r.view.getVisibility()
                    + " flag=" + Integer.toHexString(r.sbn.getNotification().flags)
                    + " idn=" + r.sbn.getId() + " ch=" + r.sbn.getNotification().getChannelId()
                    + " pkg=" + r.sbn.getPackageName() + " tgt=" + targetOf.get(r.view)
                    + " parent=" + (p == null ? "none" : p.getClass().getSimpleName())
                    + " pkids=" + (children.get(r.view) == null ? 0 : children.get(r.view).size()));
        }
    }
}
