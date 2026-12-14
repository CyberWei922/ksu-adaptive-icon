package io.ksu.iconfix;

import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.PackageItemInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Injected into scoped UI processes (Launchers, SystemUI, Settings) via Zygisk + LSPlant.
 * Hooks public AOSP Framework icon-loading APIs so fixes apply uniformly across Pixel Launcher
 * (IconProvider -> getResourcesForApplication + getDrawableForDensity), third-party launchers,
 * Recents, and Settings without relying on obfuscated launcher classes.
 */
public final class HookEntry {
    private static final String TAG = "KsuIconFix";
    private static final int ANALYZE_SIZE = 192;
    // Full xxxhdpi 108dp canvas (108 * 4 = 432px) so visible 72dp circle is 288x288px —
    // sharper than 2K launcher icon caches (231x231px), eliminating any upscale blur.
    private static final int RENDER_SIZE = 432;

    private static volatile Config sConfig = Config.defaults();
    private static volatile String sProcessName = "unknown";
    private static final ThreadLocal<Boolean> sInHook = new ThreadLocal<>();
    private static final LruCache<String, Drawable.ConstantState> sCache = new LruCache<>(256);
    private static final Map<Resources, ApplicationInfo> sAppResources =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final ConcurrentHashMap<String, String> sReported = new ConcurrentHashMap<>();
    private static final ExecutorService sReportExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "KsuIconFix-Report");
        t.setDaemon(true);
        return t;
    });

    // Registered by native libzygisk_iconfix.so via RegisterNatives
    private static native Method nativeHookMethod(Method target, Object hooker, Method callback);

    /**
     * Called from native postAppSpecialize after LSPlant::Init succeeds.
     */
    public static void init(String processName, String configJson) {
        sProcessName = processName == null ? "unknown" : processName;
        sConfig = Config.fromJson(configJson);
        Log.i(TAG, "HookEntry.init process=" + sProcessName + " enabled=" + sConfig.enabled);
        if (!sConfig.enabled) {
            return;
        }
        installHooks();
    }

    private static void installHooks() {
        // 1. LauncherActivityInfo.getIcon(int)
        try {
            Method target = LauncherActivityInfo.class.getDeclaredMethod("getIcon", int.class);
            Method cb = LauncherActivityIconHooker.class.getDeclaredMethod("callback", Object[].class);
            LauncherActivityIconHooker hooker = new LauncherActivityIconHooker();
            hooker.backup = nativeHookMethod(target, hooker, cb);
            Log.i(TAG, "Hooked LauncherActivityInfo.getIcon: " + (hooker.backup != null));
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking LauncherActivityInfo.getIcon", t);
        }

        // 2. PackageItemInfo.loadUnbadgedIcon(PackageManager)
        try {
            Method target = PackageItemInfo.class.getDeclaredMethod("loadUnbadgedIcon", PackageManager.class);
            Method cb = PackageItemIconHooker.class.getDeclaredMethod("callback", Object[].class);
            PackageItemIconHooker hooker = new PackageItemIconHooker();
            hooker.backup = nativeHookMethod(target, hooker, cb);
            Log.i(TAG, "Hooked PackageItemInfo.loadUnbadgedIcon: " + (hooker.backup != null));
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking PackageItemInfo.loadUnbadgedIcon", t);
        }

        // 3. ApplicationPackageManager.getDrawable(String, int, ApplicationInfo)
        //    and getResourcesForApplication(ApplicationInfo) -> tracks Resources -> ApplicationInfo
        try {
            Class<?> apmClass = Class.forName("android.app.ApplicationPackageManager");

            Method getDrawableTarget = apmClass.getDeclaredMethod(
                    "getDrawable", String.class, int.class, ApplicationInfo.class);
            Method getDrawableCb = ApmGetDrawableHooker.class.getDeclaredMethod("callback", Object[].class);
            ApmGetDrawableHooker getDrawableHooker = new ApmGetDrawableHooker();
            getDrawableHooker.backup = nativeHookMethod(getDrawableTarget, getDrawableHooker, getDrawableCb);
            Log.i(TAG, "Hooked ApplicationPackageManager.getDrawable: " + (getDrawableHooker.backup != null));

            Method getResTarget = apmClass.getDeclaredMethod(
                    "getResourcesForApplication", ApplicationInfo.class);
            Method getResCb = ApmGetResourcesHooker.class.getDeclaredMethod("callback", Object[].class);
            ApmGetResourcesHooker getResHooker = new ApmGetResourcesHooker();
            getResHooker.backup = nativeHookMethod(getResTarget, getResHooker, getResCb);
            Log.i(TAG, "Hooked ApplicationPackageManager.getResourcesForApplication: " + (getResHooker.backup != null));
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking ApplicationPackageManager", t);
        }

        // 4. Resources.getDrawableForDensity(int, int, Resources.Theme)
        //    Pixel Launcher IconProvider loads app icons via pm.getResourcesForApplication(ai).getDrawableForDensity(resId, dpi)
        try {
            Method target = Resources.class.getDeclaredMethod(
                    "getDrawableForDensity", int.class, int.class, Resources.Theme.class);
            Method cb = ResourcesDrawableHooker.class.getDeclaredMethod("callback", Object[].class);
            ResourcesDrawableHooker hooker = new ResourcesDrawableHooker();
            hooker.backup = nativeHookMethod(target, hooker, cb);
            Log.i(TAG, "Hooked Resources.getDrawableForDensity: " + (hooker.backup != null));
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking Resources.getDrawableForDensity", t);
        }
    }

    public static final class LauncherActivityIconHooker {
        public volatile Method backup;

        public Object callback(Object[] args) throws Throwable {
            Method b = backup;
            if (b == null) return null;
            LauncherActivityInfo self = (LauncherActivityInfo) args[0];
            Object[] origArgs = new Object[]{args[1]};
            if (Boolean.TRUE.equals(sInHook.get())) {
                return b.invoke(self, origArgs);
            }
            sInHook.set(Boolean.TRUE);
            try {
                Drawable raw = (Drawable) b.invoke(self, origArgs);
                if (raw == null) return null;
                String pkg = self.getComponentName() != null ? self.getComponentName().getPackageName() : null;
                String label = "";
                try {
                    CharSequence cs = self.getLabel();
                    if (cs != null) label = cs.toString();
                } catch (Throwable ignored) {}
                int density = (args[1] instanceof Integer) ? (Integer) args[1] : 0;
                return processIcon(pkg, label, density, raw);
            } catch (Throwable t) {
                Log.w(TAG, "Error in LauncherActivityIconHooker", t);
                return b.invoke(self, origArgs);
            } finally {
                sInHook.set(Boolean.FALSE);
            }
        }
    }

    public static final class PackageItemIconHooker {
        public volatile Method backup;

        public Object callback(Object[] args) throws Throwable {
            Method b = backup;
            if (b == null) return null;
            PackageItemInfo self = (PackageItemInfo) args[0];
            PackageManager pm = (PackageManager) args[1];
            Object[] origArgs = new Object[]{pm};
            if (Boolean.TRUE.equals(sInHook.get())) {
                return b.invoke(self, origArgs);
            }
            sInHook.set(Boolean.TRUE);
            try {
                Drawable raw = (Drawable) b.invoke(self, origArgs);
                if (raw == null) return null;
                String pkg = self.packageName;
                String label = "";
                try {
                    if (pm != null) {
                        CharSequence cs = self.loadLabel(pm);
                        if (cs != null) label = cs.toString();
                    }
                } catch (Throwable ignored) {}
                return processIcon(pkg, label, self.icon, raw);
            } catch (Throwable t) {
                Log.w(TAG, "Error in PackageItemIconHooker", t);
                return b.invoke(self, origArgs);
            } finally {
                sInHook.set(Boolean.FALSE);
            }
        }
    }

    public static final class ApmGetDrawableHooker {
        public volatile Method backup;

        public Object callback(Object[] args) throws Throwable {
            Method b = backup;
            if (b == null) return null;
            Object self = args[0];
            String pkg = (String) args[1];
            int resId = (Integer) args[2];
            ApplicationInfo appInfo = (ApplicationInfo) args[3];
            Object[] origArgs = new Object[]{pkg, resId, appInfo};
            if (Boolean.TRUE.equals(sInHook.get())) {
                return b.invoke(self, origArgs);
            }
            sInHook.set(Boolean.TRUE);
            try {
                Drawable raw = (Drawable) b.invoke(self, origArgs);
                if (raw == null || pkg == null || pkg.equals(sProcessName)) return raw;
                // Only process if it matches the app icon or launcher icon resource
                if (appInfo != null && (resId == appInfo.icon || isLikelyAppIcon(null, resId, appInfo))) {
                    String label = appInfo.nonLocalizedLabel != null ? appInfo.nonLocalizedLabel.toString() : pkg;
                    return processIcon(pkg, label, resId, raw);
                }
                return raw;
            } catch (Throwable t) {
                return b.invoke(self, origArgs);
            } finally {
                sInHook.set(Boolean.FALSE);
            }
        }
    }

    public static final class ApmGetResourcesHooker {
        public volatile Method backup;

        public Object callback(Object[] args) throws Throwable {
            Method b = backup;
            if (b == null) return null;
            Object self = args[0];
            ApplicationInfo appInfo = (ApplicationInfo) args[1];
            Object resObj = b.invoke(self, appInfo);
            if (resObj instanceof Resources && appInfo != null && appInfo.packageName != null
                    && !appInfo.packageName.equals(sProcessName)) {
                sAppResources.put((Resources) resObj, appInfo);
            }
            return resObj;
        }
    }

    public static final class ResourcesDrawableHooker {
        public volatile Method backup;

        public Object callback(Object[] args) throws Throwable {
            Method b = backup;
            if (b == null) return null;
            Resources self = (Resources) args[0];
            int resId = (Integer) args[1];
            int density = (Integer) args[2];
            Resources.Theme theme = (Resources.Theme) args[3];
            Object[] origArgs = new Object[]{resId, density, theme};

            // Fast-path: 99% of calls are for the launcher's own UI resources -> zero overhead
            ApplicationInfo appInfo = sAppResources.get(self);
            if (appInfo == null || resId == 0 || Boolean.TRUE.equals(sInHook.get())) {
                return b.invoke(self, origArgs);
            }

            sInHook.set(Boolean.TRUE);
            try {
                Drawable raw = (Drawable) b.invoke(self, origArgs);
                if (raw == null) return null;
                if (!isLikelyAppIcon(self, resId, appInfo)) {
                    return raw;
                }
                String label = appInfo.packageName;
                try {
                    if (appInfo.labelRes != 0) {
                        CharSequence cs = self.getText(appInfo.labelRes);
                        if (cs != null && cs.length() > 0) label = cs.toString();
                    } else if (appInfo.nonLocalizedLabel != null) {
                        label = appInfo.nonLocalizedLabel.toString();
                    }
                } catch (Throwable ignored) {}
                return processIcon(appInfo.packageName, label, resId ^ (density << 16), raw);
            } catch (Throwable t) {
                return b.invoke(self, origArgs);
            } finally {
                sInHook.set(Boolean.FALSE);
            }
        }
    }

    private static boolean isLikelyAppIcon(Resources res, int resId, ApplicationInfo appInfo) {
        if (appInfo != null && resId == appInfo.icon) return true;
        if (res == null) return false;
        try {
            String type = res.getResourceTypeName(resId);
            if ("mipmap".equals(type)) return true;
            if ("drawable".equals(type)) {
                String entry = res.getResourceEntryName(resId).toLowerCase(Locale.US);
                return entry.contains("launcher") || entry.contains("app_icon") || entry.equals("icon")
                        || entry.startsWith("ic_launcher") || entry.endsWith("_icon");
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static Drawable processIcon(
            String pkg,
            String label,
            int keySalt,
            Drawable raw) {
        if (pkg == null || pkg.isEmpty() || pkg.equals("android") || pkg.equals(sProcessName)) {
            return raw;
        }
        Config cfg = sConfig;
        if (!cfg.enabled) {
            return raw;
        }

        String cacheKey = pkg + "#" + keySalt + "#" + raw.getClass().getSimpleName() + "#" + cfg.configHash;
        Drawable.ConstantState cached = sCache.get(cacheKey);
        if (cached != null) {
            Drawable d = cached.newDrawable();
            if (d != null) return d;
        }

        boolean isAdaptive = (raw instanceof AdaptiveIconDrawable);
        PixelGrid analyzeGrid = rasterizeDrawable(raw, ANALYZE_SIZE);
        if (analyzeGrid == null) {
            return raw;
        }

        Config.AppOverride override = cfg.getOverride(pkg);
        IconAnalyzer.AnalysisResult analysis = IconAnalyzer.analyze(analyzeGrid, isAdaptive, cfg, override);

        String bgColorHex = "";
        String bgCss = "";
        if (analysis.action == IconAnalyzer.Action.WHITE_PLATE) {
            bgColorHex = "#ffffff";
            bgCss = "#ffffff";
        } else if (analysis.action == IconAnalyzer.Action.FULL_BLEED
                && cfg.enableAdaptiveBg
                && analysis.cropBox != null
                && !analysis.cropBox.isEmpty()) {
            IconReconstructor.BackgroundField bgField =
                    IconReconstructor.detectAdaptiveBackground(analyzeGrid, analysis.cropBox);
            if (bgField != null) {
                bgColorHex = String.format(Locale.US, "#%06x", bgField.centerColor & 0x00FFFFFF);
                bgCss = bgField.toCssBackground();
            }
        }

        reportAsync(pkg, label, raw.getClass().getSimpleName(), analysis, bgColorHex, bgCss);

        if (analysis.action == IconAnalyzer.Action.NONE || analysis.cropBox == null || analysis.cropBox.isEmpty()) {
            return raw;
        }

        // Rasterize directly at full xxxhdpi resolution (432x432) for razor-sharp output
        PixelGrid hiResGrid = rasterizeDrawable(raw, RENDER_SIZE);
        if (hiResGrid == null) {
            return raw;
        }
        PixelGrid.Bounds hiCrop = scaleBounds(analysis.cropBox, ANALYZE_SIZE, RENDER_SIZE);

        float scale = (override != null && override.scale != 1.0f)
                ? override.scale
                : (analysis.action == IconAnalyzer.Action.FULL_BLEED
                        ? cfg.defaultFullBleedScale
                        : cfg.defaultWhitePlateScale);

        Drawable fixed;
        Resources sysRes = Resources.getSystem();
        if (analysis.action == IconAnalyzer.Action.FULL_BLEED) {
            boolean stripWhiteCorners =
                    analysis.classification == IconAnalyzer.Classification.FAKE_ADAPTIVE_FULL_BLEED;
            PixelGrid rebuilt = IconReconstructor.buildFullBleed(
                    hiResGrid, hiCrop, RENDER_SIZE, scale, stripWhiteCorners, cfg.enableAdaptiveBg);
            Bitmap bmp = Bitmap.createBitmap(rebuilt.pixels, RENDER_SIZE, RENDER_SIZE, Bitmap.Config.ARGB_8888);
            bmp.setDensity(DisplayMetrics.DENSITY_XXXHIGH);
            fixed = new AdaptiveIconDrawable(new BitmapDrawable(sysRes, bmp), null);
        } else {
            PixelGrid fgGrid = IconReconstructor.buildWhitePlateForeground(hiResGrid, hiCrop, RENDER_SIZE, scale);
            Bitmap fgBmp = Bitmap.createBitmap(fgGrid.pixels, RENDER_SIZE, RENDER_SIZE, Bitmap.Config.ARGB_8888);
            fgBmp.setDensity(DisplayMetrics.DENSITY_XXXHIGH);
            fixed = new AdaptiveIconDrawable(new ColorDrawable(Color.WHITE), new BitmapDrawable(sysRes, fgBmp));
        }

        Drawable.ConstantState cs = fixed.getConstantState();
        if (cs != null) {
            sCache.put(cacheKey, cs);
        }
        return fixed;
    }

    private static PixelGrid.Bounds scaleBounds(PixelGrid.Bounds b, int fromSize, int toSize) {
        int l = Math.max(0, Math.min(toSize - 1, Math.round((float) b.left * toSize / fromSize)));
        int t = Math.max(0, Math.min(toSize - 1, Math.round((float) b.top * toSize / fromSize)));
        int r = Math.max(l, Math.min(toSize - 1, Math.round((float) (b.right + 1) * toSize / fromSize) - 1));
        int bt = Math.max(t, Math.min(toSize - 1, Math.round((float) (b.bottom + 1) * toSize / fromSize) - 1));
        return new PixelGrid.Bounds(l, t, r, bt);
    }

    private static PixelGrid rasterizeDrawable(Drawable raw, int size) {
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            if (raw instanceof AdaptiveIconDrawable) {
                AdaptiveIconDrawable aid = (AdaptiveIconDrawable) raw;
                Drawable bg = aid.getBackground();
                if (bg != null) {
                    Drawable bgMut = bg.getConstantState() != null ? bg.getConstantState().newDrawable() : bg;
                    bgMut.setBounds(0, 0, size, size);
                    bgMut.draw(canvas);
                }
                Drawable fg = aid.getForeground();
                if (fg != null) {
                    Drawable fgMut = fg.getConstantState() != null ? fg.getConstantState().newDrawable() : fg;
                    fgMut.setBounds(0, 0, size, size);
                    fgMut.draw(canvas);
                }
            } else {
                Drawable copy = raw.getConstantState() != null ? raw.getConstantState().newDrawable() : raw;
                copy.setBounds(0, 0, size, size);
                copy.draw(canvas);
            }
            int[] pixels = new int[size * size];
            bmp.getPixels(pixels, 0, size, 0, 0, size, size);
            return new PixelGrid(size, size, pixels);
        } catch (Throwable t) {
            Log.w(TAG, "rasterizeDrawable failed", t);
            return null;
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    private static void reportAsync(
            String pkg,
            String label,
            String originalType,
            IconAnalyzer.AnalysisResult r,
            String bgColorHex,
            String bgCss) {
        String sig = r.classification.name() + ":" + r.action.name() + ":" + bgCss;
        if (sig.equals(sReported.get(pkg))) {
            return;
        }
        sReported.put(pkg, sig);
        String json = String.format(Locale.US,
                "{\"packageName\":\"%s\",\"label\":\"%s\",\"sourceProcess\":\"%s\","
                        + "\"originalType\":\"%s\",\"classification\":\"%s\",\"action\":\"%s\","
                        + "\"fillRatio\":%.3f,\"contentRatio\":%.3f,\"whiteBorderRatio\":%.3f,"
                        + "\"hasInnerGreyRing\":%s,\"bgColor\":\"%s\",\"bgCss\":\"%s\",\"reason\":\"%s\",\"updatedAt\":%d}",
                esc(pkg),
                esc(label == null || label.isEmpty() ? pkg : label),
                esc(sProcessName),
                esc(originalType),
                esc(r.classification.name()),
                esc(r.action.name()),
                r.fillRatio,
                r.contentRatio,
                r.whiteBorderRatio,
                r.hasInnerGreyRing ? "true" : "false",
                esc(bgColorHex),
                esc(bgCss),
                esc(r.reason),
                System.currentTimeMillis() / 1000L);
        sReportExec.execute(() -> {
            try {
                Log.i("KsuIconFixReport", json);
            } catch (Throwable ignored) {}
        });
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c >= 0x20) sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }
}
