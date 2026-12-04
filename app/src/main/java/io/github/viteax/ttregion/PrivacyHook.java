package io.github.viteax.ttregion;

import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.location.LocationManager;
import android.net.wifi.WifiManager;
import android.telephony.TelephonyManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * What TikTok may learn about the phone, beyond the analytics TelemetryHook cuts:
 * - the clipboard, except when the user pastes into a text field;
 * - the list of installed apps: only system apps and share targets are visible;
 * - location: no GPS / network fixes, no Wi-Fi scan results, no cell towers (which would also give
 *   away the real country the SIM spoofing hides).
 *
 * Framework classes only, so it is installed before TikTok's own code runs.
 */
final class PrivacyHook {

    private static final String TAG = "TTPrivacy: ";

    private static String ownPackage;
    private static volatile Set<String> shareTargets;
    private static boolean installed;

    private PrivacyHook() {
    }

    static synchronized void setUp(String packageName) {
        if (installed) {
            return;
        }
        installed = true;
        ownPackage = packageName;
        guard("clipboard", PrivacyHook::hookClipboard);
        guard("installed apps", PrivacyHook::hookInstalledApps);
        guard("location", PrivacyHook::hookLocation);
    }

    private static void guard(String name, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            XposedBridge.log(TAG + name + ": " + t);
        }
    }

    // --- Clipboard -------------------------------------------------------------------------------

    /** TikTok reads the clipboard on start to look for links. A paste the user asked for still works. */
    private static void hookClipboard() {
        XC_MethodHook guard = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (userPaste()) {
                    return;
                }
                Class<?> type = ((java.lang.reflect.Method) param.method).getReturnType();
                param.setResult(type == boolean.class ? Boolean.FALSE : null);
            }
        };
        for (String m : new String[]{"getPrimaryClip", "getPrimaryClipDescription", "hasPrimaryClip",
                "getText", "hasText"}) {
            XposedBridge.hookAllMethods(ClipboardManager.class, m, guard);
        }
    }

    /** True when the read comes from a text field's paste (context menu, shortcut, drag and drop). */
    private static boolean userPaste() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String c = e.getClassName();
            if (c.equals("android.widget.TextView") || c.startsWith("android.widget.Editor")) {
                return true;
            }
        }
        return false;
    }

    // --- Installed apps --------------------------------------------------------------------------

    private static void hookInstalledApps() {
        Class<?> pm = XposedHelpers.findClass("android.app.ApplicationPackageManager", null);
        XC_MethodHook filter = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object result = param.getResult();
                if (result instanceof List) {
                    param.setResult(visibleOnly((PackageManager) param.thisObject, (List<?>) result));
                }
            }
        };
        for (String m : new String[]{"getInstalledPackages", "getInstalledPackagesAsUser",
                "getInstalledApplications", "getInstalledApplicationsAsUser"}) {
            XposedBridge.hookAllMethods(pm, m, filter);
        }
    }

    private static List<Object> visibleOnly(PackageManager pm, List<?> items) {
        Set<String> targets = shareTargets(pm);
        List<Object> out = new ArrayList<>();
        for (Object item : items) {
            ApplicationInfo app = item instanceof PackageInfo ? ((PackageInfo) item).applicationInfo
                    : item instanceof ApplicationInfo ? (ApplicationInfo) item : null;
            String pkg = item instanceof PackageInfo ? ((PackageInfo) item).packageName
                    : app != null ? app.packageName : null;
            boolean system = app != null && (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (system || pkg == null || pkg.equals(ownPackage) || targets.contains(pkg)) {
                out.add(item);
            }
        }
        return out;
    }

    /**
     * Apps that accept a shared link or video: TikTok's share panel lists them anyway, and hiding
     * them would empty the panel.
     */
    private static Set<String> shareTargets(PackageManager pm) {
        Set<String> s = shareTargets;
        if (s != null) {
            return s;
        }
        s = new HashSet<>();
        for (String type : new String[]{"text/plain", "video/*", "image/*"}) {
            try {
                for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_SEND).setType(type), 0)) {
                    s.add(r.activityInfo.packageName);
                }
            } catch (Throwable ignored) {
                // keep what we have
            }
        }
        shareTargets = Collections.unmodifiableSet(s);
        return shareTargets;
    }

    // --- Location --------------------------------------------------------------------------------

    private static void hookLocation() {
        XC_MethodReplacement nothing = XC_MethodReplacement.DO_NOTHING;
        XposedBridge.hookAllMethods(LocationManager.class, "getLastKnownLocation", XC_MethodReplacement.returnConstant(null));
        for (String m : new String[]{"requestLocationUpdates", "requestSingleUpdate", "getCurrentLocation"}) {
            XposedBridge.hookAllMethods(LocationManager.class, m, nothing);
        }
        XposedBridge.hookAllMethods(WifiManager.class, "getScanResults", EMPTY_LIST);
        XposedBridge.hookAllMethods(WifiManager.class, "startScan", XC_MethodReplacement.returnConstant(false));
        // Cell towers carry the real MCC (250 = Russia) next to the spoofed German SIM.
        XposedBridge.hookAllMethods(TelephonyManager.class, "getAllCellInfo", EMPTY_LIST);
        XposedBridge.hookAllMethods(TelephonyManager.class, "getCellLocation", XC_MethodReplacement.returnConstant(null));
        XposedBridge.hookAllMethods(TelephonyManager.class, "requestCellInfoUpdate", nothing);
    }

    /** A fresh list per call: callers may modify what they get. */
    private static final XC_MethodReplacement EMPTY_LIST = new XC_MethodReplacement() {
        @Override
        protected Object replaceHookedMethod(MethodHookParam param) {
            return new ArrayList<>();
        }
    };
}
