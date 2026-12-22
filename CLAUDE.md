# TikTok Region Fix

Xposed module (Vector/LSPosed, LSPatch) for TikTok: spoofs SIM/network country, cuts monitoring and third-party trackers,
cleans the feed, privacy and storage, shares/saves videos without watermark. User docs: README.md (Russian).

## Build, run, test
- No Android SDK on the laptop: build in CI on a branch – `gh workflow run build.yml --ref <branch>`, then
  `gh run download <id> -D <dir>`. A `v*` tag publishes a release.
- Test phone: rooted Galaxy S22 (adb serial RF8T11A0CQT), Magisk + Vector, module scoped to TikTok.
  `adb install -r <apk>`, `am force-stop com.zhiliaoapp.musically`, relaunch; logs: `adb logcat | grep -E "TT[A-Z][a-z]+:"`.
- Diagnostics: `adb shell setprop debug.ttregion.net 1` (every TTNet URL once, feed page ad counts, tab list);
  the outcome of every watch report is logged too. `debug.ttregion.telemetry 1` turns the telemetry part off. Both reset on reboot.

## TikTok internals (checked on 48.1.2)
- All TTNet/retrofit requests pass `com.bytedance.retrofit2.SsHttpCall.getResponseWithInterceptorChain()`;
  request in field `originalRequest`, URL in its field `url`.
- Events: `com.ss.android.common.applog.AppLog` and `com.bytedance.applog.AppLog`, static, readable names.
  Do not block them, `/service/2/app_log` or `/aweme/v1/aweme/stats`: recommendations learn from them (v0.3.0-v0.4.0 did).
- Feed: `feed.model.FeedItemList` field `items`; `Aweme.isAd()/isSoftAd()/getRoomFeedCellStruct()`; `Video.getBitRate()`.
- Top tabs: subclasses of `com.bytedance.tiktok.homepage.mainfragment.TopTabProtocol`. With the server tab
  config TikTok ignores `enable()`; every tab list is a `kotlin.Pair(keys, protocols)` – filtered there.
- TikTok's own "Download" burns in the watermark and end card on the phone; flags like `without_watermark`
  and swapping `getDownloadAddr` do not help – ShareHook downloads the file itself.
- Gecko bundles (`files/offlineX`): `com.bytedance.geckox.model.UpdatePackage` (`channel`, package `url`/`urlList`).
- Never block `/service/2/device_register/`, `dsign`, `mssdk` (login / anti-fraud).

## Inspecting a new TikTok build
Pull `base.apk`, unzip `classes*.dex`, find the defining dex with a small class_defs parser, then
`jadx --single-class <name> --single-class-output <dir> classesN.dex` (whole-APK decompile is not needed).
Callers of an obfuscated method: scan code_items for invoke opcodes referencing its method_id.

## Traps
- Bash heredocs on this laptop turn `"\n"` inside embedded Java into a real newline – edit Java with the
  Edit/Write tools or a script file.
- `cmd`-style quoting through `adb shell content delete --where` fails ("Invalid token"); delete media with `rm`
  on /sdcard (FUSE updates MediaStore).
