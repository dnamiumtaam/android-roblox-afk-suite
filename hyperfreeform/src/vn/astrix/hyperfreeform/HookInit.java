package vn.astrix.hyperfreeform;

import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class HookInit implements IXposedHookLoadPackage {
    private static final String TAG = "[HyperFreeform] ";
    private static final int MAX_FREEFORM = 10;

    private static void safeSetLimitFields(Object strategy) {
        if (strategy == null) {
            return;
        }
        try {
            XposedHelpers.setIntField(strategy, "mDefaultMaxFreeformCount", MAX_FREEFORM);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "setIntField mDefaultMaxFreeformCount failed: " + t);
        }
        try {
            XposedHelpers.setIntField(strategy, "mDefaultMaxGameFreeformCount", MAX_FREEFORM);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "setIntField mDefaultMaxGameFreeformCount failed: " + t);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !"android".equals(lpparam.packageName)) {
            return;
        }

        final ClassLoader cl = lpparam.classLoader;

        try {
            Class<?> strategyCls = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.MiuiFreeFormStackDisplayStrategy", cl);
            if (strategyCls != null) {
                XposedBridge.hookAllConstructors(strategyCls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        safeSetLimitFields(param.thisObject);
                        XposedBridge.log(TAG + "MiuiFreeFormStackDisplayStrategy limits raised to " + MAX_FREEFORM);
                    }
                });

                XposedBridge.hookAllMethods(strategyCls, "getMaxMiuiFreeFormStackCount", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.setResult(Integer.valueOf(MAX_FREEFORM));
                    }
                });

                XC_MethodHook onStackAddedHook = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        safeSetLimitFields(param.thisObject);
                        if (param.args == null || param.args.length < 3) {
                            return;
                        }
                        Object mapObj = param.args[0];
                        Object stackObj = param.args[2];
                        int size = (mapObj instanceof Map) ? ((Map<?, ?>) mapObj).size() : 0;
                        if (stackObj != null && size <= MAX_FREEFORM) {
                            try {
                                XposedHelpers.setBooleanField(stackObj, "mHasHadStackAdded", true);
                            } catch (Throwable ignored) {
                            }
                            param.setResult(null);
                        }
                    }
                };
                XposedBridge.hookAllMethods(strategyCls, "onMiuiFreeFormStasckAdded", onStackAddedHook);
                XposedBridge.hookAllMethods(strategyCls, "onMiuiFreeFormStackAdded", onStackAddedHook);

                XposedBridge.log(TAG + "Hooked MiuiFreeFormStackDisplayStrategy");
            } else {
                XposedBridge.log(TAG + "MiuiFreeFormStackDisplayStrategy not found");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Strategy hook error: " + t);
        }

        try {
            Class<?> mgrCls = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.MiuiFreeFormManagerService", cl);
            if (mgrCls != null) {
                XposedBridge.hookAllMethods(mgrCls, "getReplaceFreeForm", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object mapObj = XposedHelpers.getObjectField(
                                    param.thisObject, "mFreeFormActivityStacks");
                            int size = (mapObj instanceof Map) ? ((Map<?, ?>) mapObj).size() : 0;
                            if (size < MAX_FREEFORM) {
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "getReplaceFreeForm check failed: " + t);
                        }
                    }
                });

                XposedBridge.log(TAG + "Hooked MiuiFreeFormManagerService.getReplaceFreeForm");
            } else {
                XposedBridge.log(TAG + "MiuiFreeFormManagerService not found");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Manager hook error: " + t);
        }
    }
}
