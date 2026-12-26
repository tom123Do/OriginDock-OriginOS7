package io.github.tom123do.origindock;

import android.view.ViewGroup;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Entry point. Only the framework's window plumbing and one optional shade callback are
 * hooked; no OriginOS class name is required for the module to load.
 */
public final class DockHook implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Contract.SYSTEM_UI.equals(lpparam.packageName)) return;
        if (!Contract.SYSTEM_UI.equals(lpparam.processName)) return;

        XposedBridge.log(Contract.TAG + " " + Contract.VERSION + " loading in " + lpparam.processName);

        hookWindows();
        hookShade(lpparam.classLoader);
    }

    private static void hookWindows() {
        try {
            Class<?> vri = Class.forName("android.view.ViewRootImpl");
            XposedBridge.hookAllMethods(vri, "setView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && param.args[0] instanceof ViewGroup) {
                        Dock.addRoot((ViewGroup) param.args[0]);
                    }
                }
            });
        } catch (Throwable e) {
            Dock.fail("setView hook", e);
        }

        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            XposedBridge.hookAllMethods(wmg, "addView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && param.args[0] instanceof ViewGroup) {
                        Dock.addRoot((ViewGroup) param.args[0]);
                    }
                }
            });
        } catch (Throwable e) {
            Dock.fail("addView hook", e);
        }
    }

    /**
     * Optional: feeds the shade's own expansion fraction to the dock (fade + settle signal) and
     * provides an immediate "shade closed" signal. If the class moved, the clock's disappearance
     * in the polling loop still resets the opened state and the clock alpha drives the fade.
     */
    private static void hookShade(ClassLoader loader) {
        try {
            Class<?> manager = XposedHelpers.findClassIfExists(
                    "com.android.systemui.shade.ShadeExpansionStateManager", loader);
            if (manager == null) return;
            XposedBridge.hookAllMethods(manager, "onPanelExpansionChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length >= 3 && param.args[0] instanceof Float
                            && param.args[1] instanceof Boolean && param.args[2] instanceof Boolean) {
                        Dock.onPanelExpansion((Float) param.args[0], (Boolean) param.args[1],
                                (Boolean) param.args[2]);
                    }
                }
            });
        } catch (Throwable e) {
            Dock.fail("shade hook", e);
        }
    }
}
