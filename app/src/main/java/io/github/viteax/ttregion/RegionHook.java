package io.github.viteax.ttregion;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.telephony.ServiceState;
import android.telephony.TelephonyManager;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Makes TikTok see a German SIM card and network instead of the real (Russian) one.
 *
 * TikTok picks the content region from the SIM/network country, not from the IP address,
 * so a VPN alone keeps the restricted Russian feed. Only TikTok's own process is affected;
 * every other app keeps seeing the real SIM.
 *
 * Also loads the other parts: TelemetryHook (analytics off), PrivacyHook (clipboard, apps, location),
 * FeedHook (ads, tabs, quality, clean saving), StorageHook (unneeded downloads) and ShareHook
 * (share the video file).
 */
public class RegionHook implements IXposedHookLoadPackage {

    private static final String TAG = "TTRegion: ";

    /** Global TikTok and the TikTok Lite / regional builds. */
    private static final Set<String> TARGETS = new HashSet<>(Arrays.asList(
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.zhiliaoapp.musically.go"
    ));

    private static final String COUNTRY = "de";
    private static final String MCC_MNC = "26201";
    private static final String OPERATOR = "Telekom.de";

    /** System properties TelephonyManager reads; TikTok may also read them directly. */
    private static final Map<String, String> PROPS = new HashMap<>();

    static {
        PROPS.put("gsm.sim.operator.iso-country", COUNTRY);
        PROPS.put("gsm.operator.iso-country", COUNTRY);
        PROPS.put("gsm.sim.operator.numeric", MCC_MNC);
        PROPS.put("gsm.operator.numeric", MCC_MNC);
        PROPS.put("gsm.sim.operator.alpha", OPERATOR);
        PROPS.put("gsm.operator.alpha", OPERATOR);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGETS.contains(lpparam.packageName)) {
            return;
        }
        // Only the main process and its children with the same package; skip unrelated loads.
        if (!lpparam.isFirstApplication) {
            return;
        }

        hookTelephony("getSimCountryIso", COUNTRY);
        hookTelephony("getNetworkCountryIso", COUNTRY);
        hookTelephony("getSimOperator", MCC_MNC);
        hookTelephony("getNetworkOperator", MCC_MNC);
        hookTelephony("getSimOperatorName", OPERATOR);
        hookTelephony("getNetworkOperatorName", OPERATOR);
        hookServiceState();
        hookSystemProperties(lpparam.classLoader);
        TelemetryHook.setUp(lpparam.packageName, null, null);
        PrivacyHook.setUp(lpparam.packageName);
        hookStartup();

        XposedBridge.log(TAG + "active in " + lpparam.packageName + " -> " + COUNTRY);
    }

    private static List<XC_MethodHook.Unhook> startupHooks;

    /**
     * TikTok's classes are reliably loadable only once the Application is attached; with some LSPatch
     * setups we are loaded after attach, so the first screen is the fallback. Both hooks are removed
     * once everything is set up – otherwise they would run on every screen for nothing.
     */
    private static void hookStartup() {
        XC_MethodHook onAttach = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                // The Application subclass comes from TikTok's own loader (also under LSPatch), and
                // hooking before attach catches the events TikTok sends from attachBaseContext.
                ClassLoader cl = param.thisObject.getClass().getClassLoader();
                TelemetryHook.setUp(null, cl, null);
                StorageHook.setUp(cl, null);
                FeedHook.setUp(cl);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                started((Context) param.thisObject);
            }
        };
        XC_MethodHook onCreate = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                started((Context) param.thisObject);
            }
        };
        startupHooks = Arrays.asList(
                XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, onAttach),
                XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, onCreate));
    }

    private static synchronized void started(Context ctx) {
        if (startupHooks == null) {
            return;
        }
        TelemetryHook.setUp(null, ctx.getClassLoader(), ctx);
        StorageHook.setUp(ctx.getClassLoader(), ctx);
        FeedHook.setUp(ctx.getClassLoader());
        ShareHook.setUp(ctx);
        if (TelemetryHook.done() || ctx instanceof Activity) {
            for (XC_MethodHook.Unhook u : startupHooks) {
                u.unhook();
            }
            startupHooks = null;
        }
    }

    private static void hookTelephony(String method, String value) {
        try {
            int n = XposedBridge.hookAllMethods(
                    TelephonyManager.class, method, XC_MethodReplacement.returnConstant(value)).size();
            if (n == 0) {
                XposedBridge.log(TAG + "no overloads of TelephonyManager." + method);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "failed to hook " + method + ": " + t);
        }
    }

    /** ServiceState (TelephonyManager.getServiceState) carries the registered network's operator too. */
    private static void hookServiceState() {
        try {
            XposedBridge.hookAllMethods(ServiceState.class, "getOperatorNumeric", XC_MethodReplacement.returnConstant(MCC_MNC));
            XposedBridge.hookAllMethods(ServiceState.class, "getOperatorAlphaLong", XC_MethodReplacement.returnConstant(OPERATOR));
            XposedBridge.hookAllMethods(ServiceState.class, "getOperatorAlphaShort", XC_MethodReplacement.returnConstant(OPERATOR));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "failed to hook ServiceState: " + t);
        }
    }

    private static void hookSystemProperties(ClassLoader cl) {
        try {
            Class<?> sp = XposedHelpers.findClass("android.os.SystemProperties", cl);
            XposedBridge.hookAllMethods(sp, "get", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length == 0 || !(param.args[0] instanceof String)) {
                        return;
                    }
                    String spoofed = PROPS.get((String) param.args[0]);
                    if (spoofed != null) {
                        param.setResult(spoofed);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "failed to hook SystemProperties: " + t);
        }
    }
}
