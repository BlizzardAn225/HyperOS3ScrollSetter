package com.blizzard225.wallpaperscrollfix;

import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/** Uses Xiaomi's wake animation on the desktop renderer reused by the lockscreen. */
final class TabletWallpaperWakeFix {
    private static final String TAG = "WallpaperTabletWakeFix";
    private static final String HOST = "com.miui.miwallpaper.";
    private static final int DESKTOP_WAKE_RESET = 9;

    private final ThreadLocal<Object> wakeEngine = new ThreadLocal<>();
    private final AtomicBoolean reportedFailure = new AtomicBoolean();

    private final Field taskKind;
    private final Field taskEngine;
    private final Field desktopRenderer;
    private final Field animator;
    private final Field engineController;
    private final Field engineWindow;
    private final Field registeredListeners;
    private final Field windowListener;
    private final Field listenerWindow;
    private final Field keyguardLayout;
    private final Field locked;
    private final Field screenOn;
    private final Method sameImage;
    private final Method miuiWallpaper;
    private final Method sameNativeEffect;
    private final Method manager;
    private final Method effectId;
    private final Method shaderId;
    private final Method sameBlur;
    private final Method effectType;
    private final Method systemEffectType;
    private final Method glassId;
    private final Method effectShown;
    private final Method prepareRender;
    private final Method startWake;
    private final Method windowSurface;
    private final Method reset;
    private final Method run;
    private final Class<?> animatorClass;
    private final Class<?> desktopEngineClass;

    static void install(ClassLoader loader) {
        try {
            new TabletWallpaperWakeFix(loader).hook();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            Log.w(TAG, "same-effect wake fix unavailable", failure);
        }
    }

    private TabletWallpaperWakeFix(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> task = XH.findClass("l1.a", loader);
        desktopEngineClass = XH.findClass(HOST + "wallpaperservice.impl.desktop.DesktopImageEngineImpl", loader);
        Class<?> engine = XH.findClass(HOST + "wallpaperservice.impl.ImageEngineImpl", loader);
        Class<?> window = XH.findClass(HOST + "wallpaperservice.UniversalWallpaper$UniversalEngine", loader);
        Class<?> keyguardWindow = XH.findClass(
                HOST + "wallpaperservice.MiuiKeyguardPictorialWallpaper$KeyguardEngine", loader);
        Class<?> controller = XH.findClass(HOST + "manager.WallpaperServiceController", loader);
        Class<?> managerClass = XH.findClass(HOST + "server.MiuiWallpaperManagerService", loader);
        Class<?> systemSettings = XH.findClass(HOST + "utils.SystemSettingUtils", loader);
        Class<?> renderer = XH.findClass(HOST + "opengl.AnimImageWallpaperRenderer", loader);
        Class<?> desktopRendererClass = XH.findClass(HOST + "container.openGL.DesktopAnimImageWallpaperRenderer", loader);
        animatorClass = XH.findClass(HOST + "opengl.ordinary.AnimatorProgram", loader);

        taskKind = field(task, "a", int.class);
        taskEngine = field(task, "b", desktopEngineClass);
        desktopRenderer = field(desktopEngineClass, "H", desktopRendererClass);
        engineController = field(engine, "q", controller);
        engineWindow = field(engine, "g", window);
        windowListener = window.getDeclaredField("t");
        windowListener.setAccessible(true);
        listenerWindow = enclosingWindow(windowListener.getType(), window, loader);
        keyguardLayout = field(keyguardWindow, "w", WindowManager.LayoutParams.class);
        registeredListeners = field(controller, "r", Map.class);
        locked = field(controller, "b", boolean.class);
        screenOn = field(controller, "a", boolean.class);
        animator = field(renderer.getSuperclass(), "mAnimator", animatorClass);

        sameImage = XH.findMethodExact(controller, "o");
        miuiWallpaper = XH.findMethodExact(controller, "y");
        sameNativeEffect = XH.findMethodExact(controller, "b");
        manager = XH.findMethodExact(managerClass, "p");
        effectId = XH.findMethodExact(managerClass, "n", int.class);
        shaderId = XH.findMethodExact(managerClass, "x", int.class);
        sameBlur = XH.findMethodExact(managerClass, "F");
        effectType = XH.findMethodExact(animatorClass, "getEffectType");
        systemEffectType = XH.findMethodExact(systemSettings, "i", int.class);
        glassId = XH.findMethodExact(animatorClass, "getGlassId");
        effectShown = XH.findMethodExact(animatorClass, "isShowAnimatorStatus");
        prepareRender = XH.findMethodExact(engine, "V");
        startWake = XH.findMethodExact(renderer, "startGlassAnim");
        windowSurface = XH.findMethodExact(window, "c");
        reset = XH.findMethodExact(renderer, "resetAnimatorHideStatus");
        run = XH.findMethodExact(task, "run");
    }

    private void hook() {
        XposedInterface xposed = MainHook.xposed();
        xposed.hook(reset).intercept(this::replaceReset);
        xposed.hook(run).intercept(this::markDesktopWake);
    }

    private Object markDesktopWake(XposedInterface.Chain chain) throws Throwable {
        Object engine = null;
        try {
            if (taskKind.getInt(chain.getThisObject()) == DESKTOP_WAKE_RESET) {
                engine = taskEngine.get(chain.getThisObject());
            }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            reportFallback(failure);
        }
        if (engine == null || engine.getClass() != desktopEngineClass) {
            return chain.proceed();
        }
        Object previous = wakeEngine.get();
        wakeEngine.set(engine);
        try {
            return chain.proceed();
        } finally {
            if (previous == null) {
                wakeEngine.remove();
            } else {
                wakeEngine.set(previous);
            }
        }
    }

    private Object replaceReset(XposedInterface.Chain chain) throws Throwable {
        Object engine = wakeEngine.get();
        if (engine == null) {
            return chain.proceed();
        }
        try {
            if (startSharedWake(engine, chain.getThisObject())) {
                return null;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            reportFallback(failure);
        }
        return chain.proceed();
    }

    private boolean startSharedWake(Object engine, Object renderer) throws ReflectiveOperationException {
        Object controller = engineController.get(engine);
        if (desktopRenderer.get(engine) != renderer || !reusesDesktop(engine, controller)) {
            return false;
        }
        Object wallpaperManager = manager.invoke(null);
        int homeId = (Integer) effectId.invoke(wallpaperManager, 1);
        int shader = (Integer) shaderId.invoke(wallpaperManager, 1);
        int type = (Integer) systemEffectType.invoke(null, 1);
        Object program = animator.get(renderer);
        if (homeId <= 0 || !Integer.valueOf(homeId).equals(effectId.invoke(wallpaperManager, 2))
                || type <= 0 || !Integer.valueOf(type).equals(systemEffectType.invoke(null, 2))
                || !Integer.valueOf(shader).equals(shaderId.invoke(wallpaperManager, 2))
                || !Boolean.TRUE.equals(sameBlur.invoke(wallpaperManager))
                || !matchesProgram(program, type, shader)
                || !Boolean.TRUE.equals(effectShown.invoke(program))) {
            return false;
        }
        // The independent lockscreen also prepares its GL surface before starting the shader animation.
        prepareRender.invoke(engine);
        if (!reusesDesktop(engine, controller)
                || !matchesProgram(animator.get(renderer), type, shader)) {
            return false;
        }
        startWake.invoke(renderer);
        return true;
    }

    private void reportFallback(Throwable failure) {
        if (reportedFailure.compareAndSet(false, true)) {
            Log.w(TAG, "same-effect wake fix fell back to Xiaomi reset", failure);
        }
    }

    private boolean reusesDesktop(Object engine, Object controller) throws ReflectiveOperationException {
        if (controller == null || !locked.getBoolean(controller) || !screenOn.getBoolean(controller)
                || !Boolean.TRUE.equals(sameImage.invoke(controller))
                || !Boolean.TRUE.equals(miuiWallpaper.invoke(null))
                || !Boolean.TRUE.equals(sameNativeEffect.invoke(controller))) {
            return false;
        }
        if (!(engineWindow.get(engine) instanceof WallpaperService.Engine window)
                || window.isPreview() || window.getDisplayContext().getDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) {
            return false;
        }
        Object listener = windowListener.get(window);
        if (!(registeredListeners.get(controller) instanceof Map<?, ?> listeners)
                || listener == null || listeners.get(1) != listener
                || !keyguardLayerHidden(listeners.get(2))) {
            return false;
        }
        SurfaceHolder holder = window.getSurfaceHolder();
        Surface surface = holder == null ? null : holder.getSurface();
        return surface != null && surface.isValid()
                && windowSurface.invoke(window) instanceof SurfaceControl control && control.isValid();
    }

    private boolean keyguardLayerHidden(Object listener) throws ReflectiveOperationException {
        if (listener == null) {
            return true;
        }
        if (listenerWindow == null || !listenerWindow.getDeclaringClass().isInstance(listener)) {
            return false;
        }
        Object window = listenerWindow.get(listener);
        return keyguardLayout.getDeclaringClass().isInstance(window)
                && keyguardLayout.get(window) instanceof WindowManager.LayoutParams layout
                && layout.alpha == 0.0f;
    }

    static Field enclosingWindow(Class<?> listenerType, Class<?> window, ClassLoader loader) {
        try {
            Class<?> listener = XH.findClass(window.getName() + "$2", loader);
            if (listenerType.isAssignableFrom(listener)) {
                for (Field candidate : listener.getDeclaredFields()) {
                    if (candidate.getType() == window && !java.lang.reflect.Modifier.isStatic(candidate.getModifiers())) {
                        candidate.setAccessible(true);
                        return candidate;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // An unknown lockscreen listener cannot establish that its layer is hidden.
        }
        return null;
    }

    private boolean matchesProgram(Object program, int type, int shader) throws ReflectiveOperationException {
        return program != null && Integer.valueOf(type).equals(effectType.invoke(program))
                && Integer.valueOf(shader).equals(glassId.invoke(program))
                && program.getClass().getMethod("startGlassAnim").getDeclaringClass() != animatorClass;
    }

    private static Field field(Class<?> owner, String name, Class<?> type) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if (!type.isAssignableFrom(field.getType())) {
            throw new NoSuchFieldException(owner.getName() + "." + name);
        }
        field.setAccessible(true);
        return field;
    }
}
