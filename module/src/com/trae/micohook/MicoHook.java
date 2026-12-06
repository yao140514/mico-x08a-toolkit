package com.trae.micohook;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Runtime hooks for com.xiaomi.micolauncher.
 *
 * 1. "我的应用" (getAppListByType("mine")) is merged with every installed,
 *    launchable package on the device, so sideloaded apps show up.
 * 2. The app grid binds an empty icon URL for those items, so the real
 *    PackageManager icon is filled in afterwards.
 * 3. The screensaver pictorial URL and its title/subtitle can be overridden.
 */
public class MicoHook implements IXposedHookLoadPackage {

    private static final String TAG = "[MicoHook] ";
    private static final String LAUNCHER_PKG = "com.xiaomi.micolauncher";
    private static final int ICON_TAG_KEY = 0x4D49434F;

    private static final String PREFS_NAME = "mico_screensaver_custom";
    private static final String PREFS_KEY = "custom_image_url";
    private static final String DEFAULT_CONFIG_URL = "https://mico.yao0514.top/device.json";
    private static final String CONFIG_CACHE_PATH =
            "/data/data/com.xiaomi.micolauncher/files/mico_device_config.json";

    private static final String[] CONFIG_URL_FILES = new String[]{
            "/sdcard/mico_config_url.txt",
            "/storage/emulated/0/mico_config_url.txt",
            "/data/local/tmp/mico_config_url"
    };

    private static final String[] URL_FILES = new String[]{
            "/data/data/com.xiaomi.micolauncher/files/mico_screensaver_url",
            "/data/user/0/com.xiaomi.micolauncher/files/mico_screensaver_url",
            "/sdcard/mico_screensaver_url.txt",
            "/storage/emulated/0/mico_screensaver_url.txt",
            "/data/local/tmp/mico_screensaver_url"
    };

    private static final String[] TEXT_FILES = new String[]{
            "/data/data/com.xiaomi.micolauncher/files/mico_screensaver_text",
            "/data/user/0/com.xiaomi.micolauncher/files/mico_screensaver_text",
            "/sdcard/mico_screensaver_text.txt",
            "/storage/emulated/0/mico_screensaver_text.txt",
            "/data/local/tmp/mico_screensaver_text"
    };

    private static volatile List<PackageInfo> sInstalledCache;
    private static volatile long sInstalledCacheTime;
    private static volatile int sLastAddedCount = -1;

    private static final Map<Object, Integer> sUrlAssignments =
            new IdentityHashMap<Object, Integer>();
    private static int sUrlAssignCounter;

    private static volatile List<String> sCachedUrls;
    private static volatile long sLastFileCheck;
    private static volatile String sLastLoggedUrls;
    private static volatile String[] sCachedText;
    private static volatile long sLastTextCheck;
    private static volatile String sLastLoggedText;
    private static volatile boolean sReceiverRegistered;

    private static volatile List<String> sRemoteUrls = Collections.emptyList();
    private static volatile String sRemoteTitle;
    private static volatile String sRemoteSubtitle;
    private static volatile boolean sRemoteLoaded;
    private static volatile boolean sFetchStarted;
    private static volatile String sLastRemoteLog;
    private static volatile List<RemoteImage> sRemoteImages = Collections.emptyList();
    private static final Map<Object, RemoteImage> sImageAssignments =
            new IdentityHashMap<Object, RemoteImage>();
    private static int sImageAssignCounter;
    private static volatile String sRenderMode = "inject";
    private static volatile boolean sLoggedInjectedUrl;
    private static volatile boolean sLoggedInjectedList;

    private static volatile String sRemoteLink;
    private static volatile List<String> sRemoteHiddenApps = Collections.emptyList();
    private static volatile long sRemoteAppsRev = -1L;
    private static volatile long sLastReportedAppsRev = -1L;
    private static volatile long sLastAppsReportAt;
    private static volatile long sLastRev = -1L;
    private static volatile long sLastShellSeq = -1L;
    private static final Set<String> sExecutedShells =
            Collections.synchronizedSet(new LinkedHashSet<String>());
    private static final String SHELL_STATE_PATH =
            "/data/data/com.xiaomi.micolauncher/files/mico_shell_state.json";
    private static volatile boolean sShellStateLoaded;
    private static volatile boolean sHasShellState;
    private static volatile boolean sFirstShellPoll = true;
    private static volatile boolean sMainProcess;

    private static final String VIA_PACKAGE = "mark.via";
    private static volatile boolean sScreenControlActive;
    private static volatile Thread sScreenCaptureThread;
    private static volatile Thread sScreenInputThread;
    private static volatile int sScreenWidth;
    private static volatile int sScreenHeight;
    private static volatile long sLastScreenErrorLog;
    private static volatile boolean sViaChecked;
    private static volatile boolean sViaAvailable;
    private static volatile String sLastJumpUrl = "";
    private static volatile long sLastJumpAt;

    /**
     * Injected pictorials are mutated in place, so a snapshot of the original
     * fields is kept to make the injection fully reversible (restore stock
     * pictorial when the screensaver is switched off or all images are deleted).
     */
    private static final Map<Object, Map<String, Object>> sOriginalFields =
            new IdentityHashMap<Object, Map<String, Object>>();
    private static volatile List<?> sLastInjectedList;
    private static final Object FIELD_MISSING = new Object();
    private static final String[] INJECT_FIELDS = new String[]{
            "url", "type", "title", "subTitle",
            "videoInfoList", "adInfo", "isAd", "jumpUrl"
    };

    private static final Map<Activity, View> sOverlays =
            Collections.synchronizedMap(new WeakHashMap<Activity, View>());
    private static final Map<Activity, Integer> sContentVisibility =
            Collections.synchronizedMap(new WeakHashMap<Activity, Integer>());
    private static final Map<Activity, Boolean> sPictorialScreens =
            Collections.synchronizedMap(new WeakHashMap<Activity, Boolean>());
    private static volatile WeakReference<Activity> sCurrentScreensaver =
            new WeakReference<Activity>(null);
    private static volatile Bitmap sOverlayBitmap;
    private static volatile String sOverlayBitmapUrl;
    private static volatile int sOverlayIndex;

    private static final class RemoteImage {
        final String url;
        final String title;
        final String subtitle;
        final String link;

        RemoteImage(String url, String title, String subtitle) {
            this(url, title, subtitle, "");
        }

        RemoteImage(String url, String title, String subtitle, String link) {
            this.url = url;
            this.title = title == null ? "" : title;
            this.subtitle = subtitle == null ? "" : subtitle;
            this.link = link == null ? "" : link;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !LAUNCHER_PKG.equals(lpparam.packageName)) {
            return;
        }
        sMainProcess = lpparam.processName == null
                || lpparam.processName.equals(LAUNCHER_PKG);
        log("loaded, process=" + lpparam.processName
                + (sMainProcess ? " (main)" : " (secondary)"));
        try {
            hookAppList(lpparam.classLoader);
        } catch (Throwable t) {
            log("hookAppList failed: " + t);
        }
        try {
            hookAppIcon(lpparam.classLoader);
        } catch (Throwable t) {
            log("hookAppIcon failed: " + t);
        }
        try {
            hookScreensaver(lpparam.classLoader);
        } catch (Throwable t) {
            log("hookScreensaver failed: " + t);
        }
        try {
            hookJumpDispatch(lpparam.classLoader);
        } catch (Throwable t) {
            log("hookJumpDispatch failed: " + t);
        }
        try {
            hookPictorialClick(lpparam.classLoader);
        } catch (Throwable t) {
            log("hookPictorialClick failed: " + t);
        }
        try {
            hookBlockedLinkToast(lpparam.classLoader);
        } catch (Throwable t) {
            log("hookBlockedLinkToast failed: " + t);
        }
        try {
            hookApplicationCreate();
        } catch (Throwable t) {
            log("hookApplicationCreate failed: " + t);
        }
        try {
            startConfigFetcher();
        } catch (Throwable t) {
            log("startConfigFetcher failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // 1. "我的应用" -> all installed launchable apps
    // ------------------------------------------------------------------

    private void hookAppList(ClassLoader classLoader) {
        final Class<?> managerClass = XposedHelpers.findClass(
                "com.xiaomi.micolauncher.feature.appscreen.data.SkillDataManager", classLoader);
        final Class<?> appInfoClass = XposedHelpers.findClass(
                "com.xiaomi.mico.appstore.bean.AppInfo", classLoader);

        XposedBridge.hookAllMethods(managerClass, "getAppListByType", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length < 1) {
                    return;
                }
                if (!"mine".equals(param.args[0])) {
                    return;
                }
                try {
                    Application app = currentApp();
                    if (app == null) {
                        return;
                    }
                    PackageManager pm = app.getPackageManager();
                    long now = System.currentTimeMillis();
                    List<PackageInfo> installed = sInstalledCache;
                    if (installed == null || now - sInstalledCacheTime > 10000L) {
                        installed = pm.getInstalledPackages(0);
                        sInstalledCache = installed;
                        sInstalledCacheTime = now;
                    }
                    if (installed == null) {
                        return;
                    }

                    Object result = param.getResult();
                    List<Object> merged = new ArrayList<Object>();
                    if (result instanceof List) {
                        merged.addAll((List<?>) result);
                    }

                    int added = 0;
                    for (PackageInfo packageInfo : installed) {
                        try {
                            if (packageInfo == null) {
                                continue;
                            }
                            String pkg = packageInfo.packageName;
                            if (TextUtils.isEmpty(pkg) || LAUNCHER_PKG.equals(pkg)) {
                                continue;
                            }
                            if (pm.getLaunchIntentForPackage(pkg) == null) {
                                continue;
                            }
                            if (containsPackage(merged, pkg)) {
                                continue;
                            }

                            String label = pkg;
                            try {
                                ApplicationInfo appInfo = packageInfo.applicationInfo;
                                if (appInfo == null) {
                                    appInfo = pm.getApplicationInfo(pkg, 0);
                                }
                                if (appInfo != null) {
                                    label = appInfo.loadLabel(pm).toString();
                                }
                            } catch (Throwable ignored) {
                            }

                            Object info = XposedHelpers.newInstance(appInfoClass,
                                    "", label, pkg, "", "", "3rd_party");
                            XposedHelpers.callMethod(info, "setChannel", "mico");
                            XposedHelpers.callMethod(info, "setOnlineStatus", "online");
                            XposedHelpers.callMethod(info, "setModeType", "GENERAL");
                            long key = ((long) pkg.hashCode()) | 0x4000000000000000L;
                            XposedHelpers.callMethod(info, "setAppKey", Long.valueOf(key));
                            XposedHelpers.callMethod(info, "setRemovable", Boolean.FALSE);
                            XposedHelpers.callMethod(info, "setHidden", Boolean.FALSE);

                            merged.add(info);
                            added++;
                        } catch (Throwable ignored) {
                        }
                    }

                    int removed = 0;
                    List<String> hidden = sRemoteHiddenApps;
                    if (hidden != null && !hidden.isEmpty()) {
                        Iterator<Object> iterator = merged.iterator();
                        while (iterator.hasNext()) {
                            String pkg = packageOf(iterator.next());
                            if (pkg != null && hidden.contains(pkg)) {
                                iterator.remove();
                                removed++;
                            }
                        }
                    }

                    if (added > 0 || removed > 0) {
                        param.setResult(merged);
                        if (added != sLastAddedCount) {
                            sLastAddedCount = added;
                            log("\"mine\" list: added " + added + " installed app(s)"
                                    + (removed > 0 ? ", hidden " + removed : ""));
                        }
                    }
                } catch (Throwable t) {
                    log("getAppListByType hook error: " + t);
                }
            }
        });
    }

    private static boolean containsPackage(List<Object> list, String pkg) {
        for (Object item : list) {
            if (pkg.equals(packageOf(item))) {
                return true;
            }
        }
        return false;
    }

    private static String packageOf(Object item) {
        if (item == null) {
            return null;
        }
        try {
            Object value = XposedHelpers.callMethod(item, "getPackageName");
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 2. Fill the real app icon when iconUrl is empty
    // ------------------------------------------------------------------

    private void hookAppIcon(ClassLoader classLoader) {
        Class<?> holderClass = XposedHelpers.findClass(
                "com.xiaomi.micolauncher.feature.appscreen.viewholder.j", classLoader);

        XposedBridge.hookAllMethods(holderClass, "l", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length != 2 || param.args[0] == null) {
                    return;
                }
                try {
                    Object contextObject = XposedHelpers.getObjectField(param.thisObject, "c");
                    Object imageObject = XposedHelpers.getObjectField(param.thisObject, "i");
                    if (!(contextObject instanceof Context) || !(imageObject instanceof ImageView)) {
                        return;
                    }
                    final Context context = (Context) contextObject;
                    final ImageView imageView = (ImageView) imageObject;
                    String pkg = (String) XposedHelpers.callMethod(param.args[0], "getPackageName");
                    String iconUrl = (String) XposedHelpers.callMethod(param.args[0], "getIconUrl");

                    // Always refresh the tag so a pending runnable of a recycled
                    // view cannot overwrite the icon of the new item.
                    imageView.setTag(ICON_TAG_KEY, pkg);

                    if (TextUtils.isEmpty(iconUrl) && !TextUtils.isEmpty(pkg)) {
                        final String finalPkg = pkg;
                        setAppIcon(context, imageView, finalPkg);
                        imageView.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                Object tag = imageView.getTag(ICON_TAG_KEY);
                                if (finalPkg.equals(tag)) {
                                    setAppIcon(context, imageView, finalPkg);
                                }
                            }
                        }, 500L);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void setAppIcon(Context context, ImageView imageView, String pkg) {
        try {
            Drawable drawable = context.getPackageManager().getApplicationIcon(pkg);
            if (drawable != null) {
                imageView.setImageDrawable(drawable);
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 3. Screensaver custom image URL
    // ------------------------------------------------------------------

    private void hookScreensaver(ClassLoader classLoader) {
        Class<?> pictorialClass = XposedHelpers.findClass(
                "com.xiaomi.mico.screensaver.data.entity.Picture$Pictorial", classLoader);

        XposedBridge.hookAllMethods(pictorialClass, "getUrl", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    RemoteImage assigned = getAssignedImage(param.thisObject);
                    if (assigned != null) {
                        String url = assigned.url.replace("{i}",
                                String.valueOf(System.identityHashCode(param.thisObject)));
                        if (!sLoggedInjectedUrl) {
                            sLoggedInjectedUrl = true;
                            log("getUrl injected: " + url);
                        }
                        param.setResult(url);
                        return;
                    }
                    List<String> urls = getCustomUrls();
                    if (urls.isEmpty()) {
                        return;
                    }
                    int index = 0;
                    if (urls.size() > 1 || urls.get(0).contains("{i}")) {
                        index = assignedIndex(param.thisObject);
                    }
                    int slot = index % urls.size();
                    String url = urls.get(slot).replace("{i}", String.valueOf(index));
                    param.setResult(url);
                } catch (Throwable t) {
                    log("getUrl hook error: " + t);
                }
            }
        });

        hookTextGetter(pictorialClass, "getTitle", 0);
        hookTextGetter(pictorialClass, "getSubTitle", 1);
        hookInjectGetters(pictorialClass);
        hookPictorialList(classLoader);
        log("pictorial hooks installed");
        hookScreensaverOverlay(classLoader);
    }

    private void hookInjectGetters(Class<?> pictorialClass) {
        hookForceResult(pictorialClass, "getType", "picture");
        hookForceResult(pictorialClass, "isVideo", Boolean.FALSE);
        hookForceResult(pictorialClass, "isPicture", Boolean.TRUE);
        hookForceResult(pictorialClass, "getVideoInfoList", Collections.emptyList());
        hookForceResult(pictorialClass, "getRes480", null);
        hookForceResult(pictorialClass, "isAd", Boolean.FALSE);
        hookForceResult(pictorialClass, "getAdInfo", null);
        hookJumpUrl(pictorialClass);
    }

    private void hookJumpUrl(Class<?> pictorialClass) {
        XposedBridge.hookAllMethods(pictorialClass, "getJumpUrl", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!isInjectEnabled()) {
                    return;
                }
                String link = linkFor(param.thisObject);
                String result = link == null ? "" : link;
                if (!TextUtils.isEmpty(result)) {
                    // xe.x.k() calls getJumpUrl() right before it decides to show
                    // the misleading "intent_parse_failed" toast, so remembering
                    // the last non-empty value lets us rescue that exact click.
                    sLastJumpUrl = result;
                    sLastJumpAt = System.currentTimeMillis();
                }
                param.setResult(result);
            }
        });
    }

    private static String linkFor(Object pictorial) {
        RemoteImage assigned = getAssignedImage(pictorial);
        if (assigned != null && !TextUtils.isEmpty(assigned.link)) {
            return assigned.link;
        }
        return sRemoteLink == null ? "" : sRemoteLink;
    }

    private void hookForceResult(Class<?> clazz, String method, final Object value) {
        XposedBridge.hookAllMethods(clazz, method, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (isInjectEnabled()) {
                    param.setResult(value);
                }
            }
        });
    }

    private static boolean isInjectEnabled() {
        return "inject".equals(sRenderMode) && sRemoteLoaded && !sRemoteImages.isEmpty();
    }

    private void hookPictorialList(ClassLoader classLoader) {
        try {
            Class<?> stateClass = XposedHelpers.findClass(
                    "com.xiaomi.mico.screensaver.viewmodel.h0", classLoader);
            XposedBridge.hookAllMethods(stateClass, "a", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length != 1) {
                            return;
                        }
                        Object value = param.args[0];
                        if (value instanceof List) {
                            injectPictorialList((List<?>) value);
                        }
                    } catch (Throwable t) {
                        log("inject list hook: " + t);
                    }
                }
            });
            log("inject list hook installed");
        } catch (Throwable t) {
            log("inject list hook failed: " + t);
        }
    }

    private static void injectPictorialList(List<?> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        if (!isInjectEnabled()) {
            restorePictorialList(list);
            return;
        }
        List<?> previous = sLastInjectedList;
        if (previous != null && previous != list) {
            // The ViewModel created a new list; undo the old one and drop its
            // snapshots so a stale list can never leak custom fields.
            restorePictorialList(previous);
        }
        sLastInjectedList = list;

        int injected = 0;
        for (Object item : list) {
            try {
                RemoteImage image = getAssignedImage(item);
                if (image == null) {
                    continue;
                }
                String title = image.title;
                String subtitle = image.subtitle;
                if (TextUtils.isEmpty(title) || TextUtils.isEmpty(subtitle)) {
                    String[] global = getCustomText();
                    if (global != null) {
                        if (TextUtils.isEmpty(title)) {
                            title = global[0];
                        }
                        if (TextUtils.isEmpty(subtitle)) {
                            subtitle = global[1];
                        }
                    }
                }

                rememberOriginalFields(item);
                String url = image.url.replace("{i}",
                        String.valueOf(System.identityHashCode(item)));
                setField(item, "url", url);
                setField(item, "type", "picture");
                setField(item, "title", title);
                setField(item, "subTitle", subtitle);
                setField(item, "videoInfoList", null);
                setField(item, "adInfo", null);
                setField(item, "isAd", Boolean.FALSE);
                setField(item, "jumpUrl", linkFor(item));
                injected++;
            } catch (Throwable t) {
                log("inject item: " + t);
            }
        }
        if (injected > 0 && !sLoggedInjectedList) {
            sLoggedInjectedList = true;
            log("injected pictorial list: " + injected + " item(s)");
        }
    }

    private static void rememberOriginalFields(Object item) {
        synchronized (sOriginalFields) {
            if (sOriginalFields.containsKey(item)) {
                return;
            }
            Map<String, Object> snapshot = new HashMap<String, Object>();
            for (String name : INJECT_FIELDS) {
                Object value;
                try {
                    value = XposedHelpers.getObjectField(item, name);
                } catch (Throwable t) {
                    value = FIELD_MISSING;
                }
                snapshot.put(name, value);
            }
            sOriginalFields.put(item, snapshot);
        }
    }

    private static void restorePictorialList(List<?> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        int restored = 0;
        synchronized (sOriginalFields) {
            for (Object item : list) {
                Map<String, Object> snapshot = sOriginalFields.remove(item);
                if (snapshot == null) {
                    continue;
                }
                for (String name : INJECT_FIELDS) {
                    Object value = snapshot.get(name);
                    if (value == FIELD_MISSING) {
                        continue;
                    }
                    setField(item, name, value);
                }
                restored++;
            }
        }
        synchronized (sImageAssignments) {
            for (Object item : list) {
                sImageAssignments.remove(item);
            }
        }
        if (restored > 0) {
            log("restored pictorial list: " + restored + " item(s)");
        }
    }

    private static void restoreInjectedPictorials() {
        List<?> last = sLastInjectedList;
        if (last != null) {
            restorePictorialList(last);
            return;
        }
        List<Object> pending;
        synchronized (sOriginalFields) {
            pending = new ArrayList<Object>(sOriginalFields.keySet());
        }
        restorePictorialList(pending);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            XposedHelpers.setObjectField(target, name, value);
        } catch (Throwable ignored) {
        }
    }

    private void hookTextGetter(Class<?> pictorialClass, final String method, final int slot) {
        XposedBridge.hookAllMethods(pictorialClass, method, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    RemoteImage assigned = getAssignedImage(param.thisObject);
                    if (assigned != null) {
                        String value = slot == 0 ? assigned.title : assigned.subtitle;
                        if (TextUtils.isEmpty(value)) {
                            String[] global = getCustomText();
                            if (global != null) {
                                value = global[slot];
                            }
                        }
                        param.setResult(value == null ? "" : value);
                        return;
                    }
                    String[] text = getCustomText();
                    if (text != null) {
                        param.setResult(text[slot]);
                    }
                } catch (Throwable t) {
                    log(method + " hook error: " + t);
                }
            }
        });
    }

    private static RemoteImage getAssignedImage(Object pictorial) {
        List<RemoteImage> images = sRemoteImages;
        if (!isInjectEnabled() || images == null || images.isEmpty()) {
            return null;
        }
        synchronized (sImageAssignments) {
            RemoteImage assigned = sImageAssignments.get(pictorial);
            if (assigned == null) {
                if (sImageAssignments.size() > 256) {
                    sImageAssignments.clear();
                    sImageAssignCounter = 0;
                }
                assigned = images.get(sImageAssignCounter++ % images.size());
                sImageAssignments.put(pictorial, assigned);
            }
            return assigned;
        }
    }

    private void hookScreensaverOverlay(ClassLoader classLoader) {
        try {
            Class<?> lockClass = XposedHelpers.findClass(
                    "com.xiaomi.mico.screensaver.activity.LockScreenActivity", classLoader);

            XposedBridge.hookAllMethods(lockClass, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Activity activity = (Activity) param.thisObject;
                    sCurrentScreensaver = new WeakReference<Activity>(activity);
                    if (Boolean.TRUE.equals(sPictorialScreens.get(activity))) {
                        showScreensaverOverlay(activity);
                    } else {
                        hideScreensaverOverlay(activity);
                    }
                }
            });

            XposedBridge.hookAllMethods(lockClass, "onPause", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Activity activity = (Activity) param.thisObject;
                    hideScreensaverOverlay(activity);
                    sCurrentScreensaver = new WeakReference<Activity>(null);
                }
            });

            XposedBridge.hookAllMethods(lockClass, "onDestroy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Activity activity = (Activity) param.thisObject;
                    hideScreensaverOverlay(activity);
                    sPictorialScreens.remove(activity);
                }
            });

            XposedBridge.hookAllMethods(lockClass, "b0", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        Object fragment = param.args != null && param.args.length > 0
                                ? param.args[0] : null;
                        boolean pictorial = fragment != null
                                && fragment.getClass().getName().contains("WallPaperFragment");
                        log("screensaver fragment="
                                + (fragment == null ? "null" : fragment.getClass().getName())
                                + " pictorial=" + pictorial);
                        sPictorialScreens.put(activity, Boolean.valueOf(pictorial));
                        if (pictorial) {
                            showScreensaverOverlay(activity);
                        } else {
                            hideScreensaverOverlay(activity);
                        }
                    } catch (Throwable t) {
                        log("overlay fragment hook: " + t);
                    }
                }
            });

            log("overlay hooks installed");
        } catch (Throwable t) {
            log("overlay hooks failed: " + t);
        }
    }

    private static void showScreensaverOverlay(final Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (!"overlay".equals(sRenderMode)) {
            hideScreensaverOverlay(activity);
            return;
        }
        List<String> urls = getCustomUrls();
        if (urls == null || urls.isEmpty()) {
            hideScreensaverOverlay(activity);
            return;
        }
        View existing = sOverlays.get(activity);
        if (existing != null) {
            existing.bringToFront();
            return;
        }
        ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
        if (decor == null) {
            return;
        }

        final FrameLayout overlay = new FrameLayout(activity);
        overlay.setBackgroundColor(Color.BLACK);
        overlay.setClickable(true);
        overlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activity.finish();
            }
        });

        ImageView image = new ImageView(activity);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        overlay.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        int index = sOverlayIndex++;
        final String overlayLink = linkForIndex(index);

        String[] text = overlayTextFor(index);
        if (text != null && (!TextUtils.isEmpty(text[0]) || !TextUtils.isEmpty(text[1]))) {
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(dp(activity, 24), dp(activity, 16),
                    dp(activity, 24), dp(activity, 28));
            box.setBackgroundColor(0x66000000);
            if (!TextUtils.isEmpty(overlayLink)) {
                box.setClickable(true);
                box.setFocusable(true);
                box.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (openTarget(activity, overlayLink)) {
                            return;
                        }
                        try {
                            Intent fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(overlayLink));
                            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(fallback);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }

            if (!TextUtils.isEmpty(text[0])) {
                TextView title = new TextView(activity);
                title.setText(text[0]);
                title.setTextColor(Color.WHITE);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
                title.setTypeface(Typeface.DEFAULT_BOLD);
                title.setGravity(Gravity.CENTER);
                title.setMaxLines(2);
                title.setEllipsize(TextUtils.TruncateAt.END);
                title.setShadowLayer(6f, 0f, 2f, 0xCC000000);
                box.addView(title);
            }
            if (!TextUtils.isEmpty(text[1])) {
                TextView subtitle = new TextView(activity);
                subtitle.setText(text[1]);
                subtitle.setTextColor(0xFFEEEEEE);
                subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                subtitle.setGravity(Gravity.CENTER);
                subtitle.setMaxLines(2);
                subtitle.setEllipsize(TextUtils.TruncateAt.END);
                subtitle.setShadowLayer(6f, 0f, 2f, 0xCC000000);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                params.topMargin = dp(activity, 6);
                box.addView(subtitle, params);
            }

            FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            boxParams.gravity = Gravity.BOTTOM;
            overlay.addView(box, boxParams);
        }

        View content = activity.findViewById(android.R.id.content);
        if (content != null) {
            sContentVisibility.put(activity, Integer.valueOf(content.getVisibility()));
            content.setVisibility(View.GONE);
        }
        decor.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.bringToFront();
        sOverlays.put(activity, overlay);

        int slot = index % urls.size();
        String template = urls.get(slot);
        final String url = template.replace("{i}", String.valueOf(index));
        log("screensaver overlay: urls=" + urls.size()
                + " text=" + (text != null) + " idx=" + index);
        loadOverlayBitmap(activity, image, url);
    }

    private static String[] overlayTextFor(int index) {
        List<RemoteImage> images = sRemoteImages;
        if (images != null && !images.isEmpty()) {
            RemoteImage image = images.get(index % images.size());
            String title = image.title;
            String subtitle = image.subtitle;
            if (TextUtils.isEmpty(title) || TextUtils.isEmpty(subtitle)) {
                String[] global = getCustomText();
                if (global != null) {
                    if (TextUtils.isEmpty(title)) {
                        title = global[0];
                    }
                    if (TextUtils.isEmpty(subtitle)) {
                        subtitle = global[1];
                    }
                }
            }
            return new String[]{title, subtitle};
        }
        return getCustomText();
    }

    private static String linkForIndex(int index) {
        List<RemoteImage> images = sRemoteImages;
        if (images != null && !images.isEmpty()) {
            String link = images.get(index % images.size()).link;
            if (!TextUtils.isEmpty(link)) {
                return link;
            }
        }
        return sRemoteLink;
    }

    /**
     * Opens a web URL, an app deep link (scheme://...), an Android intent:// URI,
     * "package/Activity?key=value" or a bare package name. Web URLs prefer Via
     * (mark.via) when installed. Returns true when it was handled, false when the
     * caller should fall back to the stock behaviour.
     */
    private static boolean openTarget(Context context, String target) {
        if (context == null || TextUtils.isEmpty(target)) {
            return false;
        }
        if (isWebUrl(target)) {
            // Via first, then any installed browser. The stock handler shows
            // "页面请求异常" for http(s) links (it only understands intent://),
            // so never let a web link fall through to it.
            return openWithVia(context, target) || openWithBrowser(context, target);
        }
        Intent intent = resolveTarget(context, target);
        if (intent == null) {
            log("open target: unsupported " + target);
            return false;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (Throwable first) {
            try {
                String pkg = null;
                if (intent.getComponent() != null) {
                    pkg = intent.getComponent().getPackageName();
                } else {
                    pkg = intent.getPackage();
                }
                Intent launch = pkg == null
                        ? null
                        : context.getPackageManager().getLaunchIntentForPackage(pkg);
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(launch);
                    return true;
                }
            } catch (Throwable ignored) {
            }
            log("open target: " + first);
            return false;
        }
    }

    private static boolean isWebUrl(String value) {
        if (value == null) {
            return false;
        }
        String lower = value.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static boolean openWithVia(Context context, String url) {
        if (!isViaAvailable(context)) {
            return false;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setPackage(VIA_PACKAGE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            log("via open: " + t);
            return false;
        }
    }

    private static boolean openWithBrowser(Context context, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            log("web open: " + t);
            return false;
        }
    }

    private static boolean isViaAvailable(Context context) {
        if (sViaChecked) {
            return sViaAvailable;
        }
        sViaChecked = true;
        try {
            context.getPackageManager().getPackageInfo(VIA_PACKAGE, 0);
            sViaAvailable = true;
        } catch (Throwable t) {
            sViaAvailable = false;
        }
        return sViaAvailable;
    }

    private static Intent resolveTarget(Context context, String target) {
        String value = target.trim();
        if (value.startsWith("intent:")) {
            try {
                return Intent.parseUri(value, Intent.URI_INTENT_SCHEME);
            } catch (Throwable t) {
                log("parse intent: " + t);
                return null;
            }
        }
        int schemeEnd = value.indexOf("://");
        if (schemeEnd > 0) {
            String scheme = value.substring(0, schemeEnd).toLowerCase();
            if ("file".equals(scheme) || "content".equals(scheme)
                    || "javascript".equals(scheme) || "data".equals(scheme)
                    || "android.resource".equals(scheme)) {
                return null;
            }
            return new Intent(Intent.ACTION_VIEW, Uri.parse(value));
        }
        int query = value.indexOf('?');
        String component = query >= 0 ? value.substring(0, query) : value;
        int slash = component.indexOf('/');
        if (slash > 0) {
            String pkg = component.substring(0, slash);
            String cls = component.substring(slash + 1);
            if (cls.startsWith(".")) {
                cls = pkg + cls;
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setClassName(pkg, cls);
            if (query >= 0) {
                String queryString = value.substring(query + 1);
                for (String pair : queryString.split("&")) {
                    if (pair.isEmpty()) {
                        continue;
                    }
                    int equals = pair.indexOf('=');
                    String key = equals >= 0 ? pair.substring(0, equals) : pair;
                    String extra = equals >= 0 ? pair.substring(equals + 1) : "";
                    try {
                        key = Uri.decode(key);
                        extra = Uri.decode(extra);
                    } catch (Throwable ignored) {
                    }
                    if (!TextUtils.isEmpty(key)) {
                        intent.putExtra(key, extra);
                    }
                }
            }
            return intent;
        }
        if (value.matches("[A-Za-z0-9_.]+")) {
            return context.getPackageManager().getLaunchIntentForPackage(value);
        }
        return null;
    }

    /**
     * The stock pictorial click path calls
     * com.xiaomi.mico.screensaver.data.utils.h.a(Context, Uri). http(s) opens the
     * built-in web activity, everything else becomes ACTION_VIEW. Intercept our
     * own targets so web links can use Via and app pages / intent:// /
     * "pkg/Activity" also work in inject mode.
     */
    private void hookJumpDispatch(ClassLoader classLoader) {
        try {
            Class<?> utils = XposedHelpers.findClass(
                    "com.xiaomi.mico.screensaver.data.utils.h", classLoader);
            XposedBridge.hookAllMethods(utils, "a", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2) {
                        return;
                    }
                    Object contextArg = param.args[0];
                    Object uriArg = param.args[1];
                    if (!(contextArg instanceof Context) || !(uriArg instanceof Uri)) {
                        return;
                    }
                    String value = uriArg.toString();
                    String target = matchConfiguredTarget(value);
                    if (target == null) {
                        return;
                    }
                    if (isWebUrl(value)) {
                        if (openWithVia((Context) contextArg, target)) {
                            param.setResult(null);
                        }
                        return;
                    }
                    if (openTarget((Context) contextArg, target)) {
                        param.setResult(null);
                    }
                }
            });
            log("jump dispatch hook installed");
        } catch (Throwable t) {
            log("jump dispatch hook failed: " + t);
        }
    }

    /**
     * Stock click handler: xe.x.k(Context, String). It reads Pictorial.getJumpUrl()
     * itself and short-circuits any URL starting with "intent" to a
     * "页面请求异常" toast, so intent:// never reaches h.a(). Intercept our own
     * configured targets here, before that stock branching.
     */
    private void hookPictorialClick(ClassLoader classLoader) {
        try {
            Class<?> clickClass = XposedHelpers.findClass("xe.x", classLoader);
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2) {
                        return;
                    }
                    if (!(param.args[0] instanceof Context)) {
                        return;
                    }
                    String url;
                    try {
                        Object pictorial = XposedHelpers.getObjectField(
                                param.thisObject, "b");
                        if (pictorial == null) {
                            return;
                        }
                        Object value = XposedHelpers.callMethod(pictorial, "getJumpUrl");
                        url = value == null ? "" : value.toString();
                    } catch (Throwable t) {
                        return;
                    }
                    if (!TextUtils.isEmpty(url)) {
                        sLastJumpUrl = url;
                        sLastJumpAt = System.currentTimeMillis();
                    }
                    String target = matchConfiguredTarget(url);
                    if (target == null) {
                        log("click unmatched url: " + url);
                        return;
                    }
                    if (openTarget((Context) param.args[0], target)) {
                        param.setResult(null);
                        log("click intercept: " + target);
                    }
                }
            };

            // Hook by signature instead of the obfuscated name so a firmware
            // update that renames k(Context, String) is still covered.
            int hooked = 0;
            for (Method method : clickClass.getDeclaredMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 2 && types[0] == Context.class
                        && types[1] == String.class
                        && method.getReturnType() == Void.TYPE) {
                    XposedBridge.hookMethod(method, hook);
                    hooked++;
                }
            }
            if (hooked == 0) {
                XposedBridge.hookAllMethods(clickClass, "k", hook);
                hooked = 1;
            }
            log("pictorial click hook installed (" + hooked + " method(s))");
        } catch (Throwable t) {
            log("pictorial click hook failed: " + t);
        }
    }

    /**
     * The stock click handler rejects every non-intent URL with a
     * "页面请求异常，请稍后重试" toast. If our click hook above was not reached
     * (renamed method, unusual firmware), suppress that exact toast and open
     * the remembered configured link instead.
     */
    private void hookBlockedLinkToast(ClassLoader classLoader) {
        try {
            Class<?> toastClass = XposedHelpers.findClass(
                    "android.widget.Toast", classLoader);
            XposedBridge.hookAllMethods(toastClass, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        if (!(self instanceof Toast)) {
                            return;
                        }
                        String message = toastText((Toast) self);
                        if (TextUtils.isEmpty(message)) {
                            return;
                        }
                        if (!message.contains("页面请求异常")
                                && !message.contains("请稍后重试")) {
                            return;
                        }
                        String url = sLastJumpUrl;
                        if (TextUtils.isEmpty(url)
                                || System.currentTimeMillis() - sLastJumpAt > 5000L) {
                            return;
                        }
                        Context context = AndroidAppHelper.currentApplication();
                        if (context != null && openTarget(context, url)) {
                            param.setResult(null);
                            log("suppressed stock link error: " + url);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("blocked-link toast hook installed");
        } catch (Throwable t) {
            log("blocked-link toast hook failed: " + t);
        }
    }

    private static String toastText(Toast toast) {
        try {
            CharSequence text = readViewText(toast.getView(), 0);
            return text == null ? "" : text.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static CharSequence readViewText(View view, int depth) {
        if (view == null || depth > 6) {
            return null;
        }
        if (view instanceof TextView) {
            return ((TextView) view).getText();
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                CharSequence text = readViewText(group.getChildAt(i), depth + 1);
                if (!TextUtils.isEmpty(text)) {
                    return text;
                }
            }
        }
        return null;
    }

    private static String matchConfiguredTarget(String value) {
        if (TextUtils.isEmpty(value)) {
            return null;
        }
        String decoded;
        try {
            decoded = Uri.decode(value);
        } catch (Throwable t) {
            decoded = value;
        }
        List<RemoteImage> images = sRemoteImages;
        if (images != null) {
            for (RemoteImage image : images) {
                if (!TextUtils.isEmpty(image.link)
                        && (value.equals(image.link) || decoded.equals(image.link))) {
                    return image.link;
                }
            }
        }
        String global = sRemoteLink;
        if (!TextUtils.isEmpty(global)
                && (value.equals(global) || decoded.equals(global))) {
            return global;
        }
        return null;
    }

    private static void hideScreensaverOverlay(Activity activity) {
        if (activity == null) {
            return;
        }
        View overlay = sOverlays.remove(activity);
        if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            ((ViewGroup) overlay.getParent()).removeView(overlay);
        }
        Integer visibility = sContentVisibility.remove(activity);
        if (visibility != null) {
            View content = activity.findViewById(android.R.id.content);
            if (content != null) {
                content.setVisibility(visibility.intValue());
            }
        }
    }

    private static void loadOverlayBitmap(final Activity activity,
                                          final ImageView view,
                                          final String url) {
        Bitmap cached = sOverlayBitmap;
        if (cached != null && url.equals(sOverlayBitmapUrl)) {
            view.setImageBitmap(cached);
            return;
        }

        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Bitmap bitmap = null;
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL(url).openConnection();
                    connection.setConnectTimeout(8000);
                    connection.setReadTimeout(8000);
                    connection.setUseCaches(false);
                    connection.setRequestProperty("Cache-Control", "no-cache");
                    connection.setRequestProperty("User-Agent", "MicoHook/1.4");
                    if (connection.getResponseCode() == 200) {
                        InputStream in = connection.getInputStream();
                        bitmap = BitmapFactory.decodeStream(in);
                        in.close();
                    }
                } catch (Throwable t) {
                    log("overlay image: " + t);
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }

                final Bitmap result = bitmap;
                if (result == null) {
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            hideScreensaverOverlay(activity);
                        }
                    });
                    return;
                }

                sOverlayBitmap = result;
                sOverlayBitmapUrl = url;
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!activity.isFinishing() && sOverlays.get(activity) != null) {
                            view.setImageBitmap(result);
                        }
                    }
                });
                log("overlay image loaded: " + result.getWidth() + "x" + result.getHeight());
            }
        }, "MicoHookOverlay");
        thread.setDaemon(true);
        thread.start();
    }

    private static void refreshScreensaverOverlay() {
        final boolean custom = sRemoteLoaded && !sRemoteImages.isEmpty();
        final boolean inject = "inject".equals(sRenderMode) && custom;
        final List<?> last = sLastInjectedList;
        if (inject) {
            if (last != null) {
                injectPictorialList(last);
            }
        } else {
            restoreInjectedPictorials();
        }

        final Activity activity = sCurrentScreensaver.get();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!Boolean.TRUE.equals(sPictorialScreens.get(activity))) {
                    return;
                }
                if ("overlay".equals(sRenderMode) && custom) {
                    hideScreensaverOverlay(activity);
                    showScreensaverOverlay(activity);
                } else {
                    hideScreensaverOverlay(activity);
                    refreshScreensaverViews(activity.getWindow().getDecorView());
                }
            }
        });
    }

    /**
     * Re-binds the native carousel after the injected fields changed, so a new
     * image set takes effect without waiting for the screensaver to restart.
     */
    private static void refreshScreensaverViews(View view) {
        if (view == null) {
            return;
        }
        try {
            String name = view.getClass().getName();
            if (name.contains("RecyclerView") || name.contains("CarouselView")) {
                Object adapter = view.getClass().getMethod("getAdapter").invoke(view);
                if (adapter != null) {
                    adapter.getClass().getMethod("notifyDataSetChanged").invoke(adapter);
                }
            }
        } catch (Throwable ignored) {
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                refreshScreensaverViews(group.getChildAt(i));
            }
        }
    }

    private static int dp(Context context, int value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static int assignedIndex(Object pictorial) {
        synchronized (sUrlAssignments) {
            Integer assigned = sUrlAssignments.get(pictorial);
            if (assigned == null) {
                if (sUrlAssignments.size() > 256) {
                    sUrlAssignments.clear();
                    sUrlAssignCounter = 0;
                }
                int index = sUrlAssignCounter++;
                sUrlAssignments.put(pictorial, Integer.valueOf(index));
                return index;
            }
            return assigned.intValue();
        }
    }

    private static List<String> getCustomUrls() {
        if (sRemoteLoaded) {
            List<String> remote = new ArrayList<String>();
            for (RemoteImage image : sRemoteImages) {
                remote.add(image.url);
            }
            if (remote.isEmpty()) {
                remote = sRemoteUrls;
            }
            logUrlsOnce(remote);
            return remote;
        }

        long now = System.currentTimeMillis();
        if (now - sLastFileCheck >= 3000L) {
            sLastFileCheck = now;
            List<String> found = Collections.emptyList();
            long newest = -1L;
            for (String path : URL_FILES) {
                try {
                    File file = new File(path);
                    if (!file.exists() || !file.canRead() || file.length() <= 0
                            || file.length() > 65536L) {
                        continue;
                    }
                    List<String> parsed = parseUrls(readFile(file));
                    if (!parsed.isEmpty() && file.lastModified() >= newest) {
                        newest = file.lastModified();
                        found = parsed;
                    }
                } catch (Throwable ignored) {
                }
            }
            sCachedUrls = found;
        }
        List<String> cached = sCachedUrls;
        if (cached != null && !cached.isEmpty()) {
            logUrlsOnce(cached);
            return cached;
        }

        // Fallback: the SharedPreferences key used by the previous patched APK.
        Application app = currentApp();
        if (app != null) {
            try {
                String pref = app.getSharedPreferences(PREFS_NAME, 0)
                        .getString(PREFS_KEY, "");
                List<String> parsed = parseUrls(pref);
                if (!parsed.isEmpty()) {
                    logUrlsOnce(parsed);
                    return parsed;
                }
            } catch (Throwable ignored) {
            }
        }
        return Collections.emptyList();
    }

    private static List<String> parseUrls(String raw) {
        List<String> result = new ArrayList<String>();
        if (raw == null) {
            return result;
        }
        String[] parts = raw.split("[,\\r\\n]+");
        for (String part : parts) {
            String url = normalizeUrl(part);
            if (url != null && !result.contains(url)) {
                result.add(url);
            }
        }
        return result;
    }

    private static String[] getCustomText() {
        if (sRemoteLoaded) {
            if (sRemoteTitle == null && sRemoteSubtitle == null) {
                return null;
            }
            String[] remote = new String[]{
                    sRemoteTitle == null ? "" : sRemoteTitle,
                    sRemoteSubtitle == null ? "" : sRemoteSubtitle
            };
            logTextOnce(remote);
            return remote;
        }

        long now = System.currentTimeMillis();
        if (now - sLastTextCheck >= 3000L) {
            sLastTextCheck = now;
            String[] found = null;
            long newest = -1L;
            for (String path : TEXT_FILES) {
                try {
                    File file = new File(path);
                    if (!file.exists() || !file.canRead() || file.length() > 65536L) {
                        continue;
                    }
                    if (file.lastModified() < newest) {
                        continue;
                    }
                    String[] lines = readFile(file).split("\\r?\\n", -1);
                    String title = lines.length > 0 ? lines[0].trim() : "";
                    String subtitle = lines.length > 1 ? lines[1].trim() : "";
                    found = new String[]{title, subtitle};
                    newest = file.lastModified();
                } catch (Throwable ignored) {
                }
            }
            sCachedText = found;
        }
        String[] text = sCachedText;
        if (text != null) {
            String joined = text[0] + "\n" + text[1];
            if (!joined.equals(sLastLoggedText)) {
                sLastLoggedText = joined;
                log("screensaver text=" + text[0] + " / " + text[1]);
            }
        }
        return text;
    }

    private static String normalizeUrl(String value) {
        if (value == null) {
            return null;
        }
        String url = value.trim();
        if (url.length() == 0) {
            return null;
        }
        if (url.startsWith("/")) {
            return "file://" + url;
        }
        return url;
    }

    private static String readFile(File file) throws Exception {
        FileInputStream in = null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            in = new FileInputStream(file);
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            String value = new String(out.toByteArray(), "UTF-8");
            if (value.startsWith("\uFEFF")) {
                value = value.substring(1);
            }
            return value;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Broadcast configuration:
    // adb shell am broadcast -a com.trae.micohook.SET_URL \
    //     -p com.xiaomi.micolauncher --es url "https://example.com/a.jpg"
    // ------------------------------------------------------------------

    private void hookApplicationCreate() {
        XposedBridge.hookAllMethods(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject instanceof Context) {
                    registerReceiver((Context) param.thisObject);
                }
            }
        });
    }

    private static synchronized void registerReceiver(Context context) {
        if (sReceiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction("com.trae.micohook.SET_URL");
            filter.addAction("com.trae.micohook.CLEAR_URL");
            filter.addAction("com.trae.micohook.SET_TEXT");
            filter.addAction("com.trae.micohook.CLEAR_TEXT");
            context.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    setResultCode(1);
                    setResultData("MicoHook");
                    String action = intent.getAction();
                    if ("com.trae.micohook.SET_URL".equals(action)) {
                        String url = intent.getStringExtra("url");
                        savePref(ctx, url == null ? "" : url);
                    } else if ("com.trae.micohook.CLEAR_URL".equals(action)) {
                        savePref(ctx, "");
                    } else if ("com.trae.micohook.SET_TEXT".equals(action)) {
                        saveText(ctx, intent.getStringExtra("title"),
                                intent.getStringExtra("subtitle"));
                    } else if ("com.trae.micohook.CLEAR_TEXT".equals(action)) {
                        saveText(ctx, null, null);
                    }
                }
            }, filter);
            sReceiverRegistered = true;
            log("config receiver registered");
        } catch (Throwable t) {
            log("registerReceiver failed: " + t);
        }
    }

    private static void savePref(Context context, String raw) {
        List<String> urls = parseUrls(raw);
        String stored = joinUrls(urls);
        writeFile(new File(context.getFilesDir(), "mico_screensaver_url"),
                stored.length() == 0 ? null : stored);
        try {
            context.getSharedPreferences(PREFS_NAME, 0)
                    .edit()
                    .putString(PREFS_KEY, stored)
                    .apply();
        } catch (Throwable t) {
            log("save url pref failed: " + t);
        }
        sCachedUrls = urls;
        sLastFileCheck = System.currentTimeMillis();
        log("SET_URL count=" + urls.size() + " " + stored);
    }

    private static void saveText(Context context, String title, String subtitle) {
        File file = new File(context.getFilesDir(), "mico_screensaver_text");
        if (title == null && subtitle == null) {
            writeFile(file, null);
            sCachedText = null;
            sLastTextCheck = System.currentTimeMillis();
            log("CLEAR_TEXT");
            return;
        }
        String t = title == null ? "" : title.trim();
        String s = subtitle == null ? "" : subtitle.trim();
        writeFile(file, t + "\n" + s);
        sCachedText = new String[]{t, s};
        sLastTextCheck = System.currentTimeMillis();
        log("SET_TEXT=" + t + " / " + s);
    }

    private static void writeFile(File file, String content) {
        FileOutputStream out = null;
        try {
            if (content == null) {
                if (file.exists()) {
                    file.delete();
                }
                return;
            }
            out = new FileOutputStream(file);
            out.write(content.getBytes("UTF-8"));
        } catch (Throwable t) {
            log("write file failed: " + t);
        } finally {
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String joinUrls(List<String> urls) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < urls.size(); i++) {
            if (i > 0) {
                builder.append('\n');
            }
            builder.append(urls.get(i));
        }
        return builder.toString();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static Application currentApp() {
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app != null) {
                return app;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method method = activityThread.getMethod("currentApplication");
            Object value = method.invoke(null);
            if (value instanceof Application) {
                return (Application) value;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void startConfigFetcher() {
        synchronized (MicoHook.class) {
            if (sFetchStarted) {
                return;
            }
            sFetchStarted = true;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loadCachedConfig();
                loadShellState();
                while (true) {
                    long delay = 8000L;
                    try {
                        boolean longPolled = fetchRemoteConfig();
                        delay = longPolled ? 300L : 5000L;
                    } catch (Throwable t) {
                        log("remote config: " + t);
                    }
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "MicoHookConfig");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Long-polls /api/poll. The Worker keeps the request open until the admin
     * saves something, so changes arrive within a second. Returns true when
     * the new endpoint handled the request.
     */
    private static boolean fetchRemoteConfig() throws Exception {
        String base = apiBase();
        String pollUrl = base + "/api/poll?since=" + sLastRev
                + "&shellSince=" + sLastShellSeq
                + "&t=" + System.currentTimeMillis();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(pollUrl).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(35000);
            connection.setRequestMethod("GET");
            connection.setUseCaches(false);
            connection.setRequestProperty("Cache-Control", "no-cache");
            connection.setRequestProperty("User-Agent", "MicoHook/2.0");
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_NO_CONTENT) {
                maybeReportApps(false);
                return true;
            }
            if (code == HttpURLConnection.HTTP_NOT_FOUND
                    || code == HttpURLConnection.HTTP_BAD_METHOD) {
                fetchLegacyConfig();
                return true;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return false;
            }

            String body = readAll(connection.getInputStream(), 262144);
            JSONObject root = new JSONObject(body);
            JSONObject config = root.optJSONObject("config");
            if (config != null) {
                String configText = config.toString();
                applyRemoteConfig(configText);
                saveConfigCache(configText);
                sLastRev = config.optLong("rev", sLastRev);
            }
            JSONArray shells = root.optJSONArray("shells");
            boolean skipStale = !sHasShellState && sFirstShellPoll;
            if (shells != null && sMainProcess) {
                if (skipStale) {
                    discardStaleShells(shells);
                } else {
                    runShellCommands(shells);
                }
            }
            long shellSeq = root.optLong("shellSeq", sLastShellSeq);
            if (shellSeq != sLastShellSeq) {
                sLastShellSeq = shellSeq;
                saveShellState();
            }
            sFirstShellPoll = false;
            return true;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void fetchLegacyConfig() throws Exception {
        String configUrl = resolveConfigUrl();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(configUrl).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            connection.setRequestMethod("GET");
            connection.setUseCaches(false);
            connection.setRequestProperty("Cache-Control", "no-cache");
            connection.setRequestProperty("User-Agent", "MicoHook/2.0");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return;
            }
            String body = readAll(connection.getInputStream(), 131072);
            applyRemoteConfig(body);
            saveConfigCache(body);
            try {
                sLastRev = new JSONObject(body).optLong("rev", sLastRev);
            } catch (Throwable ignored) {
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String apiBase() {
        String configUrl = resolveConfigUrl();
        String suffix = "/device.json";
        if (configUrl.endsWith(suffix)) {
            return configUrl.substring(0, configUrl.length() - suffix.length());
        }
        int index = configUrl.lastIndexOf('/');
        return index > 8 ? configUrl.substring(0, index) : configUrl;
    }

    private static String readAll(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        int total = 0;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                break;
            }
            out.write(buffer, 0, read);
        }
        in.close();
        return new String(out.toByteArray(), "UTF-8");
    }

    // ------------------------------------------------------------------
    // 4. Remote root shell
    // ------------------------------------------------------------------

    /**
     * Persist executed command ids and the last seen sequence so a command is
     * never replayed after a process restart / reboot. Without this the boot
     * poll would re-run an old command and pop the Magisk root dialog again.
     */
    private static void loadShellState() {
        if (sShellStateLoaded) {
            return;
        }
        sShellStateLoaded = true;
        try {
            File file = new File(SHELL_STATE_PATH);
            if (!file.exists()) {
                return;
            }
            FileInputStream in = new FileInputStream(file);
            String text = readAll(in, 65536);
            JSONObject root = new JSONObject(text);
            sHasShellState = true;
            long seq = root.optLong("seq", -1L);
            if (seq > sLastShellSeq) {
                sLastShellSeq = seq;
            }
            JSONArray ids = root.optJSONArray("ids");
            if (ids != null) {
                synchronized (sExecutedShells) {
                    for (int i = 0; i < ids.length(); i++) {
                        String id = ids.optString(i, "");
                        if (!TextUtils.isEmpty(id)) {
                            sExecutedShells.add(id);
                        }
                    }
                }
            }
            log("shell state: seq=" + sLastShellSeq + " done=" + sExecutedShells.size());
        } catch (Throwable t) {
            log("shell state load: " + t);
        }
    }

    private static synchronized void saveShellState() {
        if (!sMainProcess) {
            return;
        }
        try {
            JSONObject root = new JSONObject();
            root.put("seq", sLastShellSeq);
            JSONArray ids = new JSONArray();
            synchronized (sExecutedShells) {
                for (String id : sExecutedShells) {
                    ids.put(id);
                }
            }
            root.put("ids", ids);
            File file = new File(SHELL_STATE_PATH);
            file.getParentFile().mkdirs();
            File tmp = new File(SHELL_STATE_PATH + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(root.toString().getBytes("UTF-8"));
            out.close();
            if (!tmp.renameTo(file)) {
                tmp.delete();
            }
        } catch (Throwable t) {
            log("shell state save: " + t);
        }
    }

    /**
     * Fresh install / upgrade: acknowledge commands left in the queue instead of
     * executing them, so booting the device does not pop a stale Magisk dialog.
     */
    private static void discardStaleShells(final JSONArray shells) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < shells.length(); i++) {
                    JSONObject job = shells.optJSONObject(i);
                    if (job == null) {
                        continue;
                    }
                    String id = job.optString("id", "");
                    if (TextUtils.isEmpty(id)) {
                        continue;
                    }
                    try {
                        JSONObject body = new JSONObject();
                        body.put("id", id);
                        body.put("code", 0);
                        body.put("output", "已跳过模块升级前的旧命令，请重新执行");
                        postJson("/api/shell-result", body);
                    } catch (Throwable t) {
                        log("discard shell: " + t);
                    }
                }
            }
        }, "MicoHookShellSkip").start();
    }

    private static void runShellCommands(JSONArray shells) {
        if (!sMainProcess) {
            return;
        }        for (int i = 0; i < shells.length(); i++) {
            JSONObject job = shells.optJSONObject(i);
            if (job == null) {
                continue;
            }
            String id = job.optString("id", "");
            String cmd = job.optString("cmd", "");
            if (TextUtils.isEmpty(id) || TextUtils.isEmpty(cmd)) {
                continue;
            }
            synchronized (sExecutedShells) {
                if (sExecutedShells.contains(id)) {
                    continue;
                }
                sExecutedShells.add(id);
                if (sExecutedShells.size() > 64) {
                    Iterator<String> iterator = sExecutedShells.iterator();
                    if (iterator.hasNext()) {
                        iterator.next();
                        iterator.remove();
                    }
                }
            }
            saveShellState();
            log("shell: " + cmd);
            execShell(id, cmd);
        }
    }

    private static void execShell(final String id, final String cmd) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                int code = -1;
                String output = "";
                Process process = null;
                final StringBuilder buffer = new StringBuilder();
                try {
                    ProcessBuilder builder = new ProcessBuilder("su", "-c", cmd);
                    builder.redirectErrorStream(true);
                    builder.directory(new File("/"));
                    Map<String, String> env = builder.environment();
                    env.put("PATH",
                            "/sbin:/system/sbin:/system/bin:/system/xbin"
                                    + ":/odm/bin:/vendor/bin:/vendor/xbin");
                    process = builder.start();
                    final Process running = process;
                    Thread reader = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            BufferedReader reader = null;
                            try {
                                reader = new BufferedReader(new InputStreamReader(
                                        running.getInputStream(), "UTF-8"));
                                char[] chunk = new char[2048];
                                int read;
                                int total = 0;
                                while ((read = reader.read(chunk)) != -1) {
                                    if (total < 30000) {
                                        int take = Math.min(read, 30000 - total);
                                        buffer.append(chunk, 0, take);
                                        total += take;
                                    }
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                try {
                                    if (reader != null) {
                                        reader.close();
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }, "MicoHookShellOut");
                    reader.setDaemon(true);
                    reader.start();

                    boolean finished = process.waitFor(60, TimeUnit.SECONDS);
                    if (!finished) {
                        process.destroy();
                    }
                    try {
                        reader.join(2000L);
                    } catch (InterruptedException ignored) {
                    }
                    code = finished ? process.exitValue() : 124;
                    output = buffer.toString();
                } catch (Throwable t) {
                    output = "执行失败: " + t;
                } finally {
                    if (process != null) {
                        try {
                            process.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                }

                try {
                    JSONObject body = new JSONObject();
                    body.put("id", id);
                    body.put("code", code);
                    body.put("output", output);
                    postJson("/api/shell-result", body);
                    log("shell done: " + id + " exit=" + code);
                } catch (Throwable t) {
                    log("shell result: " + t);
                }
            }
        }, "MicoHookShell");
        thread.setDaemon(true);
        thread.start();
    }

    private static void postJson(String path, JSONObject body) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(apiBase() + path).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setUseCaches(false);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] data = body.toString().getBytes("UTF-8");
            connection.setFixedLengthStreamingMode(data.length);
            connection.getOutputStream().write(data);
            connection.getOutputStream().close();
            int code = connection.getResponseCode();
            if (code >= 400) {
                throw new java.io.IOException("HTTP " + code);
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    // ------------------------------------------------------------------
    // 4b. Web screen control (screencap upload + input injection)
    // ------------------------------------------------------------------

    private static final class ScreenFrame {
        final byte[] jpeg;
        final int width;
        final int height;

        ScreenFrame(byte[] jpeg, int width, int height) {
            this.jpeg = jpeg;
            this.width = width;
            this.height = height;
        }
    }

    private static void setScreenControlActive(boolean active) {
        if (!sMainProcess || active == sScreenControlActive) {
            return;
        }
        sScreenControlActive = active;
        if (!active) {
            log("screen control: off");
            Thread capture = sScreenCaptureThread;
            Thread input = sScreenInputThread;
            sScreenCaptureThread = null;
            sScreenInputThread = null;
            if (capture != null) {
                capture.interrupt();
            }
            if (input != null) {
                input.interrupt();
            }
            return;
        }
        log("screen control: on");
        Thread capture = new Thread(new Runnable() {
            @Override
            public void run() {
                screenCaptureLoop();
            }
        }, "MicoHookScreenCapture");
        capture.setDaemon(true);
        sScreenCaptureThread = capture;
        capture.start();

        Thread input = new Thread(new Runnable() {
            @Override
            public void run() {
                screenInputLoop();
            }
        }, "MicoHookScreenInput");
        input.setDaemon(true);
        sScreenInputThread = input;
        input.start();
    }

    private static void screenCaptureLoop() {
        while (sScreenControlActive) {
            long started = System.currentTimeMillis();
            try {
                ScreenFrame frame = captureScreenFrame();
                if (frame != null && sScreenControlActive) {
                    sScreenWidth = frame.width;
                    sScreenHeight = frame.height;
                    uploadScreenFrame(frame);
                }
            } catch (Throwable t) {
                logScreenError("capture", t);
            }
            long wait = 700L - (System.currentTimeMillis() - started);
            if (wait < 60L) {
                wait = 60L;
            }
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                if (!sScreenControlActive) {
                    break;
                }
            }
        }
    }

    private static void logScreenError(String stage, Throwable t) {
        long now = System.currentTimeMillis();
        if (now - sLastScreenErrorLog < 10000L) {
            return;
        }
        sLastScreenErrorLog = now;
        log("screen " + stage + ": " + t);
    }

    private static ScreenFrame captureScreenFrame() throws Exception {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("su", "-c", "screencap -p");
            builder.redirectErrorStream(false);
            builder.directory(new File("/"));
            builder.environment().put("PATH",
                    "/sbin:/system/sbin:/system/bin:/system/xbin"
                            + ":/odm/bin:/vendor/bin:/vendor/xbin");
            process = builder.start();

            ByteArrayOutputStream raw = new ByteArrayOutputStream(1 << 20);
            InputStream in = process.getInputStream();
            byte[] buffer = new byte[16384];
            int read;
            int total = 0;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > (8 << 20)) {
                    break;
                }
                raw.write(buffer, 0, read);
            }
            in.close();

            boolean finished = process.waitFor(8, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                return null;
            }
            byte[] png = raw.toByteArray();
            if (png.length < 128) {
                return null;
            }

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(png, 0, png.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }

            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 480
                    && bounds.outHeight / (sample * 2) >= 320) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeByteArray(png, 0, png.length, options);
            if (bitmap == null) {
                return null;
            }

            int originalWidth = bounds.outWidth;
            int originalHeight = bounds.outHeight;
            Bitmap scaled = bitmap;
            if (bitmap.getWidth() > 480) {
                int width = 480;
                int height = Math.max(1,
                        Math.round(bitmap.getHeight() * 480f / bitmap.getWidth()));
                scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
                if (scaled != bitmap) {
                    bitmap.recycle();
                }
            }
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 55, jpeg);
            scaled.recycle();
            return new ScreenFrame(jpeg.toByteArray(), originalWidth, originalHeight);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private static void uploadScreenFrame(ScreenFrame frame) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(
                    apiBase() + "/api/screen/frame").openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setUseCaches(false);
            connection.setRequestProperty("Content-Type", "image/jpeg");
            connection.setRequestProperty("X-Screen-Width", String.valueOf(frame.width));
            connection.setRequestProperty("X-Screen-Height", String.valueOf(frame.height));
            connection.setRequestProperty("User-Agent", "MicoHook/2.5");
            byte[] data = frame.jpeg;
            connection.setFixedLengthStreamingMode(data.length);
            connection.getOutputStream().write(data);
            connection.getOutputStream().close();
            int code = connection.getResponseCode();
            if (code >= 400) {
                logScreenError("upload", new java.io.IOException("HTTP " + code));
            }
        } catch (Throwable t) {
            logScreenError("upload", t);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void screenInputLoop() {
        long since = 0L;
        while (sScreenControlActive) {
            try {
                JSONObject data = fetchScreenPoll(since);
                if (data == null) {
                    sleepQuietly(800L);
                    continue;
                }
                if (!data.optBoolean("active", false)) {
                    sleepQuietly(1500L);
                    continue;
                }
                JSONArray inputs = data.optJSONArray("inputs");
                if (inputs != null) {
                    for (int i = 0; i < inputs.length(); i++) {
                        JSONObject item = inputs.optJSONObject(i);
                        if (item != null) {
                            runScreenInput(item);
                        }
                    }
                }
                long seq = data.optLong("seq", since);
                if (seq > since) {
                    since = seq;
                }
            } catch (Throwable t) {
                logScreenError("input poll", t);
                sleepQuietly(1200L);
            }
        }
    }

    private static JSONObject fetchScreenPoll(long since) throws Exception {
        HttpURLConnection connection = null;
        try {
            String url = apiBase() + "/api/screen/poll?since=" + since
                    + "&t=" + System.currentTimeMillis();
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("GET");
            connection.setUseCaches(false);
            connection.setRequestProperty("Cache-Control", "no-cache");
            connection.setRequestProperty("User-Agent", "MicoHook/2.5");
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_NO_CONTENT) {
                return null;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return null;
            }
            String body = readAll(connection.getInputStream(), 65536);
            return new JSONObject(body);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void runScreenInput(JSONObject item) {
        String type = item.optString("type", "");
        int width = sScreenWidth > 0 ? sScreenWidth : 480;
        int height = sScreenHeight > 0 ? sScreenHeight : 800;
        String cmd = null;
        if ("tap".equals(type)) {
            int x = toPixel(item.optDouble("x", 0), width);
            int y = toPixel(item.optDouble("y", 0), height);
            cmd = "input tap " + x + " " + y;
        } else if ("swipe".equals(type)) {
            int x1 = toPixel(item.optDouble("x", 0), width);
            int y1 = toPixel(item.optDouble("y", 0), height);
            int x2 = toPixel(item.optDouble("x2", 0), width);
            int y2 = toPixel(item.optDouble("y2", 0), height);
            int duration = (int) Math.max(50L,
                    Math.min(1500L, Math.round(item.optDouble("duration", 300))));
            cmd = "input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration;
        } else if ("key".equals(type)) {
            int key = item.optInt("key", -1);
            if (key != 3 && key != 4 && key != 24 && key != 25
                    && key != 26 && key != 187) {
                return;
            }
            cmd = "input keyevent " + key;
        }
        if (cmd == null) {
            return;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder("su", "-c", cmd);
            builder.redirectErrorStream(true);
            builder.directory(new File("/"));
            builder.environment().put("PATH",
                    "/sbin:/system/sbin:/system/bin:/system/xbin"
                            + ":/odm/bin:/vendor/bin:/vendor/xbin");
            Process process = builder.start();
            try {
                readAll(process.getInputStream(), 4096);
            } catch (Throwable ignored) {
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy();
            }
        } catch (Throwable t) {
            logScreenError("input", t);
        }
    }

    private static int toPixel(double value, int size) {
        int pixel = (int) Math.round(value * size);
        if (pixel < 0) {
            return 0;
        }
        if (pixel >= size) {
            return size - 1;
        }
        return pixel;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 5. Installed app report (for the web app manager)
    // ------------------------------------------------------------------

    private static void maybeReportApps(boolean force) {
        long rev = sRemoteAppsRev;
        if (!force && rev == sLastReportedAppsRev) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - sLastAppsReportAt < 5000L) {
            return;
        }
        sLastAppsReportAt = now;
        sLastReportedAppsRev = rev;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                reportInstalledApps();
            }
        }, "MicoHookApps");
        thread.setDaemon(true);
        thread.start();
    }

    private static void reportInstalledApps() {
        Application app = currentApp();
        if (app == null) {
            return;
        }
        try {
            PackageManager pm = app.getPackageManager();
            JSONArray apps = new JSONArray();
            for (PackageInfo packageInfo : pm.getInstalledPackages(0)) {
                try {
                    if (packageInfo == null) {
                        continue;
                    }
                    String pkg = packageInfo.packageName;
                    if (TextUtils.isEmpty(pkg) || LAUNCHER_PKG.equals(pkg)) {
                        continue;
                    }
                    if (pm.getLaunchIntentForPackage(pkg) == null) {
                        continue;
                    }
                    String label = pkg;
                    ApplicationInfo info = packageInfo.applicationInfo;
                    if (info == null) {
                        info = pm.getApplicationInfo(pkg, 0);
                    }
                    if (info != null) {
                        label = info.loadLabel(pm).toString();
                    }
                    JSONObject item = new JSONObject();
                    item.put("pkg", pkg);
                    item.put("label", label);
                    apps.put(item);
                } catch (Throwable ignored) {
                }
            }
            JSONObject body = new JSONObject();
            body.put("apps", apps);
            postJson("/api/device/apps", body);
            log("reported " + apps.length() + " app(s), appsRev=" + sRemoteAppsRev);
        } catch (Throwable t) {
            sLastReportedAppsRev = -1L;
            log("report apps: " + t);
        }
    }

    private static void applyRemoteConfig(String body) throws Exception {
        JSONObject json = new JSONObject(body);

        List<String> urls = new ArrayList<String>();
        JSONArray array = json.optJSONArray("urls");
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                String url = normalizeUrl(array.optString(i, ""));
                if (url != null) {
                    urls.add(url);
                }
            }
        } else {
            String url = normalizeUrl(json.optString("url", ""));
            if (url != null) {
                urls.add(url);
            }
        }

        List<RemoteImage> images = new ArrayList<RemoteImage>();
        JSONArray imageArray = json.optJSONArray("images");
        if (imageArray != null) {
            for (int i = 0; i < imageArray.length(); i++) {
                JSONObject image = imageArray.optJSONObject(i);
                if (image == null) {
                    continue;
                }
                String url = normalizeUrl(image.optString("url", ""));
                if (url != null) {
                    images.add(new RemoteImage(url,
                            image.optString("title", ""),
                            image.optString("subtitle", ""),
                            image.optString("link", "")));
                }
            }
        }

        boolean enabled = json.optBoolean("enabled", true);
        boolean hasText = json.optBoolean("hasText", false);
        String renderMode = json.optString("renderMode", "inject");
        String globalTitle = hasText ? json.optString("title", "") : null;
        String globalSubtitle = hasText ? json.optString("subtitle", "") : null;
        String globalLink = enabled ? json.optString("link", "") : "";

        List<String> hiddenApps = new ArrayList<String>();
        JSONArray hiddenArray = json.optJSONArray("hiddenApps");
        if (hiddenArray != null) {
            for (int i = 0; i < hiddenArray.length() && hiddenApps.size() < 200; i++) {
                String pkg = hiddenArray.optString(i, "").trim();
                if (pkg.matches("[A-Za-z0-9_.]+")) {
                    hiddenApps.add(pkg);
                }
            }
        }
        long appsRev = json.optLong("appsRev", 0L);
        boolean screenActive = json.optBoolean("screenActive", false);

        List<String> nextUrls;
        List<RemoteImage> nextImages;
        String nextMode;
        String nextGlobalTitle;
        String nextGlobalSubtitle;
        String nextGlobalLink;
        if (enabled) {
            nextUrls = urls;
            if (!images.isEmpty()) {
                nextImages = images;
            } else {
                List<RemoteImage> fallback = new ArrayList<RemoteImage>();
                for (String url : urls) {
                    fallback.add(new RemoteImage(url, "", ""));
                }
                nextImages = fallback;
            }
            nextMode = "overlay".equals(renderMode) ? "overlay" : "inject";
            nextGlobalTitle = globalTitle;
            nextGlobalSubtitle = globalSubtitle;
            nextGlobalLink = globalLink;
        } else {
            nextUrls = Collections.emptyList();
            nextImages = Collections.emptyList();
            nextMode = sRenderMode;
            nextGlobalTitle = null;
            nextGlobalSubtitle = null;
            nextGlobalLink = "";
        }

        StringBuilder fingerprint = new StringBuilder();
        fingerprint.append(enabled).append('|').append(nextMode).append('|')
                .append(nextUrls).append('|')
                .append(nextGlobalTitle).append('|').append(nextGlobalSubtitle)
                .append('|').append(nextGlobalLink)
                .append('|').append(hiddenApps).append('|').append(appsRev)
                .append('|').append(screenActive);
        for (RemoteImage image : nextImages) {
            fingerprint.append('|').append(image.url)
                    .append('\u0001').append(image.title)
                    .append('\u0001').append(image.subtitle)
                    .append('\u0001').append(image.link);
        }
        String key = fingerprint.toString();

        sRemoteLoaded = true;
        sRemoteHiddenApps = hiddenApps;
        sRemoteAppsRev = appsRev;
        maybeReportApps(false);
        if (key.equals(sLastRemoteLog)) {
            return;
        }
        sLastRemoteLog = key;

        sRemoteUrls = nextUrls;
        sRemoteImages = nextImages;
        sRemoteTitle = nextGlobalTitle;
        sRemoteSubtitle = nextGlobalSubtitle;
        sRemoteLink = nextGlobalLink;
        sRenderMode = nextMode;

        setScreenControlActive(screenActive);

        synchronized (sImageAssignments) {
            sImageAssignments.clear();
            sImageAssignCounter = 0;
        }

        log("remote config: enabled=" + enabled
                + " mode=" + sRenderMode
                + " urls=" + urls.size()
                + " images=" + images.size()
                + " text=" + (globalTitle == null ? "off" : "on"));
        refreshScreensaverOverlay();
    }

    private static void saveConfigCache(String body) {
        try {
            File file = new File(CONFIG_CACHE_PATH);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            writeFile(file, body);
        } catch (Throwable t) {
            log("config cache write: " + t);
        }
    }

    private static void loadCachedConfig() {
        try {
            File file = new File(CONFIG_CACHE_PATH);
            if (file.exists() && file.canRead() && file.length() > 0
                    && file.length() <= 65536L) {
                applyRemoteConfig(readFile(file));
                log("remote config: loaded cache");
            }
        } catch (Throwable t) {
            log("config cache read: " + t);
        }
    }

    private static String resolveConfigUrl() {
        for (String path : CONFIG_URL_FILES) {
            try {
                File file = new File(path);
                if (!file.exists() || !file.canRead() || file.length() <= 0
                        || file.length() > 2048L) {
                    continue;
                }
                String url = readFile(file).trim();
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return url;
                }
            } catch (Throwable ignored) {
            }
        }
        return DEFAULT_CONFIG_URL;
    }

    private static void logTextOnce(String[] text) {
        String joined = text[0] + "\n" + text[1];
        if (!joined.equals(sLastLoggedText)) {
            sLastLoggedText = joined;
            log("screensaver text=" + text[0] + " / " + text[1]);
        }
    }

    private static void logUrlsOnce(List<String> urls) {
        String joined = urls.toString();
        if (!joined.equals(sLastLoggedUrls)) {
            sLastLoggedUrls = joined;
            log("screensaver urls(" + urls.size() + ")=" + joined);
        }
    }

    private static void log(String message) {
        XposedBridge.log(TAG + message);
    }
}
