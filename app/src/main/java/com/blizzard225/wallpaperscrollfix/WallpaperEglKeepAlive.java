package com.blizzard225.wallpaperscrollfix;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 增强档首帧根因修复：亮屏效果动画的首帧慢，是因为灭屏后
 * {@code ImageEngineImpl.N()} 按 {@code !EffectUtils.e()} 拆除 EGL
 * context/纹理，亮屏 {@code V()} 再重建并重新上传纹理（实测数百毫秒，
 * 大头是 Texture.use）。原生流式引擎（all-use-effect）因 e()==true
 * 从不拆除，所以首帧快。
 *
 * 本修复仅在增强档安装，且仅作用于锁屏图片引擎（KeyguardImageEngineImpl）：
 * 包裹 {@code N()} 执行期，让 N() 内部的 e() 判定读到 TRUE，从而走
 * "保留 EGL"的原生分支；N() 里调度位图缓存回收的延迟任务原样保留。
 * 作用域外的 e() 判定不受影响（桌面引擎仍按原生拆除；引擎工厂、显隐
 * 守卫仍按各档位原逻辑——本类 e() hook 抢在 IndependentLockVisibility
 * (+1) 与 WallpaperModePolicy（默认优先级）之前，作用域外一律放行）。
 *
 * 生命周期与原生流式一致：surface 销毁（B→k1.a(0)）仍无条件释放 EGL，
 * 换图/换效果由渲染器纹理上传与 getAnimatorProgram 复用判定处理。
 */
final class WallpaperEglKeepAlive {
    private static final String TAG = "WallpaperEglKeepAlive";

    private static final ThreadLocal<Boolean> keepEgl = new ThreadLocal<>();
    private static boolean loggedSkip;

    private WallpaperEglKeepAlive() {
    }

    static void install(ClassLoader cl) {
        try {
            Class<?> engine = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.ImageEngineImpl", cl);
            Class<?> keyguard = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.keyguard.KeyguardImageEngineImpl",
                    cl);
            Method finishRendering = XH.findMethodExact(engine, "N");
            if (finishRendering.getReturnType() != void.class) {
                MainHook.log("[" + TAG + "]: ImageEngineImpl.N signature changed, skip");
                return;
            }
            XposedInterface xposed = MainHook.xposed();
            xposed.hook(finishRendering).intercept(chain -> {
                if (keepEgl.get() != null || !keyguard.isInstance(chain.getThisObject())) {
                    return chain.proceed();
                }
                keepEgl.set(Boolean.TRUE);
                try {
                    if (!loggedSkip) {
                        loggedSkip = true;
                        MainHook.log("[" + TAG + "]: keep keyguard EGL across finishRendering");
                    }
                    return chain.proceed();
                } finally {
                    keepEgl.remove();
                }
            });
            MainHook.log("[" + TAG + "]: Hook ImageEngineImpl.N OK (keyguard keep-alive)");

            // e() 最高优先级 hook：仅 N() 作用域内返回 TRUE，其余放行给
            // IndependentLockVisibility(+1) / WallpaperModePolicy(默认) 的 e() 链。
            Method allowStream = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.utils.EffectUtils", cl), "e");
            xposed.hook(allowStream).setPriority(XposedInterface.PRIORITY_DEFAULT + 2)
                    .intercept(chain -> keepEgl.get() != null
                            ? Boolean.TRUE : chain.proceed());
            MainHook.log("[" + TAG + "]: Hook EffectUtils.e OK (keep-alive scope)");
        } catch (Throwable t) {
            MainHook.logError("[" + TAG + "]: install failed", t);
        }
    }
}
