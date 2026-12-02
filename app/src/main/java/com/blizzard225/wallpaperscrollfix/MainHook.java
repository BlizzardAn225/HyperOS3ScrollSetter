package com.blizzard225.wallpaperscrollfix;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;

import com.blizzard225.wallpapersetter.AppContracts;
import com.blizzard225.wallpapersetter.BuildConfig;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 现代 libxposed API（102）模块入口：按宿主包名分发到各宿主 Hook——
 *   com.miui.miwallpaper   → {@link WallpaperHostHook}（OS3/OS4 分支）
 *   com.android.thememanager → {@link ThemeHostHook}
 *   com.miui.aod           → {@link AodHostHook}
 *   system_server（scope 含 system）→ {@link WallpaperZoomFix}（方案A 抖动修复）
 * 本类同时持有跨宿主共享的状态与工具方法。
 *
 * 与旧版（de.robv IXposedHookLoadPackage）的差异：
 *   - 入口类继承 {@link XposedModule}，框架自动 attachFramework，
 *     需保留 public 无参构造器；onModuleLoaded 之前不做任何初始化；
 *   - handleLoadPackage 拆为 {@link #onPackageLoaded}（app 宿主，取
 *     PackageLoadedParam.getDefaultClassLoader）与 {@link #onSystemServerStarting}
 *     （system_server 专用回调，替代 packageName=="android" 分支）；
 *   - 模块 app 自身不再被注入（现代 API 行为变更），激活检测改由 app 侧
 *     libxposed/service 的 XposedServiceHelper 完成；
 *   - 日志走框架 {@link XposedInterface#log(int, String, String)}，仍落在
 *     /data/adb/lspd/log/ 的 modules.log，TAG 不变。
 */
public class MainHook extends XposedModule {

    static final String WALLPAPER_PKG = "com.miui.miwallpaper";
    static final String THEME_PKG = "com.android.thememanager";
    static final String AOD_PKG = "com.miui.aod";
    private static final String SYSTEM_UI_PKG = "com.android.systemui";
    static final String TAG = "WallpaperScrollFix";
    static final String SCROLL_KEY = "pref_key_wallpaper_screen_scrolled_span";
    private static final String CHANNEL_ID = "wallpaper_scroll_fix";

    // 分模式壁纸写入：APP 经 FileProvider 交图，本进程直调 MIUI 内部 API 落地
    private static final String ACTION_APPLY_WALLPAPER_MODE =
            "com.blizzard225.wallpapersetter.ACTION_APPLY_WALLPAPER_MODE";
    // 视频壁纸写入：APP 经 FileProvider 交视频+缩略图，本进程直调官方视频应用链
    private static final String ACTION_APPLY_WALLPAPER_VIDEO =
            "com.blizzard225.wallpapersetter.ACTION_APPLY_WALLPAPER_VIDEO";
    // 重启壁纸 APP：宿主内自杀（系统检测绑定断开后自动重绑拉起）
    private static final String ACTION_RESTART_WALLPAPER =
            "com.blizzard225.wallpapersetter.ACTION_RESTART_WALLPAPER";
    // 远端偏好决定下次启动的模式。广播保留 Secure 镜像供迁移和旧版本使用。
    private static final String ACTION_UPDATE_FORCE_EFFECT =
            "com.blizzard225.wallpapersetter.ACTION_UPDATE_FORCE_EFFECT";
    // 磨砂/模糊半径高级设置：广播随附数值，运行期热更新（无需重启壁纸）
    private static final String ACTION_UPDATE_BLUR_RADIUS =
            "com.blizzard225.wallpapersetter.ACTION_UPDATE_BLUR_RADIUS";
    // 壁纸状态查询：APP 查询当前壁纸类型（getter 受 READ_WALLPAPER/白名单门禁，
    // 普通 app 无权直读，由本进程代查回传），效果卡片按"静态壁纸才显示"联动
    private static final String ACTION_QUERY_WALLPAPER_STATE =
            "com.blizzard225.wallpapersetter.ACTION_QUERY_WALLPAPER_STATE";
    private static final String ACTION_WALLPAPER_STATE =
            "com.blizzard225.wallpapersetter.ACTION_WALLPAPER_STATE";
    // 模块与 setter app 的共享契约常量（各 Applier 经 MainHook 引用，避免重复定义）
    static final String SETTER_PKG = "com.blizzard225.wallpapersetter";
    /** 写入结果回传 setter app（hook 进程 Toast 被系统屏蔽，成败由 app 侧提示并清缓存） */
    static final String ACTION_APPLY_RESULT =
            "com.blizzard225.wallpapersetter.ACTION_APPLY_RESULT";
    static final String MIUI_MGR_CLASS = "com.miui.miwallpaper.MiuiWallpaperManager";
    private static final String FORCE_EFFECT_KEY = "wallpaper_force_effect_enabled";
    private static final String MODE_PREFS = "wallpaper_effect_prefs";
    private static final String EFFECT_MODE_KEY = "wallpaper_effect_mode";
    private static final int MODE_DEFAULT = 0;
    static final int MODE_ENHANCED = 1;
    private static final int MODE_FORCE = 2;
    static volatile int sEffectMode = MODE_DEFAULT;
    static volatile boolean sForceEffectEnabled = false;
    /** 壁纸宿主探测结果（null=未知）：App 经状态查询广播展示"当前工作在" */
    static volatile Boolean sWallpaperHostOs4 = null;

    static final ThreadLocal<Boolean> sIsLockscreenWallpaper = new ThreadLocal<>();

    private static volatile MainHook sInstance;
    private static boolean hostReceiverRegistered;
    private String moduleProcessName;

    public MainHook() {
        sInstance = this;
    }

    // ================================================================
    // 静态日志/接口入口：宿主 Hook 工具类均无实例，统一经此转发到框架日志
    // ================================================================
    static void log(String msg) {
        MainHook h = sInstance;
        if (h != null) {
            h.log(Log.INFO, TAG, msg);
        }
    }

    static void logError(String msg, Throwable t) {
        MainHook h = sInstance;
        if (h != null) {
            h.log(Log.ERROR, TAG, msg, t);
        }
    }

    static XposedInterface xposed() {
        MainHook h = sInstance;
        if (h == null) {
            throw new IllegalStateException("MainHook not attached");
        }
        return h;
    }

    // ================================================================
    // 生命周期：载入目标进程（每个 scope 进程各一次）
    // ================================================================
    @Override
    public void onModuleLoaded(@NonNull ModuleLoadedParam param) {
        moduleProcessName = param.getProcessName();
        SharedPreferences effectPrefs = remoteEffectPrefs();
        sEffectMode = configuredMode(effectPrefs);
        sForceEffectEnabled = sEffectMode == MODE_FORCE;
        // 半径覆盖只作用于壁纸进程，其余 scope 进程不加载（避免每进程一条无用日志）
        if (isWallpaperProcess(moduleProcessName)) {
            loadBlurRadiusConfig(effectPrefs);
        }
        log("loaded into " + moduleProcessName
                + " framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " api=" + getApiVersion()
                + " capSystem=" + hasProp(PROP_CAP_SYSTEM)
                + " capRemote=" + hasProp(PROP_CAP_REMOTE)
                + " effectMode=" + sEffectMode);
    }

    private boolean hasProp(long prop) {
        return (getFrameworkProperties() & prop) != 0;
    }

    /** 远程偏好组单次获取（档位与半径共用，进程启动读取一次）。 */
    private SharedPreferences remoteEffectPrefs() {
        if (!hasProp(PROP_CAP_REMOTE)) {
            return null;
        }
        try {
            return getRemotePreferences(MODE_PREFS);
        } catch (RuntimeException | LinkageError failure) {
            logError("could not read wallpaper effect preferences", failure);
            return null;
        }
    }

    /** 启动快照：远程偏好里的半径值（App 保存经同一 group 提交）。 */
    private void loadBlurRadiusConfig(SharedPreferences prefs) {
        if (prefs == null) {
            BlurRadiusConfig.load(null);
            return;
        }
        try {
            BlurRadiusConfig.load(prefs);
        } catch (RuntimeException | LinkageError failure) {
            logError("could not read blur radius preferences", failure);
            BlurRadiusConfig.load(null);
        }
    }

    private int configuredMode(SharedPreferences prefs) {
        if (prefs == null) {
            return MODE_DEFAULT;
        }
        try {
            int mode = prefs.getInt(EFFECT_MODE_KEY, MODE_DEFAULT);
            return mode >= MODE_DEFAULT && mode <= MODE_FORCE ? mode : MODE_DEFAULT;
        } catch (RuntimeException | LinkageError failure) {
            logError("could not read wallpaper effect mode", failure);
            return MODE_DEFAULT;
        }
    }

    private static boolean isWallpaperProcess(String processName) {
        return WALLPAPER_PKG.equals(processName) || processName.startsWith(WALLPAPER_PKG + ':');
    }

    // ================================================================
    // app 宿主分发：包载入时默认 ClassLoader 已就绪、Application 未创建，
    // 与旧 handleLoadPackage 时机等价（MiWallpaperApplication.onCreate 等
    // 早期 hook 依赖此先后序）
    // ================================================================
    @Override
    public void onPackageLoaded(@NonNull PackageLoadedParam param) {
        String pkg = param.getPackageName();
        ClassLoader cl = param.getDefaultClassLoader();
        if (WALLPAPER_PKG.equals(pkg)) {
            if (WALLPAPER_PKG.equals(moduleProcessName)) {
                registerWallpaperControl(cl);
            }
            sWallpaperHostOs4 = isOs4Host(cl);
            if (sWallpaperHostOs4) {
                boolean hookLockscreenEffects = sEffectMode != MODE_DEFAULT;
                WallpaperHostHook.hookWallpaperPkgOs4(cl, hookLockscreenEffects);
                if (WALLPAPER_PKG.equals(moduleProcessName)) {
                    if (hookLockscreenEffects) {
                        WallpaperModePolicy.install(cl);
                        DarkWallpaperStreamFix.install(cl);
                        TabletWallpaperWakeFix.install(cl);
                    }
                    IndependentLockVisibility.install(cl);
                }
            } else {
                WallpaperHostHook.hookWallpaperPkg(cl);
            }
        } else if (THEME_PKG.equals(pkg)) {
            ThemeHostHook.hookThemePkg(cl);
        } else if (AOD_PKG.equals(pkg)) {
            AodHostHook.hookAodApp(cl);
        } else if (SYSTEM_UI_PKG.equals(pkg)
                && SYSTEM_UI_PKG.equals(moduleProcessName)
                && !WallpaperZoomFix.detectFoldOrTablet(cl)) {
            WallpaperAodOffsetFix.install(cl);
        }
    }

    // ================================================================
    // system_server（LSPosed 作用域"系统框架"）：随屏滚动 × 壁纸缩放动画
    // 抖动修复（方案A），原理见 WallpaperZoomFix 类注释。
    // 框架无 PROP_CAP_SYSTEM 能力时不会进此回调，onModuleLoaded 的
    // capSystem 日志可用于排查。
    // ================================================================
    @Override
    public void onSystemServerStarting(@NonNull SystemServerStartingParam param) {
        log("hooked into system_server");
        WallpaperZoomFix.install(param.getClassLoader());
    }

    private void registerWallpaperControl(ClassLoader loader) {
        try {
            Method application = XH.findMethodExact(XH.findClass("android.app.ActivityThread", loader),
                    "currentApplication");
            Handler mainHandler = new Handler(Looper.getMainLooper());
            mainHandler.post(new Runnable() {
                private int attempts;

                @Override
                public void run() {
                    try {
                        Object current = application.invoke(null);
                        if (current instanceof Context context
                                && WALLPAPER_PKG.equals(context.getPackageName())) {
                            registerHostReceivers(context);
                        } else if (++attempts < 8) {
                            mainHandler.postDelayed(this, 250L);
                        } else {
                            log("wallpaper control receiver unavailable: application not ready");
                        }
                    } catch (ReflectiveOperationException | RuntimeException failure) {
                        logError("wallpaper control receiver unavailable", failure);
                    }
                }
            });
        } catch (RuntimeException | LinkageError failure) {
            logError("wallpaper control receiver scheduling failed", failure);
        }
    }

    // ================================================================
    // 宿主系统识别：HyperOS4 的 WallpaperUtils 含 a()，HyperOS3 只有
    // needResponseConfigChange()，以此区分两套壁纸 APP 的执行逻辑
    // ================================================================
    private boolean isOs4Host(ClassLoader classLoader) {
        try {
            Class<?> wallpaperUtils = XH.findClass(
                    "com.miui.miwallpaper.utils.WallpaperUtils", classLoader);
            wallpaperUtils.getDeclaredMethod("a");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ================================================================
    // 共享工具：随屏滚动开关看门狗 / 宿主广播（写入、重启、强制效果）
    // ================================================================

    // 处理 app 发来的显式操作，默认模式也需要这个接收器。
    private static synchronized void registerHostReceivers(final Context context) {
        if (hostReceiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_APPLY_WALLPAPER_MODE);
            filter.addAction(ACTION_APPLY_WALLPAPER_VIDEO);
            filter.addAction(ACTION_RESTART_WALLPAPER);
            filter.addAction(ACTION_UPDATE_FORCE_EFFECT);
            filter.addAction(ACTION_UPDATE_BLUR_RADIUS);
            filter.addAction(ACTION_QUERY_WALLPAPER_STATE);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    String action = intent.getAction();
                    if (ACTION_APPLY_WALLPAPER_MODE.equals(action)) {
                        WallpaperDarkApplier.apply(context, intent);
                    } else if (ACTION_APPLY_WALLPAPER_VIDEO.equals(action)) {
                        WallpaperVideoApplier.apply(context, intent);
                    } else if (ACTION_RESTART_WALLPAPER.equals(action)) {
                        log("[Restart]: suicide for rebirth (pid=" + Process.myPid() + ")");
                        Process.killProcess(Process.myPid());
                    } else if (ACTION_UPDATE_FORCE_EFFECT.equals(action)) {
                        int mode = intent.getIntExtra("effect_mode", -1);
                        if (mode >= MODE_DEFAULT && mode <= MODE_FORCE) {
                            Settings.Secure.putInt(context.getContentResolver(), EFFECT_MODE_KEY, mode);
                            Settings.Secure.putInt(context.getContentResolver(), FORCE_EFFECT_KEY,
                                    mode == MODE_FORCE ? 1 : 0);
                            // 档位进程启动时读远程偏好一次，换档需重启壁纸进程生效
                            log("effect mode saved=" + mode + ", active=" + sEffectMode
                                    + " (restart wallpaper to apply)");
                        }
                    } else if (ACTION_UPDATE_BLUR_RADIUS.equals(action)) {
                        BlurRadiusConfig.updateFromIntent(intent);
                    } else if (ACTION_QUERY_WALLPAPER_STATE.equals(action)) {
                        queryWallpaperState(context);
                    }
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            hostReceiverRegistered = true;
            log("registerHostReceivers OK");
        } catch (Throwable t) {
            logError("registerHostReceivers failed", t);
        }
    }

    /**
     * 代查当前壁纸类型回传 setter app（效果卡片"静态壁纸才显示"的判定源）。
     * getMiuiWallpaperType 为 binder getter（READ_WALLPAPER/白名单门禁，app 无权直读），
     * 本进程直调无碍；查不到的端回传 null（app 侧按未知处理）。
     */
    private static void queryWallpaperState(final Context context) {
        // The working mode is a process snapshot and does not depend on the wallpaper service.
        sendWallpaperState(context, false, null, null);
        if (!wallpaperTypesQueryRunning.compareAndSet(false, true)) return;
        new Thread(() -> {
            String home = null;
            String lock = null;
            try {
                Class<?> mgrClass = XH.findClass(MIUI_MGR_CLASS, context.getClassLoader());
                Object mgr = WallpaperDarkApplier.ensureManagerReady(context, mgrClass);
                Object t1 = XH.callMethod(mgr, "getMiuiWallpaperType", 1);
                Object t2 = XH.callMethod(mgr, "getMiuiWallpaperType", 2);
                home = t1 instanceof String ? (String) t1 : null;
                lock = t2 instanceof String ? (String) t2 : null;
                log("[QueryState]: type_home=" + home + " type_lock=" + lock);
            } catch (Throwable t) {
                logError("[QueryState]: failed", t);
            }
            sendWallpaperState(context, true, home, lock);
            wallpaperTypesQueryRunning.set(false);
        }, "ws-query-state").start();
    }

    private static final AtomicBoolean wallpaperTypesQueryRunning = new AtomicBoolean();

    private static void sendWallpaperState(Context context, boolean typesIncluded,
                                           String home, String lock) {
        try {
            Intent result = new Intent(ACTION_WALLPAPER_STATE)
                    .setPackage(SETTER_PKG)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            result.putExtra(AppContracts.HOST_TYPES_INCLUDED, typesIncluded);
            if (typesIncluded) {
                result.putExtra("type_home", home);
                result.putExtra("type_lock", lock);
            }
            Boolean hostOs4 = sWallpaperHostOs4;
            result.putExtra("host_os4", hostOs4 == null ? -1 : (hostOs4 ? 1 : 0));
            result.putExtra("effect_mode", sEffectMode);
            result.putExtra(AppContracts.HOST_MODULE_VERSION, BuildConfig.VERSION_CODE);
            context.sendBroadcast(result);
        } catch (Throwable t) {
            logError("[QueryState]: sendResult failed", t);
        }
    }

    static void registerScrollObserver(final Context context) {
        Handler handler = new Handler(Looper.getMainLooper());
        Uri uri = Settings.Secure.getUriFor(SCROLL_KEY);
        context.getContentResolver().registerContentObserver(uri, false,
                new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        int val = Settings.Secure.getInt(
                                context.getContentResolver(), SCROLL_KEY, -1);
                        log("scroll changed to " + val);
                        if (val != 1) {
                            Settings.Secure.putInt(
                                    context.getContentResolver(), SCROLL_KEY, 1);
                            int check = Settings.Secure.getInt(
                                    context.getContentResolver(), SCROLL_KEY, -1);
                            log("after fix, value=" + check);
                            if (check != 1) {
                                sendNotification(context);
                            }
                        }
                    }
                });
    }

    private static void sendNotification(Context context) {
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "壁纸滚动修复", NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(channel);
            Notification notification = new Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("随屏滚动已关闭")
                    .setContentText("自动修复失败，请手动开启随屏滚动")
                    .setAutoCancel(true)
                    .build();
            nm.notify(1001, notification);
        } catch (Throwable t) {
            logError("notification failed", t);
        }
    }
}
