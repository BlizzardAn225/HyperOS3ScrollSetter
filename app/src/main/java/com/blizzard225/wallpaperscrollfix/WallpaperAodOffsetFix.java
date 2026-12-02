package com.blizzard225.wallpaperscrollfix;

import android.graphics.Point;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceControl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/** Keeps the existing SystemUI wake/sleep animation on the shared wallpaper's current page. */
final class WallpaperAodOffsetFix {
    private static final String TAG = "WallpaperAodOffsetFix";
    private static final String VIEW_ROOT = "android.view.ViewRootImpl";
    private static final String FRAME_CALLBACK = "lambda$addKeyguardDrawingCallback$27";
    private static final String KEYGUARD_PANEL =
            "com.android.keyguard.panel.KeyguardPanelViewController";
    private static final long ACTIVE_MS = 4_000L;
    private static final ThreadLocal<Lookup> LOOKUP = new ThreadLocal<>();
    private static final ThreadLocal<Frame> DRAWING = new ThreadLocal<>();
    private static final AtomicBoolean REPORTED_FAILURE = new AtomicBoolean();

    private static Method getLayerId;
    private static Method getPosition;
    private static Field targetSurface;
    private static Method getDisplayManager;
    private static Method getRealDisplay;
    private static volatile Target activeTarget;

    private WallpaperAodOffsetFix() {
    }

    static void install(ClassLoader loader) {
        try {
            Class<?> viewRoot = XH.findClass(VIEW_ROOT, loader);
            Class<?> panel = XH.findClass(KEYGUARD_PANEL, loader);
            Class<?> proxy = XH.findClass("android.view.IWindowManager$Stub$Proxy", loader);
            Class<?> animationTarget = XH.findClass("android.view.WallpaperAnimationTarget", loader);
            Class<?> displayManager =
                    XH.findClass("android.hardware.display.DisplayManagerGlobal", loader);
            Method callback = findUniqueMethod(viewRoot, FRAME_CALLBACK);
            Method linkage = findUniqueMethod(panel, "linkageViewAnim$default");
            Method findWallpaper = XH.findMethodExact(proxy, "getWallpaperByShowWhenLocked",
                    int.class, boolean.class);
            Method scale = XH.findMethodExact(SurfaceControl.Transaction.class, "setScale",
                    SurfaceControl.class, float.class, float.class);
            Method position = XH.findMethodExact(SurfaceControl.Transaction.class, "setPosition",
                    SurfaceControl.class, float.class, float.class);
            getLayerId = XH.findMethodExact(SurfaceControl.class, "getLayerId");
            getPosition = XH.findMethodExact(animationTarget, "getPositionArray");
            targetSurface = findSurfaceField(animationTarget);
            getDisplayManager = XH.findMethodExact(displayManager, "getInstance");
            getRealDisplay = XH.findMethodExact(displayManager, "getRealDisplay", int.class);

            XposedInterface xposed = MainHook.xposed();
            xposed.hook(position).intercept(WallpaperAodOffsetFix::setPosition);
            xposed.hook(scale).intercept(WallpaperAodOffsetFix::setScale);
            xposed.hook(callback).intercept(WallpaperAodOffsetFix::draw);
            xposed.hook(findWallpaper).intercept(WallpaperAodOffsetFix::readWallpaper);
            xposed.hook(linkage).intercept(WallpaperAodOffsetFix::startLinkage);

            // These two forwarding calls were present in the hardware draw stack on the target ROM.
            deoptimize(xposed, viewRoot, "$r8$lambda$XuRzFU0WvTIJ6pjkVFkE4IZ0hlk");
            try {
                deoptimize(xposed, XH.findClass(VIEW_ROOT + "$$ExternalSyntheticLambda32", loader),
                        "onFrameDraw");
            } catch (RuntimeException ignored) {
                // The optional forwarding class can move between ROM builds.
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Wallpaper AOD offset fix unavailable on this build", failure);
        }
    }

    private static Method findUniqueMethod(Class<?> type, String name) {
        Method found = null;
        for (Method method : type.getDeclaredMethods()) {
            if (name.equals(method.getName())) {
                if (found != null) {
                    throw new IllegalStateException("Ambiguous " + type.getName() + "." + name);
                }
                found = method;
            }
        }
        if (found == null) {
            throw new IllegalStateException("Missing " + type.getName() + "." + name);
        }
        found.setAccessible(true);
        return found;
    }

    private static Field findSurfaceField(Class<?> type) {
        Field found = null;
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() == SurfaceControl.class && !Modifier.isStatic(field.getModifiers())) {
                if (found != null) {
                    throw new IllegalStateException("Ambiguous wallpaper surface");
                }
                found = field;
            }
        }
        if (found == null) {
            throw new IllegalStateException("Missing wallpaper surface");
        }
        found.setAccessible(true);
        return found;
    }

    private static void deoptimize(XposedInterface xposed, Class<?> type, String name) {
        try {
            xposed.deoptimize(findUniqueMethod(type, name));
        } catch (Throwable ignored) {
            // Forwarders may differ across ROM builds.
        }
    }

    private static Object startLinkage(XposedInterface.Chain chain) throws Throwable {
        if (LOOKUP.get() != null) {
            return chain.proceed();
        }
        activeTarget = null;
        Lookup lookup = new Lookup();
        LOOKUP.set(lookup);
        try {
            return chain.proceed();
        } finally {
            LOOKUP.remove();
        }
    }

    private static Object readWallpaper(XposedInterface.Chain chain) throws Throwable {
        Object result = chain.proceed();
        Lookup lookup = LOOKUP.get();
        if (lookup == null || (Integer) chain.getArg(0) != Display.DEFAULT_DISPLAY) {
            return result;
        }
        try {
            if ((Boolean) chain.getArg(1)) {
                lookup.sawLock = true;
                lookup.lock = result;
            } else {
                lookup.sawHome = true;
                lookup.home = result;
            }
            if (lookup.sawLock && lookup.sawHome) {
                activeTarget = createTarget(lookup);
            }
        } catch (Throwable failure) {
            activeTarget = null;
            reportFailure(failure);
        }
        return result;
    }

    private static Target createTarget(Lookup lookup) throws ReflectiveOperationException {
        if (lookup.lock == null || lookup.home != null) {
            return null;
        }
        Object surface = targetSurface.get(lookup.lock);
        float[] offset = (float[]) getPosition.invoke(lookup.lock);
        if (surface == null || offset == null || offset.length < 2
                || !Float.isFinite(offset[0]) || !Float.isFinite(offset[1])) {
            return null;
        }
        int layer = (Integer) getLayerId.invoke(surface);
        if (layer < 0 || (offset[0] == 0.0f && offset[1] == 0.0f)) {
            return null;
        }
        Display display = (Display) getRealDisplay.invoke(getDisplayManager.invoke(null),
                Display.DEFAULT_DISPLAY);
        if (display == null) {
            return null;
        }
        Point size = new Point();
        display.getRealSize(size);
        if (size.x <= 0 || size.y <= 0) {
            return null;
        }
        return new Target(layer, offset[0], offset[1], size.x, size.y);
    }

    private static Object draw(XposedInterface.Chain chain) throws Throwable {
        Target target = activeTarget;
        if (target == null || SystemClock.elapsedRealtime() > target.expiresAtMs
                || DRAWING.get() != null) {
            return chain.proceed();
        }
        DRAWING.set(new Frame(target));
        try {
            return chain.proceed();
        } finally {
            DRAWING.remove();
        }
    }

    private static Object setScale(XposedInterface.Chain chain) throws Throwable {
        Frame frame = DRAWING.get();
        Object result = chain.proceed();
        if (frame == null || frame.target != activeTarget || frame.used) {
            return result;
        }
        try {
            Object surface = chain.getArg(0);
            if (surface != null && (Integer) getLayerId.invoke(surface) == frame.target.layer) {
                frame.transaction = chain.getThisObject();
                frame.surface = surface;
                frame.scaleX = (Float) chain.getArg(1);
                frame.scaleY = (Float) chain.getArg(2);
            }
        } catch (Throwable failure) {
            reportFailure(failure);
        }
        return result;
    }

    private static Object setPosition(XposedInterface.Chain chain) throws Throwable {
        Frame frame = DRAWING.get();
        if (frame == null || frame.used || frame.target != activeTarget
                || frame.transaction != chain.getThisObject() || frame.surface != chain.getArg(0)) {
            return chain.proceed();
        }
        frame.used = true;
        Target target = frame.target;
        float x = (Float) chain.getArg(1);
        float y = (Float) chain.getArg(2);
        // Keep the platform's per-frame pivot term. The second term is the layer's page offset
        // transformed by exactly the x/y scales just queued on the same transaction.
        float stockX = Math.round((1.0f - frame.scaleX) * target.width * 0.5f);
        float stockY = Math.round((1.0f - frame.scaleY) * target.height * 0.4f);
        float deltaX = frame.scaleX * target.x;
        float deltaY = frame.scaleY * target.y;
        if (!Float.isFinite(frame.scaleX) || !Float.isFinite(frame.scaleY)
                || !isPivotOnly(x, stockX, deltaX) || !isPivotOnly(y, stockY, deltaY)) {
            return chain.proceed();
        }
        float correctedX = x + deltaX;
        float correctedY = y + deltaY;
        if (!Float.isFinite(correctedX) || !Float.isFinite(correctedY)) {
            return chain.proceed();
        }
        return chain.proceed(new Object[]{frame.surface, correctedX, correctedY});
    }

    private static boolean isPivotOnly(float original, float expected, float pageDelta) {
        return pageDelta == 0.0f
                || Math.abs(original - expected) <= Math.min(1.0f, Math.abs(pageDelta) * 0.25f);
    }

    private static void reportFailure(Throwable failure) {
        if (REPORTED_FAILURE.compareAndSet(false, true)) {
            Log.w(TAG, "Cannot read AOD wallpaper parameters", failure);
        }
    }

    private static final class Lookup {
        boolean sawLock;
        boolean sawHome;
        Object lock;
        Object home;
    }

    private static final class Target {
        final int layer;
        final float x;
        final float y;
        final int width;
        final int height;
        final long expiresAtMs = SystemClock.elapsedRealtime() + ACTIVE_MS;

        Target(int layer, float x, float y, int width, int height) {
            this.layer = layer;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }
    }

    private static final class Frame {
        final Target target;
        Object transaction;
        Object surface;
        float scaleX;
        float scaleY;
        boolean used;

        Frame(Target target) {
            this.target = target;
        }
    }
}
