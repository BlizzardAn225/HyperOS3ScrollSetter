package com.blizzard225.wallpaperscrollfix;

import android.app.WallpaperManager;
import android.content.Context;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceHolder;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/** Keeps the native streaming engine attached while a dark wallpaper changes variants. */
final class DarkWallpaperStreamFix {
    private static final String TAG = "DarkWallpaperStreamFix";
    private static final String HOST = "com.miui.miwallpaper.";
    private static final String SERVICE = HOST + "server.MiuiWallpaperManagerService";
    private static final int HOME = WallpaperManager.FLAG_SYSTEM;
    private static final int LOCK = WallpaperManager.FLAG_LOCK;
    private static final int BOTH = HOME | LOCK;

    private final ThreadLocal<Object> darkUpdate = new ThreadLocal<>();
    private final Class<?> desktopEngine;
    private final Class<?> streamingEngine;
    private final Class<?> packageUtils;
    private final Class<?> wallpaperTypes;
    private final Class<?> effectUtils;
    private final Class<?> controller;

    private DarkWallpaperStreamFix(ClassLoader cl) {
        desktopEngine = XH.findClass(HOST + "wallpaperservice.ImageWallpaper$DesktopEngine", cl);
        streamingEngine = XH.findClass(HOST + "wallpaperservice.impl.StreamingImageEngineImpl", cl);
        packageUtils = XH.findClass(HOST + "utils.PackageUtils", cl);
        wallpaperTypes = XH.findClass(HOST + "utils.WallpaperTypeUtils", cl);
        effectUtils = XH.findClass(HOST + "utils.EffectUtils", cl);
        controller = XH.findClass(HOST + "manager.WallpaperServiceController", cl);
    }

    static void install(ClassLoader cl) {
        if (!MainHook.sForceEffectEnabled && WallpaperZoomFix.detectFoldOrTablet(cl)) {
            return;
        }
        try {
            new DarkWallpaperStreamFix(cl).hook(cl);
            Log.i(TAG, "installed native dark configuration guard");
        } catch (Throwable t) {
            Log.w(TAG, "guard unavailable", t);
        }
    }

    private void hook(ClassLoader cl) throws ReflectiveOperationException {
        Class<?> service = XH.findClass(SERVICE, cl);
        Class<?> configurationCallback = XH.findClass(SERVICE + "$1", cl);
        Class<?> task = XH.findClass(HOST + "server.p", cl);
        Method run = XH.findMethodExact(task, "run");
        Method restore = XH.findMethodExact(service, "R", String.class, int.class, String.class);
        Field taskKind = task.getDeclaredField("a");
        Field taskCallback = task.getDeclaredField("b");
        Field callbackService = enclosingField(configurationCallback, service);
        taskKind.setAccessible(true);
        taskCallback.setAccessible(true);

        // R also serves the normal process restore. Only rewrite calls from the queued
        // configuration task, which visits the home and lock slots independently.
        // 守卫仅在「强制档且 WMP 镜像路由就位」时动作：增强/默认档（或 WMP 安装失败时）
        // 一律放行，保持原生深浅变体切换不被拆（对应文档"仅强制档生效"）。
        MainHook.xposed().hook(restore).intercept(chain -> {
            Object manager = darkUpdate.get();
            int which = (Integer) chain.getArg(1);
            String path = (String) chain.getArg(0);
            if (manager == null || manager != chain.getThisObject()
                    || !MainHook.sForceEffectEnabled
                    || !WallpaperModePolicy.isInstalled()
                    || !"dark".equals(chain.getArg(2))
                    || (which != HOME && which != LOCK)) {
                return chain.proceed();
            }
            if (!canKeepCombined(manager, which, path)) {
                return chain.proceed();
            }
            if (which == LOCK) {
                // The combined Android fallback uses the home image. The caller still reloads
                // the private lock image and sends the original darkModeChanged notification.
                return null;
            }
            return chain.proceed(new Object[]{path, BOTH, chain.getArg(2)});
        });
        MainHook.xposed().hook(run).intercept(chain -> {
            Object manager = null;
            try {
                Object callback = taskCallback.get(chain.getThisObject());
                if (taskKind.getInt(chain.getThisObject()) == 0
                        && configurationCallback.isInstance(callback)) {
                    manager = callbackService.get(callback);
                }
            } catch (ReflectiveOperationException | IllegalArgumentException t) {
                Log.w(TAG, "configuration task shape changed", t);
            }
            if (manager == null) {
                return chain.proceed();
            }
            Object previous = darkUpdate.get();
            darkUpdate.set(manager);
            try {
                return chain.proceed();
            } finally {
                if (previous == null) {
                    darkUpdate.remove();
                } else {
                    darkUpdate.set(previous);
                }
            }
        });
    }

    private boolean canKeepCombined(Object manager, int which, String path) {
        try {
            if (!Boolean.TRUE.equals(XH.callStaticMethod(effectUtils, "e"))) {
                return false;
            }
            Object currentController = XH.callStaticMethod(controller, "m");
            Map<?, ?> listeners = (Map<?, ?>) XH.getObjectField(currentController, "r");
            Object listener = listeners.get(HOME);
            if (listener == null) {
                return false;
            }
            Field listenerEngine = enclosingField(listener.getClass(), desktopEngine.getSuperclass());
            Object engineObject = listenerEngine.get(listener);
            if (!desktopEngine.isInstance(engineObject)
                    || !streamingEngine.isInstance(XH.getObjectField(engineObject, "f"))) {
                return false;
            }
            WallpaperService.Engine engine = (WallpaperService.Engine) engineObject;
            Context context = engine.getDisplayContext();
            Display display = context == null ? null : context.getDisplay();
            SurfaceHolder holder = engine.getSurfaceHolder();
            WallpaperManager wallpaperManager = (WallpaperManager) XH.getObjectField(manager, "j");
            if (engine.isPreview() || display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY
                    || holder == null || !holder.getSurface().isValid()
                    || engine.getWallpaperFlags() != BOTH || wallpaperManager.getWallpaperId(LOCK) != -1) {
                return false;
            }
            boolean dark = XH.getBooleanField(manager, "b");
            String home = activePath(manager, HOME, dark);
            String lock = activePath(manager, LOCK, dark);
            return home != null && lock != null
                    && (MainHook.sForceEffectEnabled
                    || !Boolean.TRUE.equals(XH.callMethod(currentController, "o")))
                    && (which == HOME ? home : lock).equals(path);
        } catch (Throwable t) {
            Log.w(TAG, "could not verify combined native streaming state", t);
            return false;
        }
    }

    private String activePath(Object manager, int which, boolean dark) {
        Object data = XH.callMethod(manager, "t", which);
        if (data == null) {
            return null;
        }
        String type = (String) XH.callStaticMethod(wallpaperTypes, "a", XH.getObjectField(data, "b"));
        Object owner = XH.getObjectField(data, "j");
        if ((!"image".equals(type) && !"dark".equals(type))
                || !Boolean.TRUE.equals(XH.callStaticMethod(packageUtils, "d", owner))) {
            return null;
        }
        String path = (String) XH.callMethod(data, "c", dark);
        if (path == null || path.isEmpty() || !new File(path).isFile()) {
            return null;
        }
        return path;
    }

    private static Field enclosingField(Class<?> type, Class<?> enclosing) throws NoSuchFieldException {
        for (Field field : type.getDeclaredFields()) {
            if (enclosing.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                return field;
            }
        }
        throw new NoSuchFieldException(type.getName() + " enclosing " + enclosing.getName());
    }
}
