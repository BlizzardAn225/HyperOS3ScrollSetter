package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 分模式壁纸写入（深色模式 dark 类型双图），运行在 com.miui.miwallpaper 进程内。
 *
 * 背景：MIUI 的深色模式壁纸是独立壁纸类型（type="dark"，与 IMAGE 同引擎渲染），
 * 数据为 dark/ 目录下浅色/深色两张并存文件；系统切换深色时引擎按 uiMode 自动换图。
 * 写入的唯一正规入口是 MIUI client API
 * {@code MiuiWallpaperManager.setMiuiDarkModeWallpaper(忽略位, 浅色图, 深色图, which)}：
 * 它 bind 本进程的壁纸服务拿目标路径表 → 本进程把位图落盘 → 服务端写 DataXML
 * （type/pathSize/path0/path1/support_dark）→ FileObserver 触发引擎重载，全程免手动刷新。
 * 权限校验为 checkCallingOrSelfPermission（同进程直调必过），因此必须在本进程内调用，
 * 普通 app 侧无法完成（免Root/Shizuku 亦不可行）。
 *
 * 写入语义（与 setter app 的勾选框对应）：
 *   - 勾浅色：若当前 type=dark → 只更新配对中的浅色位（深色文件保留）；
 *              若当前 type=image → 走系统 WallpaperManager 单图路径（行为与旧版一致）。
 *   - 勾深色：写入 dark 双图，浅色配对图取用户所选浅色图；
 *              若用户未选浅色（仅勾深色）则取当前生效的浅色壁纸文件，
 *              文件不可用时兜底为同图成对。
 *   - 强制模式下同时应用普通单图，使用原生 which=3 设置同图。
 *   - 其他同时应用请求按 which=1、2 各自独立执行。
 *
 * 版本适配：client 类 OS3/OS4 同名同签名（OS3 :527 / OS4 :1828）；
 * 反射调用均 fail-soft，失败只打日志与 Toast，不影响宿主。
 */
public final class WallpaperDarkApplier {

    private static final String TAG = MainHook.TAG;
    private static final String MIUI_SERVICE_CLASS =
            "com.miui.miwallpaper.server.MiuiWallpaperManagerService";
    private static final String TYPE_DARK = "dark";
    private static final String THEME_MAGIC_DIR = "/data/system/theme_magic/users/0/wallpaper/";
    private static final String IMAGE_REQUEST_ID = "image_request_id";
    private static final String STAGING_AUTHORITY = MainHook.SETTER_PKG + ".fileprovider";

    private static final ExecutorService APPLY_EXECUTOR = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "ws-dark-apply"));
    // Accessed only on APPLY_EXECUTOR, including repeats received while the first request runs.
    private static final LinkedHashMap<String, ApplyResult> COMPLETED = new LinkedHashMap<>();

    private static final int WHICH_HOME = 1;
    private static final int WHICH_LOCK = 2;
    private static final int WHICH_BOTH = WHICH_HOME | WHICH_LOCK;
    private static final int MASK_LIGHT = 1;
    private static final int MASK_DARK = 2;

    private final Context mContext;
    private final Object mMgr; // com.miui.miwallpaper.MiuiWallpaperManager 单例

    private WallpaperDarkApplier(Context context, Object mgr) {
        mContext = context;
        mMgr = mgr;
    }

    /** 广播入口：which 1=桌面 2=锁屏 3=两者；mask bit0=浅色 bit1=深色；uri 为 setter app FileProvider 授权图 */
    public static void apply(final Context context, Intent intent) {
        final int which = intent.getIntExtra("which", 0);
        final int mask = intent.getIntExtra("mask", 0);
        final String lightUri = intent.getStringExtra("light_uri");
        final String darkUri = intent.getStringExtra("dark_uri");
        final String requestId = intent.getStringExtra(IMAGE_REQUEST_ID);
        // setter app 单壁纸模式：仅 image 路径，当前为深浅对时也彻底替换（不保留旧深色文件）
        final boolean forceImage = intent.getBooleanExtra("force_image", false);
        if (context == null || (requestId == null && (which <= 0 || mask <= 0))) {
            return;
        }
        final boolean combinedImage = forceImage && which == WHICH_BOTH && mask == MASK_LIGHT
                && MainHook.sForceEffectEnabled;
        MainHook.log(TAG + "[DarkApply]: received which=" + which + " mask=" + mask
                + " forceImage=" + forceImage
                + " light=" + (lightUri != null) + " dark=" + (darkUri != null)
                + " requestId=" + requestId);
        APPLY_EXECUTOR.execute(() -> {
            ApplyResult previous = requestId == null ? null : COMPLETED.get(requestId);
            if (previous != null) {
                sendResult(context, requestId, previous);
                return;
            }
            ApplyResult result;
            try {
                if (requestId != null) {
                    validateRequest(requestId, which, mask);
                }
                Class<?> mgrClass = XH.findClass(
                        MainHook.MIUI_MGR_CLASS, context.getClassLoader());
                Object mgr = ensureManagerReady(context, mgrClass);
                WallpaperDarkApplier applier = new WallpaperDarkApplier(context, mgr);
                applier.applyRequest(which, mask, lightUri, darkUri, combinedImage,
                        forceImage, requestId);
                result = new ApplyResult(true, null);
            } catch (Throwable t) {
                MainHook.log(TAG + "[DarkApply]: failed: " + t
                        + "\n" + android.util.Log.getStackTraceString(t));
                result = new ApplyResult(false, t.getMessage());
            }
            if (requestId != null) {
                COMPLETED.put(requestId, result);
                if (COMPLETED.size() > 64) {
                    COMPLETED.remove(COMPLETED.keySet().iterator().next());
                }
            }
            sendResult(context, requestId, result);
        });
    }

    private static void validateRequest(String requestId, int which, int mask) {
        if (!UUID.fromString(requestId).toString().equals(requestId)
                || which < WHICH_HOME || which > WHICH_BOTH
                || mask < MASK_LIGHT || mask > (MASK_LIGHT | MASK_DARK)) {
            throw new IllegalArgumentException("图片请求参数无效");
        }
    }

    /** 写入结果回传 setter app（hook 进程 Toast 被系统屏蔽，成败由 app 侧提示并清缓存） */
    private static void sendResult(Context context, String requestId, ApplyResult outcome) {
        try {
            Intent result = new Intent(MainHook.ACTION_APPLY_RESULT).setPackage(MainHook.SETTER_PKG);
            result.putExtra("success", outcome.success());
            if (requestId != null) {
                result.putExtra(IMAGE_REQUEST_ID, requestId);
            }
            if (outcome.error() != null) {
                result.putExtra("error", outcome.error());
            }
            context.sendBroadcast(result);
        } catch (Throwable t) {
            MainHook.log(TAG + "[DarkApply]: sendResult failed: " + t);
        }
    }

    private record ApplyResult(boolean success, String error) {}

    /**
     * initSync 等 3.5s 超时后仍会返回实例（mService 可能为 null，后续 set* 全部
     * 静默 no-op），因此这里轮询 isServiceReady 确认真正就绪，未就绪重试绑定。
     */
    static Object ensureManagerReady(Context context, Class<?> mgrClass) throws Exception {
        Object mgr = XH.callStaticMethod(mgrClass, "initSync", context);
        for (int i = 0; i < 5; i++) {
            Object ready = null;
            try {
                ready = XH.callMethod(mgr, "isServiceReady");
            } catch (Throwable t) {
                MainHook.log(TAG + "[DarkApply]: isServiceReady reflect failed: " + t);
                break; // 无法探测时按原行为继续
            }
            if (Boolean.TRUE.equals(ready)) {
                return mgr;
            }
            MainHook.log(TAG + "[DarkApply]: service not ready, retry " + (i + 1) + "/5");
            Thread.sleep(1000);
            mgr = XH.callStaticMethod(mgrClass, "initSync", context);
        }
        try {
            Object ready = XH.callMethod(mgr, "isServiceReady");
            if (!Boolean.TRUE.equals(ready)) {
                throw new IllegalStateException("壁纸服务未就绪（bindService 超时）");
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Throwable ignored) {
        }
        return mgr;
    }

    private void applyRequest(int which, int mask, String lightUri, String darkUri,
            boolean combinedImage, boolean forceImage, String requestId) throws Exception {
        boolean wantDark = (mask & MASK_DARK) != 0;
        boolean wantLight = !wantDark || (mask & MASK_LIGHT) != 0;
        Bitmap light = null;
        Bitmap dark = null;
        try {
            if (wantLight || (requestId == null && lightUri != null)) {
                light = requestId == null ? decodeUri(lightUri)
                        : decodeStaged(lightUri, requestId, "light", "浅色");
                if (light == null && !wantDark) {
                    throw new IllegalStateException("浅色图片解码失败");
                }
            }
            if (wantDark) {
                dark = requestId == null ? decodeUri(darkUri)
                        : decodeStaged(darkUri, requestId, "dark", "深色");
                if (dark == null) {
                    throw new IllegalStateException("深色图片解码失败");
                }
            }
            // Decode both selected files before either target can be modified.
            if (combinedImage) {
                applyCombinedImage(light);
            } else if ((which & WHICH_BOTH) == WHICH_BOTH) {
                applyOne(WHICH_HOME, light, dark, forceImage);
                applyOne(WHICH_LOCK, light, dark, forceImage);
            } else {
                applyOne(which, light, dark, forceImage);
            }
        } finally {
            if (light != null) light.recycle();
            if (dark != null) dark.recycle();
        }
    }

    private void applyOne(int which, Bitmap light, Bitmap dark, boolean forceImage) throws Exception {
        String type = currentType(which);
        MainHook.log(TAG + "[DarkApply]: which=" + which + " currentType=" + type
                + " forceImage=" + forceImage);
        if (dark != null) {
            Bitmap existing = light == null ? decodeCurrentFile(which, type, false) : null;
            Bitmap pairedLight = light != null ? light : existing != null ? existing : dark;
            try {
                setDarkPair(which, pairedLight, dark);
            } finally {
                if (existing != null) existing.recycle();
            }
            return;
        }
        // forceImage（setter 单壁纸模式）：当前为深浅对也不保留旧深色文件，彻底替换为单图
        if (!forceImage && TYPE_DARK.equals(type)) {
            Bitmap darkExisting = decodeCurrentFile(which, type, true);
            try {
                setDarkPair(which, light, darkExisting != null ? darkExisting : light);
            } finally {
                if (darkExisting != null) darkExisting.recycle();
            }
        } else {
            setImageNoDarken(light, which, -1, -1);
        }
    }

    private void setDarkPair(int which, Bitmap light, Bitmap dark) throws Exception {
        Object result = invokeSetDark(light, dark, which);
        MainHook.log(TAG + "[DarkApply]: setDark which=" + which
                + " -> " + result + " typeAfter=" + currentType(which));
        if (!Boolean.TRUE.equals(result)) {
            throw new IllegalStateException(
                    "setMiuiDarkModeWallpaper 返回 false（服务未就绪或路径表为空）");
        }
        verifyDarkApplied(which);
    }

    private void applyCombinedImage(Bitmap light) throws Exception {
        int homeEffect = readEffectId(WHICH_HOME);
        int lockEffect = readEffectId(WHICH_LOCK);
        int commonEffect = homeEffect == lockEffect ? homeEffect : -1;
        setImageNoDarken(light, WHICH_BOTH, commonEffect, readCommonBlur());
    }

    private int readEffectId(int which) {
        try {
            Object value = XH.callMethod(mMgr, "getEffectId", which);
            return value instanceof Integer && (Integer) value >= 0 ? (Integer) value : -1;
        } catch (Throwable t) {
            MainHook.log(TAG + "[DarkApply]: getEffectId failed which=" + which + ": " + t);
            return -1;
        }
    }

    private int readCommonBlur() {
        try {
            Class<?> serviceClass = XH.findClass(MIUI_SERVICE_CLASS, mMgr.getClass().getClassLoader());
            Object service = XH.callStaticMethod(serviceClass, "p");
            // OS4 MiuiWallpaperManagerService.C(int) reads the current slot's blur flag.
            Object home = XH.callMethod(service, "C", WHICH_HOME);
            Object lock = XH.callMethod(service, "C", WHICH_LOCK);
            if (home instanceof Boolean && home.equals(lock)) {
                return (Boolean) home ? 1 : 0;
            }
        } catch (Throwable t) {
            MainHook.log(TAG + "[DarkApply]: could not read common blur state: " + t);
        }
        return -1;
    }

    /** 防 set* 静默 no-op：写入后核对 type 确实变为 dark（FileObserver 落盘有短暂延迟，给 3s 余地） */
    private void verifyDarkApplied(int which) throws Exception {
        for (int i = 0; i < 6; i++) {
            String after = currentType(which);
            if (TYPE_DARK.equals(after)) {
                MainHook.log(TAG + "[DarkApply]: verified type=dark which=" + which);
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("写入后 type 仍为 " + currentType(which)
                + "（set* 可能被 isServiceReady 静默跳过）");
    }

    /**
     * 引擎私有 21 参 setWallpaper 使用 supportDark(第10参)=false
     * ——官方锁屏编辑器的"不压暗"机制（bundle support_dark=false → MiuiWallpaperData
     * f2251m=false → uDarken 恒 false，DataXML 持久化跨重启）。
     * 返回码：0 成功 / 1002 服务未就绪 / 1004 参数 / 1005 写盘 / 1009 空 map / 1003 异常被吞。
     */
    private void setImageNoDarken(Bitmap light, int which, int effectId, int blurMode) throws Exception {
        java.lang.reflect.Method m = null;
        for (java.lang.reflect.Method candidate : mMgr.getClass().getDeclaredMethods()) {
            if (candidate.getName().equals("setWallpaper") && candidate.getParameterCount() == 21) {
                m = candidate;
                break;
            }
        }
        if (m == null) {
            throw new IllegalStateException("21 参 setWallpaper 未找到（宿主版本漂移）");
        }
        m.setAccessible(true);
        Object clockTypeInfo = new int[]{-1, -1};
        try {
            Object def = XH.getStaticObjectField(
                    XH.findClass(
                            "com.miui.miwallpaper.MiuiWallpaperManager$WallpaperApplierBuilder",
                            mMgr.getClass().getClassLoader()),
                    "DEFAULT_CLOCK_TYPE_INFO");
            if (def instanceof int[]) {
                clockTypeInfo = def;
            }
        } catch (Throwable ignored) {
        }
        // (which, type, 浅, 深, comp, videoPath, content, isVideoLoop, carousel,
        //  supportDark, effectId, blurState, supportMatting, clockStyleType,
        //  clockTypeInfo, originW, originH, linkage, doodleStatus, sensorParams, allKeyFrame)
        Object result = m.invoke(mMgr,
                which, "image", light, null,
                null, null, null,
                Boolean.FALSE, Boolean.TRUE,
                Boolean.FALSE,
                effectId, blurMode,
                Boolean.FALSE,
                null, clockTypeInfo,
                0, 0,
                null, -1, null, -1);
        MainHook.log(TAG + "[DarkApply]: setImageNoDarken which=" + which
                + " effectId=" + effectId + " blur=" + blurMode + " -> " + result);
        if (!(result instanceof Integer) || (Integer) result != 0) {
            throw new IllegalStateException("setWallpaper 返回 " + result + "（非 0 即失败）");
        }
    }

    private String currentType(int which) {
        try {
            Object type = XH.callMethod(mMgr, "getMiuiWallpaperType", which);
            return type instanceof String ? (String) type : null;
        } catch (Throwable t) {
            MainHook.log(TAG + "[DarkApply]: getMiuiWallpaperType failed: " + t);
            return null;
        }
    }

    /**
     * setMiuiDarkModeWallpaper 有 (Bitmap,Bitmap,Bitmap,int) 与
     * (InputStream,Bitmap,Bitmap,int) 两个重载，首参恒传 null ——
     * 必须显式参数类型定位 Method 后 invoke，不能走 callMethod 的实参推断。
     */
    private Object invokeSetDark(Bitmap light, Bitmap dark, int which) throws Exception {
        Class<?> mgrClass = mMgr.getClass();
        java.lang.reflect.Method m;
        try {
            m = XH.findMethodExact(mgrClass, "setMiuiDarkModeWallpaper",
                    Bitmap.class, Bitmap.class, Bitmap.class, int.class);
        } catch (Throwable t) {
            m = XH.findMethodExact(mgrClass, "setMiuiDarkModeWallpaper",
                    java.io.InputStream.class, Bitmap.class, Bitmap.class, int.class);
        }
        m.setAccessible(true);
        return m.invoke(mMgr, null, light, dark, which);
    }

    /**
     * 取当前生效的壁纸文件位图：
     *   - type=dark → getMiuiWallpaperDarkFilePath 的 [浅,深] 路径对（注意该 API
     *     无论当前类型如何都返回 dark/ 目录路径，type 非 dark 时文件不存在，不能先查）；
     *   - type≠dark 且要浅色位 → 当前生效图在 image/ 目录；
     *   - type≠dark 且要深色位 → 不存在（返回 null，调用方走同图兜底）。
     * 任一路径解码失败时尝试候选列表中的下一个。
     */
    private Bitmap decodeCurrentFile(int which, String type, boolean isDark) {
        String name = which == WHICH_LOCK ? "lock_wallpaper" : "home_wallpaper";
        java.util.ArrayList<String> candidates = new java.util.ArrayList<>(2);
        if (TYPE_DARK.equals(type)) {
            try {
                Object result = XH.callMethod(mMgr, "getMiuiWallpaperDarkFilePath", which);
                // OS4 该 API 返回 String[]{浅路径, 深路径}（兼容 List 形态）
                if (result instanceof String[] && ((String[]) result).length >= 2) {
                    candidates.add(((String[]) result)[isDark ? 1 : 0]);
                } else if (result instanceof List && ((List<?>) result).size() >= 2) {
                    candidates.add((String) ((List<?>) result).get(isDark ? 1 : 0));
                }
            } catch (Throwable t) {
                MainHook.log(TAG + "[DarkApply]: getMiuiWallpaperDarkFilePath failed: " + t);
            }
            candidates.add(THEME_MAGIC_DIR + "dark/" + name + (isDark ? "_dark.jpg" : ".jpg"));
        } else if (!isDark) {
            candidates.add(THEME_MAGIC_DIR + "image/" + name + ".jpg");
        } else {
            return null;
        }
        for (String path : candidates) {
            try {
                Bitmap bitmap = decodePath(path);
                if (bitmap != null) {
                    return bitmap;
                }
            } catch (Throwable t) {
                MainHook.log(TAG + "[DarkApply]: decode " + path + " failed: " + t);
            }
        }
        return null;
    }

    private Bitmap decodeStaged(String value, String requestId, String role, String roleLabel)
            throws IOException {
        long length = -1;
        try {
            Uri uri = value == null ? Uri.EMPTY : Uri.parse(value);
            if (!"content".equals(uri.getScheme()) || !STAGING_AUTHORITY.equals(uri.getAuthority())
                    || !uri.getPathSegments().equals(Arrays.asList("wallpaper_apply", requestId, role + ".png"))) {
                throw new IOException("暂存路径与当前请求不匹配");
            }
            try (AssetFileDescriptor descriptor = mContext.getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (descriptor == null || (length = descriptor.getLength()) == 0) {
                    throw new IOException("暂存文件为空");
                }
            }
            ImageDecoder.Source source = ImageDecoder.createSource(mContext.getContentResolver(), uri);
            Bitmap bitmap = ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
                decoder.setOnPartialImageListener(error -> false);
            });
            if (bitmap.getConfig() != Bitmap.Config.ARGB_8888) {
                Bitmap converted;
                try {
                    converted = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                } finally {
                    bitmap.recycle();
                }
                if (converted == null) {
                    throw new IOException("无法转换暂存图像格式");
                }
                bitmap = converted;
            }
            return bitmap;
        } catch (IOException | RuntimeException failure) {
            throw new IOException(roleLabel + "图片解码失败", failure);
        }
    }

    private Bitmap decodeUri(String uri) {
        if (uri == null) {
            return null;
        }
        InputStream in = null;
        try {
            in = mContext.getContentResolver().openInputStream(Uri.parse(uri));
            return BitmapFactory.decodeStream(in, null, p3Options());
        } catch (Throwable t) {
            MainHook.log(TAG + "[DarkApply]: decode " + uri + " failed: " + t);
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private Bitmap decodePath(String path) throws Exception {
        InputStream in = null;
        try {
            in = new FileInputStream(new File(path));
            return BitmapFactory.decodeStream(in, null, p3Options());
        } finally {
            closeQuietly(in);
        }
    }

    /**
     * 与 aod 编辑器链同构的解码色域（方案2）：恒 DISPLAY_P3（P3 gamut + sRGB 传函）。
     * sRGB 源装入 P3 容器数值恒等；宿主侧 writeToFile（ARGB_8888→WEBP_LOSSLESS）
     * 会带出 520B 命名 ICC "Display P3 Gamut with sRGB Transfer"，服务端
     * isWideGamut()=true → wide_color 自动置位。
     */
    static BitmapFactory.Options p3Options() {
        BitmapFactory.Options o = new BitmapFactory.Options();
        try {
            o.inPreferredColorSpace = android.graphics.ColorSpace.get(
                    android.graphics.ColorSpace.Named.DISPLAY_P3);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
