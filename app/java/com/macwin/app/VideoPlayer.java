package com.macwin.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import java.nio.ByteBuffer;

/**
 * 视频窗口的内容实现：SurfaceView + MediaCodec 解码直渲（零拷贝，硬解优先）。
 *
 * 数据路径：assets/*.mp4 → MediaExtractor → MediaCodec(硬解) → Surface(SurfaceView)
 * 解码器直接把 NV12/YUV 帧交给 SurfaceFlinger 合成，**不经过 CPU、不经过 GL 拷贝**，
 * 这是 Android 上能效最好的硬解路径；窗口的 chrome（圆角/标题栏/红绿灯）仍由 DesktopView 自绘。
 *
 * 关于层级：SurfaceView 的 surface 位于应用窗口之下，框架会在窗口上打个"透明洞"露出它。
 * 所以当窗口被遮挡/最小化/做打开动画时，必须在 DesktopView 里把 SurfaceView 隐藏回退到占位图，
 * 否则视频会穿透到上层窗口前面。
 */
final class VideoPlayer implements SurfaceHolder.Callback {

    private static final String TAG = "MacDesk";
    private static final String ASSET = "sample_h264.mp4";

    final SurfaceView view;

    /** 供 UI 显示的调试/证明信息 */
    // 这些字段从解码线程写、UI 线程读，必须 volatile（否则 UI 侧可能永远读到初始值）
    volatile String codecName = "初始化…";
    volatile boolean hardware;
    volatile int width, height;
    volatile float fps;

    private final Context ctx;
    private HandlerThread thread;
    private Handler handler;
    private MediaExtractor extractor;
    private MediaCodec codec;
    private volatile boolean released;
    /** 不可见时不往合成器投帧（省电），但解码继续、播放进度连续 */
    private volatile boolean renderEnabled = true;
    /** 已解码到的位置，用于 surface 被系统回收后从原地续播 */
    private long lastPtsUs;
    /** 不可见时先挂住输出缓冲；缓冲池挂满后解码器自然停住（不会空转烧 CPU） */
    private final java.util.ArrayDeque<Integer> heldOutputs = new java.util.ArrayDeque<>();
    private long startNs;
    private long fpsT0;
    private int fpsFrames;

    VideoPlayer(Context ctx) {
        this.ctx = ctx;
        view = new SurfaceView(ctx);
        view.getHolder().addCallback(this);
        // SurfaceView 自己不需要获得触摸，事件交给 DesktopView
        view.setClickable(false);
        view.setFocusable(false);
    }

    /**
     * 每帧由 DesktopView 调用：把 surface 摆到窗口内容槽位上。
     *
     * 注意：这里**不用 setVisibility(GONE)** 来隐藏。SurfaceView 一旦不可见，它的 surface 会被销毁，
     * 解码器得重建、视频从头开始播，遮挡/还原时会看到"跳回第 0 帧"。
     * 改为把 surface 停到窗口外（洞被裁掉，视觉上等同隐藏），解码与播放进度保持连续。
     */
    /**
     * @param visible    是否在屏幕上
     * @param keepPlaying 不可见时是否继续解码（被遮挡 = true，最小化/关闭 = false 省电）
     */
    void setBounds(float l, float t, float r, float b, boolean visible, boolean keepPlaying) {
        int w = Math.max(1, Math.round(r - l));
        int h = Math.max(1, Math.round(b - t));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(w, h);
            view.setLayoutParams(lp);
        } else if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            view.setLayoutParams(lp);
        }
        float px = visible ? l : -20000f;
        float py = visible ? t : -20000f;
        if (view.getX() != px) view.setX(px);
        if (view.getY() != py) view.setY(py);
        if (visible && !renderEnabled) drainHeld();
        renderEnabled = visible || keepPlaying;
        if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
    }

    private void drainHeld() {
        final Handler h = handler;
        if (h == null) return;
        h.post(new Runnable() {
            @Override
            public void run() {
                if (codec == null) return;
                while (!heldOutputs.isEmpty()) {
                    try {
                        codec.releaseOutputBuffer(heldOutputs.poll(), false);
                    } catch (Throwable ignored) {
                    }
                }
                fpsT0 = 0L;
                fpsFrames = 0;
            }
        });
    }

    String describe() {
        String name = shortCodecName(codecName);
        String res = width > 0 ? (width + "×" + height) : "";
        String f = fps > 1f ? String.format(java.util.Locale.US, "%.0ffps", fps) : "";
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(" · ").append(hardware ? "HW" : "SW");
        if (!res.isEmpty()) sb.append(" · ").append(res);
        if (!f.isEmpty()) sb.append(" · ").append(f);
        return sb.toString();
    }

    private static String shortCodecName(String n) {
        if (n == null) return "?";
        String s = n;
        for (String drop : new String[]{".decoder", ".avc", ".hevc", "c2.android.", "OMX.google."}) {
            s = s.replace(drop, "");
        }
        return s.length() > 26 ? s.substring(0, 25) + "…" : s;
    }

    // -------------------------------------------------------- Surface 生命周期

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (!released) start(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stop();
    }

    // ------------------------------------------------------------ 解码管线

    private void start(final Surface surface) {
        try {
            extractor = new MediaExtractor();
            AssetFileDescriptor afd = ctx.getAssets().openFd(ASSET);
            extractor.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();

            int track = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    track = i;
                    break;
                }
            }
            if (track < 0) {
                Log.w(TAG, "素材里没有视频轨");
                return;
            }
            extractor.selectTrack(track);
            if (lastPtsUs > 0) {
                // surface 被系统回收过：从上次解码位置继续，而不是回到 0
                extractor.seekTo(lastPtsUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                startNs = 0L;
            }
            MediaFormat format = extractor.getTrackFormat(track);
            width = format.getInteger(MediaFormat.KEY_WIDTH);
            height = format.getInteger(MediaFormat.KEY_HEIGHT);
            String mime = format.getString(MediaFormat.KEY_MIME);

            codec = MediaCodec.createDecoderByType(mime);
            MediaCodecInfo info = codec.getCodecInfo();
            codecName = info.getName();
            hardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? info.isHardwareAccelerated()
                    : (!codecName.startsWith("OMX.google.") && !codecName.startsWith("c2.android."));
            Log.i(TAG, "解码器=" + codecName + " 硬解=" + hardware + " " + width + "x" + height
                    + " mime=" + mime);

            thread = new HandlerThread("macdesk-decode");
            thread.start();
            handler = new Handler(thread.getLooper());
            codec.setCallback(callback, handler);
            codec.configure(format, surface, null, 0);
            startNs = 0L;
            codec.start();
        } catch (Throwable t) {
            Log.e(TAG, "启动解码失败", t);
        }
    }

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec mc, int index) {
            if (released || extractor == null) return;
            try {
                ByteBuffer buf = mc.getInputBuffer(index);
                if (buf == null) return;
                int size = extractor.readSampleData(buf, 0);
                if (size < 0) {
                    // 循环播放：回到起点
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    size = extractor.readSampleData(buf, 0);
                    if (size < 0) {
                        mc.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        return;
                    }
                }
                long ptsUs = extractor.getSampleTime();
                mc.queueInputBuffer(index, 0, size, ptsUs, 0);
                extractor.advance();
            } catch (Throwable t) {
                Log.w(TAG, "喂数据失败", t);
            }
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo bi) {
            try {
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    mc.releaseOutputBuffer(index, false);
                    return;
                }
                long now = System.nanoTime();
                long ptsNs = bi.presentationTimeUs * 1000L;
                lastPtsUs = bi.presentationTimeUs;
                if (startNs == 0L) startNs = now - ptsNs;
                long renderNs = startNs + ptsNs;
                if (renderNs < now - 100_000_000L) {
                    // 落后太多（循环回绕 / 解码器重建），重新锚定，避免"快进补帧"
                    startNs = now - ptsNs;
                    renderNs = now;
                }
                if (!renderEnabled) {
                    // 窗口不可见：挂住输出缓冲（最多 16 个），解码很快自己停住，避免空转
                    if (heldOutputs.size() < 16) heldOutputs.add(index);
                    else mc.releaseOutputBuffer(index, false);
                    return;
                }
                // 带时间戳渲染 ⇒ 按自然帧率播放；落后就直接渲
                mc.releaseOutputBuffer(index, renderNs > now ? renderNs : now);

                fpsFrames++;
                if (fpsT0 == 0L) {
                    fpsT0 = now;
                } else if (now - fpsT0 > 500_000_000L) {
                    fps = fpsFrames * 1_000_000_000f / (now - fpsT0);
                    fpsFrames = 0;
                    fpsT0 = now;
                }
            } catch (Throwable t) {
                Log.w(TAG, "渲染失败", t);
            }
        }

        @Override
        public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
            try {
                width = format.getInteger(MediaFormat.KEY_WIDTH);
                height = format.getInteger(MediaFormat.KEY_HEIGHT);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onError(MediaCodec mc, MediaCodec.CodecException e) {
            Log.e(TAG, "解码器错误", e);
        }
    };

    private void stop() {
        heldOutputs.clear();
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignored) {
        }
        codec = null;
        try {
            if (extractor != null) extractor.release();
        } catch (Throwable ignored) {
        }
        extractor = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            handler = null;
        }
    }

    void release() {
        released = true;
        stop();
        if (view.getParent() instanceof FrameLayout) {
            ((FrameLayout) view.getParent()).removeView(view);
        }
    }
}
