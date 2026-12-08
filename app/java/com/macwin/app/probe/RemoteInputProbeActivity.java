package com.macwin.app.probe;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.macwin.app.GuestInput;
import com.macwin.app.Mirror;
import com.macwin.app.remote.H264VideoSink;
import com.macwin.app.remote.RemoteSession;

import java.util.Locale;

/**
 * 探针 R5：<b>远端输入一致性</b> —— 远端窗口要能被像本机一样操作。
 *
 * <p>画面链路与 R4 探针完全相同（{@link RemoteSession#setSurface} 把 TextureView 的
 * {@link Surface} 交给宿主 H.264 解码器零拷贝直渲），所以画面回归的日志形状（{@code rvideo: cfg} /
 * {@code first_frame} / 连续 {@code fps=}）与本轮之前逐字一致 —— 输入不能把画面搞坏。
 *
 * <p>输入侧的关键点是<b>走的是同一套接缝</b>：本探针只把 {@link RemoteSession} 当
 * {@link Mirror} + {@link GuestInput} 用（编译期就证明了这两个接口被远端实现了），
 * 不直接碰协议字符串。手指触摸/多指/滚轮/按键全部转发给远端 App。
 *
 * <pre>
 *   adb -s emulator-5554 shell am start -n com.macwin.app/.probe.RemoteInputProbeActivity \
 *       --es adb_host 127.0.0.1 --ei adb_port 5557 --es open_pkg com.android.settings
 * </pre>
 *
 * <p>日志前缀：{@code rinput: }（输入）与 {@code rvideo: }（画面），全部 {@code key=value}。
 * 底部一排按钮是为了让验收可以纯用 adb 驱动（{@code input tap x y}），按钮的坐标会打进日志
 * （{@code rinput: ui button=.. rect=..}），不需要截图目测。
 */
public class RemoteInputProbeActivity extends Activity {

    private static final String TAG = "MacDesk";

    private static final String DEFAULT_HOST = "127.0.0.1";
    /** 靶机 adbd 在宿主 5554 上的反向隧道端口。 */
    private static final int DEFAULT_PORT = 5557;
    private static final String DEFAULT_PKG = "com.android.settings";

    /** 与 R4 探针、R3 探针同一块屏：1080x1920@320。 */
    private static final int WIN_ID = 1;
    private static final int WIN_W = 1080;
    private static final int WIN_H = 1920;
    private static final int WIN_DPI = 320;

    private static final int HASH_W = 64;
    private static final int HASH_H = 64;

    private TextureView texture;
    private TextView overlay;
    private LinearLayout controls;
    private Surface consumer;

    private volatile RemoteSession session;
    /** 接缝的两个视图：画面与输入（远端实现是同一个对象）。 */
    private volatile Mirror mirror;
    private volatile GuestInput guest;

    private Thread worker;
    private volatile boolean finishing;

    private long probeStartMs;
    private long videoReadyMs;
    private boolean firstFrameLogged;
    private volatile int contentHash;
    private volatile long contentChanges;
    private long lastFrames;
    private long lastSampleAt;
    private long lastHashAt;

    private static final int MAX_RELINK = 3;
    private int relinkAttempts;
    private final StringBuilder status = new StringBuilder();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        probeStartMs = SystemClock.elapsedRealtime();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay = new TextView(this);
        overlay.setTextColor(Color.WHITE);
        overlay.setTextSize(11f);
        overlay.setBackgroundColor(Color.parseColor("#99000000"));
        overlay.setPadding(16, 16, 16, 16);
        overlay.setText("RemoteInputProbe\n");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        root.addView(overlay, lp);

        controls = buildControls();
        root.addView(controls, bottomParams());

        // targetSdk 37 = 强制 edge-to-edge：窗口铺满整屏（含底部导航条那 126px），
        // 按钮放最底下会被系统手势区吞掉（实测点击完全没反应，连 onTouch 都收不到）。
        // 所以按 navigationBars 的 inset 给控制条补下内边距，再把可点区域重新打进日志。
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int bottom = android.os.Build.VERSION.SDK_INT >= 30
                        ? insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                        : insets.getSystemWindowInsetBottom();
                controls.setPadding(0, 0, 0, bottom);
                controls.post(new Runnable() {
                    @Override
                    public void run() {
                        logButtonRects(controls);
                    }
                });
                return insets;
            }
        });

        setContentView(root);

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        String pkg = DEFAULT_PKG;
        if (getIntent() != null) {
            String h = getIntent().getStringExtra("adb_host");
            if (h != null && !h.isEmpty()) host = h;
            int p = getIntent().getIntExtra("adb_port", -1);
            if (p > 0 && p <= 65535) port = p;
            String op = getIntent().getStringExtra("open_pkg");
            if (op != null && !op.isEmpty()) pkg = op;
        }
        final String fHost = host;
        final int fPort = port;
        final String fPkg = pkg;

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                st.setDefaultBufferSize(WIN_W, WIN_H);
                consumer = new Surface(st);
                Log.i(TAG, "rvideo: texture available=" + w + "x" + h
                        + " buf=" + WIN_W + "x" + WIN_H);
                startPipeline(fHost, fPort, fPkg);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Log.i(TAG, "rvideo: texture destroyed");
                finishing = true;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                // 每秒读回一次算画面哈希：光有 fps 证明不了"这不是一张静态图"
                long now = SystemClock.elapsedRealtime();
                if (now - lastHashAt < 1000) return;
                lastHashAt = now;
                Bitmap bm;
                try {
                    bm = texture.getBitmap(HASH_W, HASH_H);
                } catch (Throwable t) {
                    return;
                }
                if (bm == null) return;
                int h = 0;
                for (int y = 0; y < bm.getHeight(); y += 4) {
                    for (int x = 0; x < bm.getWidth(); x += 4) {
                        h = h * 31 + bm.getPixel(x, y);
                    }
                }
                bm.recycle();
                int prev = contentHash;
                contentHash = h;
                if (prev != 0 && prev != h) contentChanges++;
            }
        });

        texture.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                return forwardTouch(e);
            }
        });
    }

    private FrameLayout.LayoutParams bottomParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        return lp;
    }

    /**
     * 底部按钮：让验收能用 {@code adb shell input tap x y} 纯脚本驱动（键盘/滚轮/挂起/DIP 都不是手指手势）。
     * 每个按钮的位置都打进日志，点的时候不用截图猜坐标。
     */
    private LinearLayout buildControls() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Color.parseColor("#cc101010"));

        addButton(bar, "BACK", new Runnable() {
            @Override
            public void run() {
                GuestInput g = guest;
                if (g == null) return;
                Log.i(TAG, "rinput: ui button=BACK key=" + KeyEvent.KEYCODE_BACK);
                g.key(KeyEvent.KEYCODE_BACK);
            }
        });
        addButton(bar, "WHEEL+", new Runnable() {
            @Override
            public void run() {
                wheel(1f);
            }
        });
        addButton(bar, "WHEEL-", new Runnable() {
            @Override
            public void run() {
                wheel(-1f);
            }
        });
        addButton(bar, "PINCH", new Runnable() {
            @Override
            public void run() {
                pinch();
            }
        });
        addButton(bar, "SUSP", new Runnable() {
            @Override
            public void run() {
                suspend(true);
            }
        });
        addButton(bar, "RESUME", new Runnable() {
            @Override
            public void run() {
                suspend(false);
            }
        });
        addButton(bar, "DPI240", new Runnable() {
            @Override
            public void run() {
                Mirror m = mirror;
                if (m == null) return;
                Log.i(TAG, "rinput: ui button=DPI240");
                m.setDpi(240);
            }
        });
        addButton(bar, "DPI320", new Runnable() {
            @Override
            public void run() {
                Mirror m = mirror;
                if (m == null) return;
                Log.i(TAG, "rinput: ui button=DPI320");
                m.setDpi(WIN_DPI);
            }
        });
        addButton(bar, "RESIZE+", new Runnable() {
            @Override
            public void run() {
                Mirror m = mirror;
                if (m == null) return;
                // 验收用：证明远端对 w/h 变更是显式拒绝（ok=0 + 原因），不是假成功
                Log.i(TAG, "rinput: ui button=RESIZE+ req=" + (WIN_W + 120) + "x" + WIN_H);
                m.setSize(WIN_W + 120, WIN_H);
            }
        });

        // 布局完成后再打按钮坐标：getLocationOnScreen 在 addView 之后、布局之前都是 0
        bar.post(new Runnable() {
            @Override
            public void run() {
                logButtonRects(bar);
            }
        });
        return bar;
    }

    private void addButton(LinearLayout bar, String label, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(10f);
        b.setAllCaps(false);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 控制面命令是网络往返（最坏 30s 超时），绝不能在 UI 线程上等
                Thread t = new Thread(action, "rinput-ui");
                t.setDaemon(true);
                t.start();
            }
        });
        bar.addView(b, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    private void logButtonRects(ViewGroup bar) {
        int[] barAt = new int[2];
        bar.getLocationOnScreen(barAt);
        for (int i = 0; i < bar.getChildCount(); i++) {
            View c = bar.getChildAt(i);
            int[] at = new int[2];
            c.getLocationOnScreen(at);
            Log.i(TAG, "rinput: ui button=" + ((Button) c).getText()
                    + " rect=" + at[0] + "," + at[1] + "," + c.getWidth() + "," + c.getHeight());
        }
        Log.i(TAG, "rinput: ui bar rect=" + barAt[0] + "," + barAt[1]
                + "," + bar.getWidth() + "," + bar.getHeight()
                + " inset_bottom=" + bar.getPaddingBottom());
    }

    private void wheel(final float vs) {
        final GuestInput g = guest;
        if (g == null) return;
        // 方向基准：AXIS_VSCROLL 正值 = 滚轮往外推 = 内容上滚（Windows 档 = 不取反），
        // 与本机 DesktopView.wheelSign() 默认值一致 —— 探针不做自然滚动，所以原样给正向。
        float x = WIN_W / 2f;
        float y = WIN_H / 2f;
        Log.i(TAG, "rinput: ui button=WHEEL vs=" + vs + " at=" + Math.round(x) + "," + Math.round(y)
                + " dir=" + (vs > 0 ? "up/content_back" : "down/content_fwd"));
        g.mouse(4, x, y, 0, 0, vs, 0f);
    }

    /**
     * 合成一次双指张开（{@link GuestInput#touchMulti} 的 3/4 语义）。
     *
     * <p>为什么要有这个按钮：{@code adb shell input} <b>造不出第二根手指</b>（它只发单指手势），
     * 而 3→5 / 4→6 的映射正是"双指永远只有一根手指"这类静默故障的唯一来源。探针用接口语义发一段
     * 标准的双指序列，远端 {@code RemoteInject.touchMulti} 打出的 {@code act=3/4 frameAct=261/262}
     * 就是映射正确的证据（261 = 5|(1<<8)，262 = 6|(1<<8)）。
     */
    private void pinch() {
        final GuestInput g = guest;
        if (g == null) return;
        Log.i(TAG, "rinput: ui button=PINCH（合成双指：DOWN→POINTER_DOWN(3)→MOVE→POINTER_UP(4)→UP）");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long down = SystemClock.uptimeMillis();
                float cy = WIN_H * 0.45f;
                float cx = WIN_W / 2f;
                float d = 90f;
                g.touchMulti(0, 0, new int[]{0}, new float[]{cx - d}, new float[]{cy}, down);
                sleep(40);
                g.touchMulti(3, 1, new int[]{0, 1},
                        new float[]{cx - d, cx + d}, new float[]{cy, cy}, down);
                for (int i = 1; i <= 6; i++) {
                    float spread = d + i * 25f;
                    sleep(30);
                    g.touchMulti(1, 0, new int[]{0, 1},
                            new float[]{cx - spread, cx + spread}, new float[]{cy, cy}, down);
                }
                g.touchMulti(4, 1, new int[]{0, 1},
                        new float[]{cx - d - 150f, cx + d + 150f}, new float[]{cy, cy}, down);
                sleep(40);
                g.touchMulti(2, 0, new int[]{0},
                        new float[]{cx - d - 150f}, new float[]{cy}, down);
                Log.i(TAG, "rinput: pinch done win=" + WIN_ID);
            }
        }, "rinput-pinch");
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void suspend(final boolean on) {
        final RemoteSession s = session;
        if (s == null) return;
        Log.i(TAG, "rinput: ui button=" + (on ? "SUSP" : "RESUME"));
        try {
            s.suspendMode(on);
        } catch (Throwable t) {
            Log.w(TAG, "rinput: suspendMode ok=0 on=" + (on ? 1 : 0) + " err=" + t.getMessage());
        }
    }

    // ------------------------------------------------------------------ 触摸转发

    /** 视图坐标 → VD 逻辑像素（本机由 VirtualAppDisplay 做 slot→vd 换算，探针里是同一套线性比例）。 */
    private float vdX(MotionEvent e, int index) {
        int w = Math.max(1, texture.getWidth());
        float x = e.getX(index) * WIN_W / (float) w;
        return Math.max(0f, Math.min(WIN_W - 1f, x));
    }

    private float vdY(MotionEvent e, int index) {
        int h = Math.max(1, texture.getHeight());
        float y = e.getY(index) * WIN_H / (float) h;
        return Math.max(0f, Math.min(WIN_H - 1f, y));
    }

    /**
     * 手指事件 → {@link GuestInput}。多指的 3/4 语义由接口定义，5/6 的线上取反在
     * {@code RemoteSession.touchMulti} 里做（本探针不许再翻一次）。
     */
    private boolean forwardTouch(MotionEvent e) {
        GuestInput g = guest;
        if (g == null) return true;
        int am = e.getActionMasked();
        switch (am) {
            case MotionEvent.ACTION_DOWN:
                g.touch(0, vdX(e, 0), vdY(e, 0), e.getDownTime());
                Log.i(TAG, "rinput: touch act=DOWN vd=" + Math.round(vdX(e, 0)) + ","
                        + Math.round(vdY(e, 0)));
                break;
            case MotionEvent.ACTION_MOVE:
                g.touch(1, vdX(e, 0), vdY(e, 0), e.getDownTime());
                break;
            case MotionEvent.ACTION_UP:
                g.touch(2, vdX(e, 0), vdY(e, 0), e.getDownTime());
                Log.i(TAG, "rinput: touch act=UP vd=" + Math.round(vdX(e, 0)) + ","
                        + Math.round(vdY(e, 0)));
                break;
            case MotionEvent.ACTION_CANCEL:
                g.touch(2, vdX(e, 0), vdY(e, 0), e.getDownTime());
                Log.i(TAG, "rinput: touch act=CANCEL（补 UP）");
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP: {
                int n = e.getPointerCount();
                int[] ids = new int[n];
                float[] xs = new float[n];
                float[] ys = new float[n];
                for (int i = 0; i < n; i++) {
                    ids[i] = e.getPointerId(i);
                    xs[i] = vdX(e, i);
                    ys[i] = vdY(e, i);
                }
                int action = am == MotionEvent.ACTION_POINTER_DOWN ? 3 : 4;
                g.touchMulti(action, e.getActionIndex(), ids, xs, ys, e.getDownTime());
                Log.i(TAG, "rinput: multi action=" + action + " idx=" + e.getActionIndex()
                        + " pointers=" + n);
                break;
            }
            default:
                break;
        }
        return true;
    }

    /** 滚轮：真鼠标 ACTION_SCROLL 才走这里（触摸事件不会进这个方法）。 */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            int src = e.getSource();
            boolean isMouse = src == InputDevice.SOURCE_MOUSE
                    || src == InputDevice.SOURCE_MOUSE_RELATIVE
                    || src == InputDevice.SOURCE_TOUCHPAD;
            GuestInput g = guest;
            if (isMouse && g != null) {
                float vs = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                float hs = e.getAxisValue(MotionEvent.AXIS_HSCROLL);
                float x = Math.max(0f, Math.min(WIN_W - 1f, e.getX() * WIN_W / Math.max(1, texture.getWidth())));
                float y = Math.max(0f, Math.min(WIN_H - 1f, e.getY() * WIN_H / Math.max(1, texture.getHeight())));
                Log.i(TAG, "rinput: wheel raw vs=" + vs + " hs=" + hs
                        + " wheelSign=1(Windows 档：不取反) at=" + Math.round(x) + "," + Math.round(y));
                g.mouse(4, x, y, 0, 0, vs, hs);
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(e);
    }

    @Override
    protected void onDestroy() {
        finishing = true;
        final RemoteSession s = session;
        if (s != null) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    // 先焚屏再停进程：屏一 release，里面的 task 会被系统迁到主屏
                    try {
                        s.destroy(WIN_ID);
                    } catch (Throwable e) {
                        Log.w(TAG, "rvideo: destroy 失败 err=" + e.getMessage());
                    }
                    s.release();
                }
            }, "rinput-teardown");
            t.setDaemon(true);
            t.start();
        }
        if (consumer != null) {
            consumer.release();
            consumer = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ 管线

    private void startPipeline(final String host, final int port, final String pkg) {
        if (worker != null) return;
        Log.i(TAG, "rinput: probe start adb_host=" + host + " adb_port=" + port
                + " win=" + WIN_ID + " " + WIN_W + "x" + WIN_H + "@" + WIN_DPI
                + " pkg=" + pkg + " pid=" + android.os.Process.myPid());
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                runPipeline(host, port, pkg);
            }
        }, "rinput-probe");
        worker.setDaemon(true);
        worker.start();
    }

    private void runPipeline(String host, int port, String pkg) {
        RemoteSession s = connectAndOpen(host, port, pkg);
        if (s == null) return;

        while (!finishing) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (finishing) break;
            if (!s.isConnected()) {
                s = relink(s, host, port, pkg);
                if (s == null) return;
                continue;
            }
            H264VideoSink sink = s.sink(WIN_ID);
            if (sink == null) continue;
            long now = SystemClock.elapsedRealtime();
            if (!firstFrameLogged && sink.firstFrameAtMs() > 0) {
                firstFrameLogged = true;
                line("first_frame cost_ms=" + (sink.firstFrameAtMs() - videoReadyMs)
                        + " e2e_ms=" + (sink.firstFrameAtMs() - probeStartMs)
                        + " decoded=" + sink.decodedFrames()
                        + " crop=" + sink.cropWidth() + "x" + sink.cropHeight());
            }
            long frames = sink.decodedFrames();
            long dt = now - (lastSampleAt == 0 ? now - 1000 : lastSampleAt);
            long df = frames - lastFrames;
            lastFrames = frames;
            lastSampleAt = now;
            int fps = (int) (df * 1000 / Math.max(1, dt));
            line("fps=" + fps + " new_fps=" + fps + " decoded=" + frames
                    + " dropped=" + sink.droppedFrames()
                    + " bytes=" + sink.bytesIn()
                    + " size=" + sink.cropWidth() + "x" + sink.cropHeight()
                    + " hash=" + Integer.toHexString(contentHash)
                    + " chg_total=" + contentChanges
                    + " inject=" + s.injectionCount()
                    + " suspended=" + (s.isSuspended(WIN_ID) ? 1 : 0)
                    + " last=\"" + s.lastInjection() + "\"");
        }
        Log.i(TAG, "rvideo: 采样结束");
    }

    private RemoteSession connectAndOpen(String host, int port, String pkg) {
        if (finishing) return null;
        RemoteSession s = new RemoteSession(getApplicationContext(), host, port);
        session = s;
        try {
            s.bind();
            videoReadyMs = SystemClock.elapsedRealtime();
            // 单窗口接缝：Mirror/GuestInput 是"一块屏"的接口，多窗口会话必须先绑窗口
            s.bindWindow(WIN_ID);
            s.createDisplay(WIN_ID, WIN_W, WIN_H, WIN_DPI, pkg, "-", 0);
            line("display ok=1 win=" + WIN_ID + " display=" + s.displayIdOf(WIN_ID)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - probeStartMs));
            s.setSurface(WIN_ID, consumer);
            // 接缝在这里接上：探针之后只用 Mirror + GuestInput 两个视图（不再碰 RemoteSession 的专有方法）
            mirror = s;
            guest = s;
            mirror.start(WIN_W, WIN_H, WIN_DPI, true);
            Log.i(TAG, "rinput: seam ok=1 mirror=" + (mirror instanceof Mirror)
                    + " guest=" + (guest instanceof GuestInput)
                    + " describe=\"" + mirror.describe() + "\"");
            return s;
        } catch (Throwable e) {
            line("pipeline ok=0 err=" + describe(e));
            return null;
        }
    }

    private RemoteSession relink(RemoteSession old, String host, int port, String pkg) {
        if (finishing) return null;
        relinkAttempts++;
        line("relink reason=link_down attempt=" + relinkAttempts);
        mirror = null;
        guest = null;
        try {
            old.release();
        } catch (Throwable e) {
            Log.w(TAG, "rinput: 旧会话收尾失败 err=" + e.getMessage());
        }
        if (relinkAttempts > MAX_RELINK) {
            line("relink giveup=1 attempts=" + relinkAttempts);
            return null;
        }
        RemoteSession s = connectAndOpen(host, port, pkg);
        if (s != null) {
            lastFrames = 0;
            lastSampleAt = 0;
            firstFrameLogged = false;
            line("relink ok=1 attempt=" + relinkAttempts);
        }
        return s;
    }

    // ------------------------------------------------------------------ 输出

    /** 一行结论：logcat（Tag=MacDesk，前缀 {@code rvideo: }）+ 屏幕浮层。 */
    private void line(final String kv) {
        Log.i(TAG, "rvideo: " + kv);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                status.insert(0, kv + '\n');
                if (status.length() > 900) status.setLength(900);
                overlay.setText("RemoteInputProbe\n" + status);
            }
        });
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return String.format(Locale.US, "%s:%s", e.getClass().getSimpleName(),
                msg == null ? "-" : msg.replace('\n', ' '));
    }
}
