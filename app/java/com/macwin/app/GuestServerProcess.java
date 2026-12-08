package com.macwin.app;

import android.content.Context;
import android.net.LocalSocket;
import android.util.Log;

/** 负责把 shell 侧的可信屏服务拉起并保活（用 Shizuku 的 shell 身份跑 app_process）。 */
final class GuestServerProcess {

    private static final String TAG = "MacDesk";
    static final int PORT = 27901;
    private static String token = "";

    static synchronized String token() {
        if (token.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            java.util.Random r = new java.util.Random();
            for (int i = 0; i < 24; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
            token = sb.toString();
        }
        return token;
    }

    private static volatile Boolean available;
    private static long lastAttempt;

    /** 应用启动时在后台拉起服务（不要在主线程等）。 */
    static void boot(final Context context) {
        // 允许重试（Shizuku 掉线又被唤醒时），但 5s 内不重复尝试
        if (isAvailable()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastAttempt < 5000L) return;
        lastAttempt = now;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                ensureRunning(context);
            }
        }, "guest-server-boot");
        t.setDaemon(true);
        t.start();
    }

    /** 不阻塞：只返回已知状态。 */
    static boolean isAvailable() {
        return Boolean.TRUE.equals(available);
    }

    /** 能连上就说明服务在跑；否则尝试拉起一次。 */
    /** 记住 context，供监视器连接失败时重启服务用 */
    private static Context appCtx;

    static boolean ensureRunning(Context context) {
        appCtx = context.getApplicationContext();
        if (available != null && available) return true;
        if (probe()) {
            available = true;
            ensureSpy();
            return true;
        }
        if (!ShizukuBridge.isReady()) {
            Log.w(TAG, "Shizuku 未就绪，无法启动 shell 侧可信屏服务");
            available = false;
            return false;
        }
        // 先清掉可能的僵死实例（listen socket 被占但不再 accept，会导致探测一直失败）
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                ShizukuBridge.run("kill -9 $(pidof macdesk-server) 2>/dev/null; true");
            }
        });
        final String apk = context.getPackageCodePath();
        final String cmd = "nohup sh -c 'CLASSPATH=" + apk
                + " app_process /system/bin --nice-name=macdesk-server "
                + "com.macwin.app.server.GuestServer --token " + token() + "' >/dev/null 2>&1 &";
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                String out = ShizukuBridge.run(cmd);
                Log.i(TAG, "拉起 shell 侧服务: " + (out == null ? "已提交" : out.trim()));
            }
        });
        for (int i = 0; i < 20; i++) {          // 最多等 4s
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ignore) {
            }
            if (probe()) {
                available = true;
                Log.i(TAG, "shell 侧可信屏服务已就绪 (" + (i * 200) + "ms)");
                ensureSpy();
                return true;
            }
        }
        Log.w(TAG, "探测 4s 未成功（server 进程=" + serverAlive() + "）");
        available = false;
        Log.w(TAG, "shell 侧服务没起来，退回应用内虚拟屏");
        return false;
    }

    private static boolean serverAlive() {
        try {
            String out = ShizukuBridge.run("pidof macdesk-server");
            return out != null && !out.trim().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 常驻控制连接：订阅 shell 侧的输入监视器（SPY）。
     *
     * 为什么单独一条连接：监视事件是**整屏**的，与"某个窗口对应某个虚拟屏"无关；
     * 而且桌面刚起来、一个窗口都没开的时候，正是最需要任务栏能响应的时候。
     * 所以不能挂在 GuestMirror（每窗口一条）上。
     */
    /** 触摸注入模式（异步直通/同步等待），发给 shell 服务端 */
    static volatile boolean touchAsync = true;

    private static volatile boolean spyConnected;

    static void ensureSpy() {
        if (spyConnected) return;
        spyConnected = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.net.Socket s = null;
                try {
                    s = new java.net.Socket();
                    s.connect(new java.net.InetSocketAddress("127.0.0.1", PORT), 1200);
                    s.setTcpNoDelay(true);
                    java.io.OutputStream o = s.getOutputStream();
                    o.write(("TOKEN " + token() + "\n").getBytes("UTF-8"));
                    o.write(("ASYNC " + (touchAsync ? 1 : 0) + "\n").getBytes("UTF-8"));
                    o.write("SPY\n".getBytes("UTF-8"));
                    o.flush();
                    android.util.Log.i(TAG, "输入监视器控制连接已建立");
                    java.io.BufferedReader r = new java.io.BufferedReader(
                            new java.io.InputStreamReader(s.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (!line.startsWith("SPYEV ")) continue;
                        String[] f = line.split(" ");
                        if (f.length < 6) continue;
                        try {
                            GuestMirror.dispatchSpy(Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                                    Integer.parseInt(f[3]), Integer.parseInt(f[4]),
                                    Integer.parseInt(f[5]));
                        } catch (Throwable ignore) {
                        }
                    }
                } catch (Throwable t2) {
                    android.util.Log.w(TAG, "监视器控制连接失败: " + t2);
                } finally {
                    spyConnected = false;
                    if (s != null) {
                        try {
                            s.close();
                        } catch (Throwable ignore) {
                        }
                    }
                    // 连接失败通常意味着 shell 服务没了：把它重新拉起来，2s 后重连
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException ignore) {
                        return;
                    }
                    Context c = appCtx;
                    if (c != null) {
                        available = null;         // 状态未知，让 ensureRunning 重新探测/重启
                        ensureRunning(c);
                    }
                    ensureSpy();
                }
            }
        }, "macdesk-spy-ctl");
        t.setDaemon(true);
        t.start();
    }

    private static boolean probe() {
        try {
            java.net.Socket s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", PORT), 400);
            java.io.OutputStream out = s.getOutputStream();
            out.write(("TOKEN " + token() + "\n").getBytes("UTF-8"));
            out.flush();
            java.io.InputStream in = s.getInputStream();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(in, "UTF-8"));
            // 服务端会先回一行状态，能读到就算通
            String line = r.readLine();
            s.close();
            if (line == null) android.util.Log.w(TAG, "probe: 令牌被拒（服务端 token 不一致）");
            return line != null;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "probe 失败: " + t);
            return false;
        }
    }
}
