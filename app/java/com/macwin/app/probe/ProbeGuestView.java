package com.macwin.app.probe;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;

/**
 * 跑在虚拟屏（或 Presentation）上的动画内容：**自己画自己**，不依赖主流程任何 View。
 *
 * <p>为什么长得这样：
 * <ul>
 *   <li>四个角是实心洋红方块 —— 宿主侧 {@code clipToOutline} 有没有真的裁掉内容，
 *       看这四个角在不在就知道；</li>
 *   <li>整体是高饱和纯色 + 移动白带 + 左侧色条渐变 —— {@code setAlpha} 有没有生效、
 *       上层 Canvas overlay 有没有遮住，肉眼和截图都能立刻分辨；</li>
 *   <li>帧号/时间戳直接画在上面 —— 两张截图帧号不同就证明画面在推进，不是静止一帧。</li>
 * </ul>
 *
 * <p>产帧方式：{@code targetFps <= 0} 时每个 vsync 都 invalidate（尽量跑满该屏刷新率）；
 * 否则按 targetFps 限速，用来做 120/60 对比实验。
 */
public final class ProbeGuestView extends View {

    private final Paint solid = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final FrameStats drawStats = new FrameStats();

    private String label = "guest";
    private int targetFps;              // 0 / 负数 = 跟随 vsync
    private boolean timerDriven;        // 用定时器强行推帧（不跟随 vsync）
    private int baseColor = Color.rgb(0, 140, 255);

    private boolean running;
    private long lastDrawNs;
    private long startedAtMs;

    private final Choreographer choreographer = Choreographer.getInstance();
    @SuppressLint("Choreographer-PostCallback")
    private final Choreographer.FrameCallback tick = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) return;
            long now = System.nanoTime();
            if (targetFps <= 0 || lastDrawNs == 0
                    || now - lastDrawNs >= (long) (1e9 / targetFps) - 1_000_000L) {
                invalidate();
            }
            choreographer.postFrameCallback(this);
        }
    };

    public ProbeGuestView(Context context) {
        super(context);
        text.setColor(Color.WHITE);
        text.setTextSize(sp(15));
        setKeepScreenOn(true);
    }

    private float sp(float v) {
        return v * getResources().getDisplayMetrics().scaledDensity;
    }

    /** {@code fps<=0} 表示不限速（跟随所在屏的 vsync）。 */
    public void configure(String label, int fps) {
        configure(label, fps, false);
    }

    /**
     * {@code timerDriven=true} 时用定时器推帧而不是追 vsync。
     * 测 VD 刷新率时必需：主线程 Choreographer 永远只跟着 display 0 的 vsync，
     * 用它产帧就永远看不到 120 —— 得让 producer 自己跑得比 vsync 快，
     * 才能看出 SurfaceFlinger 到底接不接 120。
     */
    public void configure(String label, int fps, boolean timerDriven) {
        this.label = label == null ? "guest" : label;
        this.targetFps = fps;
        this.timerDriven = timerDriven;
        int h = Math.abs(this.label.hashCode()) % 360;
        baseColor = Color.HSVToColor(255, new float[]{h, 0.85f, 0.95f});
        invalidate();
    }

    public void start() {
        if (running) return;
        running = true;
        startedAtMs = SystemClock.elapsedRealtime();
        lastDrawNs = 0;
        if (timerDriven && targetFps > 0) {
            timer.post(tickTimer);
        } else {
            choreographer.postFrameCallback(tick);
        }
    }

    public void stop() {
        running = false;
        choreographer.removeFrameCallback(tick);
        timer.removeCallbacks(tickTimer);
    }

    private final android.os.Handler timer =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable tickTimer = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            invalidate();
            long period = Math.max(1L, Math.round(1000.0 / targetFps));
            timer.postDelayed(this, period);
        }
    };

    public long uptimeMs() {
        return startedAtMs == 0 ? 0 : SystemClock.elapsedRealtime() - startedAtMs;
    }

    public long frameCount() {
        return drawStats.count();
    }

    /** guest 自己 onDraw 的间隔统计（≈ 该屏实际能给的节奏）。 */
    public FrameStats stats() {
        return drawStats;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = System.nanoTime();
        if (lastDrawNs != 0) drawStats.add(now - lastDrawNs);
        lastDrawNs = now;

        final int w = getWidth(), h = getHeight();
        final long index = drawStats.count();

        canvas.drawColor(baseColor);

        // 四角洋红方块：圆角裁剪的探针
        int corner = Math.max(16, Math.min(w, h) / 7);
        solid.setColor(Color.MAGENTA);
        solid.setStyle(Paint.Style.FILL);
        canvas.drawRect(0, 0, corner, corner, solid);
        canvas.drawRect(w - corner, 0, w, corner, solid);
        canvas.drawRect(0, h - corner, corner, h, solid);
        canvas.drawRect(w - corner, h - corner, w, h, solid);

        // 移动白带：证明帧在推进（截图对比用）
        int band = (int) (index * 9L % Math.max(1, h));
        solid.setColor(Color.WHITE);
        canvas.drawRect(0, band, w, band + Math.max(6, h / 26), solid);

        // 左侧色条：帧号低位 → 色相，肉眼可数
        int rows = 12;
        for (int i = 0; i < rows; i++) {
            float hue = ((index + i) % rows) / (float) rows * 360f;
            solid.setColor(Color.HSVToColor(new float[]{hue, 0.9f, 1f}));
            float cw = w / 14f;
            canvas.drawRect(0, i * h / (float) rows, cw, (i + 1) * h / (float) rows, solid);
        }

        text.setTextSize(sp(15));
        String l1 = label + "  #" + index;
        String l2 = "guest_fps=" + FrameStats.fmt(drawStats.fps())
                + " tgt=" + (targetFps <= 0 ? "vsync" : targetFps);
        String l3 = "t=" + uptimeMs() + "ms";
        canvas.drawText(l1, w / 6f, h * 0.34f, text);
        canvas.drawText(l2, w / 6f, h * 0.34f + sp(20), text);
        canvas.drawText(l3, w / 6f, h * 0.34f + sp(40), text);
        // 边框：贴边的白线被裁掉多少，也能反推裁剪半径
        solid.setStyle(Paint.Style.STROKE);
        solid.setStrokeWidth(Math.max(2f, w / 160f));
        solid.setColor(Color.BLACK);
        canvas.drawRect(0, 0, w, h, solid);
    }
}
