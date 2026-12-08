package com.macwin.app.remote;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 远端设备上的 App 清单（pkg/activity/**本地化 label**）与图标（PNG）。
 *
 * <p>为什么都在服务端取：App 名和图标都是**目标设备** PackageManager 里的资源，宿主机器上根本没有这个包；
 * 服务端以 shell(uid 2000) 身份运行，{@code queryIntentActivities}/{@code getApplicationIcon}
 * 对全量已装 App 可用（与 Qt 版 {@code androdesk/server/Apps.java} 同一思路）。
 *
 * <p><b>标签必须是目标设备的本地化名</b>：宿主只按包名截断会显示 {@code browser/camera/contacts}
 * 这种英文包名段，而用户要的是「浏览器/相机/联系人」（本机开始菜单就是 {@code loadLabel} 的结果）。
 */
final class RemoteApps {

    private static final String TAG = "MacDeskRemote";

    /** 图标边长上限（宿主格子里的图标框约 29dp，96px 足够，再大只是浪费控制面带宽）。 */
    static final int ICON_PX = 96;

    /**
     * PNG 字节上限：控制面是"一行一问一答"，宿主单行读上限 8192 字节（{@code RemoteDeployer.LINE_MAX}），
     * base64 会膨胀 4/3，所以 PNG 必须压在这个数以内才塞得下。
     */
    static final int MAX_PNG_BYTES = 5200;

    /** 单条 App 清单页的默认条数：控制面一行 8192 字节，20 条（pkg+activity+中文 label）够小。 */
    static final int PAGE = 20;
    /** 单页硬上限：一行 8192B（宿主 LINE_MAX），20 条 pkg+activity+中文 label 留足余量。 */
    static final int MAX_PAGE = 20;
    /** 清单硬上限（与宿主侧 {@code DeviceLink} 的 80 保持一致）：再多的启动器入口不是本轮目标。 */
    static final int MAX_APPS = 80;
    /** 记录内字段分隔（\u0001）：中文 label 里可能有空格/全角标点，绝不能拿空格或 | 分隔。 */
    static final char FS = '\u0001';
    /** 记录之间分隔（\u0002）：应答只有一行，记录之间也必须用不会出现在文本里的字符。 */
    static final char RS = '\u0002';

    private RemoteApps() {
    }

    // ------------------------------------------------------------------ App 清单

    /** 清单缓存（同一轮分页 4 次要跑 4 次 queryIntentActivities，没必要）：5s 内复用。 */
    private static List<Entry> cached;
    private static long cachedAt;
    /**
     * 缓存有效期。**从 5s 提到 120s**（2026-11-28 真机实测）：
     * 宿主分页一次要 10~20s（HyperOS 上 queryIntentActivities 很慢），
     * 5s 的缓存等于每页都重查 —— 每次重查要对 80 个 App 重新 resolve + 取 label，CPU/IO 突发，
     * 在"只有 12Mbps 的 USB 1.1 链路"上直接把链路打掉（内核 `USB disconnect`，实测三次都断在
     * 第 3 页 `APPS 40 20`，正好是缓存过期点）。一屏的 App 清单 2 分钟内不该变。
     */
    private static final long CACHE_MS = 120000L;

    /** 一条启动器入口：{@code [pkg, activity, label]}。 */
    static final class Entry {
        final String pkg;
        final String activity;
        final String label;

        Entry(String pkg, String activity, String label) {
            this.pkg = pkg;
            this.activity = activity;
            this.label = label;
        }
    }

    /**
     * 枚举可启动的 App（一个包只留第一个 Launcher Activity），最多 {@link #MAX_APPS} 条。
     *
     * <p>顺序 = PackageManager 的返回顺序，**不在服务端排序**：宿主用与本机开始菜单同一个
     * {@code Collator(Locale.CHINA)} 排序，两边规则才真的一致。
     */
    static synchronized List<Entry> list() {
        long now = System.currentTimeMillis();
        if (cached != null && now - cachedAt < CACHE_MS) return cached;
        List<Entry> out = new ArrayList<>();
        try {
            PackageManager pm = RemoteMain.ctx.getPackageManager();
            Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(probe, 0);
            for (ResolveInfo ri : ris) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                String act = ri.activityInfo.name;
                if (pkg == null || pkg.isEmpty() || act == null || act.isEmpty()) continue;
                boolean dup = false;
                for (Entry e : out) {
                    if (e.pkg.equals(pkg)) {
                        dup = true;
                        break;
                    }
                }
                if (dup) continue;
                out.add(new Entry(pkg, act, label(pm, pkg)));
                if (out.size() >= MAX_APPS) break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "apps ok=0 err=" + t.getClass().getSimpleName()
                    + ":" + RemoteMain.oneLine(t.getMessage()));
        }
        cached = out;
        cachedAt = now;
        return out;
    }

    /**
     * 本地化应用名。回退顺序（任务要求）：{@code getApplicationLabel} → 包名最后一段 → 完整包名。
     *
     * <p>{@code getApplicationInfo(pkg, 0)} 在 shell 身份下对第三方 App 也能拿到；
     * 中文名来自目标设备的当前 locale（真机 zh-CN 会给「浏览器/相机/联系人」，模拟器 en-US 给英文名）。
     */
    static String label(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            if (cs != null && cs.length() > 0) return clean(cs.toString());
        } catch (Throwable t) {
            Log.w(TAG, "label ok=0 pkg=" + pkg + " err=" + t.getClass().getSimpleName());
        }
        int dot = pkg.lastIndexOf('.');
        if (dot >= 0 && dot < pkg.length() - 1) return clean(pkg.substring(dot + 1));
        return clean(pkg);
    }

    /** 把可能撞协议的字符（分隔符/换行）换成空格：label 是自由文本，协议不能被它撑破。 */
    private static String clean(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(c == FS || c == RS || c == '\n' || c == '\r' ? ' ' : c);
        }
        return sb.toString().trim();
    }

    /**
     * 把清单的一页编码成 {@code APPS} 的应答体（不含 {@code OK apps} 前缀）。
     *
     * <pre>
     *   &lt;total&gt; &lt;nextOffset|-1&gt; [&lt;pkg&gt;\u0001&lt;activity&gt;\u0001&lt;label&gt;(\u0002…)]
     * </pre>
     *
     * @param offset 起始下标（&lt;0 或 ≥ total 时返回空页）
     * @param limit  本页条数（夹到 1..{@link #MAX_APPS}）
     */
    static String page(List<Entry> all, int offset, int limit) {
        int from = Math.max(0, offset);
        int n = Math.max(1, Math.min(MAX_PAGE, limit));
        int to = Math.min(all.size(), from + n);
        StringBuilder recs = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (recs.length() > 0) recs.append(RS);
            Entry e = all.get(i);
            recs.append(e.pkg).append(FS).append(e.activity).append(FS).append(e.label);
        }
        String body = all.size() + " " + (to >= all.size() ? -1 : to);
        return recs.length() == 0 ? body : body + " " + recs;
    }

    /** 一页的字节数（服务端自检日志用：超过 8000 就说明分页参数不对）。 */
    static int pageBytes(String page) {
        return page == null ? 0 : page.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    // ------------------------------------------------------------------ 图标

    /**
     * 取图标并编码成 PNG。
     *
     * <p>先按 {@link #ICON_PX} 编；超过 {@link #MAX_PNG_BYTES} 就退一半尺寸再试一次；
     * 还超就返回 null —— <b>不分块</b>：分块要另立协议（一次命令对应一行应答是这条流的铁律），
     * 而宿主拿不到图标时本来就会画"首字 + 稳定色块"，少一个真图标不应该换来协议复杂度。
     */
    static byte[] iconPng(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        try {
            PackageManager pm = RemoteMain.ctx.getPackageManager();
            Drawable d = pm.getApplicationIcon(pkg);
            for (int px : new int[]{ICON_PX, ICON_PX / 2}) {
                byte[] png = encode(d, px);
                if (png.length <= MAX_PNG_BYTES) return png;
                Log.w(TAG, "icon too_big pkg=" + pkg + " px=" + px + " bytes=" + png.length
                        + " max=" + MAX_PNG_BYTES);
            }
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "icon ok=0 pkg=" + pkg + " err=" + t.getClass().getSimpleName()
                    + ":" + RemoteMain.oneLine(t.getMessage()));
            return null;
        }
    }

    /** 画到 px×px 的位图上再压 PNG（Drawable 自带尺寸/自适应图标都能这么统一处理）。 */
    private static byte[] encode(Drawable d, int px) {
        Bitmap bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, px, px);
        d.draw(c);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        bmp.recycle();
        return bos.toByteArray();
    }
}
