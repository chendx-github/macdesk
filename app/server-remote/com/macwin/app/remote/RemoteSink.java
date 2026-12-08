package com.macwin.app.remote;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * 「虚拟屏的输出面」接到「编码器的输入面」这一跳的三条实现（{@code debug.macdesk.remote_sink} 三档）。
 *
 * <p><b>为什么要有这一层</b>：R10 的结论是「硬件编码器不吐帧」，回退到软件编码器 {@code c2.android.avc.encoder}
 * 之后真机（Xiaomi 15 Pro / Android 16）<b>仍然 0 帧、仍然没有 CSD</b>，而在 emulator 上同一份代码 30fps 正常。
 * 于是怀疑点从「编码器实现」挪到了「SurfaceFlinger 到底有没有把这块 VD 合成进编码器的输入面」
 * （真机可能不允许以 shell 身份起的 app_process 把自己的 codec 输入面直接当 VD 输出面）。
 * 三档就是给这条怀疑做二分用的开关：
 * <ul>
 *   <li>{@link #MODE_CODEC}（默认）：VD 的输出面<b>直接</b>是 {@code MediaCodec.createInputSurface()}，
 *       零拷贝 = R4/R10 的现状。</li>
 *   <li>{@link #MODE_IMAGEREADER}（诊断档）：VD 的输出面改挂 {@code ImageReader}（RGBA_8888），我们只读不编码。
 *       能读到帧 ⇒ 这块 VD 本身在合成，问题在「codec 输入面」那条接法；读不到 ⇒ VD 在这台机器上就是不合成。</li>
 *   <li>{@link #MODE_GL}（很可能是真正的修法）：VD → {@code SurfaceTexture} → EGL/GLES 画一个满屏纹理
 *       到编码器输入面（scrcpy 的做法）。多一次 GPU 拷贝，但把「SF 直接写 codec 输入面」换成
 *       「SF 写普通 surface，再由我们自己的 GL 上下文喂 codec」。</li>
 * </ul>
 *
 * <p><b>为什么诊断档必须跳过「等 CSD / 编码器回退」</b>：imagereader 档的帧根本不进编码器，
 * CSD 永远为 0 是<b>预期</b>；照旧等 2s 再回退重建会把刚拉起来的内容踢掉，日志还会误报成故障。
 *
 * <p>门限与降级：gl 档初始化失败（EGL 建不出来 / 编码器输入面不接受 window surface）就地回落 codec 档；
 * 运行期 gl 一帧都没进 GL（{@link #frames()} 为 0 且等不到 CSD）时，由
 * {@link RemoteScreen#ensureFrames()} 受控降到 codec 档。imagereader 档建不起来同样回落 codec。
 */
abstract class RemoteSink {

    static final String TAG = "MacDeskRemote";

    /** 默认档：VD 直接合成到编码器输入面（零拷贝，R4/R10 的现状）。 */
    static final String MODE_CODEC = "codec";
    /** 诊断档：VD 挂 ImageReader，只读帧、不编码。 */
    static final String MODE_IMAGEREADER = "imagereader";
    /** VD → SurfaceTexture → EGL → 编码器输入面（scrcpy 的做法）。 */
    static final String MODE_GL = "gl";

    /** 系统属性：三档开关。默认 codec，出问题 {@code setprop ... codec} 就回到现状。 */
    private static final String PROP_MODE = "debug.macdesk.remote_sink";

    final String mode;
    final int winId;
    final int w;
    final int h;
    final long createdAtMs = SystemClock.uptimeMillis();

    /** 本档自己的帧计数（codec 档没有，见 {@link #frames()}）。 */
    volatile long frames;
    volatile long firstFrameAtMs;
    volatile boolean released;

    RemoteSink(String mode, int winId, int w, int h) {
        this.mode = mode;
        this.winId = winId;
        this.w = w;
        this.h = h;
    }

    /** 交给 {@code VirtualDisplayConfig.setSurface} 的那块面。 */
    abstract Surface surface();

    /** 释放本档持有的资源；<b>不许</b>释放编码器输入面（那是 {@link RemoteScreen#releaseCodec()} 的事）。 */
    abstract void release();

    /** 统计行里的帧数：默认读本档计数。 */
    long frames() {
        return frames;
    }

    /** 帧真的进了编码器吗：imagereader 档只是诊断，不进编码器（不能等 CSD、更不能回退）。 */
    boolean feedsEncoder() {
        return true;
    }

    /** 首帧相对本档创建时刻的毫秒数；-1 = 还没帧。 */
    long firstMs() {
        return firstFrameAtMs <= 0 ? -1 : firstFrameAtMs - createdAtMs;
    }

    /** 宿主通过命令行 {@code --sink} 强制指定的档位（优先级最高）。 */
    private static volatile String argMode;
    private static volatile String argSource = "none";

    static void forceMode(String m) {
        argMode = m == null ? null : m.trim().toLowerCase(Locale.ROOT);
        argSource = "arg";
        Log.i(TAG, "remote sink 指定 mode=" + argMode + " source=arg");
    }

    /** 用户实际设了什么（未校验、小写）：日志里要能看到原文，否则「设了没生效」无从判断。 */
    static String requestedMode() {
        if (argMode != null && !argMode.isEmpty()) return argMode;
        String v = RemoteScreen.prop(PROP_MODE, "");
        if (v == null || v.isEmpty()) {
            // 读不到属性时明确记一条：真机上反射被拦会走这里，别让「设了没生效」无从判断
            Log.i(TAG, "remote sink 未指定 prop=" + PROP_MODE + " 空或不可读 → 默认 " + MODE_CODEC);
            return MODE_CODEC;
        }
        return v.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 按系统属性（或 {@code forcedMode}）建一档；任何一档建不起来都回落 {@link #MODE_CODEC}。
     *
     * @param codecSurface 编码器的输入面（codec 档直接用它；gl 档把它包成 EGL window surface）
     * @param forcedMode   非 null = 强制这一档（gl 档在真机上不出帧时的受控降级用）
     */
    static RemoteSink create(RemoteScreen screen, Surface codecSurface, String forcedMode) {
        return create(screen, screen.w, screen.h, codecSurface, forcedMode);
    }

    /**
     * 按<b>显式尺寸</b>建一档：{@link RemoteScreen#resize} 在改完 {@code this.w/h} 之前就要建新的一跳
     * （新面必须先接到 VD 上，才允许放旧的），所以尺寸不能从 screen 字段里读。
     *
     * @param w  这块 VD（= 编码器输入）的宽；gl 档的 SurfaceTexture 默认缓冲尺寸按它设
     * @param h  这块 VD 的高
     */
    static RemoteSink create(RemoteScreen screen, int w, int h, Surface codecSurface, String forcedMode) {
        String raw = forcedMode != null ? forcedMode : requestedMode();
        int encW = w & ~1;
        int encH = h & ~1;
        if (MODE_IMAGEREADER.equals(raw)) {
            RemoteSink s = ImageReaderSink.create(screen.winId, w, h);
            if (s != null) return s;
            Log.w(TAG, "remote sink=imagereader 建不起来 → 回落 codec win=" + screen.winId);
            return new CodecSink(screen, w, h, MODE_CODEC, codecSurface);
        }
        if (MODE_GL.equals(raw)) {
            RemoteSink s = RemoteGlSink.create(screen.winId, w, h, encW, encH, codecSurface);
            if (s != null) return s;
            Log.w(TAG, "remote sink=gl 建不起来 → 回落 codec win=" + screen.winId);
            return new CodecSink(screen, w, h, MODE_CODEC, codecSurface);
        }
        if (!MODE_CODEC.equals(raw)) {
            Log.w(TAG, "remote sink 未知档位 mode=" + raw + " → 按 codec win=" + screen.winId);
        }
        return new CodecSink(screen, w, h, MODE_CODEC, codecSurface);
    }

    /** codec 档：VD 直接合成进编码器输入面。本类不持有资源，帧数取编码器输出帧数。 */
    static final class CodecSink extends RemoteSink {
        private final RemoteScreen screen;
        private final Surface codecSurface;

        CodecSink(RemoteScreen screen, int w, int h, String mode, Surface codecSurface) {
            // 尺寸由调用方显式给：resize 建新的一跳时 screen.w/h 还是旧值
            super(mode, screen.winId, w, h);
            this.screen = screen;
            this.codecSurface = codecSurface;
        }

        @Override
        Surface surface() {
            return codecSurface;
        }

        @Override
        void release() {
            // 输入面归 RemoteScreen.releaseCodec() 管：这里再 release 一次会让编码器拿到失效的 window
            released = true;
        }

        @Override
        long frames() {
            return screen.encodedFrames();
        }
    }

    /**
     * imagereader 档（诊断，只读不编码）：VD 的输出面挂 {@link ImageReader}，每来一帧立刻 close 掉
     * （只为了证明「SF 到底有没有合成这块屏」，所以不保留、不逐帧处理）。
     *
     * <p>每 3s 一条 {@code remote sink=imagereader frames=… first_ms=… black=…}；第 3s 额外打一条
     * {@code summary}：把「有没有帧 / 是不是全黑」一次写清。全黑只采<b>中心 1 个像素</b>，
     * 逐帧采样会把诊断本身变成负载。
     */
    static final class ImageReaderSink extends RemoteSink {

        /** 3s 周期：够看出「有没有帧」，又不至于把 log 冲爆（壳上的 grep 只看这一条）。 */
        private static final long STAT_MS = 3000L;
        /** 最多打 20 轮（60s）：之后要么已经有结论，要么这条链就是不动了。 */
        private static final int MAX_ROUNDS = 20;

        private final ImageReader reader;
        private final Surface surface;
        private HandlerThread thread;
        private Handler handler;
        private ImageReader.OnImageAvailableListener listener;
        private int rounds;
        private long lastFrames;
        private long lastAtMs = SystemClock.uptimeMillis();
        /** 中心像素 {@code #rrggbb}；"-" = 还没采到。 */
        private String pixel = "-";

        private ImageReaderSink(int winId, int w, int h, ImageReader reader) {
            super(MODE_IMAGEREADER, winId, w, h);
            this.reader = reader;
            this.surface = reader.getSurface();
        }

        static RemoteSink create(int winId, int w, int h) {
            ImageReader r;
            try {
                // RGBA_8888 + 2 张：只要最新一帧，多了纯属浪费内存（1080x1920 一张 8.3MB）
                r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            } catch (Throwable t) {
                Log.w(TAG, "ImageReader 建不起来 win=" + winId + " " + w + "x" + h
                        + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
                return null;
            }
            if (r == null) return null;
            ImageReaderSink s = new ImageReaderSink(winId, w, h, r);
            s.startStats();
            Log.i(TAG, "remote sink=imagereader start win=" + winId + " " + w + "x" + h
                    + "（诊断档：帧只读不编码，csd_ready 必为 0 是预期）");
            return s;
        }

        private void startStats() {
            thread = new HandlerThread("sink-ir-" + winId);
            thread.start();
            handler = new Handler(thread.getLooper());
            listener = new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader r) {
                    Image img = null;
                    try {
                        img = r.acquireLatestImage();
                        if (img == null) return;
                        frames++;
                        if (firstFrameAtMs == 0) firstFrameAtMs = SystemClock.uptimeMillis();
                        // 只读中心 3 个字节判断「是不是整屏黑」：图像反正已经 acquire 了，不额外读整帧
                        sampleCenterPixel(img);
                    } catch (Throwable t) {
                        // 释放与回调赛跑：这条连接已经没有意义，不打堆栈
                    } finally {
                        if (img != null) {
                            try {
                                img.close();
                            } catch (Throwable ignore) {
                            }
                        }
                    }
                }
            };
            reader.setOnImageAvailableListener(listener, handler);
            handler.postDelayed(stats, STAT_MS);
        }

        private final Runnable stats = new Runnable() {
            @Override
            public void run() {
                if (released) return;
                rounds++;
                long now = SystemClock.uptimeMillis();
                long dt = Math.max(1L, now - lastAtMs);
                long df = frames - lastFrames;
                int fps = (int) (df * 1000L / dt);
                lastFrames = frames;
                lastAtMs = now;
                Log.i(TAG, "remote sink=imagereader frames=" + frames
                        + " w=" + w + " h=" + h + " first_ms=" + firstMs() + " fps≈" + fps
                        + " black=" + black() + " px=" + pixel + " win=" + winId);
                if (rounds == 1) {
                    Log.i(TAG, "remote sink=imagereader summary ms=" + (now - createdAtMs)
                            + " frames=" + frames + " fps≈" + fps + " black=" + black()
                            + " px=" + pixel
                            + (frames == 0
                            ? "（0 帧 = 这块 VD 没被 SurfaceFlinger 合成，问题在 VD 本身，不在编码器）"
                            : "（有帧 = VD 合成正常，问题在「VD 面==编码器输入面」这条接法）"));
                }
                if (rounds < MAX_ROUNDS) handler.postDelayed(this, STAT_MS);
            }
        };

        /** 只采中心 1 个像素：够判断「是不是整屏黑」，又不读整帧（8MB/次）。 */
        private void sampleCenterPixel(Image img) {
            try {
                Image.Plane p = img.getPlanes()[0];
                ByteBuffer buf = p.getBuffer();
                int idx = (img.getHeight() / 2) * p.getRowStride()
                        + (img.getWidth() / 2) * p.getPixelStride();
                if (idx + 2 >= buf.limit()) return;
                int r = buf.get(idx) & 0xff;
                int g = buf.get(idx + 1) & 0xff;
                int b = buf.get(idx + 2) & 0xff;
                pixel = String.format(Locale.ROOT, "#%02x%02x%02x", r, g, b);
            } catch (Throwable t) {
                // 采样纯诊断：读不到就保留上一次的值（只记一次，别每帧刷屏）
                if (pixel.equals("-")) {
                    Log.w(TAG, "remote sink=imagereader 采样失败 win=" + winId
                            + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
                }
                pixel = "-";
            }
        }

        private String black() {
            if ("-".equals(pixel)) return "-";
            return "#000000".equals(pixel) ? "1" : "0";
        }

        @Override
        boolean feedsEncoder() {
            // 诊断档：帧只被读出来看一眼，没有一条进编码器 → 不能等 CSD，也不能为它回退重建
            return false;
        }

        @Override
        Surface surface() {
            return surface;
        }

        @Override
        void release() {
            if (released) return;
            released = true;
            Handler h = handler;
            if (h != null) h.removeCallbacksAndMessages(null);
            try {
                reader.setOnImageAvailableListener(null, null);
            } catch (Throwable ignore) {
            }
            try {
                reader.close();
            } catch (Throwable ignore) {
            }
            try {
                surface.release();
            } catch (Throwable ignore) {
            }
            if (thread != null) {
                thread.quitSafely();
                thread = null;
            }
        }
    }
}
