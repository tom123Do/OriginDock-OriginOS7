package io.github.tom123do.origindock;

import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.ArrayList;
import java.util.List;

/**
 * The icon row that sits beside the clock in the notification shade header. It lives in the same
 * window as the header and never creates a window of its own.
 *
 * <p>Geometry is <b>locked</b>: the first time the shade is fully open and the header has stopped
 * moving, the grid (size, gap, x, top) is measured once from laid-out positions and frozen. Every
 * later opening reuses that frozen geometry, so the icons never grow or shrink while the shade
 * animates. The bar then only rides the header's translation and fades with the shade's own
 * expansion fraction.</p>
 */
final class DockBar extends FrameLayout {

    static final class Item {
        final String target;
        final StatusBarNotification sbn;
        final boolean opened;

        Item(String target, StatusBarNotification sbn, boolean opened) {
            this.target = target;
            this.sbn = sbn;
            this.opened = opened;
        }
    }

    private final List<Item> items = new ArrayList<>();
    private int cols = Contract.DEF_COLS;
    private int rows = Contract.DEF_ROWS;
    private int sizePct = Contract.DEF_SIZE;
    private int gapDp = Contract.DEF_GAP;
    private int topDp = Contract.DEF_TOP;
    private int gridCols = Contract.DEF_COLS;
    private int gridRows = Contract.DEF_ROWS;
    private int size;
    private int gap;
    private int myWidth;
    private int myHeight;
    private int capacity;
    private boolean allowed;
    private boolean layoutDirty;
    private boolean listening;
    private View clock;
    private View dateAnchor;
    private View rightButton;

    // Fade driven by the shade opening/closing animation (not by the polled state, which is too
    // coarse): the icons fade in from the first visible frame and fully fade out after closing.
    private static final long FADE_IN_MS = 260;
    private static final long FADE_OUT_MS = 140;
    private boolean fadingIn;
    private long fadeStart;
    private long fadeLast;
    private float fade;

    // ---------------------------------------------------------------- locked geometry

    private boolean locked;
    private int lockCols = -1;
    private int lockRows = -1;
    private int lockSizePct = -1;
    private int lockGapDp = -1;
    private int lockTopDp = -1;
    private int lockGridCols;
    private int lockGridRows;
    private int lockSize;
    private int lockGap;
    private int lockCap;
    private float lockX;
    private float lockTop;
    private int lockBlockH;
    private int lockClockX;
    private int lockClockY;
    private int lockDateH;
    private int lockDateRight;
    private int lockDateY;
    private int lockScreenW;
    private int lockScreenH;
    private float lockDensity;
    private View lockClock;
    private View lockDate;
    private View lockButton;

    // Candidate seen on the previous settled tick (two identical samples are required to lock).
    private int candSize = -1;
    private int candGap = -1;
    private int candCols = -1;
    private int candRows = -1;
    private int candX = -1;
    private int candDateH = -1;
    private int candDateRight = -1;

    // Last measured room (layout positions, transforms ignored).
    private float anchorX;
    private float room;
    private int clockLayoutX;
    private int clockLayoutY;
    private int dateLayoutX;
    private int dateLayoutY;
    private int dateLayoutH;
    private int dateLayoutRight;
    private int screenW;

    private final ViewTreeObserver.OnPreDrawListener preDraw = new ViewTreeObserver.OnPreDrawListener() {
        @Override
        public boolean onPreDraw() {
            follow();
            Dock.reassertHidden();
            return true;
        }
    };

    DockBar(Context context) {
        super(context);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setVisibility(GONE);
    }

    // ---------------------------------------------------------------- wiring

    void setClock(View view) {
        if (clock == view) return;
        clock = view;
        if (locked && lockClock != view) unlock();
    }

    void setAnchors(View date, View button) {
        if (dateAnchor != date || rightButton != button) {
            dateAnchor = date;
            rightButton = button;
            layoutDirty = true;
        }
    }

    void setConfig(int columns, int rowCount, int sizePercent, int gapDips, int topDips) {
        if (cols != columns || rows != rowCount || sizePct != sizePercent
                || gapDp != gapDips || topDp != topDips) {
            cols = columns;
            rows = rowCount;
            sizePct = sizePercent;
            gapDp = gapDips;
            topDp = topDips;
            unlock();
            layoutDirty = true;
        }
    }

    void setAllowed(boolean value) {
        if (allowed != value) {
            allowed = value;
            if (!value) setVisibility(GONE);
        }
    }

    void attachTo(ViewGroup root) {
        if (root == null) return;
        if (getParent() == root) {
            if (root.getChildAt(root.getChildCount() - 1) != this) bringToFront();
            return;
        }
        ViewParent old = getParent();
        if (old instanceof ViewGroup) ((ViewGroup) old).removeView(this);
        ViewGroup.LayoutParams lp = root instanceof FrameLayout
                ? new FrameLayout.LayoutParams(Math.max(1, myWidth), Math.max(1, myHeight))
                : new ViewGroup.LayoutParams(Math.max(1, myWidth), Math.max(1, myHeight));
        root.addView(this, lp);
        bringToFront();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!listening) {
            getViewTreeObserver().addOnPreDrawListener(preDraw);
            listening = true;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (listening) {
            ViewTreeObserver vto = getViewTreeObserver();
            if (vto.isAlive()) vto.removeOnPreDrawListener(preDraw);
            listening = false;
        }
        super.onDetachedFromWindow();
    }

    // ---------------------------------------------------------------- measurement

    int capacity() {
        return capacity;
    }

    float anchor() {
        return locked ? lockX : anchorX;
    }

    float room() {
        return room;
    }

    boolean isLocked() {
        return locked;
    }

    String geo() {
        if (!locked) return "unlocked";
        return "locked size=" + lockSize + " gap=" + lockGap + " grid=" + lockGridCols + "x"
                + lockGridRows + " cap=" + lockCap + " x=" + Math.round(lockX)
                + " top=" + Math.round(lockTop) + " blockH=" + lockBlockH
                + " dateH=" + lockDateH + " dateR=" + lockDateRight;
    }

    /**
     * Called from the Dock tick. Layout positions ignore the shade animation's scale/translation,
     * so as soon as the header is visible ({@code observable}) the grid geometry is already the
     * final one: two equal samples freeze it and the icons fade in with the opening animation.
     * While the header is still invisible or hidden, an unlocked bar does not lock at all.
     */
    void measureNow(View date, View button, boolean observable, boolean settled) {
        boolean anchorChanged = dateAnchor != date || rightButton != button;
        dateAnchor = date;
        rightButton = button;
        if (anchorChanged) layoutDirty = true;
        computeRoom();
        invalidateLock();

        int[] g = null;
        if (clock != null && room > 0f && dateAnchor != null) {
            g = Rules.dock(Math.round(room), Math.round(tall()), density(), cols, rows,
                    sizePct, gapDp);
        }
        if (observable && g != null && dateAnchor != null && dateAnchor.getWidth() > 0) {
            if (locked) {
                if (settled) {
                    // The horizontal anchor is frozen: the date's left edge moves a few pixels as
                    // the clock digits change width, and icons must not chase it every minute.
                    boolean same = g[0] == lockSize && g[1] == lockGap && g[2] == lockGridCols
                            && g[3] == lockGridRows && dateLayoutH == lockDateH;
                    if (!same) lock(g);
                }
            } else {
                // First visible frame of the opening animation: layout is already final, lock now
                // so the icons fade in together with the shade instead of popping in afterwards.
                lock(g);
            }
        }
        capacity = locked ? lockCap : 0;
    }

    private boolean sameCandidate(int[] g) {
        return candSize == g[0] && candGap == g[1] && candCols == g[2] && candRows == g[3]
                && candX == Math.round(anchorX) && candDateH == dateLayoutH
                && candDateRight == dateLayoutRight;
    }

    private void saveCandidate(int[] g) {
        candSize = g[0];
        candGap = g[1];
        candCols = g[2];
        candRows = g[3];
        candX = Math.round(anchorX);
        candDateH = dateLayoutH;
        candDateRight = dateLayoutRight;
    }

    private void lock(int[] g) {
        lockCols = cols;
        lockRows = rows;
        lockSizePct = sizePct;
        lockGapDp = gapDp;
        lockTopDp = topDp;
        lockGridCols = g[2];
        lockGridRows = g[3];
        lockSize = g[0];
        lockGap = g[1];
        lockCap = g[2] * g[3];
        lockX = anchorX;
        lockBlockH = rows * lockSize + (rows - 1) * lockGap;
        float density = density();
        // Top-aligned with the date block (whose top sits on the clock's text top).
        lockTop = dateLayoutY + topDp * density;
        lockClockX = clockLayoutX;
        lockClockY = clockLayoutY;
        lockDateH = dateLayoutH;
        lockDateRight = dateLayoutRight;
        lockDateY = dateLayoutY;
        Dock.trace("lock size=" + lockSize + " gap=" + lockGap + " grid=" + lockGridCols + "x"
                + lockGridRows + " x=" + Math.round(lockX) + " top=" + Math.round(lockTop)
                + " dateH=" + lockDateH + " dateR=" + lockDateRight + " dateY=" + lockDateY
                + " room=" + Math.round(room) + " clock=" + clock.getWidth() + "x"
                + clock.getHeight());
        lockDateY = dateLayoutY;
        lockScreenW = screenW;
        lockScreenH = getResources().getDisplayMetrics().heightPixels;
        lockDensity = density;
        lockClock = clock;
        lockDate = dateAnchor;
        lockButton = rightButton;
        locked = true;
        capacity = lockCap;
        candSize = -1;
        if (size != lockSize || gap != lockGap || gridCols != lockGridCols
                || gridRows != lockGridRows) {
            size = lockSize;
            gap = lockGap;
            gridCols = lockGridCols;
            gridRows = lockGridRows;
            layoutDirty = true;
        }
    }

    private void unlock() {
        Dock.trace("unlock was size=" + lockSize + " x=" + Math.round(lockX) + " top="
                + Math.round(lockTop) + " dateH=" + lockDateH + " dateR=" + lockDateRight
                + " room=" + Math.round(room) + " dateLayoutY=" + dateLayoutY
                + " clock=" + (clock == null ? "null" : clock.getWidth() + "x" + clock.getHeight()));
        locked = false;
        capacity = 0;
        candSize = -1;
        size = 0;
        layoutDirty = true;
    }

    private void invalidateLock() {
        if (!locked) return;
        Resources res = getResources();
        boolean bad = lockCols != cols || lockRows != rows || lockSizePct != sizePct
                || lockGapDp != gapDp || lockTopDp != topDp
                || lockClock != clock || lockDate != dateAnchor || lockButton != rightButton
                || lockClockX != clockLayoutX || lockClockY != clockLayoutY
                || lockDateY != dateLayoutY || lockDateH != dateLayoutH
                || res == null || lockDensity != res.getDisplayMetrics().density
                || lockScreenW != screenW
                || lockScreenH != res.getDisplayMetrics().heightPixels
                || (lockClock != null && (!lockClock.isAttachedToWindow()
                || lockClock.getRootView() != clock.getRootView()));
        if (bad) unlock();
    }

    private float density() {
        Resources r = getResources();
        return r == null ? 3f : r.getDisplayMetrics().density;
    }

    /** Height of the header block the grid is aligned to: the two-line date block. */
    private float tall() {
        if (dateLayoutH > 0) return dateLayoutH;
        if (clock == null) return 0f;
        return Math.round(clock.getHeight() * 0.62f);
    }

    /**
     * Window position of a view from its laid-out bounds only: left/top of every ancestor is
     * summed, scroll offsets are removed, and translation/scale/alpha are ignored. During the
     * shade's open animation the header is scaled and translated; measuring the grid with this
     * helper yields the settled geometry, so the icon size never changes mid-animation.
     */
    private static void layoutPos(View v, int[] out) {
        float x = 0f;
        float y = 0f;
        View cur = v;
        int guard = 0;
        while (cur != null && guard++ < 64) {
            x += cur.getLeft();
            y += cur.getTop();
            ViewParent p = cur.getParent();
            if (!(p instanceof View)) break;
            View parent = (View) p;
            x -= parent.getScrollX();
            y -= parent.getScrollY();
            cur = parent;
        }
        out[0] = Math.round(x);
        out[1] = Math.round(y);
    }

    private void computeRoom() {
        if (clock == null) {
            anchorX = 0f;
            room = 0f;
            clockLayoutX = 0;
            clockLayoutY = 0;
            dateLayoutX = 0;
            dateLayoutY = 0;
            dateLayoutH = 0;
            dateLayoutRight = 0;
            screenW = 0;
            return;
        }
        float density = density();
        int[] c = new int[2];
        layoutPos(clock, c);
        clockLayoutX = c[0];
        clockLayoutY = c[1];
        float left = c[0] + clock.getWidth() + 8f * density;
        dateLayoutX = 0;
        dateLayoutY = c[1];
        dateLayoutH = 0;
        dateLayoutRight = 0;
        if (dateAnchor != null && dateAnchor.isAttachedToWindow()
                && dateAnchor.getWidth() > 0 && dateAnchor.getHeight() > 0) {
            int[] d = new int[2];
            layoutPos(dateAnchor, d);
            dateLayoutX = d[0];
            dateLayoutY = d[1];
            dateLayoutH = dateAnchor.getHeight();
            dateLayoutRight = d[0] + dateAnchor.getWidth();
            left = Math.max(left, dateLayoutRight + 5f * density);
        }
        View root = clock.getRootView();
        int width = root == null ? 0 : root.getWidth();
        if (width <= 0) width = getResources().getDisplayMetrics().widthPixels;
        screenW = width;
        float right = width - 64f * density;
        if (rightButton != null && rightButton.isAttachedToWindow()
                && rightButton.getWidth() > 0 && rightButton.getHeight() > 0) {
            int[] b = new int[2];
            layoutPos(rightButton, b);
            right = Math.min(right, b[0]);
        }
        anchorX = left;
        room = Math.max(0f, right - left);
    }

    private float chainAlpha(View v) {
        float alpha = 1f;
        View x = v;
        int guard = 0;
        while (x != null && guard++ < 64) {
            if (x.getVisibility() != VISIBLE) return 0f;
            alpha *= x.getAlpha();
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                alpha *= x.getTransitionAlpha();
            }
            ViewParent p = x.getParent();
            x = p instanceof View ? (View) p : null;
        }
        return alpha;
    }

    // ---------------------------------------------------------------- items

    void show(List<Item> next) {
        if (next.size() != items.size()) {
            rebuild(next);
            return;
        }
        boolean same = true;
        boolean sameState = true;
        for (int i = 0; i < next.size(); i++) {
            Item a = next.get(i);
            Item b = items.get(i);
            if (!a.target.equals(b.target)) {
                same = false;
                break;
            }
            if (a.opened != b.opened) sameState = false;
        }
        if (!same || layoutDirty) {
            rebuild(next);
            return;
        }
        if (!sameState) {
            for (int i = 0; i < items.size(); i++) {
                Item it = next.get(i);
                View child = getChildAt(i);
                if (child != null) {
                    child.setAlpha(it.opened ? 0.45f : 1f);
                    child.setContentDescription(Dock.label(it.target)
                            + (it.opened ? "，已展开" : "，已收起"));
                    child.setOnClickListener(v -> {
                        v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                        Dock.toggle(it.target);
                    });
                }
            }
            items.clear();
            items.addAll(next);
        }
    }

    private String sig(List<Item> list) {
        StringBuilder sb = new StringBuilder();
        for (Item it : list) sb.append(it.target).append(it.opened ? '1' : '0').append('|');
        return sb.toString();
    }

    private void rebuild(List<Item> next) {
        items.clear();
        items.addAll(next);
        layoutDirty = false;
        removeAllViews();
        if (!locked || size <= 0 || gridCols <= 0) {
            myWidth = 0;
            myHeight = 0;
            updateOwnLayout();
            return;
        }
        int limit = Math.min(capacity, items.size());
        for (int i = 0; i < limit; i++) {
            Item it = items.get(i);
            View icon = makeIcon(it);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size);
            lp.leftMargin = (i % gridCols) * (size + gap);
            lp.topMargin = (i / gridCols) * (size + gap);
            addView(icon, lp);
        }
        int usedRows = Math.max(1, (limit + gridCols - 1) / gridCols);
        usedRows = Math.min(usedRows, Math.max(1, gridRows));
        myWidth = gridCols * size + (gridCols - 1) * gap;
        myHeight = usedRows * size + (usedRows - 1) * gap;
        Dock.trace("rebuild size=" + size + " gap=" + gap + " limit=" + limit + " w=" + myWidth
                + " h=" + myHeight + " locked=" + locked);
        updateOwnLayout();
    }

    private void updateOwnLayout() {
        ViewGroup.LayoutParams lp = getLayoutParams();
        int w = Math.max(1, myWidth);
        int h = Math.max(1, myHeight);
        if (lp == null) {
            setLayoutParams(new FrameLayout.LayoutParams(w, h));
        } else if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            requestLayout();
        }
    }

    private View makeIcon(Item item) {
        float density = density();
        View view;
        if (Contract.USB.equals(item.target)) {
            view = new UsbView(getContext());
        } else {
            Drawable appDrawable = Dock.appIcon(item.target);
            if (appDrawable == null && Contract.LSPOSED.equals(item.target)) {
                view = new GearView(getContext());
            } else {
                ImageView iv = new ImageView(getContext());
                iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                Drawable d = appDrawable;
                boolean fromSmallIcon = false;
                if (d == null && item.sbn != null && item.sbn.getNotification().getSmallIcon() != null) {
                    try {
                        d = item.sbn.getNotification().getSmallIcon().loadDrawable(getContext());
                        fromSmallIcon = d != null;
                    } catch (Throwable e) {
                        d = null;
                    }
                }
                if (d != null) iv.setImageDrawable(d);
                if (fromSmallIcon) iv.setColorFilter(0xFF4B5563);
                view = iv;
            }
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFFF6F8FC);
        bg.setStroke(Math.max(1, Math.round(density)), 0x1F000000);
        view.setBackground(bg);
        view.setClipToOutline(true);
        int pad = Math.round(size * 0.20f);
        view.setPadding(pad, pad, pad, pad);
        view.setAlpha(item.opened ? 0.45f : 1f);
        view.setContentDescription(Dock.label(item.target) + (item.opened ? "，已展开" : "，已收起"));
        view.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            Dock.toggle(item.target);
        });
        if (!Contract.USB.equals(item.target) && !Contract.LSPOSED.equals(item.target)) {
            view.setOnLongClickListener(v -> {
                openSettings(item.target);
                return true;
            });
        }
        return view;
    }

    private void openSettings(String pkg) {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
        } catch (Throwable e) {
            Dock.fail("settings", e);
        }
    }

    // ---------------------------------------------------------------- LSPosed glyph

    /** Drawn in code because the LSPosed manager package is not installed on every rom. */
    private static final class GearView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        GearView(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth() - getPaddingLeft() - getPaddingRight();
            float h = getHeight() - getPaddingTop() - getPaddingBottom();
            if (w <= 0f || h <= 0f) return;
            float cx = getPaddingLeft() + w / 2f;
            float cy = getPaddingTop() + h / 2f;
            float r = Math.min(w, h) * 0.28f;
            paint.setColor(0xFF6E56CF);
            paint.setStyle(Paint.Style.FILL);
            int teeth = 8;
            for (int i = 0; i < teeth; i++) {
                canvas.save();
                canvas.rotate(i * 360f / teeth, cx, cy);
                canvas.drawRoundRect(cx - r * 0.24f, cy - r * 1.5f, cx + r * 0.24f,
                        cy - r * 0.7f, r * 0.14f, r * 0.14f, paint);
                canvas.restore();
            }
            canvas.drawCircle(cx, cy, r, paint);
            paint.setColor(0xFFF6F8FC);
            canvas.drawCircle(cx, cy, r * 0.42f, paint);
        }
    }

    // ---------------------------------------------------------------- frame follow

    private void follow() {
        long now = SystemClock.uptimeMillis();
        long dt = fadeLast == 0L ? 0L : Math.max(0L, now - fadeLast);
        fadeLast = now;

        boolean linked = clock != null && allowed && locked && lockClock == clock
                && clock.isAttachedToWindow();
        float base = linked ? chainAlpha(clock) : 0f;
        boolean want = linked && base > 0.01f && myWidth > 0 && !items.isEmpty();

        if (want) {
            if (!fadingIn) {
                fadingIn = true;
                fadeStart = now;
                fade = 0f;
            }
            float p = Math.min(1f, (now - fadeStart) / (float) FADE_IN_MS);
            fade = p * p * (3f - 2f * p);
        } else {
            fadingIn = false;
            fade = Math.max(0f, fade - dt / (float) FADE_OUT_MS);
            if (fade <= 0f) {
                fade = 0f;
                if (getVisibility() != GONE) setVisibility(GONE);
                return;
            }
        }
        if (!linked) {
            // The shade is gone in a single frame (screen off, keyguard): nothing to fade over.
            fade = 0f;
            fadingIn = false;
            if (getVisibility() != GONE) setVisibility(GONE);
            return;
        }
        // The header slides as the shade moves; the grid rides the translation only. The size and
        // the position inside the header come from the locked geometry and never change here.
        int[] c = new int[2];
        clock.getLocationInWindow(c);
        float dx = c[0] - lockClockX;
        float dy = c[1] - lockClockY;
        setPivotX(0f);
        setPivotY(0f);
        setScaleX(1f);
        setScaleY(1f);
        setX(lockX + dx);
        setY(lockTop + dy);
        setAlpha(fade);
        if (getVisibility() != VISIBLE) setVisibility(VISIBLE);
        if (fade < 1f) postInvalidateOnAnimation();
    }

    // ---------------------------------------------------------------- USB glyph

    private static final class UsbView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        UsbView(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth() - getPaddingLeft() - getPaddingRight();
            float h = getHeight() - getPaddingTop() - getPaddingBottom();
            if (w <= 0f || h <= 0f) return;
            float s = Math.min(w, h) / 96f;
            float ox = getPaddingLeft() + (w - 96f * s) / 2f;
            float oy = getPaddingTop() + (h - 96f * s) / 2f;
            canvas.save();
            canvas.translate(ox, oy);
            canvas.scale(s, s);
            paint.setColor(0xFF2764BB);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(7f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            canvas.drawLine(48f, 18f, 48f, 78f, paint);
            canvas.drawLine(48f, 64f, 24f, 48f, paint);
            canvas.drawLine(24f, 48f, 24f, 37f, paint);
            canvas.drawLine(48f, 50f, 72f, 36f, paint);
            canvas.drawLine(72f, 36f, 72f, 23f, paint);
            Path arrow = new Path();
            arrow.moveTo(36f, 22f);
            arrow.lineTo(48f, 9f);
            arrow.lineTo(60f, 22f);
            canvas.drawPath(arrow, paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(48f, 81f, 11f, paint);
            canvas.drawCircle(24f, 35f, 9f, paint);
            canvas.drawCircle(72f, 21f, 9f, paint);
            canvas.restore();
        }
    }
}
