package com.macwin.app.probe;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Presentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageWriter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

/**
 * ticket 01 / V0a + V0b 实验台。不动主流程一个字节，只新加这块独立入口。
 *
 * <pre>
 *  V0a  mode=writer : 本进程 ImageWriter ──▶ Surface(TextureView) ──▶ HWUI 合成
 *  V0b  mode=vd     : 本进程自建 VirtualDisplay(OWN_CONTENT_ONLY，非 TRUSTED，不带 PUBLIC)
 *                     输出 Surface = new Surface(textureView.getSurfaceTexture())
 *                     再尝试 ActivityOptions.setLaunchDisplayId 把 ProbeGuestActivity 扔上去
 * </pre>
 *
 * <p>每个窗口是一个 {@code FrameLayout{TextureView, Chrome}}：Chrome 是 TextureView 的
 * **后一个兄弟 View**，只用 Canvas 画。它能不能盖住 TextureView，就是 V0a 第 4 问的答案。
 * 圆角用 {@code setClipToOutline(true)} + 圆角 outline，alpha 用 {@code setAlpha}；
 * 画面里四个角是实心洋红方块，所以「有没有真被裁掉」截图上直接看得出来。
 *
 * <p>extras（全部可省）：
 * <pre>
 *   mode     = writer | vd
 *   windows  = 1 | 2 | 4
 *   radius   = 18（dp）
 *   alpha    = 0.5 | 1
 *   overlay  = 1 | 0      Chrome 上再画一条不透明横条，验证遮挡
 *   srcfps   = 60         writer 模式的产帧上限，0 = 不限速
 * </pre>
 *
 * <p>每 2 秒一行 {@code PROBE ...}（tag {@value #TAG}），字段顺序固定，见 {@link #logLine()}。
 */
public class TextureProbeActivity extends Activity {

    private static final String TAG = "MacDeskProbe";
    private static final long REPORT_PERIOD_MS = 2000L;

    /** V0b 虚拟屏的逻辑尺寸：小一点，4 块同时跑不至于让测量被编码/带宽噪声淹没。 */
    private static final int VD_W = 640;
    private static final int VD_H = 360;
    private static final int VD_DPI = 160;

    // ---- 参数
    private String mode = "writer";
    private int windowCount = 1;
    private float radiusDp = 18f;
    private float tvAlpha = 1f;
    private boolean showOverlay;
    private int srcFps = 60;
    /** 非 0 时向系统请一块指定 mode 的屏（HyperOS 默认会把普通 App 钉在 60Hz）。 */
    private int preferredModeId;

    // ---- 运行态
    private final List<Cell> cells = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Choreographer 回调间隔：主屏能给到的 vsync 节奏。 */
    private final FrameStats hostVsync = new FrameStats();
    /** HUD 每帧 onDraw 间隔：Host 实际合成节奏（两者不等就是掉帧）。 */
    private final FrameStats hostDraw = new FrameStats();
    private final FrameStats hostBufToUpdate = new FrameStats();
    private final FrameStats hostUpdateToVsync = new FrameStats();
    private final FrameStats hostSrcInterval = new FrameStats();

    private long startedElapsedMs;
    private long hostFrames;
    private long vsyncFrames;
    private boolean vsyncScheduled;
    private long lastVsyncNs;
    /** logcat 计数窗口：上一行报表时的累计值，fps = 差值 / 实际时间差。 */
    private long lastReportHostFrames;
    private long lastReportVsyncFrames;
    private long lastReportSrcFrames;
    private long lastReportElapsedMs = -1;

    /** 一次性结论，写进 logcat 免得只看平均值猜。 */
    private String clipVerdict = "unknown";
    private String launchVerdict = "skip";
    private String producerKind = "none";
    private int vdDisplayId = -1;

    private HudView hud;
    private final Runnable report = new Runnable() {
        @Override
        public void run() {
            logLine();
            main.postDelayed(this, REPORT_PERIOD_MS);
        }
    };

    // ---------------------------------------------------------------- 生命周期

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        readExtras();
        if (preferredModeId != 0) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = preferredModeId;
            getWindow().setAttributes(lp);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        startedElapsedMs = SystemClock.elapsedRealtime();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(16, 16, 20));
        setContentView(root);

        FrameLayout stage = new FrameLayout(this);
        stage.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        stage.addView(buildStage(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(stage);

        hud = new HudView();
        root.addView(hud, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        Log.i(TAG, "PROBE start mode=" + mode + " windows=" + windowCount
                + " radius=" + radiusDp + "dp alpha=" + tvAlpha + " overlay=" + (showOverlay ? 1 : 0)
                + " srcfps=" + srcFps + " sdk=" + Build.VERSION.SDK_INT);
        main.postDelayed(report, REPORT_PERIOD_MS);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(report);
        for (Cell c : cells) c.shutdown();
        cells.clear();
        super.onDestroy();
    }
    @Override
    protected void onResume() {
        super.onResume();
        goFullscreen();
    }

    private void goFullscreen() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Window w = getWindow();
                if (w == null) return;
                // DecorFitsSystemWindows 必须在 ContentView 就绪后调（onCreate 里 DecorView 还没建好）
                w.setDecorFitsSystemWindows(false);
                WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.systemBars());
                    c.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
        } catch (Throwable t) {
            Log.w(TAG, "PROBE fullscreen_fail " + t);
        }
    }

    // ---------------------------------------------------------------- 参数

    private void readExtras() {
        Bundle b = getIntent() == null ? null : getIntent().getExtras();
        if (b == null) return;
        String m = str(b, "mode");
        if (m != null) mode = m.toLowerCase(Locale.ROOT);
        if (!"vd".equals(mode)) mode = "writer";
        windowCount = tier((int) num(b, "windows", windowCount));
        radiusDp = num(b, "radius", radiusDp);
        float a = num(b, "alpha", tvAlpha);
        tvAlpha = a < 0f ? 0f : (a > 1f ? 1f : a);
        showOverlay = num(b, "overlay", 0f) != 0f;
        srcFps = (int) num(b, "srcfps", srcFps);
        preferredModeId = (int) num(b, "modeid", preferredModeId);
        clipVerdict = radiusDp > 0.5f ? "outline_on(radius=" + radiusDp + ")" : "off";
    }

    private static int tier(int v) {
        if (v <= 1) return 1;
        if (v <= 2) return 2;
        return 4;
    }

    private static String str(Bundle b, String k) {
        Object v = b.get(k);
        return v == null ? null : String.valueOf(v);
    }

    /** 同时吃 {@code --ei/--ef}（Number）和 {@code --es 18dp}（String），省得每次记 am 的类型。 */
    private static float num(Bundle b, String k, float def) {
        Object v = b.get(k);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(Locale.ROOT)
                    .replace("dp", "").replace("px", "").replace("f", "");
            try {
                return Float.parseFloat(s);
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    // ---------------------------------------------------------------- 布局

    /** windows 个窗口的排布：1/2 → 单行，4 → 2x2。 */
    private View buildStage() {
        LinearLayout stage = new LinearLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        int gap = dp(4);
        int rows = windowCount == 4 ? 2 : 1;
        int cols = windowCount == 1 ? 1 : 2;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < cols; c++) {
                row.addView(newCell(r * cols + c), weighted(gap));
            }
            stage.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        return stage;
    }

    private static LinearLayout.LayoutParams weighted(int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(gap, gap, gap, gap);
        return lp;
    }

    private View newCell(int index) {
        Cell cell = new Cell(index);
        cells.add(cell);
        return cell.build(this);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 一个"桌面窗口"的原型：TextureView + 圆角/alpha + Canvas 兄弟层。
     * 链路只在 {@link #onSurfaceTextureAvailable} 接一次，后面全是被动回调。
     */
    private final class Cell implements TextureView.SurfaceTextureListener {

        final int index;
        final String label;

        TextureView textureView;
        ChromeOverlay chrome;
        volatile boolean tornDown;

        // 每窗口统计
        final FrameStats bufToUpdate = new FrameStats();
        final FrameStats srcInterval = new FrameStats();
        final FrameStats updateToVsync = new FrameStats();
        /** 端到端：producer 时间戳 → 消费这帧的下一帧 vsync（含 HWUI 合成点）。 */
        final FrameStats e2e = new FrameStats();
        /** 已收到 update、等待下一帧 vsync 结算的样本。 */
        volatile long pendingUpdateAtNs;
        volatile long pendingBufferTs;
        long frames;
        long lastBufferTs;
        long lastUpdateUptimeMs;
        volatile boolean gotAnyUpdate;

        // 生产端
        Surface outputSurface;
        WriterProducer producer;
        VirtualDisplay vd;
        Presentation guestPresentation;
        int displayId = -1;
        String launchError = "";

        Cell(int index) {
            this.index = index;
            this.label = "w" + index;
        }

        View build(Context ctx) {
            FrameLayout cell = new FrameLayout(ctx);
            cell.setBackgroundColor(Color.rgb(42, 42, 50));

            TextureView tv = new TextureView(ctx);
            tv.setOpaque(false);
            tv.setAlpha(tvAlpha);
            final float radiusPx = dp(radiusDp);
            if (radiusPx > 0.5f) {
                final float r = radiusPx;
                tv.setOutlineProvider(new ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                    }
                });
                tv.setClipToOutline(true);
            }
            tv.setSurfaceTextureListener(this);
            cell.addView(tv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            textureView = tv;

            chrome = new ChromeOverlay(ctx, index, showOverlay);
            cell.addView(chrome, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            return cell;
        }

        void shutdown() {
            tornDown = true;
            if (producer != null) producer.stopAndWait();
            producer = null;
            try {
                if (vd != null) vd.release();
            } catch (Throwable ignored) {
            }
            vd = null;
            if (guestPresentation != null) {
                try {
                    guestPresentation.dismiss();
                } catch (Throwable ignored) {
                }
            }
            guestPresentation = null;
            if (outputSurface != null) outputSurface.release();
            outputSurface = null;
        }

        // ---- SurfaceTextureListener（主线程）

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
            Log.i(TAG, "PROBE surface_available win=" + index + " view=" + w + "x" + h);
            if ("vd".equals(mode)) startVd(st);
            else startWriter(st);
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            Log.i(TAG, "PROBE surface_resized win=" + index + " view=" + w + "x" + h);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
            Log.i(TAG, "PROBE surface_destroyed win=" + index);
            shutdown();
            return true;    // 不在渲染线程续命，直接释放
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture st) {
            long now = System.nanoTime();
            long ts = st.getTimestamp();
            frames++;
            gotAnyUpdate = true;
            lastUpdateUptimeMs = SystemClock.elapsedRealtime();
            if (ts > 0) {
                long lag = now - ts;
                if (lag >= 0 && lag < 1_000_000_000L) {   // 1s 以上的离谱值（首帧/时钟源差异）不计
                    bufToUpdate.add(lag);
                    hostBufToUpdate.add(lag);
                }
                if (lastBufferTs > 0 && ts > lastBufferTs) {
                    long iv = ts - lastBufferTs;
                    srcInterval.add(iv);
                    hostSrcInterval.add(iv);
                }
                lastBufferTs = ts;
            }
            // "update → 下一帧 vsync"：先挂起，下一帧 Choreographer 回调时由 host 补完
            pendingUpdateAtNs = now;
            pendingBufferTs = ts > 0 ? ts : now;
        }

        // ---- V0a：本进程 ImageWriter → Surface(TextureView)

        void startWriter(SurfaceTexture st) {
            try {
                st.setDefaultBufferSize(VD_W, VD_H);
                outputSurface = new Surface(st);
                producer = new WriterProducer(outputSurface, label, srcFps, index);
                producer.startProducer();
                producerKind = "ImageWriter";
                Log.i(TAG, "PROBE writer_started win=" + index + " fps=" + srcFps);
            } catch (Throwable t) {
                Log.e(TAG, "PROBE writer_fail win=" + index + " err=" + t, t);
                launchError = "writer: " + t.getClass().getSimpleName();
            }
        }

        // ---- V0b：本进程 VirtualDisplay → Surface(TextureView) + 启动 guest Activity

        void startVd(SurfaceTexture st) {
            try {
                st.setDefaultBufferSize(VD_W, VD_H);
                outputSurface = new Surface(st);
                DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
                // 故意**不带 PUBLIC、不带 TRUSTED**：这就是未来正式链路的权限现状。
                VirtualDisplayConfig cfg = new VirtualDisplayConfig.Builder(
                        "MacDeskProbe" + index, VD_W, VD_H, VD_DPI)
                        .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
                        .setSurface(outputSurface)
                        .build();
                vd = dm.createVirtualDisplay(cfg);
                if (vd == null) {
                    launchError = "createVirtualDisplay=null";
                    Log.e(TAG, "PROBE vd_fail win=" + index + " createVirtualDisplay=null");
                    return;
                }
                Display d = vd.getDisplay();
                displayId = d == null ? -1 : d.getDisplayId();
                vdDisplayId = displayId;
                producerKind = "VirtualDisplay";
                Log.i(TAG, "PROBE vd_created win=" + index + " displayId=" + displayId
                        + " refresh=" + (d == null ? 0 : d.getRefreshRate())
                        + " flags=0x" + Integer.toHexString(d == null ? 0 : d.getFlags()));

                // 先放一个进程内 Presentation 保底：如果 Activity 启动不了，
                // 至少能量出「VD → SurfaceTexture」这一段通不通。
                if (d != null) launchPresentation(d);
                // 正式实验：把自己的 probe Activity 扔到那块屏
                launchGuestActivity(displayId);
            } catch (Throwable t) {
                launchError = "vd: " + t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.e(TAG, "PROBE vd_fail win=" + index + " err=" + t, t);
            }
        }

        /** 保底内容源：Presentation 也跑 ProbeGuestView，行为与 Activity 完全一致。 */
        void launchPresentation(Display d) {
            try {
                // Presentation 的窗口类型是 2038（TYPE_APPLICATION_OVERLAY），Activity 自己的
                // Window Context 是 2030；直接拿 Activity 当 Context 会被 WindowManager 拒掉
                // （实测：Window type mismatch）。所以要按目标 display + 目标类型另建 Window Context。
                Context winCtx = createWindowContext(d,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
                ProbeGuestView g = new ProbeGuestView(winCtx);
                g.configure(label, 0);
                guestPresentation = new Presentation(winCtx, d) {
                    @Override
                    protected void onCreate(Bundle saved) {
                        super.onCreate(saved);
                        setContentView(g);
                    }
                };
                guestPresentation.show();
                g.start();
                Log.i(TAG, "PROBE presentation_shown win=" + index + " display=" + d.getDisplayId());
            } catch (Throwable t) {
                Log.w(TAG, "PROBE presentation_fail win=" + index + " err=" + t);
            }
        }

        void launchGuestActivity(int dispId) {
            if (dispId < 0) return;
            try {
                Intent i = new Intent(TextureProbeActivity.this, ProbeGuestActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                                | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        .putExtra("label", label + "-vd")
                        .putExtra("fps", 0);
                ActivityOptions o = ActivityOptions.makeBasic();
                o.setLaunchDisplayId(dispId);
                startActivity(i, o.toBundle());
                launchVerdict = "started_disp" + dispId;
                Log.i(TAG, "PROBE guest_launch win=" + index + " display=" + dispId
                        + " -> startActivity() 不抛异常（是否真落屏看 guest 自己的 PROBE guest 行）");
            } catch (Throwable t) {
                launchVerdict = "throw:" + t.getClass().getSimpleName();
                launchError = "launch: " + t;
                Log.w(TAG, "PROBE guest_launch_fail win=" + index + " display=" + dispId
                        + " err=" + t);
            }
        }

        // ---- HUD 汇总

        String brief() {
            long ageMs = gotAnyUpdate ? SystemClock.elapsedRealtime() - lastUpdateUptimeMs : -1;
            String fill = producer == null ? ""
                    : " fill_p50=" + FrameStats.fmt(producer.fillTime.percentileMs(0.50))
                    + " stall_p95=" + FrameStats.fmt(producer.stall.percentileMs(0.95));
            return label + "[disp=" + displayId
                    + " src_fps=" + FrameStats.fmt(srcInterval.fps())
                    + " lag_p50=" + FrameStats.fmt(bufToUpdate.percentileMs(0.50))
                    + " lag_p95=" + FrameStats.fmt(bufToUpdate.percentileMs(0.95))
                    + " upd2vs_p50=" + FrameStats.fmt(updateToVsync.percentileMs(0.50))
                    + " e2e_p50=" + FrameStats.fmt(e2e.percentileMs(0.50))
                    + fill
                    + " age=" + ageMs + "ms"
                    + " n=" + frames + "]";
        }
    }

    // ---------------------------------------------------------------- V0a 生产端

        /**
         * ImageWriter 合成帧：CPU 把图案填进 {@link Image}，打上时间戳后 queue 给
         * Surface(TextureView)。不调 {@code onImageReleased} 做人工闸：
         * {@code dequeueInputImage()} 在 3 个 buffer 都在途时自己会阻，这才是真实背压；
         * 阻在 dequeue 上的时间就是 release gate 里的 producer stall。
         *
         * <p>为什么不用 {@code HandlerThread + Choreographer}：producer 在自己的线程上
         * 追着队列跑，才能量出「产帧能力」和「消费能力（vsync）」各自的节奏。
         */
        private static final class WriterProducer extends Thread {

            private final Surface surface;
            private final String label;
            private final int fps;
            private final int seed;

            private volatile ImageWriter writer;
            private volatile boolean running;
            /** 单帧 CPU 填充耗时（归因用：writer 到底是不是瓶颈）。 */
            final FrameStats fillTime = new FrameStats(256);
            /** 阻在 dequeueInputImage 上的时间 = producer stall。 */
            final FrameStats stall = new FrameStats(256);
            private int frameNo;

        // 预置图案：底图案只建一次，每帧只改移动带，写入走 bulk IntBuffer
        private int[] pix;
        private int pixW, pixH;
        private int lastBand = -1, lastBandH = -1;

        WriterProducer(Surface surface, String label, int fps, int seed) {
            super("macdesk-writer-" + seed);
            this.surface = surface;
            this.label = label;
            this.fps = fps;
            this.seed = seed;
        }

        void startProducer() {
            running = true;
            start();     // 先起线程，再在线程内建 writer/Handler（ImageWriter.Builder 可在任意线程）
        }

        // 线程入口（start() 继承自 Thread，包一个名字避免混淆）
        @Override
        public void run() {
            try {
                writer = new ImageWriter.Builder(surface)
                        .setImageFormat(PixelFormat.RGBA_8888)
                        .setMaxImages(3)
                        .build();
            } catch (Throwable t) {
                Log.e(TAG, "PROBE writer_setup_fail " + label + " " + t);
                running = false;
                return;
            }
            Log.i(TAG, "PROBE writer_ready " + label + " fps=" + fps);
            long minIntervalNs = fps > 0 ? (long) (1e9 / fps) : 0;
            long lastPost = 0;
            while (running) {
                try {
                    if (fps > 0 && lastPost != 0) {
                        long ahead = System.nanoTime() - lastPost;
                        if (ahead < minIntervalNs) {
                            LockSupport.parkNanos(minIntervalNs - ahead);
                            continue;
                        }
                    }
                    long tDeq = System.nanoTime();
                    Image img = writer.dequeueInputImage();
                    long deqWait = System.nanoTime() - tDeq;
                    if (deqWait > 1_000_000L) stall.add(deqWait);   // >1ms 才算真阻
                    long t0 = System.nanoTime();
                    fill(img);
                    fillTime.add(System.nanoTime() - t0);
                    long ts = System.nanoTime();
                    img.setTimestamp(ts);
                    writer.queueInputImage(img);
                    lastPost = ts;
                    frameNo++;
                } catch (Throwable t) {
                    if (running) Log.w(TAG, "PROBE writer_loop_fail " + label + " " + t);
                    LockSupport.parkNanos(10_000_000L);
                }
            }
        }

        void stopAndWait() {
            running = false;
            try {
                join(1500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (writer != null) {
                try {
                    writer.close();
                } catch (Throwable ignored) {
                }
            }
        }

        /**
         * CPU 合成一张帧：洋红四角（圆角探针）+ 移动白带 + 左侧 12 级彩条。
         *
         * <p>性能够味：底图案只建一次，每帧只刷白带那一小片，
         * 写入用 {@code IntBuffer.put(int[])} 整块落存 —— 逐像素 {@code putInt}
         * 会把 writer 线程钉在 40fps 附近，测不到真实链路上限。
         */
        private void fill(Image img) {
            final int w = img.getWidth(), h = img.getHeight();
            final int rowStride = img.getPlanes()[0].getRowStride();
            final int pixelStride = img.getPlanes()[0].getPixelStride();
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            buf.order(ByteOrder.LITTLE_ENDIAN);

            final int bandH = Math.max(6, h / 26);
            final int band = (int) (frameNo * 9L % Math.max(1, h - bandH));
            final int corner = Math.max(16, Math.min(w, h) / 7);
            final int base = sw(0xFF008CFF);          // 蓝底
            final int magenta = sw(0xFFFF00FF);
            final int white = sw(0xFFFFFFFF);

            if (pix == null || pixW != w || pixH != h) {
                pix = new int[w * h];
                pixW = w;
                pixH = h;
                buildBase(w, h, base, magenta, corner);
                lastBand = -1;                        // 强制重画白带
            }

            // 上一帧白带 → 恢复底色；本帧白带 → 涂白
            if (lastBand >= 0 && lastBand < h) {
                int from = Math.max(0, lastBand), to = Math.min(h, lastBand + lastBandH);
                for (int y = from; y < to; y++) {
                    int off = y * w;
                    for (int x = 0; x < w; x++) pix[off + x] = base;
                }
            }
            for (int y = band; y < Math.min(h, band + bandH); y++) {
                int off = y * w;
                for (int x = 0; x < w; x++) pix[off + x] = white;
            }
            lastBand = band;
            lastBandH = bandH;

            if (pixelStride == 4 && (rowStride & 3) == 0) {
                java.nio.IntBuffer ib = buf.asIntBuffer();
                int cap = ib.limit();
                int rowInts = rowStride >>> 2;
                for (int y = 0; y < h; y++) {
                    int pos = y * rowInts;
                    if (pos + w > cap) break;
                    ib.position(pos);
                    ib.put(pix, y * w, w);
                }
            } else {
                // 少见布局：逐像素按 pixelStride 落存
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        int o = y * rowStride + x * pixelStride;
                        if (o + 3 >= buf.capacity()) break;
                        buf.put(o, (byte) (pix[y * w + x] & 0xFF));
                        buf.put(o + 1, (byte) ((pix[y * w + x] >>> 8) & 0xFF));
                        buf.put(o + 2, (byte) ((pix[y * w + x] >>> 16) & 0xFF));
                        buf.put(o + 3, (byte) ((pix[y * w + x] >>> 24) & 0xFF));
                    }
                }
            }
        }

        /** 底图案：蓝底 + 四角洋红（圆角探针）+ 左侧 12 级彩条。 */
        private void buildBase(int w, int h, int base, int magenta, int corner) {
            for (int y = 0; y < h; y++) {
                boolean topCorner = y < corner;
                boolean botCorner = y >= h - corner;
                for (int x = 0; x < w; x++) {
                    int c;
                    if ((topCorner || botCorner) && (x < corner || x >= w - corner)) {
                        c = magenta;
                    } else if (x < w / 14) {
                        c = sw(hueBars((int) ((y * 12L / h) % 12)));
                    } else {
                        c = base;
                    }
                    pix[y * w + x] = c;
                }
            }
        }

        /**
         * {@code 0xAARRGGBB} → 小端 IntBuffer 里变成 RGBA 字节序。
         * Image 的 RGBA_8888 内存布局是 R,G,B,A；小端下得把 R/B 对调才能对上。
         */
        private static int sw(int argb) {
            return (argb & 0xFF000000)
                    | ((argb & 0x000000FF) << 16)     // B 落到 bit16-23
                    | (argb & 0x0000FF00)             // G 原位
                    | ((argb & 0x00FF0000) >>> 16);   // R 落到 bit0-7
        }

        /** 12 级彩条，肉眼可数。 */
        private static int hueBars(int i) {
            switch (i % 12) {
                case 0: return 0xFFFF0000;
                case 1: return 0xFFFF7F00;
                case 2: return 0xFFFFFF00;
                case 3: return 0xFF00FF00;
                case 4: return 0xFF00FFFF;
                case 5: return 0xFF0000FF;
                case 6: return 0xFF8B00FF;
                case 7: return 0xFFFF00FF;
                case 8: return 0xFF800000;
                case 9: return 0xFF008000;
                case 10: return 0xFF000080;
                default: return 0xFF303030;
            }
        }
    }

    // ---------------------------------------------------------------- HUD 与报告

    private void scheduleVsyncProbe() {
        if (vsyncScheduled) return;
        vsyncScheduled = true;
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                vsyncScheduled = false;
                if (isDestroyed()) return;
                vsyncFrames++;
                if (lastVsyncNs != 0) {
                    hostVsync.add(frameTimeNanos - lastVsyncNs);
                }
                lastVsyncNs = frameTimeNanos;
                if (hud != null) hud.invalidate();   // 每帧请一次绘制，不能只靠 onDraw 自维
                // 结算每个窗口的 "update → 下一帧 vsync" 与端到端延迟
                for (Cell c : cells) {
                    long upAt = c.pendingUpdateAtNs;
                    if (upAt == 0) continue;
                    c.pendingUpdateAtNs = 0;
                    long d1 = frameTimeNanos - upAt;
                    if (d1 >= 0 && d1 < 200_000_000L) {
                        c.updateToVsync.add(d1);
                        hostUpdateToVsync.add(d1);
                    }
                    long e2eNs = frameTimeNanos - c.pendingBufferTs;
                    if (e2eNs >= 0 && e2eNs < 1_000_000_000L) {
                        c.e2e.add(e2eNs);
                    }
                }
                scheduleVsyncProbe();
            }
        });
    }

    /**
     * 固定格式一行。fps 全部用**计数差**算（不靠环形缓冲的时间跨度），
     * 分位数用滑窗环形缓冲 —— 两者分开才能即读瞬时节奏又读尾巴。
     */
    private void logLine() {
        long framesSum = 0;
        StringBuilder winBrief = new StringBuilder();
        for (Cell c : cells) {
            framesSum += c.frames;
            if (winBrief.length() > 0) winBrief.append(' ');
            winBrief.append(c.brief());
        }
        long nowMs = SystemClock.elapsedRealtime();
        double spanS = lastReportElapsedMs < 0 ? 0 : (nowMs - lastReportElapsedMs) / 1000.0;
        double hostFps = spanS > 0 ? (hostFrames - lastReportHostFrames) / spanS : 0;
        double vsFps = spanS > 0 ? (vsyncFrames - lastReportVsyncFrames) / spanS : 0;
        double srcFps = spanS > 0 ? (framesSum - lastReportSrcFrames) / spanS : 0;
        lastReportHostFrames = hostFrames;
        lastReportVsyncFrames = vsyncFrames;
        lastReportSrcFrames = framesSum;
        lastReportElapsedMs = nowMs;

        Display d = getDisplay();
        Log.i(TAG, "PROBE mode=" + mode + " windows=" + windowCount
                + " host_fps=" + FrameStats.fmt(hostFps)
                + " host_vsync=" + FrameStats.fmt(vsFps)
                + " src_fps=" + FrameStats.fmt(srcFps)
                + " buf_to_update_p50=" + FrameStats.fmt(hostBufToUpdate.percentileMs(0.50)) + "ms"
                + " buf_to_update_p95=" + FrameStats.fmt(hostBufToUpdate.percentileMs(0.95)) + "ms"
                + " src_interval_p50=" + FrameStats.fmt(hostSrcInterval.percentileMs(0.50)) + "ms"
                + " src_interval_p95=" + FrameStats.fmt(hostSrcInterval.percentileMs(0.95)) + "ms"
                + " upd2vsync_p50=" + FrameStats.fmt(hostUpdateToVsync.percentileMs(0.50)) + "ms"
                + " upd2vsync_p95=" + FrameStats.fmt(hostUpdateToVsync.percentileMs(0.95)) + "ms"
                + " frames=" + framesSum
                + " producer=" + producerKind
                + " display_refresh=" + FrameStats.fmt(d == null ? 0 : d.getRefreshRate())
                + " | " + winBrief);
    }

    /**
     * HUD 直接画在窗口最上层（TextureView 的"canvas overlay"对头），
     * 数字每帧重画，不用 XML、不用 TextView。
     */
    private final class HudView extends View {
        private final Paint bg = new Paint();
        private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mono = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long lastHudFrame;
        /** HUD 文字 5Hz 刷新就够读；每帧重算 brief() 会把测量本身变成负载。 */
        private String head1 = "";
        private String head2 = "";
        private String[] lines = new String[0];
        private String foot = "";
        private final Handler refreshH = new Handler(Looper.getMainLooper());
        private final Runnable refresh = new Runnable() {
            @Override
            public void run() {
                StringBuilder sb = new StringBuilder();
                for (Cell c : cells) sb.append(c.brief()).append('\n');
                lines = sb.toString().split("\n");
                head1 = "TextureProbe mode=" + mode + " win=" + windowCount
                        + " r=" + (int) radiusDp + "dp a=" + tvAlpha
                        + " ovl=" + (showOverlay ? 1 : 0)
                        + " elapsed=" + ((SystemClock.elapsedRealtime() - startedElapsedMs) / 1000) + "s";
                head2 = "host_fps=" + FrameStats.fmt(hostDraw.fps())
                        + " vsync=" + FrameStats.fmt(hostVsync.fps())
                        + " src_fps=" + FrameStats.fmt(hostSrcInterval.fps())
                        + " lag_p50/p95="
                        + FrameStats.fmt(hostBufToUpdate.percentileMs(0.50)) + "/"
                        + FrameStats.fmt(hostBufToUpdate.percentileMs(0.95)) + "ms"
                        + " upd2vs_p50=" + FrameStats.fmt(hostUpdateToVsync.percentileMs(0.50)) + "ms";
                foot = "clip=" + clipVerdict + " launch=" + launchVerdict
                        + (cells.isEmpty() ? "" : " err=" + cells.get(0).launchError);
                refreshH.postDelayed(this, 200L);
            }
        };

        HudView() {
            super(TextureProbeActivity.this);
            txt.setColor(0xFF7CFFB2);
            txt.setTextSize(sp(13));
            mono.setColor(0xFFFFFFFF);
            mono.setTextSize(sp(13));
            refreshH.post(refresh);
        }

        private float sp(float v) {
            return v * getResources().getDisplayMetrics().scaledDensity;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            long now = System.nanoTime();
            if (lastHudFrame != 0) hostDraw.add(now - lastHudFrame);
            lastHudFrame = now;
            hostFrames++;

            float y = sp(18);
            bg.setColor(0xE6101014);
            canvas.drawRect(0, 0, getWidth(), sp(120), bg);

            canvas.drawText(head1, sp(8), y, mono);
            y += sp(18);
            canvas.drawText(head2, sp(8), y, txt);
            y += sp(18);
            for (String line : lines) {
                canvas.drawText(line, sp(8), y, mono);
                y += sp(17);
            }
            canvas.drawText(foot, sp(8), Math.min(y + sp(2), getHeight() - sp(4)), txt);

            scheduleVsyncProbe();
            postInvalidateOnAnimation();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            refreshH.removeCallbacks(refresh);
        }
    }

    /**
     * Canvas 兄弟层：标题栏 + 边框 + （可选）不透明遮挡条。
     * 画在 TextureView **之后**（z 序更高），能不能盖住它就是 V0a 第 4 问。
     */
    private static final class ChromeOverlay extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int index;
        private final boolean overlay;

        ChromeOverlay(Context c, int index, boolean overlay) {
            super(c);
            this.index = index;
            this.overlay = overlay;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            final int w = getWidth(), h = getHeight();
            final int bar = Math.max(20, h / 9);

            p.setStyle(Paint.Style.FILL);
            p.setColor(index % 2 == 0 ? 0xEE20242C : 0xEE2C2020);
            canvas.drawRect(0, 0, w, bar, p);                 // 标题栏
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp2(this, 2));
            p.setColor(0xFFFFD54F);
            canvas.drawRect(0, 0, w, h, p);                   // 边框

            if (overlay) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF111111);                       // 完全不透明
                canvas.drawRect(0, h / 2f - bar / 2f, w, h / 2f + bar / 2f, p);
                p.setColor(0xFFFF5252);
                p.setTextSize(bar * 0.7f);
                canvas.drawText("OPAQUE OVERLAY", dp2(this, 6), h / 2f + bar * 0.25f, p);
            }
        }

        private static float dp2(View v, float d) {
            return d * v.getResources().getDisplayMetrics().density;
        }
    }
}
