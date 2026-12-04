package io.github.viteax.ttregion;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * What the feed shows and how videos play:
 * - no ads and no LIVE cells in the feed;
 * - no Shop / LIVE / deals tabs and no LIVE button in the top bar;
 * - videos play in the best quality the post has;
 * - "Download" is offered for every video (ShareHook saves it without watermark).
 *
 * Every part is independent: if a TikTok update renames something, only that part stops working.
 */
final class FeedHook {

    private static final String TAG = "TTFeed: ";
    private static final String MODEL = "com.ss.android.ugc.aweme.feed.model.";

    /** Top tabs to hide, by their protocol class (the names are kept: TikTok loads them via SPI). */
    private static final String[] HIDDEN_TABS = {
            "com.ss.android.ugc.aweme.ecommerce.mall.ShopTopTabProtocol",
            "com.ss.android.ugc.aweme.toptab.LiveTabProtocol",
            "com.ss.android.ugc.aweme.poi.transaction.godealstab.host.GoDealsCentralTabProtocol",
    };

    private static final AtomicLong removed = new AtomicLong();
    private static boolean installed;

    private FeedHook() {
    }

    static synchronized void setUp(ClassLoader cl) {
        if (installed || XposedHelpers.findClassIfExists(MODEL + "FeedItemList", cl) == null) {
            return;
        }
        installed = true;
        int ok = 0;
        ok += step("feed filter", () -> hookFeed(cl));
        ok += step("top tabs", () -> hookTabs(cl));
        ok += step("LIVE button", () -> hookLiveButton(cl));
        ok += step("best quality", () -> hookQuality(cl));
        ok += step("saving allowed", () -> hookSave(cl));
        XposedBridge.log(TAG + ok + "/5 parts active");
    }

    private interface Part {
        void run() throws Throwable;
    }

    private static int step(String name, Part part) {
        try {
            part.run();
            return 1;
        } catch (Throwable t) {
            XposedBridge.log(TAG + name + " unavailable: " + t);
            return 0;
        }
    }

    // --- Feed: ads and LIVE cells ----------------------------------------------------------------

    /** Marks a list that is already filtered, so repeated getItems() calls cost one instanceof. */
    private static final class Filtered<T> extends ArrayList<T> {
        Filtered(int capacity) {
            super(capacity);
        }
    }

    private static void hookFeed(ClassLoader cl) {
        Class<?> feed = XposedHelpers.findClass(MODEL + "FeedItemList", cl);
        // Gson fills the field directly; every reader goes through getItems() first.
        XposedHelpers.findAndHookMethod(feed, "getItems", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object items = XposedHelpers.getObjectField(param.thisObject, "items");
                if (items instanceof List && !(items instanceof Filtered)) {
                    XposedHelpers.setObjectField(param.thisObject, "items", filter((List<?>) items));
                }
            }
        });
        // Ads TikTok prefetches for later slots.
        XposedHelpers.findAndHookMethod(feed, "getPreloadAds", XC_MethodReplacement.returnConstant(null));
    }

    private static List<Object> filter(List<?> items) {
        if (TelemetryHook.verbose()) {
            int ads = 0;
            for (Object a : items) {
                if (a != null && unwanted(a)) {
                    ads++;
                }
            }
            XposedBridge.log(TAG + "feed page: " + items.size() + " items, " + ads + " ads / LIVE");
        }
        List<Object> out = new Filtered<>(items.size());
        for (Object aweme : items) {
            if (aweme != null && unwanted(aweme)) {
                long n = removed.incrementAndGet();
                if (n == 1 || n % 50 == 0) {
                    XposedBridge.log(TAG + "removed " + n + " ads / LIVE cells from the feed");
                }
            } else {
                out.add(aweme);
            }
        }
        return out;
    }

    private static boolean unwanted(Object aweme) {
        if (is(aweme, "isAd") || is(aweme, "isSoftAd")) {
            return true;
        }
        try {
            return XposedHelpers.callMethod(aweme, "getRoomFeedCellStruct") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean is(Object target, String method) {
        try {
            return Boolean.TRUE.equals(XposedHelpers.callMethod(target, method));
        } catch (Throwable t) {
            return false;
        }
    }

    // --- Top bar -----------------------------------------------------------------------------------

    private static void hookTabs(ClassLoader cl) {
        Class<?> protocol = XposedHelpers.findClass("com.bytedance.tiktok.homepage.mainfragment.TopTabProtocol", cl);
        Set<Class<?>> hidden = new HashSet<>();
        for (String name : HIDDEN_TABS) {
            Class<?> tab = XposedHelpers.findClassIfExists(name, cl);
            if (tab != null) {
                hidden.add(tab);
                XposedHelpers.findAndHookMethod(tab, "enable", XC_MethodReplacement.returnConstant(false));
            }
        }
        if (hidden.isEmpty()) {
            throw new IllegalStateException("no tab protocols found");
        }
        // With the server's tab config TikTok skips enable(). Every tab list it builds is a
        // Pair(keys, protocols) though, so the hidden ones are dropped from that pair.
        XposedBridge.hookAllConstructors(XposedHelpers.findClass("kotlin.Pair", cl), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object second = param.args.length == 2 ? param.args[1] : null;
                if (!(second instanceof List) || ((List<?>) second).isEmpty()
                        || !protocol.isInstance(((List<?>) second).get(0))) {
                    return;
                }
                List<?> protocols = (List<?>) second;
                Object first = param.args[0];
                List<?> keys = first instanceof List && ((List<?>) first).size() == protocols.size()
                        ? (List<?>) first : null;
                List<Object> keptKeys = new ArrayList<>();
                List<Object> kept = new ArrayList<>();
                for (int i = 0; i < protocols.size(); i++) {
                    Object p = protocols.get(i);
                    if (p != null && hidden.contains(p.getClass())) {
                        continue;
                    }
                    kept.add(p);
                    if (keys != null) {
                        keptKeys.add(keys.get(i));
                    }
                }
                if (kept.size() != protocols.size()) {
                    param.args[1] = kept;
                    if (keys != null) {
                        param.args[0] = keptKeys;
                    }
                }
            }
        });
        if (TelemetryHook.verbose()) {
            Class<?> node = XposedHelpers.findClassIfExists("com.ss.android.ugc.aweme.hometab.base.TopTabNode", cl);
            if (node != null) {
                XposedBridge.hookAllConstructors(node, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        for (Object a : param.args) {
                            if (protocol.isInstance(a)) {
                                XposedBridge.log(TAG + "tab " + a.getClass().getName());
                            }
                        }
                    }
                });
            }
        }
    }

    private static void hookLiveButton(ClassLoader cl) {
        Class<?> icon = XposedHelpers.findClass(
                "com.bytedance.tiktok.homepage.mainfragment.toolbar.LiveIconGenerator", cl);
        XposedHelpers.findAndHookMethod(icon, "enabled", XC_MethodReplacement.returnConstant(false));
    }

    // --- Playback quality ----------------------------------------------------------------------

    /**
     * The player picks one of the post's renditions by network speed. Leaving only the best one per
     * codec makes it always play that; the per-codec split keeps an H.264 fallback for phones
     * without an HEVC decoder.
     */
    private static void hookQuality(ClassLoader cl) {
        Class<?> video = XposedHelpers.findClass(MODEL + "Video", cl);
        XposedHelpers.findAndHookMethod(video, "getBitRate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object result = param.getResult();
                if (result instanceof List && ((List<?>) result).size() > 1) {
                    param.setResult(bestPerCodec((List<?>) result));
                }
            }
        });
    }

    private static List<Object> bestPerCodec(List<?> rates) {
        Object bestHevc = null;
        Object bestAvc = null;
        for (Object r : rates) {
            if (r == null) {
                continue;
            }
            boolean hevc = intOf(r, "isBytevc1") == 1;
            Object best = hevc ? bestHevc : bestAvc;
            if (best == null || intOf(r, "getBitRate") > intOf(best, "getBitRate")) {
                if (hevc) {
                    bestHevc = r;
                } else {
                    bestAvc = r;
                }
            }
        }
        List<Object> out = new ArrayList<>(2);
        if (bestHevc != null) {
            out.add(bestHevc);
        }
        if (bestAvc != null) {
            out.add(bestAvc);
        }
        return out;
    }

    private static int intOf(Object target, String method) {
        try {
            return (Integer) XposedHelpers.callMethod(target, method);
        } catch (Throwable t) {
            return 0;
        }
    }

    // --- Saving ----------------------------------------------------------------------------------

    /**
     * Shows "Download" also where the author turned saving off. The download itself is done by
     * ShareHook: TikTok's own one burns in a watermark and an end card on the phone.
     */
    private static void hookSave(ClassLoader cl) {
        Class<?> aweme = XposedHelpers.findClass(MODEL + "Aweme", cl);
        XposedHelpers.findAndHookMethod(aweme, "isPreventDownload", XC_MethodReplacement.returnConstant(false));
    }
}
