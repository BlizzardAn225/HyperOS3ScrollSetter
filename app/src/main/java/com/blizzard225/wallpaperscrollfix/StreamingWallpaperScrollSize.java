package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.util.Size;
import android.view.Display;
import android.view.SurfaceHolder;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keeps the two native image-update tasks on the same scrolling size calculation. */
final class StreamingWallpaperScrollSize {
    private static final String TAG = "StreamingWallpaperScrollSize";
    private static final String HOST = "com.miui.miwallpaper.";

    private StreamingWallpaperScrollSize() {
    }

    static void install(ClassLoader loader) {
        try {
            Class<?> streamEngine = XH.findClass(HOST + "wallpaperservice.impl.StreamingImageEngineImpl", loader);
            Class<?> imageEngine = XH.findClass(HOST + "wallpaperservice.impl.ImageEngineImpl", loader);
            Class<?> engineWrapper = XH.findClass(HOST + "wallpaperservice.UniversalWallpaper$UniversalEngine", loader);
            Class<?> engineService = XH.findClass(HOST + "wallpaperservice.service.EngineService", loader);
            Class<?> streamRenderer = XH.findClass(HOST + "container.openGL.StreamAnimImageWallpaperRenderer", loader);
            Class<?> desktopRenderer = XH.findClass(HOST + "container.openGL.DesktopAnimImageWallpaperRenderer", loader);
            Field renderer = typedField(streamEngine, "Z", streamRenderer);
            Field wrapper = typedField(imageEngine, "g", engineWrapper);
            Field currentEngine = typedField(engineWrapper, "f", engineService);
            Field desktop = typedField(streamRenderer, "g", desktopRenderer);
            Field scrollEnabled = typedField(desktopRenderer, "d", boolean.class);
            Method desktopSize = XH.findMethodExact(desktopRenderer, "reportSurfaceSize");
            Method streamSize = XH.findMethodExact(streamRenderer, "reportSurfaceSize");
            if (desktopSize.getReturnType() != Size.class || streamSize.getReturnType() != Size.class) {
                Log.w(TAG, "scroll size unavailable: renderer method changed");
                return;
            }

            Map<Object, WeakReference<Object>> owners = new WeakHashMap<>();
            AtomicBoolean loggedFailure = new AtomicBoolean();
            MainHook.xposed().hook(XH.findMethodExact(streamEngine, "x", SurfaceHolder.class)).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object engine = chain.getThisObject();
                    Object currentRenderer = renderer.get(engine);
                    if (currentRenderer != null) {
                        synchronized (owners) {
                            owners.put(currentRenderer, new WeakReference<>(engine));
                        }
                    }
                } catch (ReflectiveOperationException failure) {
                    warnOnce(loggedFailure, failure);
                }
                return result;
            });

            MainHook.xposed().hook(streamSize).intercept(chain -> {
                try {
                    Object currentRenderer = chain.getThisObject();
                    Object engine;
                    synchronized (owners) {
                        WeakReference<Object> reference = owners.get(currentRenderer);
                        engine = reference == null ? null : reference.get();
                    }
                    if (engine != null && renderer.get(engine) == currentRenderer) {
                        WallpaperService.Engine owner = (WallpaperService.Engine) wrapper.get(engine);
                        if (isActiveSharedEngine(owner, engine, currentEngine)) {
                            Object desktopRendererForStream = desktop.get(currentRenderer);
                            if (desktopRendererForStream != null && scrollEnabled.getBoolean(desktopRendererForStream)) {
                                // Use the streaming renderer's own desktop renderer. The parallel
                                // desktop update already uses the same renderer class and formula.
                                Size size = (Size) desktopSize.invoke(desktopRendererForStream);
                                if (size != null && size.getWidth() > 0 && size.getHeight() > 0
                                        && isActiveSharedEngine(owner, engine, currentEngine)) {
                                    return size;
                                }
                            }
                        }
                    }
                } catch (Throwable failure) {
                    warnOnce(loggedFailure, failure);
                }
                return chain.proceed();
            });
            Log.i(TAG, "stream scroll size hook installed");
        } catch (Throwable failure) {
            Log.w(TAG, "stream scroll size hook unavailable", failure);
        }
    }

    private static boolean isActiveSharedEngine(WallpaperService.Engine owner, Object engine,
            Field currentEngine) throws IllegalAccessException {
        if (owner == null || owner.isPreview() || owner.getWallpaperFlags() != 3
                || currentEngine.get(owner) != engine) {
            return false;
        }
        Context context = owner.getDisplayContext();
        Display display = context == null ? null : context.getDisplay();
        return display != null && display.getDisplayId() == Display.DEFAULT_DISPLAY;
    }

    private static Field typedField(Class<?> owner, String name, Class<?> type) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        if (field.getType() != type) {
            throw new NoSuchFieldException(owner.getName() + "." + name + " has unexpected type");
        }
        field.setAccessible(true);
        return field;
    }

    private static void warnOnce(AtomicBoolean logged, Throwable failure) {
        if (logged.compareAndSet(false, true)) {
            Log.w(TAG, "stream scroll size failed", failure);
        }
    }
}
