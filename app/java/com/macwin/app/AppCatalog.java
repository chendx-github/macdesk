package com.macwin.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 开始菜单里的应用清单：本机所有可启动 App（图标已渲染成 Bitmap）+ 两个内置窗口。 */
final class AppCatalog {

    static final class App {
        final String label;
        final String pkg;
        final String activity;
        final Bitmap icon;
        final boolean builtin;
        final int kind;      // 仅内置项用：MacWindow.KIND_VIDEO / KIND_GENERIC
        final int accent;
        /**
         * 应用所在的 Android 用户 id。**应用分身**（ColorOS/HyperOS 的「多开」）不在 user 0，
         * 而是在一个独立用户（本机是 999 MultiApp）里，包名完全相同。
         */
        final int userId;

        App(String label, String pkg, String activity, Bitmap icon,
            boolean builtin, int kind, int accent) {
            this(label, pkg, activity, icon, builtin, kind, accent, 0);
        }

        App(String label, String pkg, String activity, Bitmap icon,
            boolean builtin, int kind, int accent, int userId) {
            this.label = label;
            this.pkg = pkg;
            this.activity = activity;
            this.icon = icon;
            this.builtin = builtin;
            this.kind = kind;
            this.accent = accent;
            this.userId = userId;
        }

        /** 分身标记：同一包名在不同用户下要能区分。 */
        boolean isClone() {
            return userId != 0;
        }

        String key() {
            return builtin ? ("builtin:" + label)
                    : (pkg + (userId == 0 ? "" : "@" + userId) + "/" + activity);
        }
    }

    /**
     * 「截图」内置项的包名（它不是窗口，而是一个**动作**：点了就调宿主的 ScreenshotTool）。
     * 用 builtin: 前缀是为了复用桌面图标的既有语义（可拖到桌面、按 pkg 持久化）。
     */
    static final String PKG_SCREENSHOT = "builtin:screenshot";

    /**
     * 「键盘」内置项的包名：同样是**动作**（点了就开关宿主的 VirtualKeyboard 自绘面板）。
     * 以前虚拟键盘只能用 adb 广播打开，手指点不到；做成内置项就能从开始菜单/桌面图标打开。
     */
    static final String PKG_VK = "builtin:vk";

    private static List<App> cached;

    static List<App> get(Context context) {
        if (cached != null) return cached;
        List<App> out = new ArrayList<>();
        // 内置项（按用户要求：删掉原来的「视频测试」「系统信息」，换成「截图」）
        // 截图是**动作**不是窗口：KIND_ACTION 只用于区分，不会真的建窗口。
        out.add(new App("截图", PKG_SCREENSHOT, null, null, true, MacWindow.KIND_ACTION, 0xFF34C759));
        // 键盘也是动作：不建窗口，直接 toggle 虚拟键盘面板（图标底色沿用 pkg 前缀的默认蓝）
        out.add(new App("键盘", PKG_VK, null, null, true, MacWindow.KIND_ACTION, 0xFF0A84FF));

        PackageManager pm = context.getPackageManager();
        Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris;
        try {
            ris = pm.queryIntentActivities(probe, 0);
        } catch (Throwable t) {
            ris = new ArrayList<>();
        }
        List<App> third = new ArrayList<>();
        for (ResolveInfo ri : ris) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(context.getPackageName())) continue;   // 跳过自己
            if (ri.activityInfo.name == null) continue;
            CharSequence labelCs = ri.loadLabel(pm);
            String label = labelCs == null ? pkg : labelCs.toString().trim();
            if (label.isEmpty()) label = pkg;
            Bitmap icon = renderIcon(ri.loadIcon(pm), 96);
            third.add(new App(label, pkg, ri.activityInfo.name, icon, false,
                    MacWindow.KIND_GUEST, 0xFF2E9BF0));
        }
        final Collator coll = Collator.getInstance(java.util.Locale.CHINA);
        Collections.sort(third, new Comparator<App>() {
            @Override
            public int compare(App a, App b) {
                return coll.compare(a.label, b.label);
            }
        });
        out.addAll(third);
        cached = out;
        return cached;
    }

    /** 加载所有已安装应用（不缓存，用于刷新）。 */
    static void invalidate() {
        cached = null;
    }

    /**
     * 扫描**其他 Android 用户**里的可启动 App（应用分身）。
     *
     * <p>为什么必须单独扫：`PackageManager.queryIntentActivities` 只查当前用户（user 0），而
     * ColorOS/HyperOS 的「应用分身」是把同一个包安装在一个独立用户里（本机实测 user 999
     * "MultiApp"，里面有 com.tencent.mm 的副本）。所以微信分身在新菜单里根本看不到。
     *
     * <p>手段走 shell（Shizuku，uid 2000 有 INTERACT_ACROSS_USERS_FULL）：
     * <pre>
     *   pm list users
     *   cmd package query-activities --brief --user 999 -a MAIN -c LAUNCHER
     * </pre>
     * 图标/名字复用 user 0 里同包的（分身就是同一个 App），只给名字加「（分身）」后缀；
     * user 0 没有的包就退回包名 + 占位图标。
     *
     * <p>整个过程在后台线程跑（两次 shell 往返 ≈ 200~400ms），完成后回调（主线程）。
     */
    static void scanOtherUsers(Context context, Runnable onDone) {
        final Context app = context.getApplicationContext();
        Thread th = new Thread(() -> {
            try {
                int self = 0;
                String usersOut = sh("pm list users");
                java.util.List<Integer> ids = new java.util.ArrayList<>();
                if (usersOut != null) {
                    for (String line : usersOut.split("\n")) {
                        int u = line.indexOf("UserInfo{");
                        if (u < 0) continue;
                        int c = line.indexOf(':', u);
                        if (c < 0) continue;
                        try {
                            int id = Integer.parseInt(line.substring(u + 9, c).trim());
                            if (id != self) ids.add(id);
                        } catch (Throwable ignore) {
                        }
                    }
                }
                if (ids.isEmpty()) {
                    android.util.Log.i("MacDesk", "分身扫描：只有当前用户，跳过");
                    return;
                }
                // ★ 复制一份再改：绝不能在**缓存的那个 List** 上原地追加 —— 开始菜单/拼音预热
                //   在别的线程同时读它，原地改会 ConcurrentModificationException（实测崩溃）。
                List<App> base = new ArrayList<>(get(app));
                boolean added = false;
                for (int uid : ids) {
                    String out = sh("cmd package query-activities --brief --user " + uid
                            + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER");
                    if (out == null) continue;
                    for (String line : out.split("\n")) {
                        String t = line.trim();
                        int slash = t.indexOf('/');
                        if (slash <= 0 || t.contains(" ")) continue;
                        String pkg = t.substring(0, slash);
                        String act = t.substring(slash + 1);
                        if (!act.startsWith(".") && !act.startsWith(pkg)) continue;
                        if (existsIn(base, pkg, act, uid)) continue;
                        String label = null;
                        Bitmap icon = null;
                        for (App a : base) {
                            if (!a.builtin && pkg.equals(a.pkg) && a.userId == 0) {
                                label = a.label;
                                icon = a.icon;
                                break;
                            }
                        }
                        String lbl = (label == null ? pkg : label + "（分身）");
                        base.add(new App(lbl, pkg, act, icon, false,
                                MacWindow.KIND_GUEST, 0xFF2E9BF0, uid));
                        added = true;
                        android.util.Log.i("MacDesk", "分身 App: " + pkg + "/" + act
                                + " user=" + uid + " label=" + lbl);
                    }
                }
                if (added) {
                    // 交给下面统一排序后再**整体替换**缓存
                    // 分身按名字重新排序（保持与普通 App 一致的字母序）
                    final Collator coll = Collator.getInstance(java.util.Locale.CHINA);
                    java.util.List<App> builtins = new java.util.ArrayList<>();
                    java.util.List<App> rest = new java.util.ArrayList<>();
                    for (App a : base) {
                        if (a.builtin) builtins.add(a); else rest.add(a);
                    }
                    Collections.sort(rest, (a, b) -> coll.compare(a.label, b.label));
                    base.clear();
                    base.addAll(builtins);
                    base.addAll(rest);
                }
                cached = base;      // 原子替换（旧快照仍被老引用持有，不会被改）
                android.util.Log.i("MacDesk", "分身扫描完成 users=" + ids + " added=" + added
                        + " n=" + base.size());
            } catch (Throwable e) {
                android.util.Log.w("MacDesk", "分身扫描失败", e);
            } finally {
                if (onDone != null) new android.os.Handler(android.os.Looper.getMainLooper())
                        .post(onDone);
            }
        }, "app-clone-scan");
        th.setDaemon(true);
        th.start();
    }

    private static boolean existsIn(List<App> list, String pkg, String act, int userId) {
        for (App a : list) {
            if (!a.builtin && userId == a.userId && pkg.equals(a.pkg)
                    && act.equals(a.activity)) return true;
        }
        return false;
    }

    /** shell 身份执行（无 Shizuku 则返回 null）。 */
    private static String sh(String cmd) {
        try {
            if (!ShizukuBridge.isReady()) return null;
            return ShizukuBridge.run(cmd);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap renderIcon(Drawable d, int size) {
        if (d == null) return null;
        try {
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(c);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }
}
