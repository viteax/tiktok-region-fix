package io.github.viteax.ttregion;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Cuts the telemetry the feed does not need: performance/crash monitoring and third-party trackers.
 *
 * 1. Third-party SDKs are switched off through their own opt-outs (AppsFlyer API, Firebase/Google/Facebook
 *    manifest flags).
 * 2. Backstop in the network layer: TTNet requests to the monitoring and crash endpoints fail
 *    before leaving the phone, and the trackers' hosts do not resolve.
 *
 * Watch events must go out: recommendations learn from them (what was watched, for how long, what was
 * skipped). They are AppLog events (/service/2/app_log) and play reports (/aweme/v1/aweme/stats).
 * v0.3.0-v0.4.0 dropped both, and the feed stopped adapting.
 *
 * Also left alone: device registration (/service/2/device_register/), log/app settings and the
 * anti-fraud SDK (metasec). Without them TikTok stops working or treats the account as a bot.
 */
final class TelemetryHook {

    private static final String TAG = "TTPrivacy: ";

    /** TTNet request paths of telemetry the feed does not need. Matched as prefixes. */
    private static final String[] BLOCKED_PATHS = {
            "/monitor/collect",            // APM / Slardar: performance, exceptions, crashes, custom monitors
            "/monitor_browser/collect",    // the same for WebViews
            "/apm/",                       // APM uploads
            "/track_event",                // cp-rp.tiktokv.com event tracking
            "/tiktok/v1/screen_time/upload", // usage time
    };

    /** Not telemetry, but not wanted either; blocked even with the telemetry kill switch on. */
    private static final String[] OTHER_PATHS = {
            "/tiktok/location/",           // location lookups
            "/activity/detect/",           // location.tiktokv.com
            "/on_device_ml/",              // ML tasks run on the phone
            "/api/ad/splash/",             // ads shown on start
            "/api/ad/v1/splash/",
    };

    /** Hosts used only for telemetry. A leading dot matches the domain and its subdomains. */
    private static final String[] BLOCKED_HOSTS = {
            ".appsflyer.com", ".appsflyersdk.com",
            "app-measurement.com", ".app-measurement.com",
            "firebaselogging-pa.googleapis.com", "firebase-settings.crashlytics.com",
            "crashlyticsreports-pa.googleapis.com",
            "rtc-logger.tiktokv.us", "rtc-logger-va.tiktokv.com",
    };

    /** Hosts whose every path is telemetry: mon.tiktokv.com, mon-va.byteoversea.com, ... */
    private static final String[] MONITOR_DOMAINS = {"tiktokv.com", "tiktokv.us", "tiktokv.eu",
            "isnssdk.com", "byteoversea.com", "zijieapi.com"};

    /** What recommendations learn from; in verbose mode the outcome of these requests is logged. */
    private static final String[] WATCH_PATHS = {"/service/2/app_log", "/aweme/v1/aweme/stats"};

    private static final AtomicLong blockedRequests = new AtomicLong();
    private static final Set<String> logged = ConcurrentHashMap.newKeySet();
    /** Exact addresses to fail, added at run time (StorageHook: unwanted Gecko bundles). */
    private static final Set<String> blockedUrls = ConcurrentHashMap.newKeySet();

    /** Kill switch for diagnosing, e.g. if likes stop saving: `adb shell setprop debug.ttregion.telemetry 1`. */
    private static boolean allowed;
    private static boolean dnsHooked;
    private static boolean netHooked;
    private static boolean sdksOff;
    /** `adb shell setprop debug.ttregion.net 1`, then restart TikTok: logs every TTNet host and path once. */
    private static boolean verbose;

    private TelemetryHook() {
    }

    /** Safe to call repeatedly: each part is installed once, as soon as its classes are loadable. */
    static synchronized void setUp(String packageName, ClassLoader cl, Context ctx) {
        if (!dnsHooked) {
            dnsHooked = true;
            allowed = "1".equals(systemProperty("debug.ttregion.telemetry"));
            verbose = "1".equals(systemProperty("debug.ttregion.net"));
            if (allowed) {
                XposedBridge.log(TAG + "telemetry allowed by debug.ttregion.telemetry=1");
            } else {
                hookDns();
                hookManifestOptOuts(packageName);
            }
        }
        // The network filter also carries the non-telemetry blocks, so it is installed either way.
        if (cl != null && !netHooked) {
            netHooked = hookTtnet(cl);
        }
        if (ctx != null && !sdksOff) {
            sdksOff = true;
            if (!allowed) {
                disableAppsFlyer(cl, ctx);
            }
            XposedBridge.log(TAG + "watch events allowed, network filter " + (netHooked ? "on" : "NOT HOOKED"));
        }
    }

    static boolean verbose() {
        return verbose;
    }

    static synchronized boolean done() {
        return netHooked && sdksOff;
    }

    // --- 1. Third-party SDKs ---------------------------------------------------------------------

    private static void disableAppsFlyer(ClassLoader cl, Context ctx) {
        try {
            Class<?> lib = XposedHelpers.findClassIfExists("com.appsflyer.AppsFlyerLib", cl);
            if (lib == null) {
                return;
            }
            Object instance = XposedHelpers.callStaticMethod(lib, "getInstance");
            // Official opt-out: stops tracking and network calls until stop(false) is called.
            XposedHelpers.callMethod(instance, "stop", true, app(ctx));
            // TikTok must not turn it back on.
            XposedBridge.hookAllMethods(instance.getClass(), "start", XC_MethodReplacement.DO_NOTHING);
            XposedBridge.hookAllMethods(instance.getClass(), "logEvent", XC_MethodReplacement.DO_NOTHING);
            XposedBridge.log(TAG + "AppsFlyer stopped");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "AppsFlyer: " + t);
        }
    }

    /**
     * Opt-out flags Google and Facebook SDKs read from the app's manifest meta-data. TikTok's copy of
     * Firebase has no runtime switch left (R8 removed it), so the flags are added to what TikTok's
     * process sees of its own manifest.
     */
    private static void hookManifestOptOuts(String packageName) {
        Bundle flags = new Bundle();
        flags.putBoolean("firebase_analytics_collection_deactivated", true);
        flags.putBoolean("firebase_analytics_collection_enabled", false);
        flags.putBoolean("google_analytics_adid_collection_enabled", false);
        flags.putBoolean("google_analytics_ssaid_collection_enabled", false);
        flags.putBoolean("google_analytics_default_allow_ad_personalization_signals", false);
        flags.putBoolean("firebase_crashlytics_collection_enabled", false);
        flags.putBoolean("firebase_performance_collection_deactivated", true);
        flags.putBoolean("com.facebook.sdk.AutoLogAppEventsEnabled", false);
        flags.putBoolean("com.facebook.sdk.AdvertiserIDCollectionEnabled", false);
        flags.putBoolean("com.facebook.sdk.AutoInitEnabled", false);
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass("android.app.ApplicationPackageManager", null),
                    "getApplicationInfo", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object r = param.getResult();
                            if (r instanceof ApplicationInfo && packageName.equals(((ApplicationInfo) r).packageName)
                                    && ((ApplicationInfo) r).metaData != null) {
                                ((ApplicationInfo) r).metaData.putAll(flags);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "manifest opt-outs: " + t);
        }
    }

    // --- 2. Network backstop ---------------------------------------------------------------------

    /** Every TTNet (retrofit) request, sync or async, goes through SsHttpCall.getResponseWithInterceptorChain. */
    private static boolean hookTtnet(ClassLoader cl) {
        Class<?> call = XposedHelpers.findClassIfExists("com.bytedance.retrofit2.SsHttpCall", cl);
        if (call == null) {
            return false;
        }
        int n = XposedBridge.hookAllMethods(call, "getResponseWithInterceptorChain", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object request = XposedHelpers.getObjectField(param.thisObject, "originalRequest");
                Object url = request == null ? null : XposedHelpers.getObjectField(request, "url");
                if (!(url instanceof String)) {
                    return;
                }
                String reason = blockReason((String) url);
                if (verbose) {
                    logOnce((reason != null ? "BLOCK " : "allow ") + stripQuery((String) url));
                }
                if (reason != null) {
                    long n = blockedRequests.incrementAndGet();
                    if (!verbose) {
                        logOnce("blocking " + reason);
                        if (n % 500 == 0) {
                            XposedBridge.log(TAG + "blocked " + n + " requests");
                        }
                    }
                    param.setThrowable(new IOException("blocked by TikTok Region Fix"));
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!verbose) {
                    return;
                }
                Object request = XposedHelpers.getObjectField(param.thisObject, "originalRequest");
                Object url = request == null ? null : XposedHelpers.getObjectField(request, "url");
                if (!(url instanceof String)) {
                    return;
                }
                for (String p : WATCH_PATHS) {
                    if (((String) url).contains(p)) {
                        XposedBridge.log(TAG + "watch report " + stripQuery((String) url) + " -> " + outcome(param));
                    }
                }
            }
        }).size();
        return n > 0;
    }

    private static String outcome(XC_MethodHook.MethodHookParam param) {
        if (param.hasThrowable()) {
            return "failed: " + param.getThrowable();
        }
        StringBuilder sb = new StringBuilder();
        describe(param.getResult(), 3, sb);
        return sb.length() == 0 ? "sent, response unknown" : sb.toString();
    }

    /** Accessors are renamed by R8, so collect what looks like a status or a text body from the fields. */
    private static void describe(Object o, int depth, StringBuilder sb) {
        if (o == null || sb.length() > 400) {
            return;
        }
        if (o instanceof String) {
            String s = (String) o;
            if (!s.startsWith("http")) {
                sb.append(" '").append(s, 0, Math.min(s.length(), 120)).append("'");
            }
            return;
        }
        String name = o.getClass().getName();
        if (depth == 0 || o.getClass().isArray() || name.startsWith("java") || name.startsWith("android")) {
            return;
        }
        for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    if (f.getType() == int.class) {
                        int v = f.getInt(o);
                        if (v >= 100 && v < 600) {
                            sb.append(" HTTP ").append(v);
                        }
                    } else if (!f.getType().isPrimitive()) {
                        describe(f.get(o), depth - 1, sb);
                    }
                } catch (Throwable ignored) {
                    // not readable, try the next field
                }
            }
        }
    }

    private static void hookDns() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                Object host = param.args.length > 0 ? param.args[0] : null;
                if (host instanceof String && blockedHost(((String) host).toLowerCase(Locale.ROOT))) {
                    logOnce("blocking DNS " + host);
                    param.setThrowable(new UnknownHostException((String) host));
                }
            }
        };
        try {
            XposedBridge.hookAllMethods(InetAddress.class, "getAllByName", hook);
            XposedBridge.hookAllMethods(InetAddress.class, "getByName", hook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "DNS hook: " + t);
        }
    }

    static void blockUrl(String url) {
        if (blockedUrls.size() < 5000) {
            blockedUrls.add(stripQuery(url));
        }
    }

    /** Null when the request may go out, otherwise what matched. */
    static String blockReason(String url) {
        if (!blockedUrls.isEmpty() && blockedUrls.contains(stripQuery(url))) {
            return "unwanted Gecko bundle";
        }
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return null;
        }
        int hostStart = scheme + 3;
        int pathStart = url.indexOf('/', hostStart);
        String host = (pathStart < 0 ? url.substring(hostStart) : url.substring(hostStart, pathStart));
        int colon = host.indexOf(':');
        if (colon >= 0) {
            host = host.substring(0, colon);
        }
        host = host.toLowerCase(Locale.ROOT);
        String path = pathStart < 0 ? "/" : url.substring(pathStart);
        for (String p : OTHER_PATHS) {
            if (path.startsWith(p)) {
                return p;
            }
        }
        if (allowed) {
            return null;
        }
        if (blockedHost(host)) {
            return host;
        }
        for (String p : BLOCKED_PATHS) {
            if (path.startsWith(p)) {
                return p;
            }
        }
        return null;
    }

    static boolean blockedHost(String host) {
        for (String h : BLOCKED_HOSTS) {
            if (h.startsWith(".") ? host.endsWith(h) || host.equals(h.substring(1)) : host.equals(h)) {
                return true;
            }
        }
        // mon.tiktokv.com, mon-va.tiktokv.com, mon16-normal-useast5.tiktokv.us, mon-boot.tiktokv.com ...
        if (host.startsWith("mon.") || host.startsWith("mon-") || host.matches("mon\\d+[.-].*")) {
            for (String d : MONITOR_DOMAINS) {
                if (host.endsWith("." + d)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String stripQuery(String url) {
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }

    private static void logOnce(String line) {
        if (logged.size() < 2000 && logged.add(line)) {
            XposedBridge.log(TAG + line);
        }
    }

    /** Right after Application.attach getApplicationContext() is still null. */
    private static Context app(Context ctx) {
        Context app = ctx.getApplicationContext();
        return app != null ? app : ctx;
    }

    private static String systemProperty(String key) {
        try {
            return (String) XposedHelpers.callStaticMethod(
                    Class.forName("android.os.SystemProperties"), "get", key);
        } catch (Throwable t) {
            return null;
        }
    }
}
