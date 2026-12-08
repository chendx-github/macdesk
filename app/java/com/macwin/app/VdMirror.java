package com.macwin.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Display;

import java.nio.ByteBuffer;

/**
 * scrcpy 思路的本地版：**把虚拟屏的画面抓成帧，画进我们自绘的 canvas**，
 * 而不是把 SurfaceView 当独立图层塞进窗口里。
 *
 * <pre>
 *   虚拟屏(VirtualDisplay) ──SurfaceFlinger 合成──▶ ImageReader(RGBA) ──CPU copy──▶ Bitmap
 *                                                                                    │
 *                                            我们的 Canvas(窗口内容槽位) ◀───────────┘
 * </pre>
 *
 * 好处（对比 SurfaceView 打洞方案）：
 *  - 被其它窗口遮挡时**天然正确**：它就是我们 canvas 上的一块像素，谁在前谁在后由绘制顺序决定；
 *  - 支持圆角裁剪、缩放、半透明、窗口开合动画；
 *  - 不需要"停到屏幕外/暂停解码"那套补丁。
 * 代价：每帧一次 RGBA 拷贝（1418×394 ≈ 2.2MB，30fps 约 66MB/s），比 SurfaceView 零拷贝费一点 CPU/带宽。
 */
final class VdMirror implements Mirror {

    private static final String TAG = "MacDesk";
    private static final int MAX_FPS = 30;          // 抓帧限速，省电
    private static final int MAX_IMAGES = 3;

    interface FrameListener {
        void onFrame();
    }

    private final Context context;
    private final FrameListener listener;
    private final HandlerThread thread = new HandlerThread("macdesk-mirror");
    private Handler handler;

    private ImageReader reader;
    private VirtualDisplay display;
    private Bitmap front;      // 正在绘制的帧
    private Bitmap back;       // 正在填充的帧
    private final Object lock = new Object();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect src = new Rect();

    volatile int displayId = -1;
    volatile int vdW, vdH, dpi = 240;
    volatile boolean degraded;
    volatile String lastError = "";
    private volatile long lastFrameAt;
    private boolean logged;

    VdMirror(Context context, FrameListener listener) {
        this.context = context;
        this.listener = listener;
    }

    // ---------------------------------------------------------------- 生命周期

    @SuppressWarnings("deprecation")
    @Override
    public void start(int w, int h, int densityDpi, boolean publicDisplay) {
        vdW = Math.max(1, w);
        vdH = Math.max(1, h);
        dpi = densityDpi;
        thread.start();
        handler = new Handler(thread.getLooper());

        try {
            reader = ImageReader.newInstance(vdW, vdH, android.graphics.PixelFormat.RGBA_8888, MAX_IMAGES);
            reader.setOnImageAvailableListener(this::onImage, handler);

            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            // 默认 **不带 PUBLIC**：private display 在释放时会把里面的 task 结束掉；
            // 带 PUBLIC 的虚拟屏被释放时，Android 会把 task **迁移到主屏**，
            // 表现就是"托管的 App 突然跑到手机主界面上"（scrcpy 不会有这问题，因为它不承载 Activity）。
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | (publicDisplay ? DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC : 0);
            display = dm.createVirtualDisplay("MacDeskMirror", vdW, vdH, dpi,
                    reader.getSurface(), flags);
            if (display == null) {
                lastError = "createVirtualDisplay 返回 null";
                return;
            }
            Display d = display.getDisplay();
            displayId = d != null ? d.getDisplayId() : -1;
            Log.i(TAG, "镜像虚拟屏创建成功 id=" + displayId + " " + vdW + "x" + vdH + "@" + dpi
                    + " public=" + publicDisplay + "（ImageReader → Canvas）");
        } catch (Throwable t) {
            lastError = "启动镜像失败: " + t;
            Log.e(TAG, lastError, t);
        }
    }

    /** 窗口尺寸变化：换一块同尺寸的 ImageReader 并 re-setSurface（VirtualDisplay 可复用）。 */
    @SuppressWarnings("deprecation")
    private int pendingW = -1, pendingH = -1;
    private final Runnable applySize = new Runnable() {
        @Override
        public void run() {
            if (pendingW > 0 && pendingH > 0) applySizeNow(pendingW, pendingH);
            pendingW = pendingH = -1;
        }
    };

    /** 拖动改尺寸时每帧都会调用：做 120ms 去抖，避免不停重建 ImageReader。 */
    @Override
    public void setSize(int w, int h) {
        w = Math.max(1, w);
        h = Math.max(1, h);
        if (w == vdW && h == vdH) return;
        if (display == null) {
            vdW = w;
            vdH = h;
            return;
        }
        pendingW = w;
        pendingH = h;
        handler.removeCallbacks(applySize);
        handler.postDelayed(applySize, 120L);
    }

    private void applySizeNow(int w, int h) {
        if (w == vdW && h == vdH) return;
        if (display == null) {
            vdW = w;
            vdH = h;
            return;
        }
        try {
            ImageReader old = reader;
            reader = ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, MAX_IMAGES);
            reader.setOnImageAvailableListener(this::onImage, handler);
            display.setSurface(reader.getSurface());
            display.resize(w, h, dpi);
            vdW = w;
            vdH = h;
            synchronized (lock) {
                front = null;
                back = null;
            }
            if (old != null) old.close();
            Log.i(TAG, "镜像 resize -> " + w + "x" + h + "@" + dpi);
        } catch (Throwable t) {
            Log.w(TAG, "镜像 resize 失败", t);
        }
    }

    @Override
    public void setDpi(int newDpi) {
        dpi = Math.max(96, Math.min(640, newDpi));
        try {
            if (display != null) display.resize(vdW, vdH, dpi);
            Log.i(TAG, "镜像 dpi -> " + dpi);
        } catch (Throwable t) {
            Log.w(TAG, "镜像改 dpi 失败", t);
        }
    }

    @Override
    public void release() {
        try {
            if (display != null) display.release();
        } catch (Throwable ignored) {
        }
        display = null;
        displayId = -1;
        try {
            if (reader != null) reader.close();
        } catch (Throwable ignored) {
        }
        reader = null;
        synchronized (lock) {
            front = null;
            back = null;
        }
        thread.quitSafely();
    }

    // ---------------------------------------------------------------- 抓帧

    private void onImage(ImageReader r) {
        Image image = null;
        try {
            image = r.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastFrameAt < 1000L / MAX_FPS) {   // 限速
                image.close();
                return;
            }
            lastFrameAt = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            int w = image.getWidth(), h = image.getHeight();

            if (!logged) {
                logged = true;
                Log.i(TAG, "帧格式: " + w + "x" + h + " pixelStride=" + pixelStride
                        + " rowStride=" + rowStride + " capacity=" + buf.capacity()
                        + " 期望=" + (w * 4 * h));
            }

            synchronized (lock) {
                if (back == null || back.getWidth() != w || back.getHeight() != h) {
                    back = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                }
                copyFrame(buf, rowStride, pixelStride, w, h, back);
                Bitmap tmp = front;
                front = back;
                back = tmp;
            }
            FrameListener l = listener;
            if (l != null) l.onFrame();
        } catch (Throwable t) {
            Log.w(TAG, "抓帧失败", t);
        } finally {
            if (image != null) {
                try {
                    image.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 有些设备给的行跨距带 padding，capacity 也不等于 w*h*4；统一走行拷贝最稳。 */
    private byte[] rowBuf = new byte[0];

    private void copyFrame(ByteBuffer buf, int rowStride, int pixelStride, int w, int h, Bitmap dst) {
        final int rowBytes = w * 4;
        if (pixelStride == 4 && rowStride == rowBytes
                && buf.capacity() >= (long) rowBytes * h) {
            buf.rewind();
            dst.copyPixelsFromBuffer(buf);
            return;
        }
        // 逐行批量拷贝（去掉行 padding），比逐像素快一个数量级
        if (rowBuf.length < rowBytes * h) rowBuf = new byte[rowBytes * h];
        final int cap = buf.capacity();
        for (int y = 0; y < h; y++) {
            int base = y * rowStride;
            if (base + rowBytes > cap) break;
            buf.position(base);
            buf.get(rowBuf, y * rowBytes, rowBytes);
        }
        dst.copyPixelsFromBuffer(ByteBuffer.wrap(rowBuf, 0, rowBytes * h));
    }

    // ---------------------------------------------------------------- 绘制

    /** 让当前帧作废（例如 dpi 变了，旧的画面尺寸不再匹配）。 */
    void invalidateFrames() {
        synchronized (lock) {
            front = null;
        }
    }

    @Override
    public boolean hasFrame() {
        synchronized (lock) {
            return front != null;
        }
    }

    /** 把当前帧画到 slot 里（等比铺满，圆角裁剪由调用方负责）。 */
    @Override
    public void drawInto(Canvas canvas, RectF slot) {
        Bitmap bmp;
        synchronized (lock) {
            bmp = front;
        }
        if (bmp == null) return;
        src.set(0, 0, bmp.getWidth(), bmp.getHeight());
        canvas.drawBitmap(bmp, src, slot, paint);
    }

    @Override
    public String describe() {
        return "VD#" + displayId + " · " + vdW + "×" + vdH + " · " + dpi + "dpi · 镜像";
    }
}
