package com.macwin.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.Log;
import android.view.View;

/**
 * L0 背景层：壁纸 + 桌面图标（含被拖拽中的图标）。
 *
 * 只画、不管状态：几何与拖拽会话都在 {@link DesktopView}，
 * 这里每帧从控制器读一次，因此不需要任何事件回调。
 */
class DesktopBackgroundView extends View {

    private final DesktopView ctl;

    /**
     * 壁纸烘成的静态位图（L0 背景层最贵的那部分）。
     *
     * <p>为什么必须缓存：{@link #paintWallpaper} 一笔渐变都不是真的 shader —— {@link Ui#vGradientStops}
     * 是「180 条纯色色带」、{@link Ui#radialGlow} 是「7 层同心大圆」，两者都是整屏面积反复混合。
     * 这些像素每一帧都完全一样（颜色是写死的常量，不跟随主题/焦点/内容），却在拖动窗口时
     * 被整屏重画一次（{@code DesktopView.pushLayerState} 每帧 {@code background.invalidate()}）。
     *
     * <p>TV 显存代价：1920×1080 ARGB_8888 ≈ 8MB，换来的是每帧一次 1:1 位图贴图。
     */
    private Bitmap wallpaper;
    /** 缓存位图对应的尺寸（= 重建的唯一变化源：桌面尺寸/热插拔显示器）。 */
    private int wallpaperW, wallpaperH;
    /**
     * 回滚开关：{@code setprop debug.macdesk.wallpaper_cache 0}（重启 App 生效）→ 退回每帧重画。
     * 类加载时读一次：绘制路径里不能每帧反射读系统属性。
     */
    private static final boolean WALLPAPER_CACHE =
            GuestBackend.debugFlag("debug.macdesk.wallpaper_cache", true);

    DesktopBackgroundView(Context c, DesktopView ctl) {
        super(c);
        this.ctl = ctl;
        setClickable(false);
        setFocusable(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        drawInto(canvas);
    }

    /** 旧路径（legacy_canvas）由 DesktopView 直接调用，画在同一张 canvas 上。 */
    void drawInto(Canvas canvas) {
        drawWallpaper(canvas);
        drawDeskIcons(canvas);
    }

    private void drawWallpaper(Canvas canvas) {
        // 尺寸一律取 DesktopView 的（legacy_canvas 路径下本 View 是 GONE，getWidth() 会是 0），
        // 与缓存前的旧实现取法完全一致 —— 像素才能逐位相同。
        int w = ctl.getWidth(), h = ctl.getHeight();
        if (w <= 0 || h <= 0) return;
        if (!WALLPAPER_CACHE) {
            paintWallpaper(canvas, w, h);
            return;
        }
        if (wallpaper == null || wallpaperW != w || wallpaperH != h) rebuildWallpaper(w, h);
        // 1:1 贴（尺寸完全相同，不需要过滤）：一次采样，不再有 180 条色带 + 14 个大圆的混合
        canvas.drawBitmap(wallpaper, 0f, 0f, null);
    }

    /** 真正的壁纸画法：缓存与 {@code wallpaper_cache=0} 的回滚路径共用这一份。 */
    private void paintWallpaper(Canvas canvas, int w, int h) {
        Ui ui = ctl.ui();
        ui.vGradientStops(canvas, 0, 0, w, h,
                new int[]{0xFF0E1119, 0xFF1A1E2C, 0xFF2A2033, 0xFF101219},
                new float[]{0f, 0.35f, 0.72f, 1f});
        ui.radialGlow(canvas, w * 0.22f, h * 0.12f, Math.max(w, h) * 0.55f, 0xFF5B7CF5, 7, 0x38);
        ui.radialGlow(canvas, w * 0.82f, h * 0.92f, Math.max(w, h) * 0.60f, 0xFFC24BE0, 7, 0x38);
    }

    /** 重建壁纸位图（尺寸变化/首次绘制）。同一张位图整个拖动过程都不会重建。 */
    private void rebuildWallpaper(int w, int h) {
        long t0 = System.nanoTime();
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        paintWallpaper(new Canvas(bmp), w, h);
        Bitmap old = wallpaper;
        wallpaper = bmp;
        wallpaperW = w;
        wallpaperH = h;
        if (old != null && old != bmp) old.recycle();
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        Log.i("MacDesk", "wallpaper cache=rebuild reason=size size=" + w + "x" + h + " ms=" + ms);
        Log.i("MacDesk", "wallpaper cache=ok size=" + w + "x" + h + " mb=" + (w * h * 4L / (1024 * 1024)));
    }

    private void drawDeskIcons(Canvas canvas) {
        DeskIcon drag = ctl.deskDrag();
        for (DeskIcon d : ctl.deskIcons()) {
            if (d == drag) continue;
            drawIconCell(canvas, d, d.rect.left, d.rect.top, false);
        }
        if (drag != null) {
            // 拖拽中的图标跟随指针：拿起时放大 + 投影（手机桌面手感）
            Ui ui = ctl.ui();
            float cellW = ui.dp(DesktopView.CELL_W_DP) - ui.dp(4f);
            float lift = Math.max(0f, Math.min(1f, ctl.deskLift()));
            float x = ctl.lastTouchX() - ctl.dragOffX() - (cellW - ui.dp(34f)) / 2f + ui.dp(2f);
            float y = ctl.lastTouchY() - ctl.dragOffY();
            int sc = canvas.save();
            float scale = 1f + 0.12f * lift;
            canvas.scale(scale, scale, x + cellW / 2f, y + ui.dp(DesktopView.CELL_H_DP) / 2f);
            if (lift > 0.05f) {
                ui.softShadow(canvas, new RectF(x + ui.dp(6f), y + ui.dp(4f),
                                x + cellW - ui.dp(6f), y + ui.dp(44f)),
                        ui.dp(10f), 10f * lift, 6f * lift, 14);
            }
            drawIconCell(canvas, drag, x, y, true);
            canvas.restoreToCount(sc);
        }
    }

    private void drawIconCell(Canvas c, DeskIcon d, float x, float y, boolean dragging) {
        Ui ui = ctl.ui();
        float cellW = ui.dp(DesktopView.CELL_W_DP) - ui.dp(4f);
        float iconSize = ui.dp(27f);
        RectF r = new RectF(x, y, x + cellW, y + ui.dp(DesktopView.CELL_H_DP) - ui.dp(6f));
        if (d.isStart || d.pkg != null && d.pkg.startsWith("builtin:")) {
            // 图标底：渐变方牌
            RectF ic = new RectF(r.centerX() - iconSize / 2f, r.top + ui.dp(2f),
                    r.centerX() + iconSize / 2f, r.top + ui.dp(2f) + iconSize);
            ui.vGradientRound(c, ic, ui.dp(8f),
                    Ui.mix(d.accent, 0xFFFFFFFF, 0.10f), d.accent);
            ui.stroke.setStrokeWidth(Math.max(1f, ui.dp(0.8f)));
            ui.stroke.setColor(0x33FFFFFF);
            c.drawRoundRect(ic, ui.dp(8f), ui.dp(8f), ui.stroke);
            // 内置项的角标字形：开始菜单 = 齿轮、截图 = 「截」、键盘 = 「键」、其它 = i
            // （键盘用中文「键」而不是 ⌨：与「截」同一套字形，中文一定在系统字体里，不会画出豆腐块）
            String glyph = d.isStart ? "⚙"
                    : (d.pkg != null && d.pkg.endsWith("screenshot") ? "截"
                    : (d.pkg != null && d.pkg.endsWith(":vk") ? "键"
                    : (d.pkg != null && d.pkg.endsWith("video") ? "▶" : "i")));
            ui.label(c, glyph, ic.centerX(), ic.centerY() + ui.dp(4f), 11f,
                    0xF2FFFFFF, ui.medium, Paint.Align.CENTER);
        } else if (d.icon != null) {
            RectF ic = new RectF(r.centerX() - iconSize / 2f, r.top + ui.dp(2f),
                    r.centerX() + iconSize / 2f, r.top + ui.dp(2f) + iconSize);
            Path p = new Path();
            p.addRoundRect(ic, ui.dp(7f), ui.dp(7f), Path.Direction.CW);
            int sc = c.save();
            c.clipPath(p);
            c.drawBitmap(d.icon, null, ic, ui.bitmap);
            c.restoreToCount(sc);
        } else {
            RectF ic = new RectF(r.centerX() - iconSize / 2f, r.top + ui.dp(2f),
                    r.centerX() + iconSize / 2f, r.top + ui.dp(2f) + iconSize);
            ui.fill.setShader(null);
            ui.fill.setColor(d.accent);
            c.drawRoundRect(ic, ui.dp(8f), ui.dp(8f), ui.fill);
            ui.label(c, d.label.substring(0, 1), ic.centerX(), ic.centerY() + ui.dp(4f),
                    10f, 0xF2FFFFFF, ui.medium, Paint.Align.CENTER);
        }
        // 标签
        ui.text.setTypeface(ui.regular);
        ui.text.setTextSize(ui.dp(7.4f));
        ui.text.setColor(dragging ? 0xFFFFFFFF : (ctl.pcSelected() ? 0xFFFFFFFF : 0xDDFFFFFF));
        ui.text.setTextAlign(Paint.Align.CENTER);
        String label = d.label;
        while (label.length() > 1 && ui.text.measureText(label) > cellW + ui.dp(6f)) {
            label = label.substring(0, label.length() - 1);
        }
        c.drawText(label, r.centerX(), r.bottom - ui.dp(2f), ui.text);
        ui.text.setTextAlign(Paint.Align.LEFT);
        // 命中区域 = 整格（图标 + 标签），只在布局时算，绘制时不改
        if (!dragging) d.rect.set(x, y, x + cellW, y + ui.dp(DesktopView.CELL_H_DP) - ui.dp(6f));
    }
}