package io.github.tom123do.origindock;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Shared names between the module process (SystemUI) and the settings app. */
final class Contract {
    static final String VERSION = "0.2.8";
    static final String TAG = "OriginDock";
    static final String PACKAGE = "io.github.tom123do.origindock";
    static final String SYSTEM_UI = "com.android.systemui";

    /** Settings app SharedPreferences file; SystemUI keeps its own in device-protected storage. */
    static final String PREFS = "dock";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_TARGETS = "targets";
    static final String KEY_PROBE = "probe";
    static final String KEY_MODE = "mode";
    static final String KEY_COLS = "cols";
    static final String KEY_ROWS = "rows";
    static final String KEY_SIZE = "size";
    static final String KEY_GAP = "gap";
    static final String KEY_TOP = "top";

    /** mode: 0 = off, 1 = icons only, 2 = hide the notifications and show icons. */
    static final int MODE_OFF = 0;
    static final int MODE_ICONS_ONLY = 1;
    static final int MODE_HIDE = 2;

    static final int DEF_MODE = MODE_HIDE;
    static final int DEF_COLS = 6;
    static final int DEF_ROWS = 2;
    static final int DEF_SIZE = 100;
    static final int DEF_GAP = 4;
    static final int DEF_TOP = 0;

    static final int MIN_COLS = 3;
    static final int MAX_COLS = 8;
    static final int MIN_ROWS = 1;
    static final int MAX_ROWS = 2;
    static final int MIN_SIZE = 60;
    static final int MAX_SIZE = 100;
    static final int MIN_GAP = 0;
    static final int MAX_GAP = 12;
    static final int MIN_TOP = -40;
    static final int MAX_TOP = 40;

    static final String ACTION_SYNC = PACKAGE + ".SYNC";
    static final String PERMISSION = PACKAGE + ".permission.CONTROL";

    static final String REPLY_VERSION = "version";
    static final String REPLY_KEYS = "keys";
    static final String REPLY_LABELS = "labels";
    static final String REPLY_STATE = "state";

    /** Special targets: system notifications without a selectable launcher app. */
    static final String USB = "android:usb";
    static final String LSPOSED = "android:lsposed";
    static final String LSPOSED_MANAGER = "org.lsposed.manager";

    static final Set<String> DEFAULT_TARGETS =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(USB, LSPOSED)));

    private Contract() {}

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static String specialLabel(String target) {
        if (USB.equals(target)) return "USB 连接与调试";
        if (LSPOSED.equals(target)) return "LSPosed 状态";
        return null;
    }
}
