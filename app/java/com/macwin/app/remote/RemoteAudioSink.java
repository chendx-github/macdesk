package com.macwin.app.remote;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * 远端全局音频的播放出口，有两条通路，由设备侧发来的格式头（{@code type=3}）决定：
 * <ul>
 *   <li><b>PCM 直通</b>（{@code "PCMS" + int32 rate + int32 channels}）：{@code type=4} 的载荷就是
 *       PCM16，直接 {@link AudioTrack#write}，<b>不建 MediaCodec</b>。</li>
 *   <li><b>Opus</b>（载荷是 OpusHead）：一个包 → {@link MediaCodec} 解出 PCM → AudioTrack。</li>
 * </ul>
 *
 * <p>为什么要有 PCM 档：ADT-3 的 {@code c2.android.opus.decoder} 解手机（API 37）的 Opus 包第一包就进
 * Error 态（{@code pcm_bytes=0}；带 csd-0 不带 csd-0 都一样），宿主一个样本都拿不到。PCM 把解码这一环
 * 整个拿掉 —— 代价是带宽（48k×2ch×16bit ≈ 1536kbps），USB/adb 隧道完全吃得下。
 *
 * <p>参数与设备侧流一致（48000 / 2ch / PCM16）：一致就免了重采样 —— 让 AudioTrack 自己重采样会多一层
 * 延迟和抖动，而这条路本来就是延迟敏感的。PCM 头里带了设备侧的 rate/channels，对不上会报日志（不静默）。
 *
 * <p>为什么建完要查 {@link AudioTrack#getPerformanceMode()}：{@code PERFORMANCE_MODE_LOW_LATENCY} 只是
 * "请求"，系统可以不满足（ADT-3 这类 TV 上通常退化成 {@code NONE}：AAudio 的快速通路要求硬件深缓冲）。
 * 退化之后还按 40ms 的小缓冲播，就会每隔几十毫秒欠载一次 —— 听感是持续的"哒哒"爆音。所以退化时
 * <b>释放重建</b>一份 80ms 的缓冲（spec §3 的 60~100ms）。{@code getPerformanceMode()} 只能在创建后查，
 * 因此只能"先建小的、查、不行再重建"。
 *
 * <p>P1 的同步策略是<b>到达即播</b>：scrcpy 也不把音频对到视频时钟（只按 pts 检测 >100ms 的断点），
 * 这里 pts 只进统计与断点日志，不做重排（重排 = 主动加延迟，offset 校准留给 P2）。
 */
public final class RemoteAudioSink {

    private static final String TAG = "MacDesk";

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int BYTES_PER_SAMPLE = 2;

    /** 低延迟档的请求缓冲（≈40ms）：一块 PCM ≈21ms，两块够转。 */
    private static final int SMALL_BUFFER_MS = 40;
    /** 退化档的缓冲（80ms，spec §3 的 60~100ms 中值）：TV 上只能靠缓冲扛抖动。 */
    private static final int FALLBACK_BUFFER_MS = 80;

    /** 待喂给解码器的包上限：超过就丢最旧（音频不能像视频那样等 IDR，但也不能无界堆积）。 */
    private static final int PENDING_MAX = 16;

    /** PCM 直通格式头的魔数（设备侧 {@code RemoteAudio.PCM_MAGIC}）：4 字节魔数 + int32 rate + int32 ch。 */
    private static final byte[] PCM_MAGIC = {'P', 'C', 'M', 'S'};
    /** PCM 格式头长度：魔数 4 + rate 4 + channels 4（大端）。 */
    private static final int PCM_HEADER_LEN = 12;

    /**
     * 同一份 CSD 下最多就地重建几次解码器（0 —> 1 —> 2 次，即最多 3 个解码器实例）。
     *
     * <p>为什么必须有上限：解码器一建就进 Error（比如本机没有可用的 Opus 解码器）时，“出错就重建”
     * 会变成<b>每包一次</b>的重建风暴 —— 每次重建一个 HandlerThread + 一个 MediaCodec，CPU 与日志
     * 双爆（emulator API 36 实测：c2.android.opus.decoder 一建就报 Error 0xe，5s 内几十次重建）。
     * 到顶就认输（{@code gaveUp}），交给看门狗重启整条音频面；看门狗也只有 3 次。
     */
    private static final int MAX_REBUILDS = 2;

    /** 统计行间隔（验收要求每 2s 一行 {@code raud: frames=…}）。 */
    private static final long STATS_INTERVAL_MS = 2000L;

    private final ArrayDeque<byte[]> pendingData = new ArrayDeque<>();
    private final ArrayDeque<Long> pendingPts = new ArrayDeque<>();
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();

    private AudioTrack track;
    private MediaCodec decoder;
    private HandlerThread decThread;

    /** 当前解码器能用的 CSD（裁过的 OpusHead）：{@code csd-0} 只能 configure 时给，变了必须重建解码器。 */
    private byte[] csd;

    private volatile boolean released;
    /** 解码器报过错（CodecException）：它不会再吐输出也不会还输入缓冲，只能整块重建。 */
    private volatile boolean broken;
    /** 重建预算用完（{@link #MAX_REBUILDS}）：不再自己重建，也不再把包喂给一个已经死了的解码器。 */
    private volatile boolean gaveUp;
    private int rebuilds;
    private volatile long frames;
    private volatile long dropped;
    private volatile long encodedBytes;
    private volatile long pcmBytes;

    /**
     * 当前是不是 PCM 直通档。
     *
     * <p>为什么用 volatile 且只由格式头改：这是“这条流的载荷该怎么解释”的开关，读包线程和状态查询都要看；
     * 且它必须与“解码器是否已释放”一致 —— 一旦置 true，onFrame 就绝不再碰 decoder（否则就是这次事故里
     * 那个 {@code queueInputBuffer() ... Released state} 刷屏的源头）。
     */
    private volatile boolean pcm;
    /** 设备侧声明的采样率/声道（只用于日志对账：出口固定 48k/2ch，不一致就是变调/变速风险）。 */
    private volatile int pcmRate = SAMPLE_RATE;
    private volatile int pcmChannels = CHANNELS;

    private long statsAtMs = SystemClock.elapsedRealtime();
    private long statsFrames;
    private long statsBytes;
    private long lastPtsUs = -1;

    /**
     * 构造时**不建** {@link AudioTrack}：音频没开的时候一条已经 play() 的输出轨道就存在了
     * （多台设备就是多条），而它一旦 play() 就占住一条音频输出通路。所以推迟到真的要用那一刻
     * （第一个 CSD / 第一个包）。
     */
    RemoteAudioSink() {
    }

    /** 解码器是否报过错（由 {@code DeviceLink} 的看门狗读）。 */
    boolean broken() {
        return broken;
    }

    /**
     * 一路全局音频的格式头（{@code type=3}）：PCM 头就转 PCM 直通，OpusHead 就走原来的解码通路。
     *
     * <p>同一份头重复下发（重连补发/重启补发）时不动解码器：重建会把正在放的声音打断。
     *
     * <p>顺序：<b>先解码器、再音频出口</b>。反过来的话，解码器建失败时已经有一条 play() 着的
     * AudioTrack 在白白占着一条音频输出通路（多设备就是多路），而它一个样本也拿不到。
     * PCM 档没有解码器，所以只有“音频出口”这一步。
     */
    void onCsd(byte[] head) {
        if (head == null || head.length == 0) return;
        if (isPcmHeader(head)) {
            onPcmHeader(head);
            return;
        }
        boolean rebuild;
        synchronized (this) {
            if (csd != null && java.util.Arrays.equals(csd, head)) return;
            csd = head;
            // 格式头是 OpusHead = 设备侧回到了 Opus 档（回滚）：之后的帧要重新交给解码器
            pcm = false;
            // 新 CSD = 新的一轮：重建预算重新给（设备侧重启采集后会重发 OpusHead）
            rebuilds = 0;
            gaveUp = false;
            rebuild = true;
        }
        if (rebuild) {
            Log.i(TAG, "raud: csd bytes=" + head.length + " (重建解码器)");
            rebuildDecoder("csd");
            ensureTrack();
        }
    }

    /**
     * PCM 格式头：切到（或已处于）PCM 直通，只建音频出口，<b>绝不建解码器</b>。
     *
     * <p>为什么见到头就把旧解码器拆了：PCM 帧不该进它，留着只是一颗定时炸弹（一旦哪条路径误喂就会
     * 重现 {@code Released state} 刷屏）。
     */
    private void onPcmHeader(byte[] head) {
        int rate = readInt(head, 4);
        int channels = readInt(head, 8);
        DecoderParts parts;
        synchronized (this) {
            if (pcm && rate == pcmRate && channels == pcmChannels) return;
            pcm = true;
            pcmRate = rate;
            pcmChannels = channels;
            // 解码器的错误状态在 PCM 档无意义：不复位的话看门狗会因一个建都没建起来的解码器
            // 把整条音频面重启（日志上就是“解码器错 → restart”无限循环）
            broken = false;
            gaveUp = false;
            csd = null;
            parts = takeDecoder();
            pendingData.clear();
            pendingPts.clear();
        }
        releaseQuietly(parts);
        Log.i(TAG, "raud: pcm header ok=1 rate=" + rate + " ch=" + channels
                + " bytes=" + head.length + " → 走 PCM 直通（不建解码器）");
        if (rate != SAMPLE_RATE || channels != CHANNELS) {
            Log.w(TAG, "raud: pcm 参数与出口不一致 dev=" + rate + "/" + channels
                    + " track=" + SAMPLE_RATE + "/" + CHANNELS + " → 会变调/变速");
        }
        ensureTrack();
    }

    /** PCM 格式头判定：魔数 + 长度。OpusHead 永远不以 "PCMS" 开头，不会误判。 */
    private static boolean isPcmHeader(byte[] head) {
        if (head == null || head.length < PCM_HEADER_LEN) return false;
        for (int i = 0; i < PCM_MAGIC.length; i++) {
            if (head[i] != PCM_MAGIC[i]) return false;
        }
        return true;
    }

    /** 大端读 int32（与设备侧 {@code putInt} 对应）。 */
    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    /** 一个音频包（{@code type=4}）：PCM 档 = 原始 PCM16，Opus 档 = 一个 Opus 包（不需要再切）。 */
    void onFrame(long ptsUs, byte[] data) {
        if (released || data == null || data.length == 0) return;
        if (pcm) {
            onPcmFrame(ptsUs, data);
            return;
        }
        // 解码器进过 Error 态（典型：喂了它不认的 csd-0 / 包）：在这里（读包线程）就地重建一次。
        // 为什么不在回调里重建：rebuild 会把正在跑回调的那个 codec stop()/release()，等于回调线程
        // 自己 join 自己（见 onError 的注释）。读包线程是安全的、而且每一包都会走到 —— 就算这一包
        // 白丢了，下一包就能用新解码器解。连续重建失败会置 broken，由看门狗重启整条音频面。
        if (broken) rebuildDecoder("decoder_error");
        frames++;
        encodedBytes += data.length;
        if (frames == 1) {
            // 首包：宿主側“没声音”时第一件事就是分清“没收到包”还是“解不出来”
            Log.i(TAG, "raud: first_frame bytes=" + data.length + " pts_us=" + ptsUs);
        }
        if (lastPtsUs >= 0 && ptsUs > lastPtsUs + 100_000L) {
            // P1 不补静音，只把断点打出来：听感上"跳了一下"时能直接对上是不是这里
            Log.i(TAG, "raud: 断点 pts_us=" + ptsUs + " prev=" + lastPtsUs
                    + " gap_ms=" + ((ptsUs - lastPtsUs) / 1000));
        }
        lastPtsUs = ptsUs;
        int index = -1;
        MediaCodec dec;
        synchronized (this) {
            dec = decoder;
            if (dec != null && !freeInputs.isEmpty()) index = freeInputs.poll();
            if (dec == null) {
                // 还没 CSD：包直接丢（解不了），设备侧补发 CSD 之后立刻恢复
                dropped++;
                stats();
                return;
            }
            if (index < 0) {
                pendingData.addLast(data);
                pendingPts.addLast(ptsUs);
                while (pendingData.size() > PENDING_MAX) {
                    pendingData.removeFirst();
                    pendingPts.removeFirst();
                    dropped++;
                }
                stats();
                return;
            }
        }
        feed(dec, index, ptsUs, data);
        stats();
    }

    /**
     * PCM 直通的一帧：不碰解码器，直接阻塞写入音频出口。
     *
     * <p>为什么用 {@code WRITE_BLOCKING}：这是整条链<b>唯一</b>的节流点 —— 缓冲满了就在这里等，
     * 压力反向传回读包线程 → 设备侧连接队列丢最旧（丢一块 PCM 只是一个小缺口，非阻塞写会直接丢样本）。
     *
     * <p>注意这里绝不调用 feed/rebuildDecoder：解码器一进 Error 态就会每包刷
     * “Invalid to call at Released state”，而那正是这次要绕开的故障面。
     */
    private void onPcmFrame(long ptsUs, byte[] data) {
        frames++;
        if (frames == 1) {
            Log.i(TAG, "raud: first_frame bytes=" + data.length + " pts_us=" + ptsUs + " mode=pcm");
        }
        if (lastPtsUs >= 0 && ptsUs > lastPtsUs + 100_000L) {
            Log.i(TAG, "raud: 断点 pts_us=" + ptsUs + " prev=" + lastPtsUs
                    + " gap_ms=" + ((ptsUs - lastPtsUs) / 1000));
        }
        lastPtsUs = ptsUs;
        AudioTrack t = track;
        if (t == null) {
            // 格式头已经到了但轨没建起来（建轨失败）：这里补建，否则 PCM 会“收到了但没人接”
            ensureTrack();
            t = track;
        }
        if (t == null) {
            dropped++;
            stats();
            return;
        }
        try {
            int n = t.write(data, 0, data.length, AudioTrack.WRITE_BLOCKING);
            if (n <= 0) {
                dropped++;
                Log.w(TAG, "raud: pcm write ok=0 ret=" + n + " bytes=" + data.length);
            } else {
                pcmBytes += n;
                encodedBytes += data.length;
            }
        } catch (Throwable e) {
            dropped++;
            Log.w(TAG, "raud: pcm write 失败 err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        }
        stats();
    }

    void release() {
        released = true;
        DecoderParts parts;
        synchronized (this) {
            parts = takeDecoder();
            pendingData.clear();
            pendingPts.clear();
            csd = null;
        }
        releaseQuietly(parts);
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.pause();
                t.flush();
                t.release();
            } catch (Throwable ignore) {
            }
        }
        Log.i(TAG, "raud: sink release mode=" + (pcm ? "pcm" : "opus")
                + " frames=" + frames + " dropped=" + dropped
                + " encoded_bytes=" + encodedBytes + " pcm_bytes=" + pcmBytes
                + " track=" + (t == null ? 0 : 1));
    }

    // ------------------------------------------------------------------ 音频出口

    /** 懒建音频出口（只在真的要放的时候建，见构造函数的注释）。幂等。 */
    private void ensureTrack() {
        synchronized (this) {
            if (track != null || released) return;
        }
        createTrack();
    }

    private void createTrack() {
        try {
            AudioTrack t = openTrack(SMALL_BUFFER_MS);
            int perf = t.getPerformanceMode();
            if (perf != AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
                Log.i(TAG, "raud: track performance=" + perf + "（低延迟不可用）→ 缓冲放大到 "
                        + FALLBACK_BUFFER_MS + "ms");
                try {
                    t.release();
                } catch (Throwable ignore) {
                }
                t = openTrack(FALLBACK_BUFFER_MS);
            }
            t.play();
            track = t;
            Log.i(TAG, "raud: track ok=1 rate=" + SAMPLE_RATE + " ch=" + CHANNELS
                    + " perf=" + t.getPerformanceMode()
                    + " buf_ms=" + (t.getBufferSizeInFrames() * 1000 / SAMPLE_RATE));
        } catch (Throwable e) {
            // 音频出口建不出来不能让上游（读包线程/画面）一起死：只记日志，帧继续丢
            Log.w(TAG, "raud: track ok=0 err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        }
    }

    private static AudioTrack openTrack(int bufferMs) {
        int min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        int want = SAMPLE_RATE * CHANNELS * BYTES_PER_SAMPLE * bufferMs / 1000;
        int bytes = Math.max(min > 0 ? min : want, want);
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    // ------------------------------------------------------------------ 解码器

    private void rebuildDecoder(String why) {
        if (released || csd == null || gaveUp) return;
        if (rebuilds > MAX_REBUILDS) {
            gaveUp = true;
            broken = true;
            Log.w(TAG, "raud: decoder give_up rebuilds=" + rebuilds + " why=" + why
                    + " reason=连续重建仍进 Error 态（本机没有可用的 Opus 解码器 / CSD 不被接受）"
                    + " → 交给看门狗重启音频面");
            return;
        }
        rebuilds++;
        // 新解码器 = 新机会：先清错，真错了 feed/onError 会再置上（否则会每一包都重建一次）
        broken = false;
        DecoderParts parts;
        final byte[] head;
        synchronized (this) {
            parts = takeDecoder();
            pendingData.clear();
            pendingPts.clear();
            head = csd;
        }
        releaseQuietly(parts);
        try {
            final boolean withCsd = audCsdEnabled();
            MediaFormat fmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNELS);
            if (withCsd) {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(head));
            }
            final MediaCodec dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            dec.configure(fmt, null, null, 0);
            decThread = new HandlerThread("raud-dec");
            decThread.start();
            // setCallback 必须在 start() 之前（Running 态调用会抛）
            dec.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec mc, int index) {
                    byte[] data;
                    long pts;
                    synchronized (RemoteAudioSink.this) {
                        // 重建后的旧 codec 可能还会回调一次：它的 index 不能进新解码器的空闲表
                        if (mc != decoder) return;
                        if (pendingData.isEmpty()) {
                            freeInputs.add(index);
                            return;
                        }
                        data = pendingData.removeFirst();
                        pts = pendingPts.removeFirst();
                    }
                    feed(mc, index, pts, data);
                }

                @Override
                public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                    try {
                        synchronized (RemoteAudioSink.this) {
                            if (mc != decoder) return;
                            // 解码器真的吐出了 PCM = 它可用：重建预算归零（之后真出错还能再救一次）
                            rebuilds = 0;
                        }
                        AudioTrack t = track;
                        if (t == null) {
                            // 解码器出来了但出口还没建（CSD 缺失/建轨失败后重试成功）：这里补建，
                            // 否则 PCM 会“解出来了但没人接”，听感就是完全没声。
                            ensureTrack();
                            t = track;
                        }
                        if (t != null && info.size > 0) {
                            ByteBuffer buf = mc.getOutputBuffer(index);
                            if (buf != null) {
                                buf.position(info.offset);
                                buf.limit(info.offset + info.size);
                                // WRITE_BLOCKING：缓冲满就在这里等一下 — 这是整条音频链**唯一**的节流点。
                                // 非阻塞写会直接丢样本（= 爆音），而这里等一下只是把延迟压在缓冲上限内。
                                t.write(buf, info.size, AudioTrack.WRITE_BLOCKING);
                                pcmBytes += info.size;
                            }
                        }
                        mc.releaseOutputBuffer(index, false);
                    } catch (Throwable e) {
                        Log.w(TAG, "raud: 写 AudioTrack 失败 err=" + e.getClass().getSimpleName());
                    }
                }

                @Override
                public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                    // 不在回调里重建（会把回调线程自己 join 掉）：只置标记，由读包线程（onFrame）
                    // 或 DeviceLink 的看门狗走重启。
                    broken = true;
                    Log.w(TAG, "raud: decoder error err=" + e.getMessage() + " → 等重建/看门狗重启");
                }

                @Override
                public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
                    Log.i(TAG, "raud: decoder cfg codec=" + mc.getName()
                            + " rate=" + format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            + " ch=" + format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                }
            }, new Handler(decThread.getLooper()));
            decoder = dec;
            dec.start();
            Log.i(TAG, "raud: decoder ok=1 name=" + dec.getName() + " why=" + why
                    + " csd0=" + head.length + " csd0_set=" + (withCsd ? 1 : 0)
                    + " rate=" + SAMPLE_RATE + " ch=" + CHANNELS);
        } catch (Throwable e) {
            Log.w(TAG, "raud: decoder ok=0 why=" + why
                    + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        }
    }

    /**
     * 是否把 OpusHead 当 {@code csd-0} 交给解码器（默认 **关**）。
     *
     * <p>实测（ADT-3 + c2.android.opus.decoder）：给了 csd-0 之后解码器进 Error 态，
     * 之后每次 {@code queueInputBuffer} 都抛 IllegalStateException，声音一帧也出不来。
     * Opus 包自带帧头，MediaCodec 的 opus 解码器不需要 csd 就能解 —— 想看回原行为：
     * {@code setprop debug.macdesk.aud_csd 1}。
     */
    private static boolean audCsdEnabled() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, "debug.macdesk.aud_csd", "0");
            return Integer.parseInt(String.valueOf(v).trim()) > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把一包喂进解码器（在锁外做：{@code queueInputBuffer} 是 binder 调用）。 */
    private void feed(MediaCodec dec, int index, long ptsUs, byte[] data) {
        try {
            ByteBuffer buf = dec.getInputBuffer(index);
            if (buf == null) {
                synchronized (this) {
                    freeInputs.add(index);
                }
                return;
            }
            buf.clear();
            buf.put(data);
            dec.queueInputBuffer(index, 0, data.length, ptsUs, 0);
            if (frames <= 3) {
                // 前几包打出来：宿主"没声音"时第一件事就是分清"没收到包"还是"解不出来"
                Log.i(TAG, "raud: in n=" + frames + " bytes=" + data.length + " pts_us=" + ptsUs);
            }
        } catch (IllegalStateException bad) {
            // 解码器进 Error 态（典型：喂了它不认的 csd / 包）：置错并由读包线程重建，不能一直刷错误。
            // csd 必须留着 —— 之前这里把 csd 置 null，于是 rebuildDecoder() 开头的 csd==null 守卫
            // 直接 return，声音从此永久断掉（只能等 5s 看门狗把整条音频面重建）。
            dropped++;
            broken = true;
            synchronized (this) {
                if (decoder == dec) freeInputs.add(index);
            }
            Log.w(TAG, "raud: decoder Error 态 reason=" + bad.getMessage() + " → 下一包重建");
        } catch (Throwable e) {
            dropped++;
            synchronized (this) {
                if (decoder == dec) freeInputs.add(index);
            }
            Log.w(TAG, "raud: queueInput 失败 err=" + e.getClass().getSimpleName());
        }
    }

    /** 要释放的解码器 + 它的事件线程（摘下来和真正 stop 分开，避免回调线程抢锁自锁）。 */
    private static final class DecoderParts {
        final MediaCodec codec;
        final HandlerThread thread;

        DecoderParts(MediaCodec codec, HandlerThread thread) {
            this.codec = codec;
            this.thread = thread;
        }
    }

    private synchronized DecoderParts takeDecoder() {
        DecoderParts parts = new DecoderParts(decoder, decThread);
        decoder = null;
        decThread = null;
        freeInputs.clear();
        return parts;
    }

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

    // ------------------------------------------------------------------ 统计

    /** 每 2s 一行：帧数、码率、欠载次数（欠载 > 0 就说明音频出口来不及，听感上是爆音）。 */
    private void stats() {
        long now = SystemClock.elapsedRealtime();
        long dt = now - statsAtMs;
        if (dt < STATS_INTERVAL_MS) return;
        long df = frames - statsFrames;
        long db = encodedBytes - statsBytes;
        statsAtMs = now;
        statsFrames = frames;
        statsBytes = encodedBytes;
        AudioTrack t = track;
        int underrun = -1;
        int perf = -1;
        if (t != null) {
            try {
                underrun = t.getUnderrunCount();
            } catch (Throwable ignore) {
            }
            try {
                perf = t.getPerformanceMode();
            } catch (Throwable ignore) {
            }
        }
        // kbps 用**收到的载荷字节数**算：Opus 档 = 设备侧编码器实际吐出的码率；PCM 档 = 约 1536kbps
        // （这个数应当稳定在 1500kbps 上下，明显偏低 = 采集没满速，偏高 = 重复计数）
        long kbps = dt <= 0 ? 0 : db * 8 / dt;
        Log.i(TAG, "raud: frames=" + frames + " kbps≈" + kbps + " underrun=" + underrun
                + " df=" + df + " dropped=" + dropped + " perf=" + perf
                + " broken=" + (broken ? 1 : 0)
                + " pcm=" + (pcm ? 1 : 0)
                + " pcm_bytes=" + pcmBytes
                + " pending=" + pendingData.size());
    }
}
