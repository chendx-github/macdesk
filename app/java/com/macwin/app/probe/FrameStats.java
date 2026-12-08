package com.macwin.app.probe;

import java.util.Arrays;

/**
 * 帧间隔/延迟的环形缓冲，算 P50/P95/P99 与 fps。
 *
 * <p>样本一律存<b>纳秒</b>（{@link System#nanoTime()} 差值），打印时才换算成 ms，
 * 避免中途多次单位转换造成误差。环形缓冲满后覆盖最老的样本，
 * {@link #percentileMs(double)} 每次会拷一份出来排序（样本 ≤ 容量，2s 一次，够便宜）。
 *
 * <p>只用于 ticket 01 的实验台，不进主流程。
 */
public final class FrameStats {

    /** 常见容量：2 秒 120fps 约 240 个样本，留一点余量。 */
    public static final int DEFAULT_CAP = 512;

    private final long[] ring;
    private final long[] tsRing;    // 与 ring 同位的采样时刻（算滑窗 fps 用）
    private final long[] scratch;   // percentileMs 复用，避免每帧分配
    private int head;       // 下一个写入位置
    private int filled;     // 当前有效样本数
    private long total;     // 历史累计样本数（用于"累计帧数"）

    public FrameStats() {
        this(DEFAULT_CAP);
    }

    public FrameStats(int capacity) {
        ring = new long[Math.max(8, capacity)];
        tsRing = new long[ring.length];
        scratch = new long[ring.length];
    }

    /** 记一个样本（纳秒）。内部自带时间戳，用于 fps 计算。 */
    public synchronized void add(long nanos) {
        ring[head] = nanos;
        tsRing[head] = System.nanoTime();
        head = (head + 1) % ring.length;
        if (filled < ring.length) filled++;
        total++;
    }

    public synchronized long count() {
        return total;
    }

    public synchronized void reset() {
        head = 0;
        filled = 0;
        total = 0;
    }

    /**
     * 平均帧率：只看缓冲里<b>还在</b>的那段样本。环形覆盖后跨度会一直变大，
     * 若用"最早一次 add"做起点，fps 会随时间看起来在掉 —— 那不是真的掉帧。
     */
    public synchronized double fps() {
        if (filled < 2) return 0.0;
        int oldest = (head - filled + ring.length) % ring.length;
        int newest = (head - 1 + ring.length) % ring.length;
        double span = (tsRing[newest] - tsRing[oldest]) / 1e9;
        return span <= 0 ? 0.0 : (filled - 1) / span;
    }

    /** p 取 0..1，例如 0.5 / 0.95 / 0.99。没有样本返回 -1。 */
    public synchronized double percentileMs(double p) {
        if (filled == 0) return -1.0;
        // 环形缓冲里逻辑顺序无关紧要，分位数只看数值分布
        System.arraycopy(ring, 0, scratch, 0, filled);
        Arrays.sort(scratch, 0, filled);
        int idx = (int) Math.round(p * (filled - 1));
        if (idx < 0) idx = 0;
        if (idx > filled - 1) idx = filled - 1;
        return scratch[idx] / 1e6;
    }

    /** 给 HUD / logcat 用的统一格式：{@code p50=1.23ms p95=4.56ms}。 */
    public synchronized String p50p95() {
        return "p50=" + fmt(percentileMs(0.50)) + "ms p95=" + fmt(percentileMs(0.95)) + "ms";
    }

    public synchronized String summary() {
        return "fps=" + fmt(fps()) + " " + p50p95()
                + " p99=" + fmt(percentileMs(0.99)) + "ms n=" + total;
    }

    static String fmt(double v) {
        if (v < 0 || Double.isNaN(v) || Double.isInfinite(v)) return "-";
        return String.format("%.2f", v);
    }
}
