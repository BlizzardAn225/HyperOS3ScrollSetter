package com.blizzard225.wallpaperscrollfix;

import android.app.WallpaperManager;
import android.service.wallpaper.WallpaperService;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/** Keeps a physically separate, native static lock layer drawable. */
final class IndependentLockVisibility {
    private static final String TAG = "WallpaperLockVisibility";
    private static final String HOST = "com.miui.miwallpaper.";
    private static final int HOME = WallpaperManager.FLAG_SYSTEM;
    private static final int LOCK = WallpaperManager.FLAG_LOCK;

    private final Class<?> pictorialService;
    private final Class<?> pictorialEngine;
    private final Class<?> lockImage;
    private final Class<?> lockStream;
    private final Class<?> wallpaperTypes;
    private final Class<?> owners;
    private final ThreadLocal<Scope> scope = new ThreadLocal<>();
    private final ThreadLocal<Object> rebindStream = new ThreadLocal<>();
    private final AtomicBoolean factoryReported = new AtomicBoolean();
    private final AtomicBoolean visibilityReported = new AtomicBoolean();

    private IndependentLockVisibility(ClassLoader loader) {
        pictorialService = XH.findClass(HOST + "wallpaperservice.MiuiKeyguardPictorialWallpaper", loader);
        pictorialEngine = XH.findClass(pictorialService.getName() + "$KeyguardEngine", loader);
        lockImage = XH.findClass(HOST + "wallpaperservice.impl.keyguard.KeyguardImageEngineImpl", loader);
        lockStream = XH.findClass(HOST + "wallpaperservice.impl.keyguard.KeyguardStreamImageEngineImpl", loader);
        wallpaperTypes = XH.findClass(HOST + "utils.WallpaperTypeUtils", loader);
        owners = XH.findClass(HOST + "utils.PackageUtils", loader);
    }

    static void install(ClassLoader loader) {
        try {
            new IndependentLockVisibility(loader).hook(loader);
            Log.i(TAG, "independent static lock visibility guard installed");
        } catch (RuntimeException | LinkageError failure) {
            Log.w(TAG, "independent static lock visibility guard unavailable", failure);
        }
    }

    private void hook(ClassLoader loader) {
        Class<?> controller = XH.findClass(HOST + "manager.WallpaperServiceController", loader);
        Class<?> effects = XH.findClass(HOST + "utils.EffectUtils", loader);
        Method sameLayer = XH.findMethodExact(controller, "b");
        Method sharedEngine = XH.findMethodExact(controller, "B");
        Method streamEnabled = XH.findMethodExact(effects, "e");
        Method create = XH.findMethodExact(wallpaperTypes, "b", pictorialService.getSuperclass(),
                String.class, boolean.class, int.class);
        Method setAlpha = XH.findMethodExact(pictorialEngine, "j", float.class, boolean.class);
        Method update = XH.findMethodExact(pictorialEngine, "e", int.class, String.class);
        Method canReuse = XH.findMethodExact(lockStream, "p", String.class);
        Method wake = XH.findMethodExact(lockImage, "a");
        Method show = XH.findMethodExact(lockImage, "d");
        Method visibleAfterLayout = XH.findMethodExact(lockImage, "r");

        XposedInterface xposed = MainHook.xposed();
        xposed.hook(streamEnabled).setPriority(XposedInterface.PRIORITY_DEFAULT + 1)
                .intercept(chain -> scope.get() == null ? chain.proceed() : false);
        xposed.hook(sameLayer).intercept(this::sameLayer);
        xposed.hook(sharedEngine).intercept(this::sameLayer);
        xposed.hook(create).intercept(this::create);
        xposed.hook(setAlpha).intercept(this::setAlpha);
        xposed.hook(update).intercept(this::update);
        xposed.hook(canReuse).intercept(chain -> chain.getThisObject() == rebindStream.get()
                ? false : chain.proceed());
        for (Method method : new Method[]{wake, show, visibleAfterLayout}) {
            xposed.hook(method).intercept(this::show);
        }
    }

    private Object create(XposedInterface.Chain chain) throws Throwable {
        Object service = chain.getArg(0);
        if (!pictorialService.isInstance(service) || !isStatic(chain.getArg(1))
                || !Boolean.TRUE.equals(chain.getArg(2)) || ((Integer) chain.getArg(3) & LOCK) == 0) {
            return chain.proceed();
        }
        Object controller = null;
        try {
            controller = independentController(engineOf(service));
        } catch (RuntimeException | LinkageError ignored) {
            // Preserve the native factory on hosts with a different service layout.
        }
        if (controller == null) {
            return chain.proceed();
        }
        Object renderer = withIndependentLock(chain, controller, false);
        if (lockImage.isInstance(renderer) && factoryReported.compareAndSet(false, true)) {
            Log.i(TAG, "selected drawable renderer for independent static Pictorial lock");
        }
        return renderer;
    }

    private Object setAlpha(XposedInterface.Chain chain) throws Throwable {
        if ((Float) chain.getArg(0) != 1.0f || scope.get() != null) {
            return chain.proceed();
        }
        WallpaperService.Engine window = (WallpaperService.Engine) chain.getThisObject();
        Object controller = null;
        try {
            Object renderer = XH.getObjectField(window, "f");
            if (isCurrent(window, renderer)) {
                controller = independentController(window);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The caller will keep the native alpha decision.
        }
        return controller == null ? chain.proceed() : withIndependentLock(chain, controller, false);
    }

    private Object update(XposedInterface.Chain chain) throws Throwable {
        if (!isStatic(chain.getArg(1)) || ((Integer) chain.getArg(0) & (LOCK | 8)) == 0
                || rebindStream.get() != null) {
            return chain.proceed();
        }
        WallpaperService.Engine window = (WallpaperService.Engine) chain.getThisObject();
        Object renderer = null;
        try {
            Object current = XH.getObjectField(window, "f");
            if (lockStream.isInstance(current) && isCurrent(window, current)
                    && independentController(window) != null) {
                renderer = current;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The native update can still reuse its current renderer.
        }
        if (renderer == null) {
            return chain.proceed();
        }
        // The inherited image type check accepts the stream placeholder as a reusable image.
        // Let the native update replace that particular renderer using its usual setup path.
        rebindStream.set(renderer);
        try {
            return chain.proceed();
        } finally {
            rebindStream.remove();
        }
    }

    private Object show(XposedInterface.Chain chain) throws Throwable {
        if (scope.get() != null) {
            return chain.proceed();
        }
        Object controller = null;
        try {
            Object renderer = chain.getThisObject();
            Object window = XH.getObjectField(renderer, "g");
            if (pictorialEngine.isInstance(window) && isCurrent((WallpaperService.Engine) window, renderer)) {
                controller = independentController((WallpaperService.Engine) window);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Preserve the native visibility path for unattached renderers.
        }
        return controller == null ? chain.proceed() : withIndependentLock(chain, controller, true);
    }

    private Object sameLayer(XposedInterface.Chain chain) throws Throwable {
        Scope current = scope.get();
        if (current == null || !current.visibility || current.controller != chain.getThisObject()) {
            return chain.proceed();
        }
        Object result = chain.proceed();
        if (Boolean.TRUE.equals(result) && visibilityReported.compareAndSet(false, true)) {
            Log.i(TAG, "keeping actual independent static lock visible");
        }
        return false;
    }

    private Object withIndependentLock(XposedInterface.Chain chain, Object controller, boolean visibility)
            throws Throwable {
        if (scope.get() != null) {
            return chain.proceed();
        }
        scope.set(new Scope(controller, visibility));
        try {
            return chain.proceed();
        } finally {
            scope.remove();
        }
    }

    private WallpaperService.Engine engineOf(Object service) {
        Object engine = XH.getObjectField(service, "d");
        return pictorialEngine.isInstance(engine) ? (WallpaperService.Engine) engine : null;
    }

    private boolean isCurrent(WallpaperService.Engine window, Object renderer) {
        if (!lockImage.isInstance(renderer) && !lockStream.isInstance(renderer)) {
            return false;
        }
        Object service = XH.getObjectField(renderer, "d");
        return pictorialService.isInstance(service) && window == engineOf(service)
                && XH.getObjectField(window, "f") == renderer
                && XH.getObjectField(renderer, "g") == window;
    }

    private Object independentController(WallpaperService.Engine window) {
        if (!WallpaperModePolicy.hasFlags(window, LOCK)) {
            return null;
        }
        Object controller = XH.getObjectField(window, "o");
        Object manager = XH.getObjectField(controller, "m");
        boolean dark = XH.getBooleanField(manager, "b");
        if (!validStaticSlot(manager, HOME, dark) || !validStaticSlot(manager, LOCK, dark)) {
            return null;
        }
        WallpaperManager system = (WallpaperManager) XH.getObjectField(manager, "j");
        // The system already knows both committed slots during cold Pictorial attachment,
        // even when the desktop engine has not been instantiated in this process yet.
        return system.getWallpaperId(HOME) > 0 && system.getWallpaperId(LOCK) > 0 ? controller : null;
    }

    private boolean validStaticSlot(Object manager, int which, boolean dark) {
        Object slot = XH.callMethod(manager, "t", which);
        if (slot == null || !isStatic(XH.callStaticMethod(wallpaperTypes, "a", XH.getObjectField(slot, "b")))
                || !Boolean.TRUE.equals(XH.callStaticMethod(owners, "d", XH.getObjectField(slot, "j")))) {
            return false;
        }
        Object path = XH.callMethod(slot, "c", dark);
        return path instanceof String file && !file.isEmpty() && new File(file).isFile();
    }

    private static boolean isStatic(Object type) {
        return "image".equals(type) || "dark".equals(type);
    }

    private record Scope(Object controller, boolean visibility) {}
}
