package com.macwin.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.LocalSocket;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 客户端：连到 shell 侧常驻服务（{@code GuestServer}）的一块**可信虚拟屏**。
 *
 * 为什么不用进程内的 VirtualDisplay：Android 12+ 里非 TRUSTED 的虚拟屏无法承载别的 App 的
 * Activity，它们内部一跳转就被迁回主屏（"子页面逃逸"）。TRUSTED 需要 ADD_TRUSTED_DISPLAY，
 * 零售机上只有 shell 有 —— 所以造屏/塞 App/注入输入都在 shell 进程里做，我们只收帧。
 */
final class GuestMirror implements Mirror, GuestInput {

    private static final String TAG = "MacDesk";
    private static final int MAX_FPS = 30;

    private final int sessionId;
    private final String pkg;
    private final String activity;
    private final String label;
    private final Runnable invalidate;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private java.net.Socket socket;
    private OutputStream cmdOut;
    private final java.util.concurrent.LinkedBlockingQueue<String> cmdQueue =
            new java.util.concurrent.LinkedBlockingQueue<>();
    private volatile boolean released;
    /** 输入监视器（旁路看全部输入）。整个进程只需要一个连接订阅一次。 */
    private static final java.util.concurrent.atomic.AtomicBoolean SPY_REQUESTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    interface SpyListener {
        void onSpyEvent(int action, int x, int y, int toolType, int deviceId);
    }

    private static volatile SpyListener spyListener;

    static void setSpyListener(SpyListener l) {
        spyListener = l;
    }

    /** 由 shell 服务的常驻控制连接派发监视事件。 */
    static void dispatchSpy(int action, int x, int y, int toolType, int deviceId) {
        SpyListener l = spyListener;
        if (l != null) l.onSpyEvent(action, x, y, toolType, deviceId);
    }

    private volatile boolean started;
    private volatile Bitmap front;
    private volatile String status = "…";
    private volatile String error = "";
    private long lastAccept;
    private int dpi = VirtualAppDisplay.DEFAULT_VD_DPI;

    GuestMirror(int sessionId, String pkg, String activity, String label, Runnable invalidate) {
        this.sessionId = sessionId;
        this.pkg = pkg;
        this.activity = activity;
        this.label = label;
        this.invalidate = invalidate;
    }

    /** 连接 + 发 OPEN 必须在后台线程（主线程做网络会抛 NetworkOnMainThreadException）。 */
    boolean connect() {
        try {
            socket = new java.net.Socket();
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", GuestServerProcess.PORT), 1500);
            socket.setTcpNoDelay(true);
            cmdOut = socket.getOutputStream();
            cmdOut.write(("TOKEN " + GuestServerProcess.token() + "\n").getBytes("UTF-8"));
            cmdOut.flush();
            Thread t = new Thread(this::readLoop, "guest-mirror-" + sessionId);
            t.setDaemon(true);
            t.start();
            Thread w = new Thread(this::writeLoop, "guest-cmd-" + sessionId);
            w.setDaemon(true);
            w.start();
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "连接 shell 服务失败", e);
            closeQuietly();
            return false;
        }
    }

    @Override
    public void start(int w, int h, int dpi, boolean publicDisplay) {
        if (started) return;
        started = true;
        this.dpi = dpi;
        send("ASYNC " + (GuestServerProcess.touchAsync ? 1 : 0));   // 注入模式先于一切输入
        send("OPEN " + sessionId + " " + w + " " + h + " " + dpi + " " + pkg + " " + activity);
        status = "VD#" + sessionId + " · " + w + "×" + h + " · " + dpi + "dpi · 可信镜像";
    }

    @Override
    public void setSize(int w, int h) {
        // 虚拟屏尺寸固定，窗口只是缩放视口
    }

    @Override
    public void setDpi(int dpi) {
        this.dpi = dpi;
        send("DPI " + sessionId + " " + dpi);
        status = "VD#" + sessionId + " · " + dpi + "dpi · 可信镜像";
    }

    String error() {
        return error;
    }

    @Override
    public boolean hasFrame() {
        return front != null;
    }

    @Override
    public void drawInto(Canvas c, RectF slot) {
        Bitmap b = front;
        if (b == null || b.isRecycled()) return;
        c.drawBitmap(b, null, slot, paint);
    }

    @Override
    public String describe() {
        return status;
    }

    @Override
    public void release() {
        released = true;
        send("CLOSE " + sessionId);
        closeQuietly();
        front = null;
    }

    // -------------------------------------------------------------- 输入/命令

    public void tap(float x, float y) {
        send("TAP " + sessionId + " " + Math.round(x) + " " + Math.round(y));
    }

    public void swipe(float x1, float y1, float x2, float y2, int dur) {
        send("SWIPE " + sessionId + " " + Math.round(x1) + " " + Math.round(y1) + " "
                + Math.round(x2) + " " + Math.round(y2) + " " + Math.max(60, dur));
    }

    public void key(int code) {
        send("KEY " + sessionId + " " + code);
    }

    /** action: 0=hover 1=down 2=up 3=move 4=scroll（坐标已是虚拟屏像素） */
    /** 运行中切换注入模式 */
    public void sendAsync(boolean async) {
        send("ASYNC " + (async ? 1 : 0));
    }

    /**
     * TCP 分支的 mouse() 本来就发 `MOUSE` 命令（shell 侧走 InputInjector.mouse），
     * 即**天生就是真鼠标**，所以「鼠标直通」开关在这里只记一笔，不改变行为。
     */
    @Override
    public void setMousePassthrough(boolean on) {
        android.util.Log.i(TAG, "鼠标直通(忽略)=TCP 分支本就是真鼠标 on=" + on);
    }

    // TCP 回滚分支没有 uhid（它走 shell 侧 InputInjector），这三条只能 no-op；
    // 必须打告警：否则用户切到「真鼠标/真键盘」后完全没反应，日志里却看不出原因。
    @Override
    public void mouseUhid(int buttons, float dx, float dy, float vscroll, float hscroll) {
        android.util.Log.w(TAG, "uhid 鼠标不支持(TCP 回滚分支) id=" + sessionId
                + " dx=" + dx + " dy=" + dy + " btn=" + buttons);
    }

    @Override
    public void setMouseScheme(String scheme) {
        // 远端是另一份注入代码（RemoteInject），鼠标语义由它自己决定，这里不下发。
        Log.i(TAG, "鼠标语义（远端不适用）scheme=" + scheme);
    }

    public void setKeyMode(int mode) {
        android.util.Log.w(TAG, "键盘通道(忽略)=TCP 回滚分支没有 uhid id=" + sessionId
                + " mode=" + mode);
    }

    @Override
    public void notif() {
        android.util.Log.w(TAG, "通知栏绑定不支持(TCP 回滚分支) id=" + sessionId);
    }

    public void mouse(int action, float x, float y, int buttonState, int meta,
               float vscroll, float hscroll) {
        send("MOUSE " + sessionId + " " + action + " " + Math.round(x) + " " + Math.round(y)
                + " " + buttonState + " " + meta + " " + vscroll + " " + hscroll);
    }

    /**
     * 多指：TCP 回滚分支的协议只有单指 TOUCH，这里**降级成单指**（用第一根手指），
     * 双指缩放在这条回滚路径上不可用 —— 需要多指请用默认的 AIDL/Surface 路径。
     */
    @Override
    public void touchMulti(int action, int actionIndex, int[] pointerIds,
                           float[] xs, float[] ys, long downTime) {
        if (xs == null || xs.length == 0) return;
        int idx = Math.max(0, Math.min(xs.length - 1, actionIndex));
        switch (action) {
            case 0: touch(0, xs[idx], ys[idx], downTime); break;
            case 1: touch(1, xs[idx], ys[idx], downTime); break;
            case 2: touch(2, xs[idx], ys[idx], downTime); break;
            case 3: // 第二根手指按下：协议不支持，忽略（保持单指拖动）
                break;
            default: break;
        }
    }

    /** action: 0=down 1=move 2=up（guest 像素坐标） */
    public void touch(int action, float x, float y, long downTime) {
        send("TOUCH " + sessionId + " " + action + " " + Math.round(x) + " " + Math.round(y)
                + " " + downTime);
    }

    public void keyInject(int action, int keyCode, int meta) {
        android.util.Log.i(TAG, "keyInject sid=" + sessionId + " act=" + action
                + " code=" + keyCode + " meta=" + meta);
        send("KEY2 " + sessionId + " " + action + " " + keyCode + " " + meta);
    }

    public void relaunch() {
        send("LAUNCH " + sessionId + " " + pkg + " " + activity);
    }

    public void stopApp() {
        send("STOP " + pkg);
    }

    /** 命令入队；由 writeLoop 在后台线程真正写 socket。 */
    private void send(String line) {
        cmdQueue.offer(line);
    }

    private void writeLoop() {
        while (!released) {
            try {
                String line = cmdQueue.take();
                synchronized (this) {
                    if (cmdOut == null) continue;
                    cmdOut.write((line + "\n").getBytes("UTF-8"));
                    cmdOut.flush();
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Log.w(TAG, "发送失败", t);
                return;
            }
        }
    }

    // ---------------------------------------------------------------- 收帧

    private void readLoop() {
        try {
            InputStream raw = socket.getInputStream();
            DataInputStream in = new DataInputStream(raw);
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            while (!released) {
                int b = in.read();
                if (b < 0) break;
                if (b == 'F') {                       // 帧：int id + int len + jpeg
                    int id = in.readInt();
                    int len = in.readInt();
                    byte[] data = new byte[len];
                    in.readFully(data);
                    if (id != sessionId) continue;
                    long now = System.currentTimeMillis();
                    if (now - lastAccept < 1000 / MAX_FPS) continue;
                    lastAccept = now;
                    Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, len);
                    if (bmp != null) {
                        Bitmap old = front;
                        front = bmp;
                        if (old != null && !old.isRecycled()) old.recycle();
                        if (invalidate != null) invalidate.run();
                    }
                } else {                              // 文本行
                    text.write(b);
                    if (b == '\n') {
                        String line = text.toString("UTF-8").trim();
                        text.reset();
                        if (line.startsWith("SPYEV ")) {
                            SpyListener l = spyListener;
                            if (l != null) {
                                String[] f = line.split(" ");
                                if (f.length >= 6) {
                                    try {
                                        l.onSpyEvent(Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                                                Integer.parseInt(f[3]), Integer.parseInt(f[4]),
                                                Integer.parseInt(f[5]));
                                    } catch (Throwable ignore) {
                                    }
                                }
                            }
                        } else if (line.startsWith("OK ")) {
                            Log.i(TAG, "可信屏就绪: " + line + " (" + label + ")");
                        } else if (line.startsWith("ERR ")) {
                            String msg = line.substring(4);
                            int sp = msg.indexOf(' ');
                            error = sp > 0 ? msg.substring(sp + 1) : msg;
                            Log.w(TAG, "启动失败: " + error + " (" + label + ")");
                            if (invalidate != null) invalidate.run();
                        }
                    }
                    if (text.size() > 4096) text.reset();
                }
            }
        } catch (Throwable t) {
            if (!released) Log.w(TAG, "收帧断开: " + t);
        }
    }

    private void closeQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignore) {
        }
        socket = null;
        cmdOut = null;
    }
}
