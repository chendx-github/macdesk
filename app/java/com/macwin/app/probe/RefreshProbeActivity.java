package com.macwin.app.probe;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Presentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ticket 01 / V1：刷新率实测。依次建 3 块虚拟屏（request 120 / 60 / 0），外加一块
 * legacy {@code createVirtualDisplay} 做对照，量：
 *
 * <pre>
 *   request → Display.getRefreshRate() / Display.Mode / supportedModes
 *           → ImageReader 实际收到帧的节奏（= SurfaceFlinger 在这块屏上的真实产帧率）
 *           → 屏上 guest 自己的 onDraw 节奏
 * </pre>
 *
 * <p>内容源用 V0b 实测可行的那条路：<b>进程内 Presentation</b>（不需要任何特权）。
 * 自家 Activity 靠 {@code setLaunchDisplayId} 落不到非 TRUSTED 的私屏上（实测
 * SecurityException），所以本文件也顺手把那个结论当对照打出来（{@code own_launch=}）。
 *
 * <p>注意：无 root、非 priv-app 的普通安装拿不到 ADD_TRUSTED_DISPLAY，本实验所有屏都是
 * OWN_CONTENT_ONLY 的普通虚拟屏 —— {@code setRequestedRefreshRate} 在这个身份下能不能生效，
 * 正是本 ticket 要量的事。
 */
public class RefreshProbeActivity extends Activity {

    private static final String TAG = "MacDeskProbe";

    private static final int W = 720, H = 1280, DPI = 160;
    private static final int[] REQUESTED = {120, 60, 0};
    /** 建屏 + Presentation 起画的时间。 */
    private static final long SETTLE_MS = 1500L;
    /** 每个 request 的采样窗口。 */
    private static final long MEASURE_MS = 3500L;

    private static final class Slot {
        final int request;
        final boolean modern;
        VirtualDisplay vd;
        ImageReader reader;
        HandlerThread ht;
        Presentation pres;
        ProbeGuestView guest;
        int displayId = -1;
        float apiRefresh = 0f;
        String mode = "-";
        String modes = "-";
        String ownLaunch = "-";
        final AtomicLong frames = new AtomicLong();
        final FrameStats vdInterval = new FrameStats();
        volatile long lastStamp;
        long measureStartFrames;
        long measureStartMs;
        /** 测量窗口结束时冻结下来的 reader 帧率（-1 = 还没结算）。 */
        double finalReaderFps = -1;
        /** 这块屏上真正在产帧的内容源：presentation / activity / none。 */
        String guestSource = "none";
        /** 测完并已释放的轮次不再进周期报表（否则 fps 会被释放后的空行时间稀释）。 */
        volatile boolean done;

        Slot(int request, boolean modern) {
            this.request = request;
            this.modern = modern;
        }

        /** 采样窗口内的 reader（= SurfaceFlinger 往这块 VD 合成输出）帧率。 */
        double readerFpsNow() {
            long ms = SystemClock.elapsedRealtime() - measureStartMs;
            return ms <= 0 ? 0 : (frames.get() - measureStartFrames) * 1000.0 / ms;
        }

        double readerFpsReported() {
            return finalReaderFps >= 0 ? finalReaderFps : readerFpsNow();
        }

        String describe() {
            return (modern ? "modern" : "legacy") + " request=" + request
                    + " actual=" + FrameStats.fmt(apiRefresh)
                    + " reader_fps=" + FrameStats.fmt(readerFpsReported())
                    + " guest(" + guestSource + ")_fps="
                    + FrameStats.fmt(guest == null ? 0 : guest.stats().fps());
        }
    }

    private final List<Slot> slots = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private long startedAt;
    private Hud hud;

    private final Runnable report = new Runnable() {
        @Override
        public void run() {
            for (Slot s : slots) {
                if (s.vd == null || s.done) continue;
                Log.i(TAG, "PROBE refresh request=" + s.request
                        + (s.modern ? " api=VirtualDisplayConfig" : " api=legacy")
                        + " actual=" + FrameStats.fmt(s.apiRefresh)
                        + " mode=" + s.mode
                        + " reader_fps=" + FrameStats.fmt(s.readerFpsReported())
                        + " guest(" + s.guestSource + ")_fps="
                        + FrameStats.fmt(s.guest == null ? 0 : s.guest.stats().fps())
                        + " displayId=" + s.displayId);
            }
            main.postDelayed(this, 2000L);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        startedAt = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(10, 12, 16));
        setContentView(root);
        hud = new Hud(this);
        root.addView(hud, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        Log.i(TAG, "PROBE refresh_start sdk=" + Build.VERSION.SDK_INT
                + " main_display=" + getDisplay().getDisplayId()
                + " main_refresh=" + FrameStats.fmt(getDisplay().getRefreshRate()));
        main.postDelayed(report, 2000L);
        runStep(0);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(report);
        for (Slot s : slots) release(s);
        super.onDestroy();
    }

    /**
     * 串行跑一轮：前 3 轮走 {@code VirtualDisplayConfig.setRequestedRefreshRate}（120/60/0），
     * 第 4 轮走 legacy {@code createVirtualDisplay}。每轮：建屏 → 上 guest → 静置 →
     * 清零 → 采 MEASURE_MS → 打一行 → 释放 → 下一轮。
     */
    private void runStep(int idx) {
        if (idx >= REQUESTED.length + 1) {
            main.removeCallbacks(report);
            logSummary();
            return;
        }
        final boolean modern = idx < REQUESTED.length;
        final int req = modern ? REQUESTED[idx] : 60;
        final Slot s = new Slot(req, modern);
        slots.add(s);
        hud.invalidate();
        Log.i(TAG, "PROBE refresh_step " + (idx + 1) + "/" + (REQUESTED.length + 1)
                + " request=" + req + (modern ? " api=VirtualDisplayConfig" : " api=legacy"));
        if (!create(s)) {
            main.postDelayed(() -> runStep(idx + 1), 500L);
            return;
        }
        main.postDelayed(() -> {            // 静置结束：把计数器归零，开始算窗口
            s.measureStartFrames = s.frames.get();
            s.measureStartMs = SystemClock.elapsedRealtime();
        }, SETTLE_MS);
        main.postDelayed(() -> {            // 采样结束：冻结数字 → 打一行 → 释放 → 下一轮
            long ms = SystemClock.elapsedRealtime() - s.measureStartMs;
            s.finalReaderFps = s.readerFpsNow();   // 必须在 release 之前冻结
            long readerFrames = s.frames.get() - s.measureStartFrames;
            s.done = true;
            Log.i(TAG, "PROBE refresh request=" + s.request
                    + (s.modern ? " api=VirtualDisplayConfig" : " api=legacy")
                    + " actual=" + FrameStats.fmt(s.apiRefresh)
                    + " mode=" + s.mode
                    + " supportedModes=" + s.modes
                    // reader_fps = SurfaceFlinger 往这块 VD 输出面合成帧的速率（= 该屏实际产帧能力）
                    + " reader_fps=" + FrameStats.fmt(s.finalReaderFps)
                    + " reader_interval " + s.vdInterval.p50p95()
                    // guest_fps = 屏上内容自己 onDraw 的速率（102 与 60 对比就能看出它是不是 vsync 受限）
                    + " guest_source=" + s.guestSource
                    + " guest_fps=" + FrameStats.fmt(s.guest == null ? 0 : s.guest.stats().fps())
                    + " guest_interval " + (s.guest == null ? "-" : s.guest.stats().p50p95())
                    + " own_launch=" + s.ownLaunch
                    + " displayId=" + s.displayId
                    + " frames=" + readerFrames
                    + " window=" + ms + "ms");
            hud.invalidate();
            release(s);
            main.postDelayed(() -> runStep(idx + 1), 800L);
        }, SETTLE_MS + MEASURE_MS);
    }

    /** 建 ImageReader + 虚拟屏 + Presentation guest；失败时把原因打进日志。 */
    private boolean create(Slot s) {
        try {
            s.ht = new HandlerThread("probe-vd-" + s.request);
            s.ht.start();
            s.reader = ImageReader.newInstance(W, H, android.graphics.PixelFormat.RGBA_8888, 3);
            s.reader.setOnImageAvailableListener(r -> drain(r, s), new Handler(s.ht.getLooper()));
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            String name = (s.modern ? "MacDeskRq" : "MacDeskLegacy") + s.request;
            if (s.modern) {
                VirtualDisplayConfig.Builder b = new VirtualDisplayConfig.Builder(name, W, H, DPI)
                        .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
                        .setSurface(s.reader.getSurface());
                if (s.request > 0) b.setRequestedRefreshRate(s.request);
                s.vd = dm.createVirtualDisplay(b.build());
            } else {
                s.vd = dm.createVirtualDisplay(name, W, H, DPI, s.reader.getSurface(),
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
            }
            if (s.vd == null) {
                Log.e(TAG, "PROBE refresh_fail request=" + s.request
                        + " createVirtualDisplay=null api=" + (s.modern ? "modern" : "legacy"));
                return false;
            }
            Display d = s.vd.getDisplay();
            s.displayId = d == null ? -1 : d.getDisplayId();
            s.apiRefresh = d == null ? 0f : d.getRefreshRate();
            s.mode = d == null ? "-" : modeOf(d);
            s.modes = modesOf(d);
            Log.i(TAG, "PROBE refresh_created request=" + s.request + " displayId=" + s.displayId
                    + " actual=" + FrameStats.fmt(s.apiRefresh) + " mode=" + s.mode
                    + " supportedModes=" + s.modes);
            showGuest(s, d);
            tryOwnLaunch(s, d);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "PROBE refresh_fail request=" + s.request + " err=" + t, t);
            s.ownLaunch = "create-failed:" + t.getClass().getSimpleName();
            return false;
        }
    }

    /** 数 ImageReader 收到的帧 —— 这就是 SurfaceFlinger 在这块屏上的真实合成节奏。 */
    private static void drain(ImageReader r, Slot s) {
        Image img;
        while ((img = r.acquireNextImage()) != null) {
            try {
                long stamp = img.getTimestamp();
                long basis = stamp > 0 ? stamp : System.nanoTime();
                if (s.lastStamp != 0 && basis > s.lastStamp) s.vdInterval.add(basis - s.lastStamp);
                s.lastStamp = basis;
                s.frames.incrementAndGet();
            } catch (Throwable ignored) {
            } finally {
                img.close();
            }
        }
    }

    /** 在目标屏上放一个 Presentation，里面跑 {@link ProbeGuestView}（不限速，追屏的 vsync）。 */
    private void showGuest(Slot s, Display d) {
        if (d == null) return;
        try {
            Context winCtx = createWindowContext(d,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            ProbeGuestView g = new ProbeGuestView(winCtx);
            // 定时器驱动 + 120fps：主线程 Choreographer 永远跟着 display 0 的 vsync，
            // 用它产帧就永远看不到 120，得让 producer 自己跑快一档。
            g.configure("rq" + s.request, 120, true);
            s.guest = g;
            s.guestSource = "presentation";
            s.pres = new Presentation(winCtx, d) {
                @Override
                protected void onCreate(Bundle saved) {
                    super.onCreate(saved);
                    setContentView(g);
                }
            };
            s.pres.show();
            g.start();
        } catch (Throwable t) {
            Log.w(TAG, "PROBE refresh_guest_fail request=" + s.request + " err=" + t);
        }
    }

    /** 顺手对照：自家 uid 能不能把 Activity 扔上这块屏（V0b 已知会被拒）。 */
    private void tryOwnLaunch(Slot s, Display d) {
        if (d == null || s.displayId < 0) return;
        try {
            Intent i = new Intent(this, ProbeGuestActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    .putExtra("label", "own" + s.request)
                    .putExtra("fps", 0);
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setLaunchDisplayId(s.displayId);
            startActivity(i, o.toBundle());
            s.ownLaunch = "started";
        } catch (Throwable t) {
            s.ownLaunch = t.getClass().getSimpleName();
        }
    }

    private void release(Slot s) {
        if (s.guest != null) s.guest.stop();
        if (s.pres != null) {
            try {
                s.pres.dismiss();
            } catch (Throwable ignored) {
            }
        }
        if (s.vd != null) {
            try {
                s.vd.release();
            } catch (Throwable ignored) {
            }
        }
        if (s.reader != null) {
            try {
                s.reader.close();
            } catch (Throwable ignored) {
            }
        }
        if (s.ht != null) s.ht.quitSafely();
    }

    private static String modeOf(Display d) {
        Display.Mode m = d.getMode();
        return m == null ? "-" : m.getPhysicalWidth() + "x" + m.getPhysicalHeight()
                + "@" + FrameStats.fmt(m.getRefreshRate());
    }

    private static String modesOf(Display d) {
        if (d == null) return "-";
        StringBuilder sb = new StringBuilder("[");
        for (Display.Mode m : d.getSupportedModes()) {
            if (sb.length() > 1) sb.append(' ');
            sb.append((int) m.getRefreshRate());
        }
        return sb.append(']').toString();
    }

    private void logSummary() {
        StringBuilder sb = new StringBuilder();
        for (Slot s : slots) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append("rq").append(s.request).append(s.modern ? "M" : "L")
                    .append(": actual=").append(FrameStats.fmt(s.apiRefresh))
                    .append(" mode=").append(s.mode)
                    .append(" reader=").append(FrameStats.fmt(s.readerFpsReported()))
                    .append(" guest(").append(s.guestSource).append(")=")
                    .append(FrameStats.fmt(s.guest == null ? 0 : s.guest.stats().fps()))
                    .append(" own=").append(s.ownLaunch);
        }
        Log.i(TAG, "PROBE refresh summary elapsed="
                + ((SystemClock.elapsedRealtime() - startedAt) / 1000) + "s " + sb);
    }

    /** 简单 HUD：把每块屏的 request→actual 摆出来，方便截图留证。 */
    private static final class Hud extends View {
        private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bg = new Paint();
        private final RefreshProbeActivity host;

        Hud(RefreshProbeActivity host) {
            super(host);
            this.host = host;
            txt.setColor(0xFF7CFFB2);
            txt.setTextSize(15 * host.getResources().getDisplayMetrics().scaledDensity);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            final float sd = host.getResources().getDisplayMetrics().scaledDensity;
            bg.setColor(0xE60E1014);
            canvas.drawRect(0, 0, getWidth(), 150 * sd, bg);
            float y = 20 * sd;
            canvas.drawText("RefreshProbe — request 120/60/0 (VirtualDisplayConfig) + legacy",
                    10, y, txt);
            y += 22 * sd;
            for (Slot s : host.slots) {
                canvas.drawText(s.describe(), 10, y, txt);
                y += 19 * sd;
            }
            postInvalidateOnAnimation();
        }
    }
}
