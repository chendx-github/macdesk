package com.macwin.app;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

/**
 * 共享绘制工具：密度换算、画笔、颜色 alpha 组合。
 * 所有窗口/桌面 chrome 都由 Canvas 在本类提供的画笔上自绘（硬件加速画布 = GPU 渲染）。
 */
final class Ui {
    final float d; // density

    final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** 专用于 drawBitmap 的画笔：带 FILTER_BITMAP，且不会被其它绘制改掉 alpha */
    final Paint bitmap = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    final Typeface mono = Typeface.create("monospace", Typeface.NORMAL);

    Ui(float density) {
        this.d = density;
        stroke.setStyle(Paint.Style.STROKE);
    }

    float dp(float v) {
        return v * d;
    }

    static int alpha(int color, int a) {
        return (color & 0x00FFFFFF) | ((a & 0xFF) << 24);
    }

    static int mix(int c1, int c2, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a1 = (c1 >>> 24), a2 = (c2 >>> 24);
        int r = (int) (((c1 >> 16) & 0xFF) + (((c2 >> 16) & 0xFF) - ((c1 >> 16) & 0xFF)) * t);
        int g = (int) (((c1 >> 8) & 0xFF) + (((c2 >> 8) & 0xFF) - ((c1 >> 8) & 0xFF)) * t);
        int b = (int) ((c1 & 0xFF) + ((c2 & 0xFF) - (c1 & 0xFF)) * t);
        int a = (int) (a1 + (a2 - a1) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    void roundRect(Canvas c, RectF r, float radius, int color) {
        fill.setShader(null);
        fill.setColor(color);
        c.drawRoundRect(r, radius, radius, fill);
    }

    void roundRect(Canvas c, float l, float t, float rr, float b, float radius, int color) {
        fill.setShader(null);
        fill.setColor(color);
        c.drawRoundRect(l, t, rr, b, radius, radius, fill);
    }

    void circle(Canvas c, float cx, float cy, float radius, int color) {
        fill.setShader(null);
        fill.setColor(color);
        c.drawCircle(cx, cy, radius, fill);
    }

    // ---------------------------------------------------------------- 渐变
    // 说明：部分 ROM（如 HyperOS 的 HWUI/Vulkan 路径）会把 Skia 着色器里的颜色再做一次
    // sRGB->linear 转换，导致暗色渐变压得几乎全黑，而纯色填充不受影响。
    // 因此这里所有“渐变”都改成纯色分带 / 同心圆叠加，跨设备行为一致。

    private void band(Canvas c, float l, float t, float r, float b, int c0, int c1) {
        if (r <= l || b <= t) return;
        float hpx = b - t;
        int bands = (int) Math.max(6f, Math.min(160f, hpx / Math.max(2f, dp(2.5f))));
        fill.setShader(null);
        for (int i = 0; i < bands; i++) {
            float y0 = t + hpx * i / bands;
            float y1 = t + hpx * (i + 1) / bands;
            fill.setColor(mix(c0, c1, (i + 0.5f) / bands));
            c.drawRect(l, y0, r, y1 + 0.75f, fill);
        }
    }

    /** 竖向渐变（纯色分带实现）。 */
    void vGradient(Canvas c, float l, float t, float r, float b, int c0, int c1) {
        band(c, l, t, r, b, c0, c1);
    }

    /** 多停靠点竖向渐变。 */
    void vGradientStops(Canvas c, float l, float t, float r, float b, int[] colors, float[] stops) {
        if (r <= l || b <= t) return;
        float hpx = b - t;
        int bands = (int) Math.max(6f, Math.min(180f, hpx / Math.max(2f, dp(2.2f))));
        fill.setShader(null);
        for (int i = 0; i < bands; i++) {
            float y0 = t + hpx * i / bands;
            float y1 = t + hpx * (i + 1) / bands;
            fill.setColor(sampleStops(colors, stops, (i + 0.5f) / bands));
            c.drawRect(l, y0, r, y1 + 0.75f, fill);
        }
    }

    /** 圆角矩形竖向渐变。 */
    void vGradientRound(Canvas c, RectF rect, float radius, int c0, int c1) {
        Path p = new Path();
        p.addRoundRect(rect, radius, radius, Path.Direction.CW);
        int sc = c.save();
        c.clipPath(p);
        band(c, rect.left, rect.top, rect.right, rect.bottom, c0, c1);
        c.restoreToCount(sc);
    }

    /**
     * 径向柔光：同心圆叠加，每圈的增量透明度按线性衰减反推，使得中心累计 alpha ≈ maxAlpha。
     */
    void radialGlow(Canvas c, float cx, float cy, float radius, int rgb, int rings, int maxAlpha) {
        float prev = 0f;
        fill.setShader(null);
        for (int k = 0; k < rings; k++) {
            float target = maxAlpha * (k + 1) / (float) rings / 255f;
            float add = (target - prev) / Math.max(0.0001f, 1f - prev);
            prev = target;
            float rr = radius * (rings - k) / (float) rings;
            fill.setColor(alpha(rgb, Math.round(Math.max(0f, Math.min(1f, add)) * 255f)));
            c.drawCircle(cx, cy, rr, fill);
        }
    }

    static int sampleStops(int[] colors, float[] stops, float t) {
        t = Math.max(0f, Math.min(1f, t));
        for (int i = 1; i < colors.length; i++) {
            if (t <= stops[i]) {
                float span = stops[i] - stops[i - 1];
                float f = span <= 0f ? 0f : (t - stops[i - 1]) / span;
                return mix(colors[i - 1], colors[i], f);
            }
        }
        return colors[colors.length - 1];
    }

    /** 软阴影：HW 画布不支持 BlurMaskFilter，用多层叠加矩形近似（GPU 友好）。 */
    void softShadow(Canvas c, RectF r, float radius, float spreadDp, float dyDp, int alphaPerStep) {
        int steps = 9;
        fill.setShader(null);
        for (int i = steps; i >= 1; i--) {
            float grow = dp(spreadDp) * i / steps;
            fill.setColor(Ui.alpha(0xFF000000, alphaPerStep));
            c.drawRoundRect(r.left - grow, r.top - grow + dp(dyDp),
                    r.right + grow, r.bottom + grow + dp(dyDp),
                    radius + grow, radius + grow, fill);
        }
    }

    void label(Canvas c, String s, float x, float y, float sizeSp, int color, Typeface tf, Paint.Align align) {
        text.setShader(null);
        text.setTypeface(tf);
        text.setTextSize(sizeSp * d);
        text.setColor(color);
        text.setTextAlign(align);
        c.drawText(s, x, y, text);
    }
}
