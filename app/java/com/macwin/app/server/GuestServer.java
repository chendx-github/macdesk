package com.macwin.app.server;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * 以 **shell 身份**运行的常驻服务（由 Shizuku 用 app_process 拉起）。
 *
 * 为什么必须有个 shell 侧的服务：
 *   Android 12+ 规定，非 **TRUSTED** 的虚拟屏不能承载别的 App 的 Activity —— 它们一旦
 *   内部 startActivity（NEW_TASK）就会被系统迁回主屏。而 TRUSTED 需要 ADD_TRUSTED_DISPLAY
 *   （signature|role），普通 App 在零售机上永远拿不到，**shell(uid 2000) 有**。
 *   所以真正"造屏 + 塞 App + 注入输入"的工作交给这里，App 只负责收帧、画窗口。
 *
 * 通信：本地抽象 socket，命令是文本行，画面是 JPEG 帧。
 *   OPEN  &lt;id&gt; &lt;w&gt; &lt;h&gt; &lt;dpi&gt; &lt;pkg&gt; &lt;activity&gt;
 *   LAUNCH/CLOSE/STOP/TAP/SWIPE/KEY &lt;id&gt; ...
 * 服务端 → 客户端： 'F' &lt;int id&gt; &lt;int len&gt; &lt;jpeg bytes&gt;
 */
public final class GuestServer {

    private static final String TAG = "MacDeskSrv";
    /** 所有 shell 命令单线程串行执行：多个 input 进程并发会互相打断触摸序列 */
    private static final java.util.concurrent.ExecutorService SHELL =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    public static final int PORT = 27901;
    private static String token = "";

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignore) {
        }
        Log.i(TAG, "GuestServer 启动 uid=" + android.os.Process.myUid());
        Context ctx = systemContext();
        if (ctx == null) {
            Log.e(TAG, "拿不到 system context，退出");
            return;
        }
        // createVirtualDisplay 会校验 "调用方包名 ↔ uid"：system context 的包名是 android，
        // 而我们的 uid 是 shell(2000) → 必须换成 com.android.shell 这个包的 context。
        Context shellCtx = ctx;
        try {
            shellCtx = ctx.createPackageContext("com.android.shell",
                    Context.CONTEXT_IGNORE_SECURITY | Context.CONTEXT_INCLUDE_CODE);
            Log.i(TAG, "使用 shell context: " + shellCtx.getPackageName());
        } catch (Throwable t) {
            Log.w(TAG, "shell context 拿不到，继续用 system context", t);
        }
        DisplayManager dm = (DisplayManager) shellCtx.getSystemService(Context.DISPLAY_SERVICE);
        HandlerThread capThread = new HandlerThread("cap");
        capThread.start();
        if (args != null && args.length > 0 && "--selftest".equals(args[0])) {
            selftest(dm, new Handler(capThread.getLooper()));
            return;
        }
        for (int i = 0; i < (args == null ? 0 : args.length) - 1; i++) {
            if ("--token".equals(args[i])) token = args[i + 1];
        }
        try {
            java.net.ServerSocket server = new java.net.ServerSocket();
            server.setReuseAddress(true);
            server.bind(new java.net.InetSocketAddress(
                    java.net.InetAddress.getByName("127.0.0.1"), PORT), 4);
            Log.i(TAG, "监听 127.0.0.1:" + PORT + " token=" + (token.isEmpty() ? "无" : "有"));
            while (true) {
                java.net.Socket c = server.accept();
                new Session(c, dm, new Handler(capThread.getLooper())).start();
            }
        } catch (Throwable t) {
            Log.e(TAG, "服务异常", t);
            System.exit(1);
        }
    }

    /** 自检：建一块可信屏 → 启动 Settings → 抓 30 帧看是否正常 */
    private static void selftest(DisplayManager dm, Handler cap) {
        try {
            final int[] count = {0};
            final ImageReader reader = ImageReader.newInstance(720, 1280, PixelFormat.RGBA_8888, 3);
            final int FLAG_TRUSTED = 1 << 10;
            VirtualDisplay vd = dm.createVirtualDisplay("MacDeskSelfTest", 720, 1280, 120,
                    reader.getSurface(),
                    FLAG_TRUSTED | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC, null, null);
            final int did = vd.getDisplay().getDisplayId();
            Log.i(TAG, "selftest 可信屏 display=" + did);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader r) {
                    android.media.Image img = r.acquireLatestImage();
                    if (img != null) {
                        count[0]++;
                        if (count[0] <= 3 || count[0] % 20 == 0) {
                            Log.i(TAG, "selftest 帧 #" + count[0] + " " + img.getWidth() + "x" + img.getHeight());
                        }
                        img.close();
                    }
                }
            }, cap);
            sh2("am start -W --display " + did + " -n com.android.settings/.Settings");
            Thread.sleep(3000);
            Log.i(TAG, "selftest 步骤1 Settings 首页 → " + where("com.android.settings"));
            // 点两下进子页面（网络和互联网 / 已连接设备），看子页会不会被迁回主屏
            sh2("input -d " + did + " tap 360 400");
            Thread.sleep(2500);
            Log.i(TAG, "selftest 步骤2 点子页 → " + where("com.android.settings"));
            sh2("input -d " + did + " tap 360 300");
            Thread.sleep(2500);
            Log.i(TAG, "selftest 步骤3 再点深一层 → " + where("com.android.settings"));
            // 决定性验证：浏览器启动时会 SplashActivity → BrowserActivity 新建 task
            sh2("am force-stop com.android.browser");
            sh2("am start -W --display " + did
                    + " -n com.android.browser/com.android.browser.launch.SplashActivity");
            Thread.sleep(4000);
            Log.i(TAG, "selftest 浏览器(内部会新建 task) → " + where("com.android.browser"));
            sh2("input -d " + did + " tap 360 200");
            Thread.sleep(2500);
            Log.i(TAG, "selftest 浏览器点子页 → " + where("com.android.browser"));
            Log.i(TAG, "selftest 结束，共 " + count[0] + " 帧");
            try {
                vd.release();
                reader.close();
            } catch (Throwable ignore) {
            }
            System.exit(0);      // 必须显式退出：cap 线程是非 daemon，否则进程残留并占着 display
        } catch (Throwable t) {
            Log.e(TAG, "selftest 失败", t);
        }
    }

    private static void sh2(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            p.waitFor();
        } catch (Throwable ignore) {
        }
    }

    /** 查某个包的 top activity 落在哪块 display（-1 = 找不到）。 */
    private static String where(String pkg) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                    "dumpsys activity activities"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            int cur = -1;
            String line;
            String needle = pkg + "/";
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.startsWith("Display #")) {
                    int i = "Display #".length(), j = i;
                    while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                    try {
                        cur = Integer.parseInt(t.substring(i, j));
                    } catch (Throwable ignore) {
                        cur = -1;
                    }
                    continue;
                }
                if (t.startsWith("topResumedActivity=") && t.contains(needle)) {
                    return "Display #" + cur + " :: " + t;
                }
            }
        } catch (Throwable ignore) {
        }
        return "找不到";
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method systemMain = at.getDeclaredMethod("systemMain");
            Object thread = systemMain.invoke(null);
            Method getSystemContext = at.getDeclaredMethod("getSystemContext");
            return (Context) getSystemContext.invoke(thread);
        } catch (Throwable t) {
            Log.e(TAG, "systemContext 失败", t);
            return null;
        }
    }

    // ------------------------------------------------------------------ 会话

    private static final class Session extends Thread {
        private final java.net.Socket socket;
        private final DisplayManager dm;
        private final Handler capHandler;
        private final Map<Integer, Screen> screens = new HashMap<>();
        private DataOutputStream out;

        Session(java.net.Socket s, DisplayManager dm, Handler cap) {
            this.socket = s;
            this.dm = dm;
            this.capHandler = cap;
            setName("srv-session");
        }

        @Override
        public void run() {
            try {
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), "UTF-8"));
                String hello = in.readLine();
                if (hello == null || !hello.startsWith("TOKEN ") || !hello.substring(6).equals(token)) {
                    Log.w(TAG, "令牌不对，拒绝连接");
                    socket.close();
                    return;
                }
                Log.i(TAG, "客户端接入 ✓");
                out = new DataOutputStream(new java.io.BufferedOutputStream(
                        socket.getOutputStream(), 1 << 16));
                synchronized (this) {
                    out.write("HELLO\n".getBytes("UTF-8"));
                    out.flush();
                }
                String line;
                while ((line = in.readLine()) != null) {
                    try {
                        handle(line.trim());
                    } catch (Throwable t) {
                        Log.w(TAG, "命令失败: " + line, t);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "会话结束: " + t);
            } finally {
                InputSpy.removeSink(this::onSpyEvent);
                synchronized (screens) {
                    for (Screen sc : screens.values()) sc.release();
                    screens.clear();
                }
                try {
                    socket.close();
                } catch (Throwable ignore) {
                }
            }
        }

        private void handle(String line) throws Exception {
            String[] p = line.split(" ");
            if (p.length == 0) return;
            switch (p[0]) {
                case "OPEN": {
                    int id = Integer.parseInt(p[1]);
                    int w = Integer.parseInt(p[2]);
                    int h = Integer.parseInt(p[3]);
                    int dpi = Integer.parseInt(p[4]);
                    String pkg = p[5];
                    String act = p[6];
                    Screen sc = new Screen(id, w, h, dpi, this);
                    synchronized (screens) {
                        screens.put(id, sc);
                    }
                    sc.start();
                    launch(sc, pkg, act);
                    reply("OK " + id + " " + sc.liveDisplayId());
                    break;
                }
                case "LAUNCH": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) launch(sc, p[2], p[3]);
                    break;
                }
                case "TAP": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) {
                        int did = sc.liveDisplayId();
                        Log.i(TAG, "TAP display=" + did + " at " + p[2] + "," + p[3]);
                        sh("input -d " + did + " tap " + p[2] + " " + p[3]);
                    } else {
                        Log.w(TAG, "TAP: 找不到 session " + p[1]);
                    }
                    break;
                }
                case "SWIPE": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) {
                        sh("input -d " + sc.liveDisplayId() + " swipe " + p[2] + " " + p[3]
                                + " " + p[4] + " " + p[5] + " " + p[6]);
                    }
                    break;
                }
                case "MOUSE": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) {
                        // TCP 回滚分支的 Screen 没有存 pkg，传空串 → 走默认"真鼠标"语义
                        boolean ok = InputInjector.mouse(sc.liveDisplayId(), "",
                                Integer.parseInt(p[2]),
                                Float.parseFloat(p[3]), Float.parseFloat(p[4]),
                                Integer.parseInt(p[5]), Integer.parseInt(p[6]),
                                Float.parseFloat(p[7]), Float.parseFloat(p[8]));
                        if (!ok) Log.w(TAG, "鼠标注入未成功 action=" + p[2]);
                    }
                    break;
                }
                case "TOUCH": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) {
                        int act = Integer.parseInt(p[2]);
                        long dt = Long.parseLong(p[5]);
                        boolean ok = InputInjector.touch(sc.liveDisplayId(), act,
                                Float.parseFloat(p[3]), Float.parseFloat(p[4]), dt);
                        if (act != 1 || !ok) {
                            Log.i(TAG, "TOUCH act=" + act + " ok=" + ok + " disp=" + sc.displayId
                                    + " xy=" + Math.round(Float.parseFloat(p[3])) + ","
                                    + Math.round(Float.parseFloat(p[4])) + " dt=" + dt);
                        }
                    }
                    break;
                }
                case "KEY2": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) {
                        boolean ok = InputInjector.key(sc.liveDisplayId(),
                                Integer.parseInt(p[3]), Integer.parseInt(p[4]),
                                Integer.parseInt(p[2]));
                        if (!ok) Log.w(TAG, "按键注入未成功 code=" + p[3]);
                    }
                    break;
                }
                case "KEY": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) sh("input -d " + sc.liveDisplayId() + " keyevent " + p[2]);
                    break;
                }
                case "ASYNC": {
                    // App 侧切换触摸注入模式（1=异步直通 0=同步等待）
                    InputInjector.setTouchAsync("1".equals(p[1]));
                    break;
                }
                case "SPY":
                    // App 请求开始旁路监听输入（用于自行判定被厂商手势区吞掉的点击）
                    InputSpy.addSink(this::onSpyEvent);
                    reply("OK SPY");
                    break;
                case "STOP": {
                    sh("am force-stop " + p[1]);
                    break;
                }
                case "DPI": {
                    Screen sc = get(Integer.parseInt(p[1]));
                    if (sc != null) sc.setDpi(Integer.parseInt(p[2]));
                    break;
                }
                case "CLOSE": {
                    int id = Integer.parseInt(p[1]);
                    Screen sc;
                    synchronized (screens) {
                        sc = screens.remove(id);
                    }
                    if (sc != null) sc.release();
                    break;
                }
                default:
                    Log.w(TAG, "未知命令 " + line);
            }
        }

        private Screen get(int id) {
            synchronized (screens) {
                return screens.get(id);
            }
        }

        private void launch(Screen sc, String pkg, String act) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                        "am start -W --display " + sc.liveDisplayId() + " -n " + pkg + "/" + act});
                StringBuilder sb = new StringBuilder();
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append(' ');
                p.waitFor();
                String out = sb.toString().trim();
                Log.i(TAG, "launch " + pkg + "/" + act + " -> " + out);
                if (!out.contains("Status: ok")) {
                    reply("ERR " + sc.id + " " + (out.isEmpty() ? "启动失败" : out));
                }
            } catch (Throwable t) {
                Log.w(TAG, "launch 失败", t);
                reply("ERR " + sc.id + " " + t);
            }
        }

        void onSpyEvent(int action, int x, int y, int toolType, int deviceId) {
            reply("SPYEV " + action + " " + x + " " + y + " " + toolType + " " + deviceId);
        }

        /** 回一行状态（客户端可读可不读）。 */
        synchronized void reply(String s) {
            try {
                out.write((s + "\n").getBytes("UTF-8"));
                out.flush();
            } catch (Throwable ignore) {
            }
        }

        private static final class Frame {
            final int id;
            final byte[] data;

            Frame(int id, byte[] data) {
                this.id = id;
                this.data = data;
            }
        }

        private final java.util.concurrent.ArrayBlockingQueue<Frame> pending =
                new java.util.concurrent.ArrayBlockingQueue<>(2);
        private Thread writer;

        /** 发一帧：丢进有界队列，由独立线程写；客户端慢了就丢帧，绝不阻塞抓帧线程。 */
        void sendFrame(final int id, final byte[] jpeg) {
            if (writer == null) {
                writer = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        while (true) {
                            try {
                                Frame f = pending.take();
                                synchronized (Session.this) {
                                    out.write('F');
                                    out.writeInt(f.id);
                                    out.writeInt(f.data.length);
                                    out.write(f.data);
                                    out.flush();
                                }
                            } catch (InterruptedException e) {
                                return;
                            } catch (Throwable t) {
                                return;
                            }
                        }
                    }
                }, "srv-writer");
                writer.setDaemon(true);
                writer.start();
            }
            if (!pending.offer(new Frame(id, jpeg))) {   // 满了：丢掉最旧的一帧
                pending.poll();
                pending.offer(new Frame(id, jpeg));
            }
        }

        private static void sh(final String cmd) {
            SHELL.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        Process p = Runtime.getRuntime().exec(
                                new String[]{"/system/bin/sh", "-c", cmd + " 2>&1"});
                        int rc = p.waitFor();
                        if (rc != 0) Log.w(TAG, "sh rc=" + rc + " " + cmd);
                    } catch (Throwable t) {
                        Log.w(TAG, "sh 失败: " + cmd, t);
                    }
                }
            });
        }
    }

    // ---------------------------------------------------------------- 一块屏

    private static final class Screen {
        final int id;
        final int w, h, dpi;
        final Session session;
        final ImageReader reader;
        VirtualDisplay display;
        int displayId = -1;

        private Bitmap bmp;
        private byte[] rowBuf = new byte[0];
        private long lastFrame;
        private final ByteArrayOutputStream jpegBuf = new ByteArrayOutputStream(1 << 18);

        Screen(int id, int w, int h, int dpi, Session session) {
            this.id = id;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.session = session;
            this.reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        }

        /** 实时 displayId：VirtualDisplay 重建/系统重排后缓存值会过期，注入就丢到虚空。 */
        int liveDisplayId() {
            VirtualDisplay d = display;
            try {
                if (d != null) {
                    int now = d.getDisplay().getDisplayId();
                    if (now >= 0) {
                        if (now != displayId) {
                            Log.i(TAG, "屏幕 " + id + " displayId 变化 " + displayId
                                    + " -> " + now);
                            displayId = now;
                        }
                        return now;
                    }
                }
            } catch (Throwable ignore) {
            }
            return displayId;
        }

        void start() {
            // VIRTUAL_DISPLAY_FLAG_TRUSTED 在 SDK stub 里被隐藏了，值 = 1<<10 = 1024
            final int FLAG_TRUSTED = 1 << 10;
            int flags = FLAG_TRUSTED                                    // ★ 关键：可信副屏
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
            display = session.dm.createVirtualDisplay("MacDeskGuest" + id, w, h, dpi,
                    reader.getSurface(), flags, null, null);
            displayId = display.getDisplay().getDisplayId();
            Log.i(TAG, "创建可信虚拟屏 id=" + id + " display=" + displayId + " " + w + "x" + h + "@" + dpi);
            HandlerThread cap = new HandlerThread("cap-" + id);
            cap.start();
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader r) {
                    onImage();
                }
            }, new Handler(cap.getLooper()));
        }

        private void onImage() {
            android.media.Image image = null;
            try {
                image = reader.acquireLatestImage();
                if (image == null) return;
                long now = System.currentTimeMillis();
                if (now - lastFrame < 33) {          // ~30fps
                    return;
                }
                lastFrame = now;
                android.media.Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int rowStride = plane.getRowStride();
                int pixelStride = plane.getPixelStride();
                int rowBytes = w * 4;
                if (bmp == null) bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                if (rowStride == rowBytes && buf.capacity() >= (long) rowBytes * h) {
                    buf.rewind();
                    bmp.copyPixelsFromBuffer(buf);
                } else {
                    if (rowBuf.length < rowBytes * h) rowBuf = new byte[rowBytes * h];
                    int cap = buf.capacity();
                    for (int y = 0; y < h; y++) {
                        int base = (y * rowStride) + 0;
                        if (base + rowBytes > cap) break;
                        buf.position(base);
                        buf.get(rowBuf, y * rowBytes, rowBytes);
                    }
                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rowBuf, 0, rowBytes * h));
                }
                jpegBuf.reset();
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, jpegBuf);
                session.sendFrame(id, jpegBuf.toByteArray());
            } catch (Throwable t) {
                Log.w(TAG, "抓帧失败", t);
            } finally {
                if (image != null) image.close();
            }
        }

        void setDpi(int newDpi) {
            try {
                display.resize(w, h, Math.max(96, Math.min(640, newDpi)));
                Log.i(TAG, "屏 " + id + " dpi -> " + newDpi);
            } catch (Throwable t) {
                Log.w(TAG, "改 dpi 失败", t);
            }
        }

        void release() {
            try {
                if (display != null) display.release();
            } catch (Throwable ignore) {
            }
            try {
                reader.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
