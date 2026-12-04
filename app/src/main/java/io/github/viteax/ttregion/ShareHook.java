package io.github.viteax.ttregion;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Sends the video file (no watermark, H.264 mp4) instead of a link from TikTok's share sheet.
 *
 * 1. TikTok builds an AwemeSharePackage for the post the sheet was opened on – remember that post.
 * 2. The chosen app is started with ACTION_SEND carrying a link – hold it back.
 * 3. Download the clean video, put it into MediaStore and re-send the same intent with the file.
 *
 * Anything unexpected (photo post, live, profile, download error) leaves TikTok's link sharing as is.
 *
 * "Download" in the same sheet saves the clean video to Movies/TikTok instead of TikTok's own copy,
 * which has a watermark and an end card burned in on the phone.
 */
final class ShareHook {

    private static final String TAG = "TTShare: ";
    private static final String AWEME = "com.ss.android.ugc.aweme.feed.model.Aweme";
    private static final String AWEME_PACKAGE = "com.ss.android.ugc.aweme.share.improve.pkg.AwemeSharePackage";
    private static final String HANDLED = "ttshare_handled";
    private static final String FOLDER = Environment.DIRECTORY_MOVIES + "/TTShare/";
    private static final String SAVE_FOLDER = Environment.DIRECTORY_MOVIES + "/TikTok/";
    /** The sheet's "Download" item; the UI languages used in the family. */
    private static final Set<String> DOWNLOAD_LABELS = new HashSet<>(Arrays.asList(
            "download", "save video", "скачать", "сохранить", "сохранить видео", "загрузить"));
    private static final long SHEET_TTL_MS = 60_000;
    private static final long KEEP_FILES_SEC = 24 * 60 * 60;

    private static volatile Object sharedAweme;
    private static volatile long sharedAt;
    private static boolean installed;

    private ShareHook() {
    }

    /** Called once TikTok's classes are loadable (see RegionHook); later calls do nothing. */
    static void setUp(Context ctx) {
        synchronized (ShareHook.class) {
            if (installed) {
                return;
            }
            installed = true;
        }
        try {
            hookSharePackage(ctx.getClassLoader());
            hookStartActivity();
            hookDownloadClick();
            XposedBridge.log(TAG + "ready in TikTok " + tiktokVersion(ctx));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "install failed in TikTok " + tiktokVersion(ctx) + ": " + t);
            // Without adb nobody sees the log, so say it on screen: otherwise sharing silently stays a link.
            String text = "TikTok Region Fix: отправка видео файлом не работает с TikTok " + tiktokVersion(ctx)
                    + ", будет уходить ссылка (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")";
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> Toast.makeText(app, text, Toast.LENGTH_LONG).show(), 3000);
        }
    }

    private static String tiktokVersion(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void hookSharePackage(ClassLoader cl) {
        Class<?> awemePackage = XposedHelpers.findClass(AWEME_PACKAGE, cl);
        Class<?> aweme = XposedHelpers.findClass(AWEME, cl);
        XposedBridge.hookAllConstructors(awemePackage, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                // The post may be assigned after construction, so keep the package and read it later.
                sharedAweme = new Pending(param.thisObject, aweme);
                sharedAt = System.currentTimeMillis();
            }
        });
        // A sheet for anything else (profile, live, sound) must not resend the previous video.
        Class<?> base = awemePackage.getSuperclass();
        if (base != null && base != Object.class) {
            XposedBridge.hookAllConstructors(base, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!awemePackage.isInstance(param.thisObject)) {
                        sharedAweme = null;
                    }
                }
            });
        }
        XposedBridge.log(TAG + "watching " + awemePackage.getName() + " (base " + base + ")");
    }

    /** A share package whose post is looked up by type, not by an obfuscated field name. */
    private static final class Pending {
        private final Object sharePackage;
        private final Class<?> awemeClass;

        Pending(Object sharePackage, Class<?> awemeClass) {
            this.sharePackage = sharePackage;
            this.awemeClass = awemeClass;
        }

        Object aweme() {
            for (Class<?> c = sharePackage.getClass(); c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object value = f.get(sharePackage);
                        if (awemeClass.isInstance(value)) {
                            return value;
                        }
                    } catch (Throwable ignored) {
                        // unreadable field – keep looking
                    }
                }
            }
            return null;
        }
    }

    private static void hookStartActivity() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (takeOver((Context) param.thisObject, (Intent) param.args[0])) {
                        param.setResult(null);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "intercept failed: " + t);
                }
            }
        };
        XposedHelpers.findAndHookMethod(Activity.class, "startActivityForResult",
                Intent.class, int.class, Bundle.class, hook);
        XposedHelpers.findAndHookMethod("android.app.ContextImpl", null, "startActivity",
                Intent.class, Bundle.class, hook);
    }

    /** Returns true when the original launch must be cancelled. */
    private static boolean takeOver(Context ctx, Intent original) {
        Object pending = sharedAweme;
        if (original == null || pending == null || System.currentTimeMillis() - sharedAt > SHEET_TTL_MS
                || original.getBooleanExtra(HANDLED, false)) {
            return false;
        }
        boolean chooser = Intent.ACTION_CHOOSER.equals(original.getAction());
        Intent send = chooser ? original.<Intent>getParcelableExtra(Intent.EXTRA_INTENT) : original;
        // Logged so that an app TikTok opens some other way (deep link) can be diagnosed.
        XposedBridge.log(TAG + "launch while sharing: " + original.getAction() + " pkg="
                + (send == null ? null : send.getPackage()) + " cmp=" + (send == null ? null : send.getComponent()));
        if (send == null || !Intent.ACTION_SEND.equals(send.getAction())) {
            return false;
        }
        CharSequence text = send.getCharSequenceExtra(Intent.EXTRA_TEXT);
        boolean hasLink = text != null && text.toString().contains("tiktok.com/");
        if (!hasLink && !send.hasExtra(Intent.EXTRA_STREAM)) {
            return false;
        }
        Object aweme = ((Pending) pending).aweme();
        if (aweme == null || call(aweme, "getPhotoModeImageInfo") != null) {
            return false;
        }
        List<String> urls = videoUrls(aweme);
        if (urls.isEmpty()) {
            XposedBridge.log(TAG + "no video url in the post");
            return false;
        }
        String id = String.valueOf(call(aweme, "getAid"));
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        Handler main = new Handler(Looper.getMainLooper());
        main.post(() -> Toast.makeText(app, "Готовлю видео…", Toast.LENGTH_SHORT).show());
        sharedAweme = null;
        new Thread(() -> {
            try {
                Uri file = download(app, urls, id, FOLDER, true);
                main.post(() -> launch(ctx, app, withFile(send, file, chooser)));
            } catch (Throwable t) {
                XposedBridge.log(TAG + "download failed: " + t);
                main.post(() -> {
                    Toast.makeText(app, "Не вышло скачать видео, отправляю ссылку", Toast.LENGTH_LONG).show();
                    launch(ctx, app, new Intent(original).putExtra(HANDLED, true));
                });
            }
        }, "TTShare").start();
        return true;
    }

    private static Intent withFile(Intent send, Uri file, boolean chooser) {
        Intent out = new Intent(Intent.ACTION_SEND)
                .setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, file)
                .putExtra(HANDLED, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        out.setClipData(ClipData.newRawUri("video", file));
        // Keep only the target app: the original activity may accept text but not video.
        String target = send.getComponent() != null ? send.getComponent().getPackageName() : send.getPackage();
        if (target != null) {
            out.setPackage(target);
        }
        if (chooser || target == null) {
            return Intent.createChooser(out, null).putExtra(HANDLED, true);
        }
        return out;
    }

    private static void launch(Context ctx, Context app, Intent intent) {
        boolean alive = ctx instanceof Activity && !((Activity) ctx).isFinishing() && !((Activity) ctx).isDestroyed();
        try {
            if (alive) {
                ctx.startActivity(intent);
            } else {
                app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "launch failed: " + t);
            Toast.makeText(app, "Приложение не приняло видео, оно лежит в Movies/TTShare", Toast.LENGTH_LONG).show();
        }
    }

    /** A tap on "Download" in the share sheet of a video: save the clean file ourselves. */
    private static void hookDownloadClick() {
        XposedHelpers.findAndHookMethod(View.class, "performClick", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object pending = sharedAweme;
                if (pending == null || System.currentTimeMillis() - sharedAt > SHEET_TTL_MS) {
                    return;
                }
                View item = (View) param.thisObject;
                CharSequence label = label(item, 3);
                if (label == null || !DOWNLOAD_LABELS.contains(label.toString().trim().toLowerCase(Locale.ROOT))) {
                    return;
                }
                Object aweme = ((Pending) pending).aweme();
                if (aweme == null || call(aweme, "getPhotoModeImageInfo") != null) {
                    return; // photo posts: TikTok's own download
                }
                // Saving may use HEVC (1080p where H.264 stops at 576p); sharing stays H.264 for old players.
                List<String> urls = bestUrls(aweme, true);
                if (urls.isEmpty()) {
                    return;
                }
                param.setResult(true);
                closeSheet(item);
                save(item.getContext(), urls, String.valueOf(call(aweme, "getAid")));
            }
        });
    }

    private static void save(Context ctx, List<String> urls, String id) {
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        Handler main = new Handler(Looper.getMainLooper());
        Toast.makeText(app, "Сохраняю видео…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                download(app, urls, id, SAVE_FOLDER, false);
                main.post(() -> Toast.makeText(app, "Сохранено в Movies/TikTok", Toast.LENGTH_SHORT).show());
            } catch (Throwable t) {
                XposedBridge.log(TAG + "save failed: " + t);
                main.post(() -> Toast.makeText(app, "Не вышло сохранить видео (проверьте VPN)", Toast.LENGTH_LONG).show());
            }
        }, "TTSave").start();
    }

    /** The item's visible text: the view itself or a TextView inside it. */
    private static CharSequence label(View v, int depth) {
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            return t != null && t.length() > 0 ? t : null;
        }
        if (v.getContentDescription() != null && v.getContentDescription().length() > 0) {
            return v.getContentDescription();
        }
        if (depth > 0 && v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                CharSequence t = label(g.getChildAt(i), depth - 1);
                if (t != null) {
                    return t;
                }
            }
        }
        return null;
    }

    /** Like the Back key: the sheet is a dialog or a fragment, both close on it. */
    private static void closeSheet(View item) {
        try {
            View root = item.getRootView();
            root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
            root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "sheet not closed: " + t);
        }
    }

    /** The highest-bitrate rendition first (H.264 only unless hevc), then the usual playback addresses. */
    private static List<String> bestUrls(Object aweme, boolean hevc) {
        List<String> out = new ArrayList<>();
        Object video = call(aweme, "getVideo");
        Object rates = video == null ? null : call(video, "getBitRate");
        if (rates instanceof List) {
            Object best = null;
            int bestRate = -1;
            for (Object r : (List<?>) rates) {
                Object codec = r == null ? null : call(r, "isBytevc1");
                Object rate = r == null ? null : call(r, "getBitRate");
                boolean usable = hevc || Integer.valueOf(0).equals(codec);
                if (usable && rate instanceof Integer && (Integer) rate > bestRate) {
                    best = r;
                    bestRate = (Integer) rate;
                }
            }
            Object address = best == null ? null : call(best, "getPlayAddr");
            Object list = address == null ? null : call(address, "getUrlList");
            if (list instanceof List) {
                for (Object url : (List<?>) list) {
                    if (url instanceof String && ((String) url).startsWith("http")) {
                        out.add((String) url);
                    }
                }
            }
        }
        for (String url : videoUrls(aweme)) {
            if (!out.contains(url)) {
                out.add(url);
            }
        }
        return out;
    }

    /** Clean playback addresses, H.264 first; getDownloadAddr is the watermarked one and is not used. */
    private static List<String> videoUrls(Object aweme) {
        List<String> out = new ArrayList<>();
        Object video = call(aweme, "getVideo");
        if (video == null) {
            return out;
        }
        for (String getter : new String[]{"getPlayAddrH264", "getPlayAddr"}) {
            Object address = call(video, getter);
            Object list = address == null ? null : call(address, "getUrlList");
            if (list instanceof List) {
                for (Object url : (List<?>) list) {
                    if (url instanceof String && ((String) url).startsWith("http") && !out.contains(url)) {
                        out.add((String) url);
                    }
                }
            }
        }
        return out;
    }

    private static Object call(Object target, String method) {
        try {
            return XposedHelpers.callMethod(target, method);
        } catch (Throwable t) {
            XposedBridge.log(TAG + target.getClass().getSimpleName() + "." + method + " unavailable: " + t);
            return null;
        }
    }

    private static Uri download(Context ctx, List<String> urls, String id, String folder, boolean temporary)
            throws IOException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw new IOException("needs Android 10+");
        }
        ContentResolver resolver = ctx.getContentResolver();
        Uri collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        if (temporary) {
            deleteOld(resolver, collection);
        }
        Uri saved = findSaved(resolver, collection, id, folder);
        if (saved != null) {
            XposedBridge.log(TAG + "reusing the saved copy of " + id);
            return saved;
        }

        IOException last = null;
        // Every entry is a CDN mirror or a fallback rendition of the same video.
        for (String url : urls) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "tiktok_" + id + ".mp4");
            values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri item = resolver.insert(collection, values);
            if (item == null) {
                throw new IOException("MediaStore insert failed");
            }
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(20_000);
                connection.setRequestProperty("Referer", "https://www.tiktok.com/");
                if (connection.getResponseCode() != 200) {
                    throw new IOException("HTTP " + connection.getResponseCode());
                }
                long size = 0;
                try (InputStream in = connection.getInputStream();
                     OutputStream out = resolver.openOutputStream(item)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int n; (n = in.read(buffer)) != -1; ) {
                        out.write(buffer, 0, n);
                        size += n;
                    }
                }
                long expected = connection.getContentLengthLong();
                if (size == 0 || (expected > 0 && size != expected)) {
                    throw new IOException("incomplete: " + size + " of " + expected);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(item, done, null, null);
                XposedBridge.log(TAG + "saved " + size + " bytes for " + id);
                return item;
            } catch (IOException e) {
                last = e;
                resolver.delete(item, null, null);
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
        throw last != null ? last : new IOException("no urls");
    }

    /** The copy from an earlier share of the same post, so the gallery gets one file per video. */
    private static Uri findSaved(ContentResolver resolver, Uri collection, String id, String folder) {
        String where = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME
                + "=? AND " + MediaStore.MediaColumns.IS_PENDING + "=0 AND " + MediaStore.MediaColumns.SIZE + ">0";
        String[] args = {folder, "tiktok_" + id + ".mp4"};
        try (android.database.Cursor cursor = resolver.query(
                collection, new String[]{MediaStore.MediaColumns._ID}, where, args, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                Uri item = ContentUris.withAppendedId(collection, cursor.getLong(0));
                // The row can outlive a file removed behind MediaStore's back.
                resolver.openFileDescriptor(item, "r").close();
                return item;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "saved copy unusable: " + t);
        }
        return null;
    }

    /** The shared copies are temporary: drop the ones older than a day. Only touches Movies/TTShare. */
    private static void deleteOld(ContentResolver resolver, Uri collection) {
        String where = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DATE_ADDED + "<?";
        String[] args = {FOLDER, String.valueOf(System.currentTimeMillis() / 1000 - KEEP_FILES_SEC)};
        try (android.database.Cursor cursor = resolver.query(
                collection, new String[]{MediaStore.MediaColumns._ID}, where, args, null)) {
            while (cursor != null && cursor.moveToNext()) {
                resolver.delete(ContentUris.withAppendedId(collection, cursor.getLong(0)), null, null);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "cleanup failed: " + t);
        }
    }
}
