package com.macwin.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * L2 顶层：任务栏（含开始菜单/托盘弹层）/ 控制台 / 空桌面提示 / 输入诊断 / 拖拽磁贴 / hint。
 *
 * 旧路径把「输入诊断」和「拖拽磁贴」画在窗口**之下**（onDraw 里排在窗口循环之前），
 * 被上层窗口盖住——V4 把它们归到本层（窗口之上），这是**有意的 z 修正**。
 * 为了 legacy_canvas 能回滚到逐像素一致，这两段单独放在 {@link #drawUnderlay}：
 * 旧路径仍在窗口循环之前调用它，分层路径由 {@link #onDraw} 在窗口之上调用。
 */
class DesktopOverlay extends View {

    private final DesktopView ctl;

    DesktopOverlay(Context c, DesktopView ctl) {
        super(c);
        this.ctl = ctl;
        setClickable(false);
        setFocusable(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        drawUnderlay(canvas);
        drawOverlay(canvas);
    }

    /** 旧路径在窗口之下画的两段（分层路径里它们浮到窗口之上）。 */
    void drawUnderlay(Canvas canvas) {
        drawInputDiag(canvas);
        if (ctl.menuDragApp() != null) drawDraggingTile(canvas);
    }

    /** 旧路径在窗口之上画的全部内容，顺序与原 onDraw 一致。 */
    void drawOverlay(Canvas canvas) {
        Ui ui = ctl.ui();
        Taskbar taskbar = ctl.taskbar();
        if (ctl.barVisible()) {
            taskbar.draw(canvas, ctl.windows(), ctl.apps(), ctl.active(), ctl.clockText(),
                    ShizukuBridge.status(), ctl.glRenderer(), ctl.fps(), ctl.animating());
        } else {
            // 隐藏时底边留一条 1px 提示
            ui.fill.setShader(null);
            ui.fill.setColor(0x22FFFFFF);
            canvas.drawRect(ctl.getWidth() * 0.34f, ctl.getHeight() - 1f,
                    ctl.getWidth() * 0.66f, ctl.getHeight(), ui.fill);
        }
        // 右下角统一设置面板（per-app + 全局），替代旧的顶部控制台
        ctl.drawSettingsPanel(canvas);
        // 拖角缩放中的尺寸气泡（小米小窗式）：贴在窗口上沿内侧
        String pill = ctl.resizePillText();
        float[] pillPos = ctl.resizePillPos();
        if (pill != null && pillPos != null) {
            ui.text.setTypeface(ui.mono);
            ui.text.setTextSize(ui.dp(9.5f));
            float tw = ui.text.measureText(pill);
            float padX = ui.dp(9f), h = ui.dp(22f);
            RectF pr = new RectF(pillPos[0] - tw / 2f - padX, pillPos[1] - h / 2f,
                    pillPos[0] + tw / 2f + padX, pillPos[1] + h / 2f);
            ui.roundRect(canvas, pr, ui.dp(11f), 0xF00E0E12);
            ui.text.setColor(0xFFEDEDF2);
            ui.text.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(pill, pillPos[0], pillPos[1] + ui.dp(3.4f), ui.text);
            ui.text.setTextAlign(Paint.Align.LEFT);
        }

        if (ctl.windows().isEmpty() && !taskbar.menuOpen) drawEmptyHint(canvas);

        if (ctl.hintText() != null) {
            if (SystemClock.uptimeMillis() < ctl.hintUntil()) {
                float w = ui.dp(280f);
                RectF r = new RectF(ctl.getWidth() / 2f - w / 2f, ui.dp(10f),
                        ctl.getWidth() / 2f + w / 2f, ui.dp(38f));
                ui.roundRect(canvas, r, ui.dp(6f), 0xE6000000);
                ui.label(canvas, ctl.hintText(), r.centerX(), r.centerY() + ui.dp(4f), 10f,
                        0xFFEDEDF2, ui.medium, Paint.Align.CENTER);
                ctl.postInvalidateOnAnimation();
            } else {
                ctl.clearHint();
            }
        }
    }

    private void drawInputDiag(Canvas c) {
        if (!ctl.inputDiag()) return;
        Ui ui = ctl.ui();
        float w = Math.max(ctl.getWidth() * 0.62f, ui.dp(200f));
        RectF r = new RectF(ui.dp(60f), ctl.insetT() + ui.dp(36f),
                ui.dp(60f) + w, ctl.insetT() + ui.dp(36f) + ui.dp(30f));
        ui.fill.setShader(null);
        ui.fill.setColor(0xE6101010);
        c.drawRoundRect(r, ui.dp(4f), ui.dp(4f), ui.fill);
        ui.label(c, ctl.diagL1(), r.left + ui.dp(6f), r.top + ui.dp(9f), 8.5f,
                0xFFFFFFFF, ui.medium, Paint.Align.LEFT);
        ui.label(c, ctl.diagL2(), r.left + ui.dp(6f), r.top + ui.dp(21f), 8.5f,
                0xFF80FFB0, ui.regular, Paint.Align.LEFT);
    }

    /** 从开始菜单拖出来的磁贴跟随指针。 */
    private void drawDraggingTile(Canvas canvas) {
        AppCatalog.App app = ctl.menuDragApp();
        Ui ui = ctl.ui();
        if (app == null) return;
        float iconSize = ui.dp(40f);
        float x = ctl.lastTouchX() - iconSize / 2f, y = ctl.lastTouchY() - iconSize / 2f;
        RectF ic = new RectF(x, y, x + iconSize, y + iconSize);
        ui.fill.setShader(null);
        ui.fill.setColor(0x66FFFFFF);
        drawRoundOutline(canvas, ic, ui.dp(9f), 0x33FFFFFF);
        if (app.icon != null) {
            Path p = new Path();
            p.addRoundRect(ic, ui.dp(9f), ui.dp(9f), Path.Direction.CW);
            int sc = canvas.save();
            canvas.clipPath(p);
            canvas.drawBitmap(app.icon, null, ic, ui.bitmap);
            canvas.restoreToCount(sc);
        } else {
            ui.fill.setShader(null);
            ui.fill.setColor(app.accent);
            canvas.drawRoundRect(ic, ui.dp(9f), ui.dp(9f), ui.fill);
            ui.label(canvas, app.label.substring(0, 1), ic.centerX(),
                    ic.centerY() + ui.dp(5f), 13f, 0xF2FFFFFF, ui.medium, Paint.Align.CENTER);
        }
        ui.label(canvas, app.label, ic.centerX(), ic.bottom + ui.dp(12f),
                10f, 0xFFFFFFFF, ui.medium, Paint.Align.CENTER);
    }

    private void drawRoundOutline(Canvas c, RectF r, float rad, int color) {
        Ui ui = ctl.ui();
        ui.stroke.setStrokeWidth(Math.max(1.5f, ui.dp(1.2f)));
        ui.stroke.setColor(color);
        c.drawRoundRect(r, rad, rad, ui.stroke);
    }

    private void drawEmptyHint(Canvas canvas) {
        Ui ui = ctl.ui();
        float cx = ctl.getWidth() / 2f;
        float cy = ctl.windowAreaRect().centerY();
        ui.label(canvas, "点左下角「开始」启动应用", cx, cy, 15f, 0x99FFFFFF,
                ui.medium, Paint.Align.CENTER);
        ui.label(canvas, "每个 App 独立窗口 + 独立虚拟屏", cx, cy + ui.dp(26f),
                11f, 0x55FFFFFF, ui.regular, Paint.Align.CENTER);
    }
}