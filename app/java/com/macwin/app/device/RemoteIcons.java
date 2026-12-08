package com.macwin.app.device;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * 远端 App 图标的宿主编缓存：内存 + 磁盘（{@code files/remote_icons/<sha1(pkg)>.png}）。
 *
 * <p>为什么需要它：图标走 {@code DeviceLink} 的控制面逐个拉（真机 80 个 App，一轮 2~5 秒），
 * 拉到的图标必须能立刻画、下次打开列表不用再拉。**拿不到图标不是错误** ——
 * 调用方（{@code Taskbar}）会退化画"首字 + 按包名生成的稳定色块"，所以这里的 API 全部不抛异常。
 *
 * <p>线程约定：{@code get(pkg)} 只读内存（UI 绘制线程每帧都调，绝不能碰磁盘）；
 * {@code load}/{@code put} 只允许在 {@code DeviceRegistry} 的 device-io 线程上调用。
 */
public final class RemoteIcons {

    private static final String TAG = "MacDesk";
    /** 磁盘目录名（测试/清理时直接看 {@code files/remote_icons}）。 */
    static final String DIR = "remote_icons";

    /** 内存缓存。只在 {@link #mem} 的锁里读写（UI 线程每帧读、device-io 线程写）。 */
    private static final Map<String, Bitmap> mem = new HashMap<>();
    /** 磁盘目录（init 时定一次，之后只读）。 */
    private static volatile File dir;

    private RemoteIcons() {
    }

    /** 绑定 app 私有目录（{@code DeviceRegistry} 构造时调一次；没绑定就只走内存缓存）。 */
    public static synchronized void init(Context ctx) {
        if (dir != null || ctx == null) return;
        File d = new File(ctx.getApplicationContext().getFilesDir(), DIR);
        if (!d.isDirectory() && !d.mkdirs()) {
            Log.w(TAG, "rdevice: icons 磁盘缓存目录建不了 path=" + d);
            return;
        }
        dir = d;
        Log.i(TAG, "rdevice: icons cache dir=" + d.getAbsolutePath());
    }

    /** 内存里已有的图标（UI 线程安全；没有返回 null = 画色块）。 */
    public static Bitmap get(String pkg) {
        if (pkg == null) return null;
        synchronized (mem) {
            return mem.get(pkg);
        }
    }

    /**
     * 内存没有就读磁盘并放进内存（device-io 线程）。
     *
     * @return 图标；磁盘也没有返回 null
     */
    static Bitmap load(Context ctx, String pkg) {
        if (pkg == null) return null;
        Bitmap hit = get(pkg);
        if (hit != null) return hit;
        File f = fileOf(ctx, pkg);
        if (f == null || !f.isFile()) return null;
        // 解码放在锁外：UI 绘制线程的 get() 不该被这里的 IO/解码挡住（文件很小，但一帧也经不起十几次）
        Bitmap decoded = BitmapFactory.decodeFile(f.getAbsolutePath());
        if (decoded == null) {
            // 坏文件（半截写入/版本不符）直接删掉：留着会让这个包永远"缓存命中"却没有图标
            Log.w(TAG, "rdevice: icon 缓存文件解不开，删掉 pkg=" + pkg + " path=" + f);
            f.delete();
            return null;
        }
        synchronized (mem) {
            mem.put(pkg, decoded);
        }
        return decoded;
    }

    /** 写入内存 + 磁盘（device-io 线程）。 */
    static void put(Context ctx, String pkg, Bitmap bmp) {
        if (pkg == null || bmp == null) return;
        synchronized (mem) {
            mem.put(pkg, bmp);
        }
        File f = fileOf(ctx, pkg);
        if (f == null) return;
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (Throwable t) {
            Log.w(TAG, "rdevice: icon 落盘失败 pkg=" + pkg + " err=" + t.getClass().getSimpleName());
            tmp.delete();
            return;
        }
        // 原子替换：解码端只可能看到完整文件，不会撞见半截 PNG
        if (!tmp.renameTo(f)) {
            tmp.delete();
            Log.w(TAG, "rdevice: icon 落盘 rename 失败 pkg=" + pkg + " path=" + f);
        }
    }

    /** 磁盘缓存文件数（日志/验收用）。 */
    static int diskCount(Context ctx) {
        File d = dirOf(ctx);
        if (d == null || !d.isDirectory()) return 0;
        File[] fs = d.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) if (f.getName().endsWith(".png")) n++;
        return n;
    }

    /**
     * 找不到真图标时的格底色：按包名算一个**稳定**色相（同一包名每次/每台机器都一样）。
     */
    public static int accent(String pkg) {
        int h = pkg == null ? 0 : pkg.hashCode();
        float hue = Math.abs(h % 360);
        return Color.HSVToColor(new float[]{hue, 0.55f, 0.80f});
    }

    private static File dirOf(Context ctx) {
        if (dir != null) return dir;
        File d = new File(ctx.getApplicationContext().getFilesDir(), DIR);
        return d.isDirectory() ? d : null;
    }

    private static File fileOf(Context ctx, String pkg) {
        File d = dirOf(ctx);
        return d == null ? null : new File(d, sha1(pkg) + ".png");
    }

    /** 文件名用 SHA-1 而不是 hashCode：避免两个不同包名撞同一个缓存文件（会画出别人的图标）。 */
    private static String sha1(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xf, 16))
                    .append(Character.forDigit(b & 0xf, 16));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
