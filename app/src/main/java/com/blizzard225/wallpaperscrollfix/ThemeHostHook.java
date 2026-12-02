package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.graphics.Bitmap;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * com.android.thememanager（主题）宿主 Hook：
 * 强开壁纸 isScrollable 相关参数 + 桌面壁纸跳过裁切。
 * 适配 11.5.4（versionName 11.5.4.0）：类名已去混淆——
 * util.lh→util.WallpaperUtils、util.oc→util.FixScreenSizeUtils、util.ngy→util.WallpaperTrackData、
 * template.c→template.WallpaperApplyParam；方法短名 qkj8→cv06、d→ktq（private）；
 * WindowScreenUtils$ScreenType 漂移到 basemodule.utils 包；其余方法短名未变。
 */
class ThemeHostHook {

    private ThemeHostHook() {
    }

    // ================================================================
    // com.android.thememanager
    // ================================================================
    static void hookThemePkg(ClassLoader cl) {
        MainHook.log("hooked into " + MainHook.THEME_PKG);

        hookThemeOcQ(cl);
        hookThemeOcN(cl);
        hookThemeN5r1(cl);
        hookThemeL(cl);
        hookThemeLrht(cl);
        hookThemeGyi(cl);
        hookThemeNi7(cl);
        hookThemeTemplateApiCrop(cl);
        hookThemeApplyWallpaper(cl);
    }

    private static void hookThemeOcQ(ClassLoader cl) {
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.FixScreenSizeUtils", cl),
                    "q", int.class, int.class, boolean.class, boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean original = (Boolean) chain.getArg(2);
                if (!original) {
                    MainHook.log("[Theme]: FixScreenSizeUtils.q isScrollable false->true "
                            + " img=" + chain.getArg(0) + "x" + chain.getArg(1));
                    return chain.proceed(new Object[]{
                            chain.getArg(0), chain.getArg(1), true, chain.getArg(3)});
                }
                return chain.proceed();
            });
            MainHook.log("Hook FixScreenSizeUtils.q OK");
        } catch (Throwable t) {
            MainHook.logError("Hook FixScreenSizeUtils.q failed", t);
        }
    }

    private static void hookThemeOcN(ClassLoader cl) {
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.FixScreenSizeUtils", cl),
                    "n", boolean.class, int.class, int.class, float.class, boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean original = (Boolean) chain.getArg(0);
                if (!original) {
                    MainHook.log("[Theme]: FixScreenSizeUtils.n isScrollable false->true");
                    return chain.proceed(new Object[]{
                            true, chain.getArg(1), chain.getArg(2), chain.getArg(3), chain.getArg(4)});
                }
                return chain.proceed();
            });
            MainHook.log("Hook FixScreenSizeUtils.n OK");
        } catch (Throwable t) {
            MainHook.logError("Hook FixScreenSizeUtils.n failed", t);
        }
    }

    private static void hookThemeN5r1(ClassLoader cl) {
        try {
            Class<?> screenTypeClass = XH.findClass(
                    "com.android.thememanager.basemodule.utils.WindowScreenUtils$ScreenType", cl);
            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.WallpaperUtils", cl),
                    "n5r1", boolean.class, screenTypeClass);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean original = (Boolean) chain.getArg(0);
                if (!original) {
                    MainHook.log("[Theme]: WallpaperUtils.n5r1 isScrollable false->true");
                    return chain.proceed(new Object[]{true, chain.getArg(1)});
                }
                return chain.proceed();
            });
            MainHook.log("Hook WallpaperUtils.n5r1 OK");
        } catch (Throwable t) {
            MainHook.logError("Hook WallpaperUtils.n5r1 failed", t);
        }
    }

    private static void hookThemeL(ClassLoader cl) {
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.WallpaperUtils", cl),
                    "l", boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean original = (Boolean) chain.getArg(0);
                if (!original) {
                    MainHook.log("[Theme]: WallpaperUtils.l isScrollable false->true");
                    return chain.proceed(new Object[]{true});
                }
                return chain.proceed();
            });
            MainHook.log("Hook WallpaperUtils.l OK");
        } catch (Throwable t) {
            MainHook.logError("Hook WallpaperUtils.l failed", t);
        }
    }

    private static void hookThemeLrht(ClassLoader cl) {
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.WallpaperUtils", cl),
                    "lrht");
            MainHook.xposed().hook(m).intercept(chain -> true);
            MainHook.log("Hook WallpaperUtils.lrht -> true OK");
        } catch (Throwable t) {
            MainHook.logError("Hook WallpaperUtils.lrht failed", t);
        }
    }

    private static void hookThemeGyi(ClassLoader cl) {
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.WallpaperUtils", cl),
                    "gyi", Context.class, boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean original = (Boolean) chain.getArg(1);
                if (!original) {
                    MainHook.log("[Theme]: WallpaperUtils.gyi false->true");
                    return chain.proceed(new Object[]{chain.getArg(0), true});
                }
                return chain.proceed();
            });
            MainHook.log("Hook WallpaperUtils.gyi OK");
        } catch (Throwable t) {
            MainHook.logError("Hook WallpaperUtils.gyi failed", t);
        }
    }

    private static void hookThemeNi7(ClassLoader cl) {
        try {
            Class<?> ngyClass = XH.findClass("com.android.thememanager.util.WallpaperTrackData", cl);
            Class<?> applyInfosClass = XH.findClass(
                    "com.android.thememanager.model.WallpaperApplyInfos", cl);

            Method m = XH.findMethodExact(
                    XH.findClass("com.android.thememanager.util.WallpaperUtils", cl),
                    "ni7",
                    Context.class,
                    String.class,
                    Bitmap.class,
                    android.graphics.Matrix.class,
                    boolean.class,
                    boolean.class,
                    boolean.class,
                    boolean.class,
                    Bitmap.class,
                    ngyClass,
                    applyInfosClass,
                    boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                Object[] args = chain.getArgs().toArray();
                boolean isLockscreen = (Boolean) args[5];
                boolean isScrollable = (Boolean) args[6];
                if (!isLockscreen && !isScrollable) {
                    args[6] = true;
                    MainHook.log("[Theme]: WallpaperUtils.ni7 isScrollable false->true");
                    return chain.proceed(args);
                }
                return chain.proceed();
            });
            MainHook.log("Hook WallpaperUtils.ni7 OK");
        } catch (Throwable t) {
            MainHook.logError("Hook WallpaperUtils.ni7 failed", t);
        }
    }

    private static void hookThemeApplyWallpaper(ClassLoader cl) {
        Class<?> wallpaperInfoClass;
        Class<?> wallpaperApplyParamClass;
        try {
            wallpaperInfoClass = cl.loadClass(
                    "com.miui.keyguard.editor.data.bean.WallpaperInfo");
            wallpaperApplyParamClass = cl.loadClass(
                    "com.miui.keyguard.editor.data.template.WallpaperApplyParam");
        } catch (Throwable t) {
            MainHook.logError("[Theme]: Failed to load classes for applyWallpaper hooks", t);
            return;
        }

        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.keyguard.editor.data.template.TemplateApiImpl", cl),
                    "cv06",
                    wallpaperInfoClass, String.class,
                    boolean.class, boolean.class, boolean.class,
                    Bitmap.class, wallpaperApplyParamClass, boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean isLock = (Boolean) chain.getArg(3);
                MainHook.sIsLockscreenWallpaper.set(isLock);
                MainHook.log("[Theme]: cv06(applyImageWallpaper) isLock=" + isLock);
                try {
                    return chain.proceed();
                } finally {
                    MainHook.sIsLockscreenWallpaper.remove();
                }
            });
            MainHook.log("[Theme]: Hook cv06(applyImageWallpaper) OK");
        } catch (Throwable t) {
            MainHook.logError("[Theme]: Hook cv06(applyImageWallpaper) failed", t);
        }

        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.keyguard.editor.data.template.TemplateApiImpl", cl),
                    "ktq",
                    wallpaperInfoClass, String.class,
                    boolean.class, boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                boolean isLock = (Boolean) chain.getArg(2);
                MainHook.sIsLockscreenWallpaper.set(isLock);
                MainHook.log("[Theme]: ktq(applyGalleryWallpaper) isLock=" + isLock);
                try {
                    return chain.proceed();
                } finally {
                    MainHook.sIsLockscreenWallpaper.remove();
                }
            });
            MainHook.log("[Theme]: Hook ktq(applyGalleryWallpaper) OK");
        } catch (Throwable t) {
            MainHook.logError("[Theme]: Hook ktq(applyGalleryWallpaper) failed", t);
        }
    }

    // ================================================================
    // thememanagerOS3: Hook TemplateApiImpl.s() 跳过裁切
    // 仅对桌面壁纸跳过裁切，锁屏壁纸允许正常裁切
    // ================================================================
    private static void hookThemeTemplateApiCrop(ClassLoader cl) {
        try {
            Class<?> wallpaperPositionInfo = cl.loadClass(
                    "com.miui.keyguard.editor.data.bean.WallpaperPositionInfo");
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.keyguard.editor.data.template.TemplateApiImpl", cl),
                    "s",
                    Bitmap.class, wallpaperPositionInfo, boolean.class);
            MainHook.xposed().hook(m).intercept(chain -> {
                Boolean isLock = MainHook.sIsLockscreenWallpaper.get();
                if (isLock != null && isLock) {
                    MainHook.log("[Theme]: s(cropBitmap) allowing normal crop for lockscreen wallpaper");
                    return chain.proceed();
                }
                Bitmap original = (Bitmap) chain.getArg(0);
                if (original != null) {
                    MainHook.log("[Theme]: s(cropBitmap) intercepted for home wallpaper, "
                            + "returning original " + original.getWidth() + "x" + original.getHeight());
                    return original;
                }
                return chain.proceed();
            });
            MainHook.log("[Theme]: Hook TemplateApiImpl.s OK");
        } catch (Throwable t) {
            MainHook.logError("[Theme]: Hook TemplateApiImpl.s failed", t);
        }
    }
}
