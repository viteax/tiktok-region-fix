package io.github.viteax.ttregion;

import android.content.Context;

import java.io.File;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Disk and traffic TikTok spends on things nobody asked for.
 *
 * Gecko pre-downloads web bundles for LIVE gifts, shopping, the wallet and ad landing pages into
 * files/offlineX – 1.8 GB on a test phone. Those channels are not downloaded any more, and what is
 * already there is deleted; a page that needs one of them loads it from the network instead.
 *
 * Also deletes TikTok's local debug logs (files/logs, ALog), which the server can ask to upload.
 */
final class StorageHook {

    private static final String TAG = "TTStorage: ";

    /** Gecko channel names containing any of these are not kept. */
    private static final String[] UNWANTED_CHANNELS = {
            "live_revenue", "live_ecommerce", "live_interaction_gamepad", "live_user_level",
            "ecommerce", "ecom_", "tiktokec", "shop", "mall", "wallet", "upay",
            "landing_page", "gift", "golden_envelope",
    };

    private static boolean hooked;
    private static boolean cleaned;

    private StorageHook() {
    }

    static synchronized void setUp(ClassLoader cl, Context ctx) {
        if (!hooked && cl != null) {
            hooked = hookGecko(cl);
        }
        if (!cleaned && ctx != null) {
            cleaned = true;
            File files = ctx.getFilesDir();
            new Thread(() -> clean(files), "TTStorage").start();
        }
    }

    static boolean unwanted(String channel) {
        if (channel == null) {
            return false;
        }
        String c = channel.toLowerCase(Locale.ROOT);
        for (String u : UNWANTED_CHANNELS) {
            if (c.contains(u)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gecko asks the UpdatePackage for its package's addresses right before downloading. For an
     * unwanted channel those addresses go to the network filter, which then fails the download.
     */
    private static boolean hookGecko(ClassLoader cl) {
        Class<?> update = XposedHelpers.findClassIfExists("com.bytedance.geckox.model.UpdatePackage", cl);
        if (update == null) {
            return false;
        }
        XC_MethodHook collect = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object pkg = param.getResult();
                if (pkg == null || !unwanted((String) XposedHelpers.getObjectField(param.thisObject, "channel"))) {
                    return;
                }
                Object url = XposedHelpers.getObjectField(pkg, "url");
                if (url instanceof String) {
                    TelemetryHook.blockUrl((String) url);
                }
                Object list = XposedHelpers.getObjectField(pkg, "urlList");
                if (list instanceof List) {
                    for (Object u : (List<?>) list) {
                        if (u instanceof String) {
                            TelemetryHook.blockUrl((String) u);
                        }
                    }
                }
            }
        };
        int n = 0;
        for (String m : new String[]{"getPackage", "getFullPackage", "getPatch"}) {
            n += XposedBridge.hookAllMethods(update, m, collect).size();
        }
        return n > 0;
    }

    private static void clean(File files) {
        long freed = 0;
        // files/offlineX/<access key>/<channel>/...
        File[] keys = new File(files, "offlineX").listFiles();
        if (keys != null) {
            for (File key : keys) {
                File[] channels = key.listFiles();
                if (channels == null) {
                    continue;
                }
                for (File channel : channels) {
                    if (channel.isDirectory() && unwanted(channel.getName())) {
                        freed += delete(channel);
                    }
                }
            }
        }
        File[] logs = new File(files, "logs").listFiles();
        if (logs != null) {
            for (File log : logs) {
                // The file being written now is kept; it goes on the next start.
                if (log.isFile() && System.currentTimeMillis() - log.lastModified() > 60_000) {
                    freed += delete(log);
                }
            }
        }
        if (freed > 0) {
            XposedBridge.log(TAG + "freed " + freed / (1024 * 1024) + " MB");
        }
    }

    private static long delete(File f) {
        long size = 0;
        File[] children = f.isDirectory() ? f.listFiles() : null;
        if (children != null) {
            for (File c : children) {
                size += delete(c);
            }
            f.delete();
            return size;
        }
        size = f.length();
        return f.delete() ? size : 0;
    }
}
