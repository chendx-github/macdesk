package com.macwin.app.remote;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * 一块远端窗口的 H.264 解码出口：码流 → {@link MediaCodec} 解码器 → <b>调用方给的 Surface</b>。
 *
 * <p>这正是 R1 设计 §0 第 2 条说的"视频面的抽象点就是 Surface 本身"：本地是
 * {@code VirtualDisplay.setSurface(consumer)}，远端是 {@code decoder.configure(fmt, consumer, null, 0)}，
 * 两者对上层是同一件事 —— 消费者都是 TextureView 的 SurfaceTexture。解码器零拷贝直渲，
 * 绝不把帧解成 Bitmap（那要多一次 GPU→CPU→GPU 的搬运，30fps 下直接烧满 CPU）。
 *
 * <p>五个必须做对的点：
 * <ol>
 *   <li><b>没 CSD 之前不解码</b>：先到的帧全丢（否则日志里全是 {@code non-existing PPS 0 referenced}），
 *       并让传输层去要 IDR。</li>
 *   <li><b>解码器的第一帧必须是 IDR</b>：CSD 先于 Surface 到达时，首包 IDR 会在解码器还没建好时被丢，
 *       之后的 P 帧一喂进去 MediaCodec 就停在"等同步点"（不吐输出、不还输入缓冲），
 *       连后面补发的 IDR 都抢不到缓冲 → 永久黑窗。{@link #needKeyFrame} 专门管这件事，
 *       详见它的注释与 {@link AnnexB#isIdr}。</li>
 *   <li><b>CSD 变更 → 重建解码器</b>：{@code csd-0} 不能通过 setParameters 改，只能 release + 重新 configure。</li>
 *   <li><b>丢帧后要 IDR</b>：服务端丢帧时已经标了"只放行 IDR"，这里在"解码器还没准备好"的分支补一次
 *       keyframe 请求（带节流，不能每帧都打）。</li>
 *   <li><b>{@code releaseOutputBuffer(index, true)}</b>：false 只是把 buffer 还回去，不上屏（黑窗）；
 *       唯一允许传 false 的地方是 {@link #pushAllowed} 的限速分支（见那里）。</li>
 * </ol>
 */
public final class H264VideoSink {

    private static final String TAG = "MacDesk";

    /** 请求 IDR 的节流间隔：解码器没准备好时帧会连续到达，不能每帧都打一条 ctl 命令。 */
    private static final int KEYFRAME_REQ_MIN_INTERVAL_MS = 500;

    /** 单个输入包上限（防呆）：1080p 的 IDR 也远小于它。 */
    private static final int MAX_INPUT = 4 * 1024 * 1024;

    /** 要 IDR 的回调（由传输层实现 → 控制面 {@code KEYFRAME <win>}）。 */
    public interface KeyFrameRequester {
        void requestKeyFrame(int winId);
    }

    private final int winId;
    private final int hintW;
    private final int hintH;

    private Surface consumer;
    private byte[] csd;
    /** 没 start 码的 CSD（极少数厂商给长度前缀格式）：只能当第一帧喂进去，不能塞进 format。 */
    private byte[] inBandCsd;
    private MediaCodec decoder;
    private HandlerThread decThread;
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();

    /**
     * 解码器还没见到同步点（IDR）：在它之前喂的帧一律丢掉。
     *
     * <p>为什么要有这个标志（两条都是实测出来的）：
     * <ol>
     *   <li>新建/重建解码器后的<b>第一帧必须是 IDR</b>。先喂 P 帧时 MediaCodec 会停在"等同步点" 状态，
     *       既不吐输出也不还输入缓冲，后面的 IDR 连缓冲都抢不到 → 画面永久黑。
     *       CSD 先于 Surface 到达时这个窗口很长（首包 IDR 在解码器还没建好时就被丢了）。</li>
     *   <li>“输入缓冲全占满”而跳帧时，码流已经断了参：后续 P 帧解出来也是错的，只能等下一个 IDR。</li>
     * </ol>
     * 由本对象的锁保护（与 {@link #freeInputs} 同一把）。
     */
    private boolean needKeyFrame = true;

    private KeyFrameRequester requester = new KeyFrameRequester() {
        @Override
        public void requestKeyFrame(int id) {
        }
    };

    private volatile long decodedFrames;
    private volatile long droppedFrames;
    private volatile long bytesIn;
    private volatile int cropW = -1;
    private volatile int cropH = -1;
    private volatile long firstFrameAtMs = -1;
    private long lastKfReqAt;
    private volatile boolean released;

    // ------------------------------------------------- 上屏节流（宿主渲染出口的帧率上限）

    /**
     * 上屏帧率上限（{@code debug.macdesk.host_fps_cap}，默认 60；{@code 0} = 关掉整条门）。
     *
     * <p><b>为什么门只能在这里</b>：设备侧编码出来的帧率（实测 72~116fps）远高于面板 60Hz，
     * 多出来的帧在宿主只有一个去处 —— MediaCodec 解码后直接写进 TextureView 的 BufferQueue。
     * 宿主 App 每帧没有任何代码被调用（{@code RemoteWindow} 只是控制面，TextureView 的
     * {@code updateTexImage} 由 HWUI 在 vsync 里做），所以“少喂帧给合成器”只能在渲染出口这一步做。
     *
     * <p><b>代价说清楚</b>：{@code releaseOutputBuffer(index,false)} 只省“上屏/合成”，**不省解码**
     * （解码器照样把帧解出来）。真正省解码与带宽的是设备侧编码目标帧率（{@code RemoteScreen}
     * 的 {@code KEY_FRAME_RATE}/{@code max-fps-to-encoder}）—— 那是另一条链上的改动，不在本类。
     *
     * <p><b>为什么不能丢输入侧</b>：丢了 P 帧后面的帧就缺参考帧，整条流要等下一个 IDR 才能恢复
     * （见 {@link #needKeyFrame}）；所以门只放在输出，输入永远全喂。
     */
    private volatile int hostFpsCap = readHostFpsCap();
    /** 令牌桶：容量 2 帧（容忍解码器成对吐帧的抖动），每 1/cap 秒补 1 个令牌。 */
    private double capTokens = 2.0;
    private long capLastNs;
    /** 被本门丢掉的帧数（只统计“没上屏”，不影响 {@link #decodedFrames} 的语义）。 */
    private volatile long capSkipped;
    /** 统计窗口（{@code 2s} 一行）：本窗口内上屏帧数与上次输出时刻。 */
    private long capPush;
    private long capStatsAt;

    private static int readHostFpsCap() {
        int def = 60;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = String.valueOf(get.invoke(null, "debug.macdesk.host_fps_cap",
                    String.valueOf(def))).trim();
            int n = Integer.parseInt(v);
            return n <= 0 ? 0 : Math.min(n, 240);
        } catch (Throwable t) {
            return def;
        }
    }

    /**
     * 这一帧准不准上屏（令牌桶）。
     *
     * <p>三个不受限的例外（用户看得见的地方不能因为节流而“黑着等下个 IDR”）：
     * <ol>
     *   <li>首帧（{@link #firstFrameAtMs} 还没定）—— 它决定窗口“有画面了”的判定；</li>
     *   <li>IDR/关键帧与 CSD（{@code BUFFER_FLAG_CODEC_CONFIG}）—— CSD 重建或丢帧后靠它恢复画面，
     *       丢掉就是多黑一段时间；</li>
     *   <li>{@code cap=0} —— 整条门关掉（回滚）。</li>
     * </ol>
     */
    private boolean pushAllowed(MediaCodec.BufferInfo info) {
        int cap = hostFpsCap;
        if (cap <= 0) return true;
        int bypass = MediaCodec.BUFFER_FLAG_KEY_FRAME | MediaCodec.BUFFER_FLAG_CODEC_CONFIG;
        if (firstFrameAtMs < 0 || (info.flags & bypass) != 0) return true;
        long now = System.nanoTime();
        if (capLastNs == 0L) capLastNs = now;
        double add = (now - capLastNs) / 1e9 * cap;
        capLastNs = now;
        capTokens = Math.min(2.0, capTokens + add);
        if (capTokens >= 1.0) {
            capTokens -= 1.0;
            return true;
        }
        return false;
    }

    /** 每 2s 一行上屏统计（{@code push_fps} = 真正交给合成器的帧率）。 */
    private void logPushStats() {
        long now = SystemClock.elapsedRealtime();
        if (capStatsAt == 0L) {
            capStatsAt = now;
            return;
        }
        long dt = now - capStatsAt;
        if (dt < 2000L) return;
        // 顺手重读开关：{@code setprop debug.macdesk.host_fps_cap N} 不用重启/重连就生效
        hostFpsCap = readHostFpsCap();
        Log.i(TAG, String.format(java.util.Locale.US,
                "rvideo: push cap=%d push_fps=%.1f skipped=%d decoded=%d win=%d",
                hostFpsCap, capPush * 1000.0 / dt, capSkipped, decodedFrames, winId));
        capPush = 0;
        capSkipped = 0;
        capStatsAt = now;
    }

    H264VideoSink(int winId, int hintW, int hintH) {
        this.winId = winId;
        this.hintW = hintW & ~1;
        this.hintH = hintH & ~1;
    }

    void setKeyFrameRequester(KeyFrameRequester r) {
        if (r != null) requester = r;
    }

    /** 交上消费端 Surface（TextureView 的 SurfaceTexture 的 Surface）。可以换/清空后再交。 */
    void attach(Surface surface) {
        boolean ready;
        synchronized (this) {
            consumer = surface;
            ready = csd != null;
            Log.i(TAG, "rvideo: sink attach win=" + winId + " size=" + hintW + "x" + hintH
                    + " csd=" + (csd == null ? 0 : csd.length) + " surface=" + (surface != null ? 1 : 0));
        }
        if (ready) {
            configure();
        }
    }

    /** 解绑输出（TextureView 销毁/关窗）：解码器释放，Surface 由调用方负责。 */
    void detach() {
        DecoderParts parts;
        synchronized (this) {
            parts = takeDecoder();
            consumer = null;
        }
        // stop()/release() 必须在锁外做：解码器的回调线程会来抢这把锁（见 takeDecoder 注释）
        releaseQuietly(parts);
        Log.i(TAG, "rvideo: sink detach win=" + winId + " decoded=" + decodedFrames);
    }

    /** 收到 CSD（Annex-B 的 SPS+PPS 拼接）。变了就重建解码器。 */
    void onCsd(byte[] data) {
        if (data == null || data.length == 0) return;
        DecoderParts parts;
        boolean rebuild;
        synchronized (this) {
            if (csd != null && java.util.Arrays.equals(csd, data)) {
                // 同一份 CSD 重复下发（新连接补发/重连）：不动解码器，否则会把正在解的码流打断
                return;
            }
            csd = data;
            parts = decoder != null ? takeDecoder() : null;
            rebuild = consumer != null;
        }
        if (parts != null) {
            Log.i(TAG, "rvideo: csd 变更 → 重建解码器 win=" + winId + " bytes=" + data.length);
            releaseQuietly(parts);
        }
        if (rebuild) {
            configure();
        } else {
            Log.i(TAG, "rvideo: csd 已缓存（等 Surface）win=" + winId + " bytes=" + data.length);
        }
    }

    /** 一个码流包。没准备好（或还没见到 IDR）就丢（并要 IDR），绝不把半截码流喂进解码器。 */
    void onFrame(long ptsUs, byte[] data) {
        if (data == null || data.length == 0 || data.length > MAX_INPUT) {
            droppedFrames++;
            return;
        }
        // 先归一化再判 IDR：ensure() 可能重建成新数组，后面喂进去的必须是同一份数据
        byte[] payload = AnnexB.ensure(data);
        boolean idr = AnnexB.isIdr(payload);
        MediaCodec dec;
        int index;
        boolean unsynced;
        synchronized (this) {
            dec = decoder;
            // 解码器存在但还没同步：只放行 IDR
            unsynced = dec != null && needKeyFrame && !idr;
            index = -1;
            if (dec != null && !unsynced) {
                if (idr) needKeyFrame = false;
                index = freeInputs.isEmpty() ? -1 : freeInputs.poll();
            }
        }
        if (dec == null) {
            // 解码器还没建好（CSD/Surface 还没齐）：这一帧扔掉，但要让上游补 IDR
            droppedFrames++;
            requestKeyFrameThrottled();
            return;
        }
        if (unsynced) {
            // 只丢不喂：留出输入缓冲给后续真正能解的那一个 IDR
            droppedFrames++;
            requestKeyFrameThrottled();
            return;
        }
        if (index < 0) {
            // 输入缓冲全在解码器手里 = 解码跟不上（或者它已经卡住）：这一帧被跳过后面的 P 帧
            // 就缺参考帧了，只能等下一个 IDR 重新同步（与服务端丢帧后的 dropUntilIdr 同一个道理）
            synchronized (this) {
                needKeyFrame = true;
            }
            droppedFrames++;
            requestKeyFrameThrottled();
            return;
        }
        try {
            ByteBuffer buf = dec.getInputBuffer(index);
            if (buf == null) {
                droppedFrames++;
                synchronized (this) {
                    freeInputs.add(index);
                }
                return;
            }
            buf.clear();
            buf.put(payload);
            dec.queueInputBuffer(index, 0, payload.length, ptsUs, 0);
            bytesIn += payload.length;
        } catch (Throwable t) {
            droppedFrames++;
            synchronized (this) {
                freeInputs.add(index);
            }
            Log.w(TAG, "rvideo: queueInput 失败 win=" + winId + " err=" + t.getClass().getSimpleName());
        }
    }

    public long decodedFrames() {
        return decodedFrames;
    }

    public long droppedFrames() {
        return droppedFrames;
    }

    public long bytesIn() {
        return bytesIn;
    }

    public int cropWidth() {
        return cropW;
    }

    public int cropHeight() {
        return cropH;
    }

    /** 首帧渲染时刻（{@code elapsedRealtime}）；-1 = 还没出过帧。 */
    public long firstFrameAtMs() {
        return firstFrameAtMs;
    }

    void release() {
        released = true;
        DecoderParts parts;
        synchronized (this) {
            parts = takeDecoder();
            consumer = null;
            csd = null;
        }
        releaseQuietly(parts);
    }

    // ------------------------------------------------------------------ 解码器

    private void configure() {
        if (released || consumer == null || csd == null) return;
        try {
            byte[][] parts = AnnexB.splitCsd(csd);
            MediaFormat fmt = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, hintW, hintH);
            if (parts != null) {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(parts[0]));
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(parts[1]));
                inBandCsd = null;
            } else {
                // 没有 start 码：不能塞进 format（解出来是垃圾），只能当第一帧喂进去
                inBandCsd = csd;
            }
            try {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);   // 0 = realtime
            } catch (Throwable ignore) {
            }

            final MediaCodec dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            dec.configure(fmt, consumer, null, 0);
            // 新解码器必须先见到 IDR 才有意义（见 needKeyFrame 的注释）
            needKeyFrame = true;
            decThread = new HandlerThread("dec-" + winId);
            decThread.start();
            // setCallback 必须在 start() 之前（Running 态调用会抛 CodecException）
            dec.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec mc, int index) {
                    synchronized (H264VideoSink.this) {
                        freeInputs.add(index);
                    }
                    maybeFeedInBandCsd(mc, index);
                }
                @Override
                public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                    try {
                        // ★ 上屏节流（见 {@link #pushAllowed}）：只在“交给输出面”这一步让路。
                        //   false = 把 buffer 还给解码器、不上屏（不是“上屏后再丢”）。
                        boolean push = pushAllowed(info);
                        mc.releaseOutputBuffer(index, push);
                        if (!push) {
                            capSkipped++;
                            logPushStats();
                            return;
                        }
                        decodedFrames++;
                        capPush++;
                        logPushStats();
                        if (firstFrameAtMs < 0) {
                            firstFrameAtMs = SystemClock.elapsedRealtime();
                            Log.i(TAG, "rvideo: first_frame win=" + winId
                                    + " decoded=" + decodedFrames + " bytes=" + bytesIn);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "rvideo: releaseOutputBuffer 失败 win=" + winId
                                + " err=" + t.getClass().getSimpleName());
                    }
                }

                @Override
                public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                    Log.w(TAG, "rvideo: decoder error win=" + winId + " err=" + e.getMessage());
                }

                @Override
                public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
                    // 真实可显示几何：编码器常按 16 对齐（1080 → 1088），以流里的值为准打日志，
                    // 但窗口几何仍以宿主请求的 VD 尺寸为准（R1 设计 §3.2）
                    int w = format.containsKey(MediaFormat.KEY_WIDTH)
                            ? format.getInteger(MediaFormat.KEY_WIDTH) : -1;
                    int h = format.containsKey(MediaFormat.KEY_HEIGHT)
                            ? format.getInteger(MediaFormat.KEY_HEIGHT) : -1;
                    cropW = w;
                    cropH = h;
                    Log.i(TAG, "rvideo: cfg win=" + winId + " w=" + w + " h=" + h
                            + " req=" + hintW + "x" + hintH
                            + " csd_bytes=" + (csd == null ? 0 : csd.length)
                            + " codec=" + mc.getName());
                }
            }, new Handler(decThread.getLooper()));
            decoder = dec;
            dec.start();
            Log.i(TAG, "rvideo: decoder ok=1 win=" + winId + " name=" + dec.getName()
                    + " size=" + hintW + "x" + hintH
                    + " csd0=" + (parts == null ? "-" : String.valueOf(parts[0].length))
                    + " csd1=" + (parts == null ? "-" : String.valueOf(parts[1].length)));
        } catch (Throwable t) {
            decoder = null;
            Log.w(TAG, "rvideo: 解码器创建失败 win=" + winId + " err=" + t.getClass().getSimpleName()
                    + ":" + t.getMessage());
        }
    }

    /** 要释放的解码器 + 它的事件线程（见 {@link #takeDecoder()}）。 */
    private static final class DecoderParts {
        final MediaCodec codec;
        final HandlerThread thread;

        DecoderParts(MediaCodec codec, HandlerThread thread) {
            this.codec = codec;
            this.thread = thread;
        }
    }

    /**
     * 把当前解码器从字段上摘下来（在锁内，很快）。
     *
     * <p>为什么摘下来和真正 stop() 要分开：解码器的回调线程会来抢这把锁
     * （{@code onInputBufferAvailable} 要往 {@code freeInputs} 里放 index），
     * 而 {@code stop()} 会等回调线程把事件处理完 —— 在锁内 stop 就是一次自锁。
     */
    private synchronized DecoderParts takeDecoder() {
        DecoderParts parts = new DecoderParts(decoder, decThread);
        decoder = null;
        decThread = null;
        freeInputs.clear();
        return parts;
    }

    /** 在锁外释放（stop 失败也要继续 release，否则 codec 实例会泄漏）。 */
    private static void releaseQuietly(DecoderParts parts) {
        if (parts == null) return;
        try {
            if (parts.codec != null) parts.codec.stop();
        } catch (Throwable ignore) {
        }
        try {
            if (parts.codec != null) parts.codec.release();
        } catch (Throwable ignore) {
        }
        if (parts.thread != null) parts.thread.quitSafely();
    }

    /** 没有 start 码的 CSD：借第一个空闲输入缓冲喂进去（pts 0），随后正常帧才解得出来。 */
    private void maybeFeedInBandCsd(MediaCodec mc, int index) {
        final byte[] inBand;
        synchronized (this) {
            inBand = inBandCsd;
            if (inBand == null) return;
            inBandCsd = null;
            // 把这个 index 从空闲池里摘出来：它马上要被 CSD 占用，不能留给后面的帧
            freeInputs.remove(index);
        }
        try {
            ByteBuffer buf = mc.getInputBuffer(index);
            if (buf == null) return;
            buf.clear();
            buf.put(inBand);
            mc.queueInputBuffer(index, 0, inBand.length, 0, 0);
            Log.i(TAG, "rvideo: csd 以 in-band 方式喂入 win=" + winId + " bytes=" + inBand.length);
        } catch (Throwable t) {
            Log.w(TAG, "rvideo: in-band csd 失败 win=" + winId + " err=" + t.getClass().getSimpleName());
            synchronized (this) {
                freeInputs.add(index);
            }
        }
    }

    private void requestKeyFrameThrottled() {
        long now = SystemClock.uptimeMillis();
        if (now - lastKfReqAt < KEYFRAME_REQ_MIN_INTERVAL_MS) return;
        lastKfReqAt = now;
        Log.i(TAG, "rvideo: 要 IDR win=" + winId + " reason=解码器未就绪");
        requester.requestKeyFrame(winId);
    }
}
