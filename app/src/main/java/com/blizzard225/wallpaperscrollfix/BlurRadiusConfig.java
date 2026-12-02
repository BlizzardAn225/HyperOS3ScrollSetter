package com.blizzard225.wallpaperscrollfix;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.opengl.GLES20;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 磨砂/模糊/透镜半径高级设置。
 *
 * Moru 五档材质（10000..10004）的烘焙半径 + 模糊（30000 / BlurGlass）高斯半径
 * + 透镜（60000 / Geometry）四类半径：大球面 888、小球面 470.5、胶囊端部 210、
 * 圆角方板圆角 110。宿主中的这些值全部硬编码，本类把用户配置覆盖到计算链上：
 *   - Moru：反射改写 MoruGlassParam 枚举常量的 blurRadius 字段，覆盖
 *     setup() 与联动 mix 的全部 makeFrosting 调用点；
 *   - 透镜球面：hook L/RSphereAndRoundGeo.glProgramDrawEffectUniform，执行前
 *     写 sRadInit / sRad2Init（每帧覆盖，surface 重建后也不会丢）；
 *   - 胶囊端部：同一方法执行后按用户值改写 uCapsuleLens_Size_NB 的 x/z
 *     （半宽与端部圆角，不超过半长）；
 *   - 圆角方板：同一方法执行后改写 uRoundBoxLens_Size_NB_R.w（不超过半边长）；
 *   - BlurGlass：hook setRadius(float)，按 用户值/76 等比缩放原生调用；
 *     排除 MixTextureProgram / Gradient2D_3DAnimGLProgram 的内部实例。
 *
 * 生效时机：保存后重新“设置效果”即重建程序/重烘焙，无需重启壁纸进程。
 * 配置来源：libxposed 远程偏好 group wallpaper_effect_prefs（进程启动时读）
 * + App 保存后的广播（运行期热更新，不依赖框架推送）。
 */
final class BlurRadiusConfig {
    private static final String TAG = "WallpaperBlurRadius";

    /** 行顺序必须与 App 侧 RADIUS_ROWS 一致。 */
    private static final String[] KEYS = {
            "blur_radius_10000", "blur_radius_10001", "blur_radius_10002",
            "blur_radius_10003", "blur_radius_10004", "blur_radius_30000",
            "lens_radius_60000", "lens_radius2_60000",
            "lens_capsule_60000", "lens_corner_60000"
    };
    private static final int[] DEFAULTS = {10, 25, 8, 25, 20, 76, 888, 470, 210, 110};
    private static final int[] MAX_VALUES = {76, 76, 76, 76, 76, 76, 2000, 2000, 2000, 2000};
    private static final int MIN_RADIUS = 1;
    private static final int BLUR_GLASS_INDEX = 5;
    private static final int LENS_SPHERE_INDEX = 6;
    private static final int LENS_SPHERE2_INDEX = 7;
    private static final int LENS_CAPSULE_INDEX = 8;
    private static final int LENS_CORNER_INDEX = 9;
    private static final float SCREEN_BASE = 2400.0f;
    /** 旧版单透镜键（首版只有大球面）。 */
    private static final String LEGACY_LENS_KEY = "blur_radius_60000";

    private static volatile int[] values = DEFAULTS.clone();

    private static Class<?> moruParamClass;
    private static Field moruRadiusField;
    private static Object[] moruConstants;

    /** MixTextureProgram / Gradient 内部私有 BlurGlass 实例（保持原生 60 / 76）。 */
    private static final Map<Object, Boolean> excluded =
            Collections.synchronizedMap(new WeakHashMap<>());

    private BlurRadiusConfig() {
    }

    // ================================================================
    // 配置读取 / 更新
    // ================================================================

    static void load(SharedPreferences prefs) {
        int[] updated = DEFAULTS.clone();
        for (int i = 0; i < updated.length; i++) {
            int fallback = DEFAULTS[i];
            int value = fallback;
            if (prefs != null) {
                try {
                    value = prefs.getInt(KEYS[i], fallback);
                    if (i == LENS_SPHERE_INDEX && !prefs.contains(KEYS[i])) {
                        value = prefs.getInt(LEGACY_LENS_KEY, value);
                    }
                } catch (RuntimeException ignored) {
                    value = fallback;
                }
            }
            updated[i] = value >= MIN_RADIUS && value <= MAX_VALUES[i] ? value : fallback;
        }
        values = updated;
        MainHook.log("[" + TAG + "]: loaded " + describe());
    }

    static void updateFromIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        int[] updated = values.clone();
        for (int i = 0; i < updated.length; i++) {
            if (!intent.hasExtra(KEYS[i])) {
                continue;
            }
            int value = intent.getIntExtra(KEYS[i], -1);
            updated[i] = value >= MIN_RADIUS && value <= MAX_VALUES[i] ? value : DEFAULTS[i];
        }
        values = updated;
        MainHook.log("[" + TAG + "]: updated " + describe());
        applyMoru();
    }

    private static String describe() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(KEYS[i]).append('=').append(values[i]);
        }
        return builder.toString();
    }

    // ================================================================
    // Hook 安装（壁纸进程，OS4 公共段）
    // ================================================================

    static void install(ClassLoader cl) {
        try {
            moruParamClass = XH.findClass(
                    "com.miui.miwallpaper.opengl.moru.MoruGlassParam", cl);
            moruRadiusField = moruParamClass.getDeclaredField("blurRadius");
            moruRadiusField.setAccessible(true);
            moruConstants = moruParamClass.getEnumConstants();
            applyMoru();
            MainHook.log("[" + TAG + "]: Hook MoruGlassParam OK (" + describe() + ")");
        } catch (Throwable t) {
            moruParamClass = null;
            moruRadiusField = null;
            moruConstants = null;
            MainHook.logError("[" + TAG + "]: Moru radius override unavailable", t);
        }
        hookBlurGlass(cl);
        hookLensSphere(cl, "LSphereAndRoundGeo", "sRadInit", LENS_SPHERE_INDEX);
        hookLensSphere(cl, "RSphereAndRoundGeo", "sRad2Init", LENS_SPHERE2_INDEX);
        hookLensUniform(cl, "RSphereAndRoundGeo", "uCapsuleLens_Size_NB",
                LENS_CAPSULE_INDEX, true);
        hookLensUniform(cl, "LSphereAndRoundGeo", "uRoundBoxLens_Size_NB_R",
                LENS_CORNER_INDEX, false);
        excludeInternalBlurGlass(cl,
                "com.miui.miwallpaper.opengl.mix.MixTextureProgram", "mBlurGlassAnimGLProgram");
        excludeInternalBlurGlass(cl,
                "com.miui.miwallpaper.opengl.gradient3D.Gradient2D_3DAnimGLProgram",
                "mBlurAnimGLProgram");
    }

    /** 把用户值写回枚举常量（setup / mix 烘焙时读取的就是该字段）。 */
    private static void applyMoru() {
        if (moruParamClass == null || moruRadiusField == null || moruConstants == null) {
            return;
        }
        for (Object constant : moruConstants) {
            if (!(constant instanceof Enum<?> item)) {
                continue;
            }
            int index = item.ordinal();
            if (index < 0 || index >= BLUR_GLASS_INDEX) {
                continue;
            }
            try {
                moruRadiusField.setInt(constant, values[index]);
            } catch (Throwable t) {
                MainHook.logError("[" + TAG + "]: set Moru radius failed", t);
                return;
            }
        }
    }

    private static void hookBlurGlass(ClassLoader cl) {
        try {
            Class<?> program = XH.findClass(
                    "com.miui.miwallpaper.opengl.guass.BlurGlassAnimGLProgram", cl);
            Method setRadius = XH.findMethodExact(program, "setRadius", float.class);
            if (setRadius.getReturnType() != void.class) {
                MainHook.log("[" + TAG + "]: BlurGlass.setRadius signature changed, skip");
                return;
            }
            MainHook.xposed().hook(setRadius).intercept(chain -> {
                Object instance = chain.getThisObject();
                int user = values[BLUR_GLASS_INDEX];
                float radius = (Float) chain.getArg(0);
                if (user == DEFAULTS[BLUR_GLASS_INDEX] || radius <= 0.0f
                        || excluded.containsKey(instance)) {
                    return chain.proceed();
                }
                float scaled = radius * user / (float) DEFAULTS[BLUR_GLASS_INDEX];
                return chain.proceed(new Object[]{scaled});
            });
            MainHook.log("[" + TAG + "]: Hook BlurGlassAnimGLProgram.setRadius OK");
        } catch (Throwable t) {
            MainHook.logError("[" + TAG + "]: BlurGlass radius hook failed", t);
        }
    }

    /**
     * 球面半径：glProgramDrawEffectUniform 执行前写 sRadInit/sRad2Init。
     * 原生公式为 常量 × max(W,H)/2400，用户值即 2400 基准下的设计半径。
     */
    private static void hookLensSphere(ClassLoader cl, String simpleName,
                                       String radiusFieldName, int index) {
        try {
            Class<?> type = XH.findClass(
                    "com.miui.miwallpaper.opengl.geo." + simpleName, cl);
            Method upload = XH.findMethodExact(type, "glProgramDrawEffectUniform",
                    boolean.class, int.class, boolean.class);
            if (upload.getReturnType() != void.class) {
                MainHook.log("[" + TAG + "]: " + simpleName + " signature changed, skip");
                return;
            }
            final Field radiusField = type.getDeclaredField(radiusFieldName);
            radiusField.setAccessible(true);
            MainHook.xposed().hook(upload).intercept(chain -> {
                int value = values[index];
                if (value == DEFAULTS[index]) {
                    return chain.proceed();
                }
                Object program = chain.getThisObject();
                Float original = null;
                try {
                    float scale = screenScale(program);
                    if (scale > 0.0f) {
                        float nativeRadius = radiusField.getFloat(program);
                        radiusField.setFloat(program, scale * value);
                        original = nativeRadius;
                    }
                } catch (RuntimeException | ReflectiveOperationException | LinkageError ignored) {
                }
                try {
                    return chain.proceed();
                } finally {
                    if (original != null) {
                        radiusField.setFloat(program, original);
                    }
                }
            });
            MainHook.log("[" + TAG + "]: Hook " + simpleName + "." + radiusFieldName + " OK");
        } catch (Throwable t) {
            MainHook.logError("[" + TAG + "]: lens sphere hook failed (" + simpleName + ")", t);
        }
    }

    /**
     * 胶囊端部 / 圆角方板：uniform 由 surface 回调上传一次，因此在每帧
     * glProgramDrawEffectUniform 执行后读回并改写目标分量（程序此时已绑定）。
     */
    private static void hookLensUniform(ClassLoader cl, String simpleName,
                                        String uniformFieldName, int index,
                                        boolean capsule) {
        try {
            Class<?> type = XH.findClass(
                    "com.miui.miwallpaper.opengl.geo." + simpleName, cl);
            Class<?> wallType = XH.findClass(
                    "com.miui.miwallpaper.opengl.geo.GeometryAnimGLWallpaper", cl);
            Method upload = XH.findMethodExact(type, "glProgramDrawEffectUniform",
                    boolean.class, int.class, boolean.class);
            if (upload.getReturnType() != void.class) {
                MainHook.log("[" + TAG + "]: " + simpleName + " signature changed, skip");
                return;
            }
            final Field uniformField = wallType.getDeclaredField(uniformFieldName);
            uniformField.setAccessible(true);
            Map<Object, Boolean> overridden = Collections.synchronizedMap(new WeakHashMap<>());
            MainHook.xposed().hook(upload).intercept(chain -> {
                Object result = chain.proceed();
                Object program = chain.getThisObject();
                int value = values[index];
                boolean restore = value == DEFAULTS[index];
                if (!restore || overridden.containsKey(program)) {
                    try {
                        if (applyLensUniform(program, uniformField, value, capsule, restore)) {
                            if (restore) {
                                overridden.remove(program);
                            } else {
                                overridden.put(program, Boolean.TRUE);
                            }
                        }
                    } catch (Throwable ignored) {
                        // uniform 读取失败时保持原生值。
                    }
                }
                return result;
            });
            MainHook.log("[" + TAG + "]: Hook " + simpleName + "."
                    + uniformFieldName + " OK");
        } catch (Throwable t) {
            MainHook.logError("[" + TAG + "]: lens uniform hook failed (" + simpleName + ")", t);
        }
    }

    private static boolean applyLensUniform(Object program, Field uniformField,
                                            int user, boolean capsule, boolean restore)
            throws IllegalAccessException {
        float scale = screenScale(program);
        if (scale <= 0.0f) {
            return false;
        }
        Object glWallpaper = XH.getObjectField(program, "mGeoAnimGLWallpaper");
        int location = uniformField.getInt(glWallpaper);
        if (location < 0) {
            return false;
        }
        int[] currentProgram = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, currentProgram, 0);
        if (currentProgram[0] == 0) {
            return false;
        }
        float[] uniform = new float[4];
        GLES20.glGetUniformfv(currentProgram[0], location, uniform, 0);
        if (capsule) {
            // uCapsuleLens_Size_NB = (半宽, 半长, 端部半径, NB)：端部半径不超过半长
            float halfWidth;
            if (restore) {
                float[] nativeSize = (float[]) XH.getObjectField(program, "cSizeInit");
                halfWidth = nativeSize[0] * scale * 0.5f;
            } else {
                halfWidth = Math.min(user * scale, uniform[1]);
            }
            float radius = Math.min(halfWidth, uniform[1]);
            GLES20.glUniform4f(location, halfWidth, uniform[1], radius, uniform[3]);
        } else {
            // uRoundBoxLens_Size_NB_R = (半边长, 边长, NB, 圆角半径)：圆角不超过半边长
            float radius = Math.min(user * scale, uniform[0]);
            GLES20.glUniform4f(location, uniform[0], uniform[1], uniform[2], radius);
        }
        return true;
    }

    /** max(屏宽,屏高)/2400；读取失败返回 0（调用方跳过覆盖）。 */
    private static float screenScale(Object program) {
        Object screen = XH.getObjectField(program, "mScreenSize");
        if (screen instanceof Rect rect && rect.width() > 0 && rect.height() > 0) {
            return Math.max(rect.width(), rect.height()) / SCREEN_BASE;
        }
        return 0.0f;
    }

    /** 记录内部使用的 BlurGlass 实例（联动 60 / 渐变 76 不参与用户缩放）。 */
    private static void excludeInternalBlurGlass(ClassLoader cl, String className,
                                                 String fieldName) {
        try {
            Class<?> clazz = XH.findClass(className, cl);
            int hooked = 0;
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                try {
                    MainHook.xposed().hook(ctor).intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object inner = XH.getObjectField(chain.getThisObject(), fieldName);
                            if (inner != null) {
                                excluded.put(inner, Boolean.TRUE);
                            }
                        } catch (Throwable ignored) {
                            // 字段漂移时仅失去排除能力，不影响主流程。
                        }
                        return result;
                    });
                    hooked++;
                } catch (Throwable t) {
                    MainHook.logError("[" + TAG + "]: hook ctor failed (" + className + ")", t);
                }
            }
            MainHook.log("[" + TAG + "]: exclude " + className + " x" + hooked);
        } catch (Throwable t) {
            MainHook.logError("[" + TAG + "]: exclude unavailable (" + className + ")", t);
        }
    }
}
