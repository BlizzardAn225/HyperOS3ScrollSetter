package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;

/**
 * 视频壁纸写入，运行在 com.miui.miwallpaper 进程内（模块激活路线）。
 *
 * 路线（视频壁纸技术路线-交接文档 §3）：不自己发明设置通道，复刻 thememanager
 * 官方应用链——本进程内直调 {@code MiuiWallpaperManager.setMiuiVideoWallpaper(
 * path, thumbnail, which)}：内部经 binder setWallpaper3 拿目标路径表，由官方
 * 客户端回调完成复制落盘（先视频后缩略图，thumbnail 的 .jpg CLOSE_WRITE 是
 * 唯一提交触发器），FileObserver 生效。权限闸为 SET_WALLPAPER（normal，
 * 同进程自查必过）；宿主 uid 是 theme_magic 目录属主，文件写天然可行。
 *
 * 源路径可读性：setter app 传入 FileProvider 授权 URI，本类先流式拷进
 * 宿主自己的 cache（同 uid 必可读）再以绝对路径发起应用。
 * which 只用 1（桌面）/2（锁屏）分别调用（isValidWhich 不认合并值 3）。
 * 视频无深色双图、无随屏滚动；设"桌面"时官方语义会 clear 系统锁屏壁纸。
 */
public final class WallpaperVideoApplier {

    private static final String TYPE_VIDEO = "video";

    private WallpaperVideoApplier() {
    }

    /** 广播入口：which 1=桌面 2=锁屏；video_uri/thumb_uri 为 setter app FileProvider 授权文件 */
    public static void apply(final Context context, Intent intent) {
        final int which = intent.getIntExtra("which", 0);
        final String videoUri = intent.getStringExtra("video_uri");
        final String thumbUri = intent.getStringExtra("thumb_uri");
        if ((which != 1 && which != 2) || videoUri == null || thumbUri == null) {
            MainHook.log("[VideoApply]: bad params which=" + which
                    + " video=" + (videoUri != null) + " thumb=" + (thumbUri != null));
            return;
        }
        MainHook.log("[VideoApply]: received which=" + which);
        new Thread(() -> {
            try {
                // 1) 源视频拷进宿主 cache（规避跨进程文件可见性/授权时效）
                File hostVideo = copyToHostCache(context, Uri.parse(videoUri), "video.mp4");
                if (hostVideo == null) {
                    throw new IllegalStateException("视频拷入宿主缓存失败");
                }
                // 2) 缩略图解码为 Bitmap（官方 API 需要 Bitmap，客户端回调自行压缩写盘）
                Bitmap thumb = decodeUri(context, thumbUri);
                if (thumb == null) {
                    throw new IllegalStateException("缩略图解码失败");
                }
                // 3) 客户端单例就绪（initSync 假返回防御，同 DarkApplier）
                Class<?> mgrClass = XH.findClass(MainHook.MIUI_MGR_CLASS, context.getClassLoader());
                Object mgr = WallpaperDarkApplier.ensureManagerReady(context, mgrClass);
                // 4) 官方应用链：setMiuiVideoWallpaper(path, thumbnail, which)，
                //    3 参重载内部 loop 恒 true；复制顺序（先视频后缩略图）由官方回调保证
                Method m = XH.findMethodExact(mgrClass, "setMiuiVideoWallpaper",
                        String.class, Bitmap.class, int.class);
                m.setAccessible(true);
                Object result = m.invoke(mgr, hostVideo.getAbsolutePath(), thumb, which);
                MainHook.log("[VideoApply]: setVideo which=" + which
                        + " -> " + result + " size=" + hostVideo.length());
                if (!Boolean.TRUE.equals(result)) {
                    throw new IllegalStateException(
                            "setMiuiVideoWallpaper 返回 false（服务未就绪或路径表为空）");
                }
                verifyVideoApplied(mgr, which);
                sendResult(context, which, true, null);
            } catch (Throwable t) {
                MainHook.log("[VideoApply]: failed: " + t
                        + "\n" + android.util.Log.getStackTraceString(t));
                sendResult(context, which, false, t.getMessage());
            }
        }, "ws-video-apply").start();
    }

    /** 写入结果回传 setter app */
    private static void sendResult(Context context, int which, boolean success, String error) {
        try {
            Intent result = new Intent(MainHook.ACTION_APPLY_RESULT).setPackage(MainHook.SETTER_PKG);
            result.putExtra("success", success);
            result.putExtra("type", "video");
            result.putExtra("which", which);
            if (error != null) {
                result.putExtra("error", error);
            }
            context.sendBroadcast(result);
        } catch (Throwable t) {
            MainHook.log("[VideoApply]: sendResult failed: " + t);
        }
    }

    /** 防 set* 静默 no-op：写入后核对 type 确实变为 video（FileObserver 有短暂延迟） */
    private static void verifyVideoApplied(Object mgr, int which) throws Exception {
        for (int i = 0; i < 8; i++) {
            Object type;
            try {
                type = XH.callMethod(mgr, "getMiuiWallpaperType", which);
            } catch (Throwable t) {
                MainHook.log("[VideoApply]: getMiuiWallpaperType failed: " + t);
                return; // 无法探测时按成功处理（主调用已返回 true）
            }
            if (TYPE_VIDEO.equals(type)) {
                MainHook.log("[VideoApply]: verified type=video which=" + which);
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("写入后 type 未变为 video（可能被静默跳过）");
    }

    private static File copyToHostCache(Context context, Uri uri, String name) {
        File dir = new File(context.getCacheDir(), "video_apply");
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        File out = new File(dir, name);
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            in = context.getContentResolver().openInputStream(uri);
            if (in == null) {
                return null;
            }
            fos = new FileOutputStream(out);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.getFD().sync();
            return out;
        } catch (Throwable t) {
            MainHook.log("[VideoApply]: copy " + uri + " failed: " + t);
            return null;
        } finally {
            closeQuietly(in);
            closeQuietly(fos);
        }
    }

    private static Bitmap decodeUri(Context context, String uri) {
        InputStream in = null;
        try {
            in = context.getContentResolver().openInputStream(Uri.parse(uri));
            return BitmapFactory.decodeStream(in, null, WallpaperDarkApplier.p3Options());
        } catch (Throwable t) {
            MainHook.log("[VideoApply]: decode " + uri + " failed: " + t);
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
