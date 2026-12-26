package io.github.tom123do.origindock;

/** JVM tests for the pure rules; run by build.ps1 -Test. */
public final class RulesTest {
    private static int failures;

    public static void main(String[] args) {
        target();
        grid();
        dock();
        if (failures > 0) {
            System.err.println(failures + " check(s) failed");
            System.exit(1);
        }
        System.out.println("RulesTest passed");
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            failures++;
            System.err.println("FAIL " + name);
        }
    }

    private static final int GN = Rules.ONGOING;

    private static void target() {
        String normal = "com.example.chat";
        check("normal, ongoing", normal.equals(
                Rules.target(normal, 1, "chat", GN, false, false)));
        check("normal, not ongoing", Rules.target(normal, 1, "chat", 0, false, false) == null);
        check("no clear only", normal.equals(
                Rules.target(normal, 1, "chat", Rules.NO_CLEAR, false, false)));
        check("foreground service only", normal.equals(
                Rules.target(normal, 1, "chat", Rules.FOREGROUND_SERVICE, false, false)));
        check("keep is never docked", Rules.target(normal, 1, "call", GN, false, true) == null);
        check("autogroup summary is skipped", Rules.target(
                normal, 1, "chat", GN | Rules.AUTOGROUP_SUMMARY, false, false) == null);
        check("summary with children is skipped", Rules.target(
                normal, 1, "chat", GN | Rules.GROUP_SUMMARY, true, false) == null);
        check("summary alone is docked", normal.equals(Rules.target(
                normal, 1, "chat", GN | Rules.GROUP_SUMMARY, false, false)));

        // System UI and its USB ids / channels.
        check("systemui USB debugging id", Contract.USB.equals(
                Rules.target(Contract.SYSTEM_UI, 10004, "usb", GN, false, false)));
        check("systemui USB mode id", Contract.USB.equals(
                Rules.target(Contract.SYSTEM_UI, 10005, "usb", GN, false, false)));
        check("systemui usb channel", Contract.USB.equals(
                Rules.target(Contract.SYSTEM_UI, 99, "USB", GN, false, false)));
        check("systemui other", Rules.target(
                Contract.SYSTEM_UI, 99, "other", GN, false, false) == null);

        // Framework notifications on OriginOS-like builds.
        check("framework USB", Contract.USB.equals(
                Rules.target("android", 32, "USB", GN, false, false)));
        check("framework developer", Contract.USB.equals(
                Rules.target("android", 32, "DEVELOPER_IMPORTANT", GN, false, false)));
        check("framework usb lowercase", Contract.USB.equals(
                Rules.target("android", 32, "vivo_usb", GN, false, false)));
        check("framework lsposed", Contract.LSPOSED.equals(
                Rules.target("android", 1, "lsposed_status", GN, false, false)));
        check("framework null channel", Rules.target("android", 1, null, GN, false, false) == null);
        check("framework other channel", Rules.target("android", 1, "sys", GN, false, false) == null);

        // Vendor uploads.
        String vivo = "com.vivo.systemuiplugin";
        check("vivo plugin usb channel", Contract.USB.equals(
                Rules.target(vivo, 7, "usb_notify", GN, false, false)));
        check("vivo plugin other channel", vivo.equals(
                Rules.target(vivo, 7, "sync", GN, false, false)));
        check("vivo chat app", "com.vivo.game".equals(
                Rules.target("com.vivo.game", 3, "download", GN, false, false)));
    }

    private static void grid() {
        float d = 3.5f;
        for (int n = 1; n <= 30; n++) {
            int[] g = Rules.grid(n, 560, 137, d);
            if (g == null) {
                check("grid n=" + n + " should fit", false);
                continue;
            }
            if (g[2] == n) {
                check("grid n=" + n + " width", n * g[0] + (n - 1) * g[1] <= 560);
                check("grid n=" + n + " height", g[0] <= 137);
            } else {
                // Two-row layout: every rendered row must fit the measured room.
                check("grid n=" + n + " columns", g[2] >= 1);
                check("grid n=" + n + " width",
                        g[2] * g[0] + (g[2] - 1) * g[1] <= 560);
                check("grid n=" + n + " two rows",
                        2 * g[0] + Math.round(4 * d) <= 137);
            }
        }
        check("tiny grid", Rules.grid(1, 20, 20, 3.5f) == null);
        check("one icon picks max size", Rules.grid(1, 400, 137, d)[0] == 91);
    }

    private static void dock() {
        float d = 3.0625f;
        int[] g = Rules.dock(354, 168, d);
        check("dock fits", g != null);
        if (g != null) {
            check("dock columns", g[2] == 6);
            check("dock rows", g[3] == 2);
            check("dock width", g[2] * g[0] + (g[2] - 1) * g[1] <= 354);
            check("dock height", g[3] * g[0] + (g[3] - 1) * g[1] <= 168);
            check("dock square width-limited", g[0] == (354 - 5 * 12) / 6);
        }
        int[] h = Rules.dock(500, 80, 3f);
        check("dock height-limited", h != null && h[0] == (80 - 12) / 2);
        check("dock too small", Rules.dock(60, 40, d) == null);
        check("dock zero room", Rules.dock(0, 168, d) == null);

        int[] oneRow = Rules.dock(354, 168, d, 6, 1, 100, 4);
        check("one row fits", oneRow != null && oneRow[3] == 1);
        if (oneRow != null) {
            check("one row height", oneRow[0] <= 168);
            check("one row width", oneRow[2] * oneRow[0] + (oneRow[2] - 1) * oneRow[1] <= 354);
        }
        int[] four = Rules.dock(354, 168, d, 4, 2, 100, 4);
        check("four columns", four != null && four[2] == 4 && four[3] == 2);
        if (four != null) {
            check("four columns width", four[2] * four[0] + (four[2] - 1) * four[1] <= 354);
        }
        int[] small = Rules.dock(354, 168, d, 6, 2, 70, 4);
        check("size percent", small != null && small[0] == Math.round(g[0] * 0.7f));
        int[] wide = Rules.dock(354, 168, d, 6, 2, 100, 8);
        check("gap", wide != null && wide[1] == Math.round(8 * d));
        int[] clamped = Rules.dock(500, 400, 2f, 20, 5, 500, -3);
        check("clamped columns", clamped != null && clamped[2] == Contract.MAX_COLS
                && clamped[3] == Contract.MAX_ROWS && clamped[1] == 0);
        if (clamped != null) {
            check("clamped width", clamped[2] * clamped[0] + (clamped[2] - 1) * clamped[1] <= 500);
            check("clamped height", clamped[3] * clamped[0] + (clamped[3] - 1) * clamped[1] <= 400);
        }
        int[] full = Rules.dock(354, 168, d, 6, 2, 140, 4);
        check("size capped at the fitted cell", full != null && full[0] == g[0]);
    }
}
