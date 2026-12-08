package com.macwin.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 截图工具：Windows「截图工具 / Win+Shift+S」体验的自绘版，快捷键 **Ctrl+Alt+Q**。
 *
 * <p>为什么用 PixelCopy 而不是 {@code view.draw(canvas)}：
 * MacDesk 的窗口画面是 {@code TextureView}（虚拟屏纹理直连），它不在 View 的 display list 里，
 * {@code draw()} 只会画出壁纸和 chrome，App 画面是空的。PixelCopy 抓的是**窗口合成结果**，
 * 所以壁纸 + 任务栏 + 每个窗口里的 App 画面都是所见即所得。
 * （唯一例外：{@code VideoPlayer} 用的是独立 SurfaceView，它的内容在窗口之下、抓不到，会留黑块。）
 *
 * <p>交互（对齐 Windows 截图工具）：
 * <ul>
 *   <li>触发 → 先**冻结**当前画面（PixelCopy），再压一层暗色遮罩，全程画面不动</li>
 *   <li>拖动 = 选区；松开 = 提交；<b>单击不动 = 截整屏</b></li>
 *   <li>Esc / 返回键 / 鼠标右键 = 取消</li>
 *   <li>提交后：PNG 落盘（App 私有 Pictures）+ 尽量写入系统相册（API 29+）+ 丢进剪贴板，
 *       右下角弹一个缩略图浮层，点一下关闭</li>
 * </ul>
 *
 * <p>选区与预览都挂在 {@link DesktopRootLayout} 的**最顶层**（在任务栏/菜单之上的临时层），
 * 选区层吃掉所有触摸与按键，所以不会误操作到底下的窗口。
 */
final class ScreenshotTool {

    private static final String TAG = "MacDesk";
    /** 拖拽小于这个位移算「单击」→ 截整屏 */
    private static final float TAP_SLOP_DP = 6f;
    /** 预览浮层自动消失时间 */
    private static final long PREVIEW_MS = 4200L;

    private final Activity activity;
    private final DesktopRootLayout root;
    private final Ui ui;

    private SnipView snip;
    private PreviewView preview;
    private boolean capturing;

    ScreenshotTool(Activity activity, DesktopRootLayout root) {
        this.activity = activity;
        this.root = root;
        this.ui = new Ui(activity.getResources().getDisplayMetrics().density);
    }

    boolean active() {
        return snip != null;
    }

    // ------------------------------------------------------------------ 快捷键

    /**
     * 截图快捷键：**Ctrl+Alt+Q**（Windows 截图工具同款手感）。
     * 只看 ACTION_DOWN，避免按下+抬起各触发一次。
     */
    static boolean isHotkey(KeyEvent e) {
        if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (e.getKeyCode() != KeyEvent.KEYCODE_Q) return false;
        int meta = e.getMetaState();
        return (meta & KeyEvent.META_CTRL_ON) != 0 && (meta & KeyEvent.META_ALT_ON) != 0;
    }

    /**
     * 选区进行中：吃掉所有按键（Esc/返回 = 取消）。
     * 必须在 Activity.dispatchKeyEvent 里先问，不能指望 SnipView 拿到焦点 ——
     * 面板/搜索那套「子 View 一重排就丢焦点」的坑在这里同样适用。
     */
    boolean handleKey(KeyEvent e) {
        if (snip == null) return false;
        int code = e.getKeyCode();
        boolean up = e.getAction() == KeyEvent.ACTION_UP;
        if (code == KeyEvent.KEYCODE_ESCAPE || code == KeyEvent.KEYCODE_BACK) {
            if (up) snip.cancel("esc");
            return true;
        }
        return true;      // 其余按键一律吞掉，别在半截选区时把键转发进 guest
    }

    // ------------------------------------------------------------------ 抓帧

    /** 触发一次截图：先冻结当前画面，成功后再叠选区 UI。reason 只用于日志对账。 */
    void start(String reason) {
        if (snip != null) {
            Log.i(TAG, "截图: 已在选区中忽略 reason=" + reason);
            return;
        }
        if (capturing) {
            Log.i(TAG, "截图: 上一次抓帧未完成忽略 reason=" + reason);
            return;
        }
        final int w = root.getWidth(), h = root.getHeight();
        if (w <= 0 || h <= 0) {
            Log.w(TAG, "截图: 根容器还没布局 w=" + w + " h=" + h);
            return;
        }
        capturing = true;
        final long t0 = SystemClock.uptimeMillis();
        final Bitmap frozen = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(activity.getWindow(), frozen,
                    new PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int result) {
                            capturing = false;
                            long cost = SystemClock.uptimeMillis() - t0;
                            if (result != PixelCopy.SUCCESS) {
                                frozen.recycle();
                                Log.w(TAG, "截图: 冻结失败 result=" + result
                                        + " cost=" + cost + "ms reason=" + reason);
                                return;
                            }
                            Log.i(TAG, "截图: 冻结 ok=1 w=" + w + " h=" + h
                                    + " cost=" + cost + "ms reason=" + reason);
                            showSnip(frozen);
                        }
                    }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            capturing = false;
            frozen.recycle();
            Log.w(TAG, "截图: PixelCopy 抛异常", t);
        }
    }

    private void showSnip(Bitmap frozen) {
        dismissPreview();
        snip = new SnipView(frozen);
        root.addTopLayer(snip, match());
        snip.requestFocus();
        Log.i(TAG, "截图: 选区就绪（拖动选择 / 单击截整屏 / Esc 取消）");
    }

    private void removeSnip() {
        if (snip != null) {
            root.removeTopLayer(snip);
            snip = null;
        }
    }

    // ------------------------------------------------------------------ 提交

    /** 提交选区：裁剪 → 落盘/相册/剪贴板 → 弹预览。坐标是冻结帧坐标（= 根容器坐标）。 */
    private void commit(Bitmap frozen, int l, int t, int w, int h, String reason) {
        int fw = frozen.getWidth(), fh = frozen.getHeight();
        l = Math.max(0, Math.min(l, fw - 1));
        t = Math.max(0, Math.min(t, fh - 1));
        w = Math.max(1, Math.min(w, fw - l));
        h = Math.max(1, Math.min(h, fh - t));

        Bitmap cut;
        try {
            cut = Bitmap.createBitmap(frozen, l, t, w, h);
        } catch (Throwable e) {
            Log.w(TAG, "截图: 裁剪失败", e);
            return;
        }
        Log.i(TAG, "截图: 选区 reason=" + reason + " x=" + l + " y=" + t
                + " w=" + w + " h=" + h);

        final String name = "MacDesk_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".png";
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Shot shot = persist(cut, name);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        clipboard(shot, name);
                        showPreview(cut, shot);
                    }
                });
            }
        }, "snip-save").start();
    }

    private static final class Shot {
        String path;
        Uri uri;
        long bytes;
    }

    /** 落盘：先写 App 私有 Pictures（免权限、一定成功），再争取写进系统相册。 */
    private Shot persist(Bitmap bmp, String name) {
        Shot shot = new Shot();
        // ① App 私有目录：任何版本、任何权限状态都能写
        try {
            File dir = activity.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                FileOutputStream os = new FileOutputStream(f);
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                os.close();
                shot.path = f.getAbsolutePath();
                shot.bytes = f.length();
                Log.i(TAG, "截图: 已保存 path=" + shot.path + " bytes=" + shot.bytes);
            }
        } catch (Throwable e) {
            Log.w(TAG, "截图: 写私有目录失败", e);
        }
        // ② 系统相册（API 29+ 用 RELATIVE_PATH + IS_PENDING，不需要任何权限）
        if (Build.VERSION.SDK_INT >= 29) {
            Uri uri = null;
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                v.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/MacDesk");
                v.put(MediaStore.Images.Media.IS_PENDING, 1);
                uri = activity.getContentResolver()
                        .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IllegalStateException("insert 返回 null");
                OutputStream os = activity.getContentResolver().openOutputStream(uri);
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                os.close();
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                activity.getContentResolver().update(uri, done, null, null);
                shot.uri = uri;
                Log.i(TAG, "截图: 已入相册 uri=" + uri + "（Pictures/MacDesk）");
            } catch (Throwable e) {
                if (uri != null) {
                    try {
                        activity.getContentResolver().delete(uri, null, null);
                    } catch (Throwable ignore) {
                    }
                }
                Log.w(TAG, "截图: 写相册失败（不影响私有目录落盘）", e);
            }
        } else {
            Log.i(TAG, "截图: 跳过相册（API " + Build.VERSION.SDK_INT + " < 29）");
        }
        return shot;
    }

    /** 剪贴板：优先放相册的 content:// URI（别的 App 能直接粘贴图片），否则退成文本路径。 */
    private void clipboard(Shot shot, String name) {
        try {
            ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            ClipData clip;
            if (shot.uri != null) {
                clip = ClipData.newUri(activity.getContentResolver(), "MacDesk 截图", shot.uri);
            } else {
                clip = ClipData.newPlainText("MacDesk 截图 " + name,
                        shot.path == null ? name : shot.path);
            }
            cm.setPrimaryClip(clip);
            Log.i(TAG, "截图: 剪贴板 ok=1 kind=" + (shot.uri != null ? "uri" : "text"));
        } catch (Throwable e) {
            Log.w(TAG, "截图: 剪贴板失败", e);
        }
    }

    // ------------------------------------------------------------------ 预览浮层

    private void showPreview(Bitmap cut, Shot shot) {
        dismissPreview();
        String where = shot.uri != null ? "已保存到 相册/MacDesk · 已复制"
                : (shot.path != null ? "已保存 · 已复制" : "已复制（未落盘）");
        preview = new PreviewView(cut, where);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                (int) ui.dp(292f), (int) ui.dp(228f),
                android.view.Gravity.END | android.view.Gravity.BOTTOM);
        lp.rightMargin = (int) ui.dp(16f);
        lp.bottomMargin = (int) ui.dp(76f);
        root.addTopLayer(preview, lp);
        preview.postDelayed(previewDismiss, PREVIEW_MS);
        Log.i(TAG, "截图: 预览 where=" + where);
    }

    private final Runnable previewDismiss = new Runnable() {
        @Override
        public void run() {
            dismissPreview();
        }
    };

    private void dismissPreview() {
        if (preview != null) {
            root.removeTopLayer(preview);
            preview.recycleShot();
            preview = null;
        }
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    // =================================================================== 选区层

    /** 选区层：冻结帧 + 压暗 + 选区还原亮度 + 十字线 + 尺寸标签 + 顶部提示。 */
    private final class SnipView extends View {

        private final Bitmap frozen;
        private final RectF sel = new RectF();
        private final Paint dimPaint = new Paint();

        private boolean dragging;
        private boolean finished;
        private float downX, downY, curX, curY;
        private boolean hover;
        private float hoverX, hoverY;

        SnipView(Bitmap frozen) {
            super(activity);
            this.frozen = frozen;
            dimPaint.setColor(0x99000000);       // 压暗到 ~60%，选区还原成原亮度（Windows 同款观感）
            setClickable(true);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        // ---------------------------------------------------------- 触摸

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (finished) return true;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    // 鼠标右键/中键 = 取消（Windows 里右键也是取消）
                    if ((e.getButtonState()
                            & (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_TERTIARY)) != 0) {
                        cancel("right");
                        return true;
                    }
                    dragging = true;
                    downX = curX = e.getX();
                    downY = curY = e.getY();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!dragging) return true;
                    curX = e.getX();
                    curY = e.getY();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP: {
                    if (!dragging) return true;
                    dragging = false;
                    curX = e.getX();
                    curY = e.getY();
                    float dx = Math.abs(curX - downX), dy = Math.abs(curY - downY);
                    if (dx < ui.dp(TAP_SLOP_DP) && dy < ui.dp(TAP_SLOP_DP)) {
                        commitAll("单击整屏");
                    } else {
                        commitSelection();
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    cancel("cancel");
                    return true;
                default:
                    return true;
            }
        }

        /** 鼠标悬停十字线（触摸设备不会有这个事件，不影响）。 */
        @Override
        public boolean onGenericMotionEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_HOVER_MOVE) {
                hover = true;
                hoverX = e.getX();
                hoverY = e.getY();
                invalidate();
                return true;
            }
            if (a == MotionEvent.ACTION_HOVER_EXIT) {
                hover = false;
                invalidate();
                return true;
            }
            return true;
        }

        // ---------------------------------------------------------- 提交/取消

        private void commitAll(String reason) {
            finished = true;
            removeSnip();
            commit(frozen, 0, 0, frozen.getWidth(), frozen.getHeight(), reason);
            recycle();
        }

        private void commitSelection() {
            RectF r = currentSel();
            if (r.width() < ui.dp(4f) || r.height() < ui.dp(4f)) {
                cancel("toosmall");
                return;
            }
            finished = true;
            removeSnip();
            commit(frozen, Math.round(r.left), Math.round(r.top),
                    Math.round(r.width()), Math.round(r.height()), "drag");
            recycle();
        }

        void cancel(String reason) {
            if (finished) return;
            finished = true;
            Log.i(TAG, "截图: 取消 reason=" + reason);
            removeSnip();
            recycle();
        }

        private void recycle() {
            try {
                if (!frozen.isRecycled()) frozen.recycle();
            } catch (Throwable ignore) {
            }
        }

        // ---------------------------------------------------------- 绘制

        private RectF currentSel() {
            sel.set(Math.min(downX, curX), Math.min(downY, curY),
                    Math.max(downX, curX), Math.max(downY, curY));
            return sel;
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (frozen.isRecycled()) return;

            c.drawBitmap(frozen, 0f, 0f, ui.bitmap);
            c.drawRect(0f, 0f, w, h, dimPaint);

            boolean hasSel = dragging && (Math.abs(curX - downX) > 1f || Math.abs(curY - downY) > 1f);
            if (hasSel) {
                RectF r = currentSel();
                int sc = c.save();
                c.clipRect(r);
                c.drawBitmap(frozen, 0f, 0f, ui.bitmap);   // 选区内还原原亮度
                c.restoreToCount(sc);

                ui.stroke.setStrokeWidth(Math.max(1.5f, ui.dp(1.4f)));
                ui.stroke.setColor(0xFF0A84FF);
                c.drawRect(r, ui.stroke);

                // 尺寸标签（贴选区左上外侧，出屏就翻到内侧）
                String label = Math.round(r.width()) + " × " + Math.round(r.height());
                ui.text.setTypeface(ui.mono);
                ui.text.setTextSize(ui.dp(11f));
                float tw = ui.text.measureText(label);
                float bw = tw + ui.dp(14f), bh = ui.dp(20f);
                float bx = r.left;
                float by = r.top - bh - ui.dp(4f);
                if (by < ui.dp(44f)) by = r.top + ui.dp(4f);
                if (bx + bw > w - ui.dp(4f)) bx = w - bw - ui.dp(4f);
                bx = Math.max(ui.dp(4f), bx);
                ui.roundRect(c, new RectF(bx, by, bx + bw, by + bh), ui.dp(4f), 0xE60A84FF);
                ui.label(c, label, bx + ui.dp(7f), by + bh - ui.dp(6f),
                        11f, 0xFFFFFFFF, ui.mono, Paint.Align.LEFT);
            } else if (hover) {
                // 十字线：只在悬停时画，帮助瞄准（Windows 截图工具同款）
                ui.stroke.setStrokeWidth(1f);
                ui.stroke.setColor(0x66FFFFFF);
                c.drawLine(0f, hoverY, w, hoverY, ui.stroke);
                c.drawLine(hoverX, 0f, hoverX, h, ui.stroke);
            }

            // 顶部提示条
            String hint = "拖动选择区域 · 单击截整屏 · Esc 取消";
            ui.text.setTypeface(ui.regular);
            ui.text.setTextSize(ui.dp(12f));
            float tw = ui.text.measureText(hint);
            float bw = tw + ui.dp(28f), bh = ui.dp(30f);
            float bx = (w - bw) / 2f;
            float by = ui.dp(18f);
            ui.roundRect(c, new RectF(bx, by, bx + bw, by + bh), bh / 2f, 0xD9000000);
            ui.label(c, hint, w / 2f, by + bh - ui.dp(10f),
                    12f, 0xFFEDEDF2, ui.regular, Paint.Align.CENTER);
        }
    }

    // =================================================================== 预览层

    /** 右下角缩略图浮层：只在自身范围内吃触摸（点一下关闭），不挡桌面其它区域。 */
    private final class PreviewView extends View {

        private final Bitmap shot;
        private final String where;

        PreviewView(Bitmap shot, String where) {
            super(activity);
            this.shot = shot;
            this.where = where;
            setClickable(true);
        }

        void recycleShot() {
            try {
                if (shot != null && !shot.isRecycled()) shot.recycle();
            } catch (Throwable ignore) {
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                Log.i(TAG, "截图: 预览关闭（点击）");
                dismissPreview();
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            if (shot == null || shot.isRecycled()) return;
            int w = getWidth(), h = getHeight();
            RectF panel = new RectF(0f, 0f, w, h);
            ui.softShadow(c, panel, ui.dp(10f), 10f, 4f, 10);
            ui.roundRect(c, panel, ui.dp(10f), 0xF214161C);
            ui.stroke.setStrokeWidth(1f);
            ui.stroke.setColor(0x33FFFFFF);
            c.drawRoundRect(panel, ui.dp(10f), ui.dp(10f), ui.stroke);

            float pad = ui.dp(10f);
            float textH = ui.dp(38f);
            RectF box = new RectF(pad, pad, w - pad, h - pad - textH);
            // 等比完整显示（预览只求看全，不求裁切）
            float s = Math.min(box.width() / shot.getWidth(), box.height() / shot.getHeight());
            float dw = shot.getWidth() * s, dh = shot.getHeight() * s;
            RectF dst = new RectF(box.centerX() - dw / 2f, box.centerY() - dh / 2f,
                    box.centerX() + dw / 2f, box.centerY() + dh / 2f);
            ui.roundRect(c, box, ui.dp(6f), 0xFF0A0B0F);
            c.drawBitmap(shot, null, dst, ui.bitmap);

            ui.label(c, where, pad + ui.dp(2f), h - pad - ui.dp(18f),
                    11.5f, 0xFFEDEDF2, ui.medium, Paint.Align.LEFT);
            ui.label(c, "Ctrl+Alt+Q 再截一张 · 点我关闭", pad + ui.dp(2f), h - pad - ui.dp(4f),
                    9.5f, 0x99FFFFFF, ui.mono, Paint.Align.LEFT);
        }
    }
}
