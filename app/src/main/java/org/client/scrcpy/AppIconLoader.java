package org.client.scrcpy;

import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.Set;
import java.util.Map;
import java.util.HashSet;
import java.util.HashMap;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import org.client.scrcpy.utils.AdbHelper;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Iterator;

/** 远程手机应用图标：内存缓存 + 磁盘缓存，没有时通过 ADB 拉取。 */
final class AppIconLoader {

    private static final String TAG = "Scrcpy";
    private static final long ICON_RETRY_MS = 60_000;
    private static final long MAX_ICON_APK_BYTES = 400L * 1024 * 1024;

    private final Context context;
    // 内存缓存 + 磁盘缓存（getFilesDir()/app_icons），下次打开直接读磁盘，不用等 ADB 连接
    private final Map<String, Bitmap> appIconCache = new HashMap<>();
    private final Set<String> appIconLoading = new HashSet<>();
    private final Map<String, Long> appIconFailedAt = new HashMap<>();
    private final ExecutorService iconExecutor = Executors.newSingleThreadExecutor();

    AppIconLoader(Context context) {
        this.context = context;
    }

    /** 图标保存在 getFilesDir()/app_icons/<手机序列号>/<包名>.png，应用重启后依然在。 */
    private File iconFile(String serial, String pkg) {
        File dir = new File(context.getFilesDir(), "app_icons");
        String safe = serial.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(new File(dir, safe), pkg + ".png");
    }

    /** 同步读取本地已保存的图标（很小的 PNG，读取很快）；没有就返回 null。 */
    Drawable loadSaved(String serial, String pkg) {
        String key = serial + "|" + pkg;
        Bitmap bmp;
        synchronized (appIconCache) {
            bmp = appIconCache.get(key);
        }
        if (bmp == null) {
            File f = iconFile(serial, pkg);
            if (!f.exists()) {
                return null;
            }
            bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bmp == null) {
                return null;
            }
            synchronized (appIconCache) {
                appIconCache.put(key, bmp);
            }
        }
        return new BitmapDrawable(context.getResources(), bmp);
    }

    /**
     * 在后台拉取图标，成功后调用 onLoaded（在后台线程调用）。
     * 同一个图标不会重复拉取；失败后 60 秒内不再重试。
     */
    void fetch(final String serial, final String pkg, final Runnable onLoaded) {
        final String key = serial + "|" + pkg;
        synchronized (appIconCache) {
            Long failed = appIconFailedAt.get(key);
            if (failed != null && SystemClock.elapsedRealtime() - failed < ICON_RETRY_MS) return;
            if (!appIconLoading.add(key)) return;
        }
        iconExecutor.execute(() -> {
            boolean ok = false;
            try {
                ok = fetchAndSaveIcon(serial, pkg);
            } catch (Throwable t) {
                Log.w(TAG, "Unable to load remote icon for " + pkg + ": " + t);
            }
            synchronized (appIconCache) {
                appIconLoading.remove(key);
                if (!ok) appIconFailedAt.put(key, SystemClock.elapsedRealtime());
            }
            if (ok) onLoaded.run();
        });
    }

    /** 手机刚连上时清掉它的失败记录，让图标马上重新拉取。 */
    void retryFailed(String serial) {
        synchronized (appIconCache) {
            String prefix = serial + "|";
            Iterator<String> it = appIconFailedAt.keySet().iterator();
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
        }
    }

    void shutdown() {
        iconExecutor.shutdownNow();
    }

    /** 通过 ADB 把应用的 base.apk 拉到缓存，解析出图标存成 PNG，随后删除 APK。 */
    private boolean fetchAndSaveIcon(String serial, String pkg) {
        String paths = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "pm", "path", pkg);
        String remote = null;
        if (paths != null) {
            for (String line : paths.split("\\r?\\n")) {
                String t = line.trim();
                if (!t.startsWith("package:")) continue;
                String p = t.substring(8).trim();
                // 分包安装时有好几个 apk，图标在 base.apk 里
                if (remote == null || p.endsWith("/base.apk")) remote = p;
            }
        }
        if (remote == null) return false;

        String sizeText = MultiActivity.firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                "shell", "stat", "-c", "%s", remote));
        try {
            if (Long.parseLong(sizeText.trim()) > MAX_ICON_APK_BYTES) return false;
        } catch (NumberFormatException ignored) {
            // 读不到大小就照常拉取
        }

        File dir = new File(context.getCacheDir(), "remote_app_icons");
        if (!dir.exists()) dir.mkdirs();
        File apk = new File(dir, Integer.toHexString((serial + "|" + pkg).hashCode()) + ".apk");
        try {
            apk.delete();
            AdbHelper.adbCmd(App.mContext, "-s", serial, "pull", remote, apk.getAbsolutePath());
            if (!apk.exists() || apk.length() == 0) return false;
            Bitmap bmp = renderApkIcon(apk.getAbsolutePath());
            if (bmp == null) return false;
            File out = iconFile(serial, pkg);
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Cannot save icon for " + pkg + ": " + e);
            return false;
        } finally {
            apk.delete();
        }
    }

    /** 直接从 APK 文件里读出图标（尽量取高密度版本），渲染成 192×192 的位图。 */
    private Bitmap renderApkIcon(String apkPath) {
        PackageManager pm = context.getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(apkPath, 0);
        if (pi == null || pi.applicationInfo == null) return null;
        ApplicationInfo ai = pi.applicationInfo;
        ai.sourceDir = apkPath;
        ai.publicSourceDir = apkPath;
        Drawable d = null;
        try {
            Resources res = pm.getResourcesForApplication(ai);
            if (ai.icon != 0) {
                d = res.getDrawableForDensity(ai.icon, DisplayMetrics.DENSITY_XXXHIGH, null);
            }
        } catch (Exception ignored) {
            // 退回到下面的默认方式
        }
        if (d == null) d = ai.loadIcon(pm);
        return drawableToIconBitmap(d, 192);
    }

    private Bitmap drawableToIconBitmap(Drawable d, int size) {
        if (d == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && d instanceof AdaptiveIconDrawable) {
            // 自适应图标：把背景层和前景层铺满后取中间可见的那部分，圆角由界面统一裁切
            AdaptiveIconDrawable ad = (AdaptiveIconDrawable) d;
            int full = Math.round(size * 108f / 72f);
            Bitmap big = Bitmap.createBitmap(full, full, Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(big);
            Drawable bg = ad.getBackground();
            Drawable fg = ad.getForeground();
            if (bg != null) {
                bg.setBounds(0, 0, full, full);
                bg.draw(bc);
            }
            if (fg != null) {
                fg.setBounds(0, 0, full, full);
                fg.draw(bc);
            }
            int off = (full - size) / 2;
            return Bitmap.createBitmap(big, off, off, size, size);
        }
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.setBounds(0, 0, size, size);
        d.draw(c);
        return b;
    }
}
