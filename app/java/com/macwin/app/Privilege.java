package com.macwin.app;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 权限能力探测 + 特权操作兜底。
 *
 * Android 的硬性限制：把**第三方 App** 启动到自己的 VirtualDisplay 上、以及向虚拟显示注入触摸，
 * 都需要 signature 级权限（INTERNAL_SYSTEM_WINDOW / INJECT_EVENTS / ACTIVITY_EMBEDDING）。
 * 普通应用拿不到，只能：
 *   1) 装成 priv-app（/system/priv-app，需要 root + 可写 system），或
 *   2) 通过 su 执行 `am start --display N` / `input -d N tap x y`（需要 root）。
 * 这里统一做能力探测，拿不到就退化为"仅承载自己的 guest 内容"。
 */
final class Privilege {

    private static final String TAG = "MacDesk";

    private static Boolean root;
    private static String suPath = "su";

    private Privilege() {
    }

    /** 是否持有 INTERNAL_SYSTEM_WINDOW（能把别的 App 启动到自己的虚拟屏）。 */
    static boolean hasInternalSystemWindow(android.content.Context ctx) {
        try {
            return ctx.checkSelfPermission("android.permission.INTERNAL_SYSTEM_WINDOW")
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 是否有 root（能执行 su -c）。 */
    static synchronized boolean hasRoot() {
        if (root != null) return root;
        root = false;
        for (String s : new String[]{"su", "/system/bin/su", "/system/xbin/su", "/sbin/su"}) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{s, "-c", "id"});
                String out = read(p);
                if (p.waitFor() == 0 && out.contains("uid=0")) {
                    root = true;
                    suPath = s;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        Log.i(TAG, "root=" + root + " su=" + suPath);
        return root;
    }

    private static String read(Process p) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /** 以 root 执行一条 shell 命令，返回输出（失败返回 null）。 */
    static String sh(String cmd) {
        if (!hasRoot()) return null;
        try {
            Process p = Runtime.getRuntime().exec(new String[]{suPath, "-c", cmd});
            String out = read(p);
            int rc = p.waitFor();
            Log.i(TAG, "sh(" + rc + "): " + cmd + " -> " + out.trim());
            return rc == 0 ? out : null;
        } catch (Throwable t) {
            Log.w(TAG, "sh 失败: " + cmd, t);
            return null;
        }
    }

    /** 用 root 把某个 App 启动到指定 display 上。 */
    static boolean launchOnDisplayRoot(int displayId, String pkg) {
        String out = sh("am start --display " + displayId + " --activity-single-top -n "
                + pkg + "/" + resolveLauncherActivity(pkg));
        return out != null;
    }

    static String resolveLauncherActivity(String pkg) {
        // am 也接受 package 形式；这里尽量给出 <pkg>/.<Activity>
        try {
            android.content.pm.PackageManager pm =
                    MainActivity.appContext.getPackageManager();
            android.content.Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i != null && i.getComponent() != null) {
                return i.getComponent().getClassName();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 向指定 display 注入一次点击（root 兜底，普通应用无 INJECT_EVENTS 权限）。 */
    static boolean tapOnDisplayRoot(int displayId, float x, float y) {
        return sh("input -d " + displayId + " tap " + Math.round(x) + " " + Math.round(y)) != null;
    }
}
