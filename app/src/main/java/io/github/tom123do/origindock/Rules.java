package io.github.tom123do.origindock;

import java.util.Locale;

/**
 * Pure rules: which notifications may be tucked away and how big the icon grid may be.
 * Deliberately free of Android imports so the same code runs in JVM tests.
 */
final class Rules {
    static final int ONGOING = 0x2;
    static final int NO_CLEAR = 0x20;
    static final int FOREGROUND_SERVICE = 0x40;
    static final int GROUP_SUMMARY = 0x200;
    static final int AUTOGROUP_SUMMARY = 0x400;

    /** ColorOS notification ids, kept for people who use the same module on a ColorOS build. */
    static final int COLOROS_USB_DEBUGGING = 10004;
    static final int COLOROS_USB_MODE = 10005;

    private Rules() {}

    /**
     * Returns the target a notification belongs to, or null when it must stay visible.
     *
     * @param groupHasChildren true when the notification is a group summary whose group has children
     * @param keep             keep for full screen intents, calls and media (never tuck those away)
     */
    static String target(String pkg, int id, String channel, int flags, boolean groupHasChildren,
                         boolean keep) {
        if (keep) return null;
        if ((flags & (ONGOING | NO_CLEAR | FOREGROUND_SERVICE)) == 0) return null;
        if ((flags & AUTOGROUP_SUMMARY) != 0) return null;
        if ((flags & GROUP_SUMMARY) != 0 && groupHasChildren) return null;
        if (pkg == null) return null;

        String lowerChannel = channel == null ? null : channel.toLowerCase(Locale.ROOT);

        if (Contract.SYSTEM_UI.equals(pkg)) {
            // AOSP / ColorOS USB notifications, and vivo system UI channels that contain "usb".
            if (id == COLOROS_USB_DEBUGGING || id == COLOROS_USB_MODE) return Contract.USB;
            if (lowerChannel != null && lowerChannel.contains("usb")) return Contract.USB;
            return null;
        }
        if ("android".equals(pkg)) {
            if (channel == null) return null;
            if (channel.equals("USB") || channel.startsWith("DEVELOPER") || lowerChannel.contains("usb")) {
                return Contract.USB;
            }
            if ("lsposed_status".equals(channel)) return Contract.LSPOSED;
            return null;
        }
        // OriginOS system plugins may own the USB notification; channel names still say "usb".
        if (pkg.startsWith("com.vivo") && lowerChannel != null && lowerChannel.contains("usb")) {
            return Contract.USB;
        }
        return pkg;
    }

    /**
     * Fits icons into the room beside the clock.
     *
     * @return {size, gap, columns} for one row, or for two rows when one row is too wide;
     *         null when even the minimum size does not fit
     */
    static int[] grid(int count, int width, int height, float density) {
        int gap = Math.round(7 * density);
        int max = Math.max(0, Math.round(Math.min(26 * density, height)));
        int min = Math.round(20 * density);
        for (int size = max; size >= min; size -= 2) {
            if (count * size + (count - 1) * gap <= width) return new int[]{size, gap, count};
        }
        // Two rows are not square any more; shrink the cell so two cells fit in the height.
        // Floor, so the bar's rounded row gap can never push the second row over the edge.
        int small = (int) Math.floor(Math.min(20 * density, (height - 4 * density) / 2f));
        int columns = (width + gap) / (small + gap);
        if (small < 14 * density || columns < 1) return null;
        return new int[]{small, gap, columns};
    }

    /** Default fixed grid beside the OriginOS 7 clock: two rows of six cells. */
    static int[] dock(int width, int height, float density) {
        return dock(width, height, density, Contract.DEF_COLS, Contract.DEF_ROWS,
                Contract.DEF_SIZE, Contract.DEF_GAP);
    }

    /**
     * Fixed grid beside the OriginOS 7 clock, sized to the room between the date and the header
     * button and to the clock's height.
     *
     * @param columns 4..8 cells per row
     * @param rows    1..2 rows
     * @param sizePct 60..140, scales the auto-computed cell size
     * @param gapDp   gap between cells in dp (0..12)
     * @return {size, gap, columns, rows}, or null when the room is too small
     */
    static int[] dock(int width, int height, float density, int columns, int rows,
                      int sizePct, int gapDp) {
        columns = Contract.clamp(columns, Contract.MIN_COLS, Contract.MAX_COLS);
        rows = Contract.clamp(rows, Contract.MIN_ROWS, Contract.MAX_ROWS);
        sizePct = Contract.clamp(sizePct, Contract.MIN_SIZE, Contract.MAX_SIZE);
        gapDp = Contract.clamp(gapDp, Contract.MIN_GAP, Contract.MAX_GAP);
        if (width <= 0 || height <= 0) return null;
        int gap = Math.round(gapDp * density);
        int fitted = Math.min((width - (columns - 1) * gap) / columns,
                (height - (rows - 1) * gap) / rows);
        int size = Math.min(fitted, Math.round(fitted * sizePct / 100f));
        if (size < Math.round(10 * density)) return null;
        return new int[]{size, gap, columns, rows};
    }
}
