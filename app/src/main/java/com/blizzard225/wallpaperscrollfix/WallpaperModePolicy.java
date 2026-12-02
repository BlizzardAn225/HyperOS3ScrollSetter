package com.blizzard225.wallpaperscrollfix;

import android.app.WallpaperManager;
import android.os.Handler;
import android.os.Looper;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/** Routes MiWallpaper's owned static mirrors and matches their native engine selection. */
final class WallpaperModePolicy {
    private static final String TAG = "WallpaperModeTrace";
    private static final String HOST = "com.miui.miwallpaper.";
    private static final int HOME = WallpaperManager.FLAG_SYSTEM;
    private static final int LOCK = WallpaperManager.FLAG_LOCK;
    private static final int BOTH = HOME | LOCK;

    private static volatile boolean installed;
    private static boolean loggedUnmanagedBoth;

    private final ThreadLocal<Update> applying = new ThreadLocal<>();
    private final ThreadLocal<Boolean> writing = new ThreadLocal<>();
    private final ThreadLocal<Boolean> independentLock = new ThreadLocal<>();
    private volatile WeakReference<WallpaperService.Engine> desktop = new WeakReference<>(null);
    private volatile WeakReference<WallpaperService.Engine> keyguard = new WeakReference<>(null);
    private volatile WeakReference<Object> manager = new WeakReference<>(null);

    private final Class<?> effectUtils;
    private final Class<?> packageUtils;
    private final Class<?> wallpaperTypes;
    private final Class<?> controller;
    private final Class<?> desktopWindow;
    private final Class<?> keyguardWindow;
    private final Class<?> streamEngine;
    private final Method publish;
    private final Method selectDesktop;
    private final Method nativeBoth;

    private WallpaperModePolicy(ClassLoader loader) {
        Class<?> managerType = XH.findClass(HOST + "server.MiuiWallpaperManagerService", loader);
        effectUtils = XH.findClass(HOST + "utils.EffectUtils", loader);
        packageUtils = XH.findClass(HOST + "utils.PackageUtils", loader);
        wallpaperTypes = XH.findClass(HOST + "utils.WallpaperTypeUtils", loader);
        controller = XH.findClass(HOST + "manager.WallpaperServiceController", loader);
        desktopWindow = XH.findClass(HOST + "wallpaperservice.ImageWallpaper$DesktopEngine", loader);
        keyguardWindow = XH.findClass(HOST + "wallpaperservice.MiuiKeyguardPictorialWallpaper$KeyguardEngine", loader);
        streamEngine = XH.findClass(HOST + "wallpaperservice.impl.StreamingImageEngineImpl", loader);
        publish = XH.findMethodExact(managerType, "S", String.class, String.class, String.class, int.class);
        selectDesktop = XH.findMethodExact(desktopWindow, "d", int.class, String.class);
        nativeBoth = XH.findMethodExact(managerType, "H");
    }

    static void install(ClassLoader loader) {
        try {
            WallpaperModePolicy policy = new WallpaperModePolicy(loader);
            policy.hook();
            installed = true;
            Log.i(TAG, "static wallpaper mode policy installed");
        } catch (Throwable failure) {
            Log.w(TAG, "static wallpaper mode policy unavailable", failure);
        }
    }

    static boolean isInstalled() {
        return installed;
    }

    private void hook() {
        Class<?> managerType = publish.getDeclaringClass();
        Method update = XH.findMethodExact(managerType, "d", String.class, int.class,
                String.class, String.class, int.class, int.class, boolean.class);
        Method restore = XH.findMethodExact(managerType, "O");
        Method effectSettings = XH.findMethodExact(managerType, "W",
                XH.findClass(HOST + "server.MiuiWallpaperData", managerType.getClassLoader()));
        Method shared = XH.findMethodExact(controller, "B");
        Method allowStream = XH.findMethodExact(effectUtils, "e");
        Method desktopFactory = XH.findMethodExact(desktopWindow, "b");
        Method keyguardFactory = XH.findMethodExact(keyguardWindow, "b");
        Method keyguardAlpha = XH.findMethodExact(keyguardWindow, "j", float.class, boolean.class);
        Method flagsChanged = XH.findMethodExact(WallpaperService.Engine.class, "onWallpaperFlagsChanged", int.class);
        Method destroy = XH.findMethodExact(desktopWindow.getSuperclass(), "onDestroy");

        XposedInterface xposed = MainHook.xposed();
        xposed.hook(publish).intercept(this::publish);
        xposed.hook(update).intercept(this::update);
        xposed.hook(effectSettings).intercept(chain -> {
            Object result = chain.proceed();
            if (installed && MainHook.sForceEffectEnabled) {
                queueDesktopSelection();
            }
            return result;
        });
        xposed.hook(restore).intercept(chain -> {
            Object service = chain.getThisObject();
            manager = new WeakReference<>(service);
            Object result = chain.proceed();
            reconcileAfterRestore(service);
            return result;
        });
        xposed.hook(nativeBoth).intercept(chain -> {
            Update updateState = applying.get();
            if (installed && updateState != null && updateState.manager == chain.getThisObject()) {
                // Both file-observer callbacks need to reach S. S owns the mirror targets.
                return false;
            }
            return chain.proceed();
        });
        xposed.hook(desktopFactory).intercept(chain -> {
            WallpaperService.Engine engine = (WallpaperService.Engine) chain.getThisObject();
            if (isPrimary(engine)) {
                desktop = new WeakReference<>(engine);
            }
            return chain.proceed();
        });
        xposed.hook(keyguardFactory).intercept(chain -> {
            WallpaperService.Engine engine = (WallpaperService.Engine) chain.getThisObject();
            if (isPrimary(engine)) {
                keyguard = new WeakReference<>(engine);
            }
            return withIndependentLock(chain);
        });
        xposed.hook(keyguardAlpha).intercept(this::withIndependentLock);
        xposed.hook(destroy).intercept(chain -> {
            Object engine = chain.getThisObject();
            if (engine == desktop.get()) {
                desktop = new WeakReference<>(null);
            }
            if (engine == keyguard.get()) {
                keyguard = new WeakReference<>(null);
            }
            return chain.proceed();
        });
        xposed.hook(flagsChanged).intercept(chain -> {
            Object result = chain.proceed();
            if (installed && desktopWindow.isInstance(chain.getThisObject())
                    && chain.getThisObject() == desktop.get()) {
                queueDesktopSelection();
            }
            return result;
        });
        xposed.hook(shared).intercept(chain -> {
            Object result = chain.proceed();
            if (installed && Boolean.TRUE.equals(result)
                    && hasFlags(desktop.get(), HOME) && hasFlags(keyguard.get(), LOCK)
                    && ownsStaticPair(manager.get())) {
                return false;
            }
            return result;
        });
        xposed.hook(allowStream).intercept(chain -> {
            if (!installed) {
                return chain.proceed();
            }
            return MainHook.sForceEffectEnabled && independentLock.get() == null
                    && hasFlags(desktop.get(), BOTH) && eligibleForStream(manager.get());
        });
    }

    private Object withIndependentLock(XposedInterface.Chain chain) throws Throwable {
        if (!installed || independentLock.get() != null
                || !hasFlags((WallpaperService.Engine) chain.getThisObject(), LOCK)) {
            return chain.proceed();
        }
        independentLock.set(Boolean.TRUE);
        try {
            return chain.proceed();
        } finally {
            independentLock.remove();
        }
    }

    private Object update(XposedInterface.Chain chain) throws Throwable {
        Object service = chain.getThisObject();
        int target = (Integer) chain.getArg(1);
        if (!installed || (target != HOME && target != LOCK)
                || !isStatic((String) chain.getArg(2)) || !owns(chain.getArg(3))
                || !ownsStaticPair(service)) {
            return chain.proceed();
        }
        manager = new WeakReference<>(service);
        Update previous = applying.get();
        boolean both;
        try {
            both = Boolean.TRUE.equals(nativeBoth.invoke(service));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return chain.proceed();
        }
        applying.set(new Update(service, target, both));
        try {
            return chain.proceed();
        } finally {
            if (previous == null) {
                applying.remove();
            } else {
                applying.set(previous);
            }
        }
    }

    private Object publish(XposedInterface.Chain chain) throws Throwable {
        if (!installed || writing.get() != null) {
            return chain.proceed();
        }
        Object service = chain.getThisObject();
        String path = (String) chain.getArg(0);
        String type = (String) chain.getArg(1);
        Object owner = chain.getArg(2);
        int requested = (Integer) chain.getArg(3);
        if ((requested != HOME && requested != LOCK && requested != BOTH)
                || !isStatic(type) || !owns(owner) || !ownsStaticPair(service)) {
            if (requested == BOTH && !loggedUnmanagedBoth) {
                loggedUnmanagedBoth = true;
                Log.i(TAG, "unmanaged both-publish passed through (which=3 possible)"
                        + " type=" + type);
            }
            return chain.proceed();
        }
        Pair pair = readPair(service);
        if (pair == null) {
            return chain.proceed();
        }
        Update update = applying.get();
        boolean ownedUpdate = update != null && update.manager == service;
        int target = ownedUpdate ? update.target : requested;
        if (target == BOTH) {
            target = pair.lock.path.equals(path) && !pair.home.path.equals(path) ? LOCK : HOME;
        }
        Mirror source = target == LOCK ? pair.lock : pair.home;
        if (!source.path.equals(path)) {
            Log.i(TAG, "mirror path mismatch, native pass-through which=" + requested);
            return chain.proceed();
        }
        manager = new WeakReference<>(service);
        if (MainHook.sForceEffectEnabled) {
            SharedRenderer sharedRenderer = publicationRenderer(service, pair);
            if (sharedRenderer != SharedRenderer.NONE) {
                if (target == LOCK && isCombined(service)) {
                    Log.i(TAG, "force kept which=3 for lock update renderer=" + sharedRenderer
                            + " type=" + pair.home.type);
                    queueDesktopSelection();
                    return null;
                }
                Log.i(TAG, "force published home mirror which=3 renderer=" + sharedRenderer
                        + " type=" + pair.home.type);
                Object result = chain.proceed(new Object[]{pair.home.path, pair.home.type, "none", BOTH});
                queueDesktopSelection();
                return result;
            }
            if (ownedUpdate && update.both && target == HOME && "image".equals(source.type)
                    && isCombined(service)) {
                // The other file observer still owns its private update. Keep the currently
                // valid combined binding while this explicit two-slot write is in flight.
                Log.i(TAG, "force deferred first mirror of simultaneous wallpaper set");
                return null;
            }
        }
        if (target == HOME) {
            ensureIndependentLock(service, pair.lock);
        }
        if (target != requested) {
            Log.i(TAG, "independent mirror which=" + requested + "->" + target);
            return chain.proceed(new Object[]{path, type, owner, target});
        }
        return chain.proceed();
    }

    private void reconcileAfterRestore(Object service) {
        Pair pair = readPair(service);
        if (pair == null) {
            return;
        }
        SharedRenderer sharedRenderer = publicationRenderer(service, pair);
        if (sharedRenderer != SharedRenderer.NONE) {
            if (!isCombined(service)) {
                Log.i(TAG, "force restoring combined static mirror renderer=" + sharedRenderer
                        + " type=" + pair.home.type);
                writeMirror(service, pair.home, BOTH);
            }
        } else {
            ensureIndependentLock(service, pair.lock);
        }
        queueDesktopSelection();
    }

    private void ensureIndependentLock(Object service, Mirror lock) {
        try {
            WallpaperManager wallpaperManager = (WallpaperManager) XH.getObjectField(service, "j");
            if (wallpaperManager.getWallpaperId(HOME) > 0 && wallpaperManager.getWallpaperId(LOCK) == -1) {
                Log.i(TAG, "restoring independent lock from its MiWallpaper slot");
                writeMirror(service, lock, LOCK);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "independent lock restore unavailable", failure);
        }
    }

    private boolean isCombined(Object service) {
        try {
            return hasFlags(desktop.get(), BOTH)
                    && ((WallpaperManager) XH.getObjectField(service, "j")).getWallpaperId(LOCK) == -1;
        } catch (Throwable failure) {
            return false;
        }
    }

    private void writeMirror(Object service, Mirror mirror, int flag) {
        writing.set(Boolean.TRUE);
        try {
            publish.invoke(service, mirror.path, mirror.type, "none", flag);
        } catch (Throwable failure) {
            Log.w(TAG, "static mirror publish failed which=" + flag, failure);
        } finally {
            writing.remove();
        }
    }

    private void queueDesktopSelection() {
        WallpaperService.Engine engine = desktop.get();
        if (engine == null || !MainHook.sForceEffectEnabled) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (engine != desktop.get() || !isPrimary(engine)
                        || !engine.getSurfaceHolder().getSurface().isValid()
                        || XH.getBooleanField(engine, "e")) {
                    return;
                }
                Object current = XH.getObjectField(engine, "f");
                Object service = manager.get();
                boolean stream = hasFlags(engine, BOTH) && eligibleForStream(service);
                if (current == null || stream == streamEngine.isInstance(current) || service == null) {
                    return;
                }
                String type = (String) XH.callMethod(service, "v", HOME);
                if (isStatic(type)) {
                    Log.i(TAG, "updating main engine after flags=" + engine.getWallpaperFlags()
                            + " streaming=" + stream);
                    selectDesktop.invoke(engine, HOME, type);
                }
            } catch (Throwable failure) {
                Log.w(TAG, "main engine selection unavailable", failure);
            }
        });
    }

    private boolean eligibleForStream(Object service) {
        return ownsStaticPair(service) && supportsSharedStreamTrial(service);
    }

    private SharedRenderer sharedRenderer(Object service) {
        if (!MainHook.sForceEffectEnabled || !ownsStaticPair(service)) {
            return SharedRenderer.NONE;
        }
        try {
            if (XH.getBooleanField(service, "a")
                    || !"image".equals(XH.callMethod(service, "v", HOME))
                    || !"image".equals(XH.callMethod(service, "v", LOCK))
                    || !Boolean.TRUE.equals(XH.callMethod(XH.callStaticMethod(controller, "m"), "o"))) {
                return SharedRenderer.NONE;
            }
            int homeEffect = (Integer) XH.callMethod(service, "n", HOME);
            int lockEffect = (Integer) XH.callMethod(service, "n", LOCK);
            if (supportsStreamEffect(homeEffect) && supportsStreamEffect(lockEffect)) {
                return SharedRenderer.STREAM;
            }
            if (homeEffect == 0 && lockEffect == 0 && blurDisabled(service)) {
                return SharedRenderer.DESKTOP;
            }
        } catch (Throwable failure) {
            return SharedRenderer.NONE;
        }
        return SharedRenderer.NONE;
    }

    private SharedRenderer publicationRenderer(Object service, Pair pair) {
        if (supportsSharedStreamTrial(service)) {
            return SharedRenderer.STREAM;
        }
        if (!MainHook.sForceEffectEnabled || !"dark".equals(pair.home.type) || !"dark".equals(pair.lock.type)) {
            return sharedRenderer(service);
        }
        // Only S/O need to confirm both variants on disk. Native o() only describes the
        // currently cached variant and may be stale between the two dark-mode callbacks.
        try {
            DarkEffect effect = matchingDarkEffect(service);
            if (effect == null) {
                return SharedRenderer.NONE;
            }
            Object homeSlot = XH.callMethod(service, "t", HOME);
            Object lockSlot = XH.callMethod(service, "t", LOCK);
            DarkFiles home = darkFiles(homeSlot);
            DarkFiles lock = darkFiles(lockSlot);
            if (home == null || lock == null
                    || !sameBytes(home.light, lock.light) || !sameBytes(home.dark, lock.dark)
                    || !home.equals(darkFiles(homeSlot)) || !lock.equals(darkFiles(lockSlot))
                    || homeSlot != XH.callMethod(service, "t", HOME)
                    || lockSlot != XH.callMethod(service, "t", LOCK)
                    || !pair.equals(readPair(service)) || !effect.equals(matchingDarkEffect(service))) {
                return SharedRenderer.NONE;
            }
            return SharedRenderer.DESKTOP;
        } catch (IOException | RuntimeException | LinkageError failure) {
            return SharedRenderer.NONE;
        }
    }

    private boolean supportsSharedStreamTrial(Object service) {
        if (!MainHook.sForceEffectEnabled || service == null) {
            return false;
        }
        try {
            // Callers have already verified the private slots. The stream renderer
            // can compose two images and effects while Android uses one binding.
            return !XH.getBooleanField(service, "a")
                    && supportsStreamEffect((Integer) XH.callMethod(service, "n", HOME))
                    && supportsStreamEffect((Integer) XH.callMethod(service, "n", LOCK))
                    && hasNativeEffects();
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    private DarkEffect matchingDarkEffect(Object service) {
        if (XH.getBooleanField(service, "a")) {
            return null;
        }
        int effectId = (Integer) XH.callMethod(service, "n", HOME);
        boolean blur = (Boolean) XH.callMethod(service, "C", HOME);
        if (!Integer.valueOf(effectId).equals(XH.callMethod(service, "n", LOCK))
                || !Boolean.valueOf(blur).equals(XH.callMethod(service, "C", LOCK))) {
            return null;
        }
        if (effectId == 0) {
            return blur ? null : new DarkEffect(0, false);
        }
        // These are the ordinary desktop effects exposed by the app. Other native
        // effects may depend on additional slot-specific textures or configuration.
        if (!((effectId >= 10000 && effectId <= 10004) || effectId == 30000
                || effectId == 60000 || effectId == 70000)) {
            return null;
        }
        Class<?> settings = XH.findClass(HOST + "utils.SystemSettingUtils", effectUtils.getClassLoader());
        Integer type = effectId / 10000;
        if (!type.equals(XH.callStaticMethod(settings, "i", HOME))
                || !type.equals(XH.callStaticMethod(settings, "i", LOCK))) {
            return null;
        }
        return new DarkEffect(effectId, blur);
    }

    private boolean blurDisabled(Object service) {
        return Boolean.FALSE.equals(XH.callMethod(service, "C", HOME))
                && Boolean.FALSE.equals(XH.callMethod(service, "C", LOCK));
    }

    private DarkFiles darkFiles(Object slot) throws IOException {
        if (slot == null || !XH.getBooleanField(slot, "m")
                || !(XH.getObjectField(slot, "i") instanceof List<?> variants) || variants.size() != 2
                || !(variants.get(0) instanceof String light) || !(variants.get(1) instanceof String dark)
                || light.isEmpty() || dark.isEmpty() || light.equals(dark)) {
            return null;
        }
        FileStamp lightFile = stamp(new File(light).toPath());
        FileStamp darkFile = stamp(new File(dark).toPath());
        return lightFile != null && darkFile != null ? new DarkFiles(lightFile, darkFile) : null;
    }

    private static FileStamp stamp(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return attrs.isRegularFile() && attrs.size() > 0 && attrs.fileKey() != null
                ? new FileStamp(path, attrs.fileKey(), attrs.size(), attrs.lastModifiedTime()) : null;
    }

    private static boolean sameBytes(FileStamp left, FileStamp right) throws IOException {
        if (left.size != right.size) {
            return false;
        }
        try (InputStream leftInput = Files.newInputStream(left.path);
                InputStream rightInput = Files.newInputStream(right.path)) {
            byte[] leftBlock = new byte[32 * 1024];
            byte[] rightBlock = new byte[leftBlock.length];
            int count;
            while ((count = leftInput.readNBytes(leftBlock, 0, leftBlock.length)) != 0) {
                if (rightInput.readNBytes(rightBlock, 0, count) != count) {
                    return false;
                }
                for (int index = 0; index < count; index++) {
                    if (leftBlock[index] != rightBlock[index]) {
                        return false;
                    }
                }
            }
            return rightInput.read() == -1;
        }
    }

    private static boolean supportsStreamEffect(int effect) {
        int type = effect / 10000;
        return type > 0 && type != 2 && type != 10;
    }

    private boolean hasNativeEffects() {
        try {
            return Boolean.TRUE.equals(XH.callStaticMethod(effectUtils, "d"));
        } catch (Throwable failure) {
            return false;
        }
    }

    private boolean ownsStaticPair(Object service) {
        if (service == null) {
            return false;
        }
        try {
            return ownsStaticSlot(service, HOME) && ownsStaticSlot(service, LOCK);
        } catch (Throwable failure) {
            return false;
        }
    }

    private boolean ownsStaticSlot(Object service, int which) {
        Object data = XH.callMethod(service, "t", which);
        return data != null && isStatic(typeOf(data)) && owns(XH.getObjectField(data, "j"));
    }

    private Pair readPair(Object service) {
        if (!ownsStaticPair(service)) {
            return null;
        }
        try {
            boolean dark = XH.getBooleanField(service, "b");
            Mirror home = readMirror(XH.callMethod(service, "t", HOME), dark);
            Mirror lock = readMirror(XH.callMethod(service, "t", LOCK), dark);
            return home != null && lock != null ? new Pair(home, lock) : null;
        } catch (Throwable failure) {
            return null;
        }
    }

    private Mirror readMirror(Object data, boolean dark) {
        String path = (String) XH.callMethod(data, "c", dark);
        return path != null && !path.isEmpty() && new File(path).isFile()
                ? new Mirror(path, typeOf(data)) : null;
    }

    private String typeOf(Object data) {
        return (String) XH.callStaticMethod(wallpaperTypes, "a", XH.getObjectField(data, "b"));
    }

    private boolean owns(Object owner) {
        try {
            return owner instanceof String && Boolean.TRUE.equals(XH.callStaticMethod(packageUtils, "d", owner));
        } catch (Throwable failure) {
            return false;
        }
    }

    private static boolean isStatic(String type) {
        return "image".equals(type) || "dark".equals(type);
    }

    private static boolean isPrimary(WallpaperService.Engine engine) {
        if (engine == null || engine.isPreview() || engine.getDisplayContext() == null) {
            return false;
        }
        Display display = engine.getDisplayContext().getDisplay();
        return display != null && display.getDisplayId() == Display.DEFAULT_DISPLAY;
    }

    static boolean hasFlags(WallpaperService.Engine engine, int flags) {
        return isPrimary(engine) && engine.getWallpaperFlags() == flags;
    }

    private enum SharedRenderer {
        NONE, DESKTOP, STREAM
    }

    private record Update(Object manager, int target, boolean both) {}
    private record Mirror(String path, String type) {}
    private record Pair(Mirror home, Mirror lock) {}
    private record FileStamp(Path path, Object fileKey, long size, FileTime modified) {}
    private record DarkFiles(FileStamp light, FileStamp dark) {}
    private record DarkEffect(int id, boolean blur) {}
}
