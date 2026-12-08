package com.macwin.app;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

import rikka.shizuku.Shizuku;

/**
 * Shizuku 桥：拿到 **shell (uid 2000)** 身份执行命令。
 *
 * 为什么这样就够：`com.android.shell` 在系统里持有
 *   android.permission.ADD_TRUSTED_DISPLAY : granted=true
 *   android.permission.INTERNAL_SYSTEM_WINDOW : granted=true
 * 所以用 shell 身份执行
 *   am start --display &lt;id&gt; -n pkg/.Activity      → 把任意 App 启动到我们的虚拟屏
 *   input -d &lt;id&gt; tap/swipe x y ...               → 把触摸打进虚拟屏
 * 就能在没有 root、没有平台签名的正式版系统上实现"虚拟屏托管本机 App"。
 *
 * 权限由用户在 Shizuku App 里一次性授权（弹窗）。
 */
final class ShizukuBridge {

    private static final String TAG = "MacDesk";
    static final int REQ_PERMISSION = 4242;

    private static boolean inited;
    private static volatile boolean binderAlive;
    private static Runnable onStateChanged;

    private ShizukuBridge() {
    }

    static void init(Context context, Runnable stateListener) {
        onStateChanged = stateListener;
        if (inited) return;
        try {
            // 需要 API 11+（Android 11+ 的 Shizuku）
            Shizuku.addBinderReceivedListenerSticky(() -> {
                binderAlive = true;
                Log.i(TAG, "Shizuku binder 已连接，已授权=" + hasPermission());
                notifyState();
            });
            Shizuku.addBinderDeadListener(() -> {
                binderAlive = false;
                Log.i(TAG, "Shizuku binder 断开");
                notifyState();
            });
            inited = true;
            binderAlive = Shizuku.pingBinder();
            Log.i(TAG, "Shizuku init: alive=" + binderAlive + " perm=" + hasPermission()
                    + " uid=" + safeUid());
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku 不可用: " + t);
            inited = false;
        }
    }

    /** 所有 shell 命令都必须在这个线程上跑：绝不能阻塞 UI 线程（会 ANR）。 */
    private static final java.util.concurrent.ExecutorService EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "macdesk-sh");
                t.setDaemon(true);
                return t;
            });

    static void exec(Runnable r) {
        EXEC.execute(r);
    }

    private static void notifyState() {
        Runnable r = onStateChanged;
        if (r != null) r.run();
    }

    private static int safeUid() {
        try {
            return Shizuku.getUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** binder 在且已授权，才算可用。 */
    static boolean isReady() {
        try {
            return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == 0; // 0 = PERMISSION_GRANTED
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean hasBinder() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean hasPermission() {
        try {
            return Shizuku.checkSelfPermission() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 弹 Shizuku 授权框（用户点一次"允许"）。 */
    static void requestPermission() {
        try {
            Shizuku.requestPermission(REQ_PERMISSION);
        } catch (Throwable t) {
            Log.w(TAG, "requestPermission 失败（Shizuku 没启动？）: " + t);
        }
    }

    private static volatile String cachedStatus = "Shizuku ?";
    private static volatile long statusAt;

    /** 状态短标签（1s 缓存；onDraw 每帧调用不能碰 binder）。 */
    static String status() {
        long now = System.currentTimeMillis();
        if (now - statusAt > 1000L) {
            statusAt = now;
            cachedStatus = !hasBinder() ? "Shizuku ✗"
                    : (hasPermission() ? "Shizuku ✓" : "Shizuku 待授权");
        }
        return cachedStatus;
    }

    /** 以 shell 身份执行命令，返回 stdout（失败 null）。 */
    static String run(String cmd) {
        try {
            if (!isReady()) {
                Log.w(TAG, "Shizuku 未就绪，跳过: " + cmd);
                return null;
            }
            // Shizuku.newProcess 在 api 13.1.5 里是 private static，用反射调用
            java.lang.reflect.Method m = Shizuku.class.getDeclaredMethod("newProcess",
                    String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null,
                    new String[]{"/system/bin/sh", "-c", cmd + " 2>&1"}, null, null);
            if (p == null) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            int rc = p.waitFor();
            String shown = sb.toString().trim();
            if (shown.length() > 240) shown = shown.substring(0, 240) + "…";
            Log.i(TAG, "shizuku(" + rc + ") " + cmd + " -> " + shown);
            return rc == 0 ? sb.toString() : null;
        } catch (Throwable t) {
            Log.w(TAG, "shizuku 执行失败: " + cmd, t);
            return null;
        }
    }
}
