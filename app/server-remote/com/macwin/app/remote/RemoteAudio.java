package com.macwin.app.remote;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * 全局音频面：一条<b>独立端口</b>（默认 27933）上的二进制音频流，一台设备一路（winId 恒为 0）。
 *
 * <p>为什么不和视频共用一条流：视频大 IDR 一进同一条队列就把音频堵在它后面（听感上是每几秒"断一下"）。
 * 两条流在 adb 上是两条独立的 A_OPEN，互不排队 —— 与 {@link RemoteVideo} 之所以独立于控制面同一个道理。
 *
 * <p>握手（与视频面同一个 token）：
 * <pre>
 *   C&gt;S  AUDIO &lt;token&gt;\n
 *   S&gt;C  OK audio port=27933\n     # 之后这条流上只有二进制包
 * </pre>
 * 包格式沿用视频面的 17 字节头（大端）：
 * <pre>
 *   [1B type][4B winId][4B len][8B ptsUs] + payload
 *   type=3 AUDIO_CSD   payload = 格式头：Opus 档是裁过的 OpusHead（宿主当 {@code csd-0}），
 *                               PCM 档是 "PCMS" + int32 rate + int32 channels（{@link #pcmHeader}）
 *   type=4 AUDIO_FRAME payload = Opus 档：一个 Opus 包（一个 output buffer = 一包，不要自己再切帧）
 *                               PCM 档：一块原始 PCM16（小端，交错），长度即 read 返回的字节数
 * </pre>
 *
 * <p>采集/编码参数照 scrcpy：{@code REMOTE_SUBMIX} / 48kHz / 2ch / PCM16 / Opus@128kbps。
 *
 * <p><b>两条通路（{@code debug.macdesk.aud_pcm}，默认 1 = PCM 直通）</b>：
 * <ul>
 *   <li>PCM 直通：{@link AudioRecord} 读出来的 PCM16 直接当载荷发，<b>不建 MediaCodec</b>。
 *       为什么默认走它：ADT-3 的 {@code c2.android.opus.decoder} 收到手机（API 37）编码的包第一包就进
 *       Error 态（{@code pcm_bytes=0}，两种 csd 都一样），宿主根本解不出声音。PCM 把这一环整个拿掉，
 *       代价是带宽（48k×2ch×16bit ≈ 1536kbps；USB/adb 隧道扛得住）。</li>
 *   <li>Opus：原通路，{@code setprop debug.macdesk.aud_pcm 0} 回滚用。</li>
 * </ul>
 * shell(uid 2000) 持有 {@code CAPTURE_AUDIO_OUTPUT}，所以不需要 root/Shizuku；API≥31 必须给
 * {@link AudioRecord.Builder#setContext} 喂 {@code com.android.shell} 的 package context（{@link RemoteMain#ctx}），
 * 否则 {@code build()} 拿不到 AttributionSource 直接抛。
 *
 * <p>三条不能省的守护（都是"手机整机变哑"这个事故面逼出来的，不是锦上添花）：
 * <ol>
 *   <li><b>释放顺序固定</b>：先 stop 编码器，再 stop+release {@link AudioRecord}。AudioRecord 不 release
 *       时 REMOTE_SUBMIX 会一直把整机输出"抽走"，症状就是手机自己永久无声。</li>
 *   <li><b>最后一条连接断开就停采集</b>：宿主崩了/链路断了没人发 {@code AUDIO off}，采集必须自己停
 *       （见 {@link #disconnect}）—— 否则手机上永远没有外放。</li>
 *   <li><b>开是幂等的</b>：宿主看门狗会重复发 {@code AUDIO on}，已经在采就只回状态、不重建
 *       （重建会先恢复外放再被抽走，听感是一次"咔"）。</li>
 * </ol>
 */
final class RemoteAudio {

    private static final String TAG = RemoteMain.TAG;

    /** 音频面端口：与控制面 27931 / 视频面 27932 错开（USB 拥塞时音频不能被视频的队列堵住）。 */
    static final int DEFAULT_PORT = 27933;

    /** 包类型：3 = AUDIO_CSD（格式头，Opus 档发 OpusHead，PCM 档发 PCM 头），4 = AUDIO_FRAME（1/2 已被视频面占用）。 */
    static final int TYPE_CSD = 3;
    static final int TYPE_FRAME = 4;

    /** PCM 直通开关：1（默认）= 不编码，直接发 PCM16；0 = 原来的 Opus 通路（回滚）。 */
    private static final String PROP_PCM = "debug.macdesk.aud_pcm";

    /**
     * PCM 档格式头的魔数。
     *
     * <p>为什么还要格式头：宿主必须先知道“这条流是 PCM 还是 Opus”才决定建不建解码器（建错了就是又一遍
     * Error 态刷屏）。载荷只有 4 字节魔数 + 两个 int32，宿主一眼就能分流。
     */
    private static final byte[] PCM_MAGIC = {'P', 'C', 'M', 'S'};

    /** 每 5s 一行 {@code aud: pcm …}：真机验收要靠 grep 对账（帧数是否在涨、有没有卡住）。 */
    private static final long PCM_LOG_INTERVAL_MS = 5000L;

    /**
     * 全局音恒用 winId=0。
     *
     * <p>为什么不按窗口分：{@code AudioRecord}/{@code AudioPlaybackCaptureConfiguration} 都没有 display 维度
     * （spec §1），一块屏一份声音在 API 36 上物理不可行。协议里保留 winId 字段只是让包格式与视频面一致。
     */
    static final int WIN_ID = 0;

    static final int SAMPLE_RATE = 48000;
    static final int CHANNELS = 2;
    private static final int BYTES_PER_SAMPLE = 2;
    private static final int BIT_RATE = 128000;

    /**
     * 一次最多读 1024 samples（= 4096 字节）。
     *
     * <p>不是"越小越省"：录音通路本来就按 1024 samples 一块交上来，读更小的块只会在拿到第一块后干等；
     * 读更大的块等于自己往延迟上加时间。
     */
    private static final int MAX_READ_SIZE = 1024 * CHANNELS * BYTES_PER_SAMPLE;

    /** 每连接队列：音频包几百字节、21ms 一包，8 个足够盖住抖动；满了丢最旧（绝不反压编码器）。 */
    private static final int QUEUE_LEN = 8;

    private static final int HANDSHAKE_TIMEOUT_MS = 5000;
    private static final int HANDSHAKE_LINE_MAX = 256;

    private static final Object LOCK = new Object();
    private static final List<AudConn> CONNS = new ArrayList<>();

    private static volatile int port = DEFAULT_PORT;

    /**
     * 最近一次的格式头（Opus 档 = 裁过的 OpusHead，PCM 档 = {@link #pcmHeader}）：新连接接入时补发。
     *
     * <p>为什么两种档共用一份：宿主只认“这条流的第一包 type=3”，谁先到谁定档；分两份字段就得再记一个
     * “当前是哪档”的状态，而那个状态和队列顺序可能不一致（先补发旧档再开始新档 = 宿主建错解码器）。
     */
    private static volatile byte[] lastHeader;

    /** 当前采集会话（null = 没在采）。 */
    private static Session session;

    /** 给 AudioRecord.Builder 用的 shell 上下文（见 {@link ShellContext} 的注释）。 */
    private static android.content.Context shellCtx;

    private RemoteAudio() {
    }

    // ------------------------------------------------------------------ 监听

    static void start(int p) {
        port = p;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try (ServerSocket server = new ServerSocket()) {
                    server.setReuseAddress(true);
                    // 只 bind 回环：这条流只可能来自 adbd 的 tcp: 代理（与视频面同口径）
                    server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4);
                    Log.i(TAG, "aud listen ok=1 addr=127.0.0.1:" + port);
                    while (true) {
                        final Socket s = server.accept();
                        Thread ct = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(s);
                            }
                        }, "aud-conn");
                        ct.setDaemon(true);
                        ct.start();
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "aud 监听异常 port=" + port + " err=" + e.getClass().getSimpleName(), e);
                }
            }
        }, "aud-accept");
        t.setDaemon(true);
        t.start();
    }

    static int connCount() {
        synchronized (LOCK) {
            return CONNS.size();
        }
    }

    /** 一行状态（{@code AUDIO STATE} 的应答内容）：宿主/真机对账时不用猜。 */
    static String state() {
        Session s;
        synchronized (LOCK) {
            s = session;
        }
        return "enabled=" + (s != null && s.alive() ? 1 : 0)
                + " conns=" + connCount()
                + " pcm=" + (pcmEnabled() ? 1 : 0)
                + " csd=" + (lastHeader == null ? 0 : lastHeader.length)
                + (s == null ? "" : " frames=" + s.frames + " bytes=" + s.bytes);
    }

    // ------------------------------------------------------------------ 开 / 关（RemoteCtl 的 AUDIO on|off）

    /**
     * {@code AUDIO on}：开始采集 + 编码（<b>幂等</b>，见类注释第 3 条守护）。
     *
     * @return 采集是否在跑（false = 建不出来，宿主看门狗会退避重试）
     */
    static boolean enable(String why) {
        synchronized (LOCK) {
            Session cur = session;
            if (cur != null && cur.alive()) {
                Log.i(TAG, "aud: on already=1 reason=" + why + " " + state());
                return true;
            }
            // 线程已经自己退了（read 失败/编码器错）但登记还在：先彻底释放，不留半条命
            if (cur != null) session = null;
            Session fresh = new Session(why);
            if (!fresh.start()) return false;
            session = fresh;
            return true;
        }
    }

    /** {@code AUDIO off}：停采集 + 释放 AudioRecord（手机立刻恢复外放）。重复调用无害。 */
    static void disable(String why) {
        Session s;
        synchronized (LOCK) {
            s = session;
            session = null;
        }
        if (s == null) {
            Log.i(TAG, "aud: off already=1 reason=" + why);
            return;
        }
        s.stop(why);
    }

    /** 采集线程自己结束时回调：把登记清掉，下一次 {@code AUDIO on} 才会真的重建。 */
    private static void onSessionEnded(Session s) {
        synchronized (LOCK) {
            if (session == s) session = null;
        }
        Log.i(TAG, "aud: session 结束 conns=" + connCount() + "（下一次 AUDIO on 会重建）");
    }

    // ------------------------------------------------------------------ 帧出口（编码线程调用）

    private static void broadcast(Packet p) {
        AudConn[] targets;
        synchronized (LOCK) {
            if (CONNS.isEmpty()) return;
            targets = CONNS.toArray(new AudConn[0]);
        }
        for (AudConn c : targets) c.enqueue(p);
    }

    // ------------------------------------------------------------------ 一条音频连接

    private static void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            // 握手期必须有读超时（同 RemoteVideo）：未认证的连接不能无限占着一个线程
            s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            String hello = readLine(in, HANDSHAKE_LINE_MAX);
            if (hello == null || !hello.startsWith("AUDIO ")) {
                Log.w(TAG, "aud 握手失败 reason=首行不是 AUDIO hello=" + RemoteMain.oneLine(hello));
                writeLine(out, "ERR audio 缺少 AUDIO 行");
                s.close();
                return;
            }
            String got = hello.substring("AUDIO ".length()).trim();
            if (!got.equals(RemoteMain.token)) {
                // 与 ctl/video 一致：明确回一行 ERR 再关，宿主才能区分"被拒"与"没服务"
                Log.w(TAG, "aud 握手失败 reason=token 不匹配 len=" + got.length());
                writeLine(out, "ERR audio token 不匹配");
                s.close();
                return;
            }
            // 握手完成：之后是长连接二进制流，读超时会误伤正常空闲
            s.setSoTimeout(0);
            writeLine(out, "OK audio port=" + port);
            attach(s, in, out);
        } catch (Throwable t) {
            Log.i(TAG, "aud 连接结束 reason=" + t.getClass().getSimpleName() + " conns=" + connCount());
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 已认证的一条二进制连接：挂进连接表、补 CSD、跑读循环（阻塞到连接结束）。
     *
     * <p>本方法不得对输入流用 {@code BufferedReader}：它的预读会把包头吃掉（与 RemoteVideo 同一个坑）。
     */
    private static void attach(Socket s, InputStream in, OutputStream out) {
        AudConn conn = new AudConn(s, out);
        // 补发 CSD 必须在**登记进 CONNS 之前**入队：一旦登记，编码线程的广播就可能抢先把帧塞进
        // 这条连接的队列（实测踩过：新连接首包是 FRAME，宿主没有 csd-0，解码器永远建不起来 →
        // 日志上"有包但没有声音"）。先入队 CSD 再登记，队列里就一定是 CSD 在前。
        byte[] header = lastHeader;
        if (header != null && header.length > 0) {
            conn.enqueue(new Packet(TYPE_CSD, 0, header));
            Log.i(TAG, "aud 补发 header bytes=" + header.length + " pcm=" + (pcmEnabled() ? 1 : 0));
        }
        synchronized (LOCK) {
            CONNS.add(conn);
        }
        conn.startWriter();
        Log.i(TAG, "aud 接入 from=" + s.getRemoteSocketAddress() + " " + state());
        try {
            byte[] sink = new byte[256];
            while (in.read(sink) >= 0) {
                // 这条流上客户端不发东西：读到 EOF/异常就代表"宿主没了"
            }
        } catch (Throwable t) {
            Log.i(TAG, "aud 连接结束 reason=" + t.getClass().getSimpleName());
        } finally {
            disconnect(conn);
        }
    }

    /** 摘掉一条连接；<b>最后一条</b>断开就停采集（见类注释第 2 条守护）。 */
    private static void disconnect(AudConn conn) {
        int left;
        synchronized (LOCK) {
            CONNS.remove(conn);
            left = CONNS.size();
        }
        conn.close();
        Log.i(TAG, "aud 断开 conns=" + left);
        if (left == 0) disable("音频流断开");
    }

    /** 单个二进制包（同一对象广播给多条连接，内容不可变）。 */
    private static final class Packet {
        final int type;
        final long ptsUs;
        final byte[] data;

        Packet(int type, long ptsUs, byte[] data) {
            this.type = type;
            this.ptsUs = ptsUs;
            this.data = data;
        }
    }

    /** 一条音频连接：有界队列 + 写线程（与视频面同构，只是不丢帧策略更简单）。 */
    private static final class AudConn {
        private final Socket socket;
        private final OutputStream out;
        private final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<>(QUEUE_LEN);
        private volatile boolean dead;
        private Thread writer;
        private long sent;
        private long dropped;

        AudConn(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        void enqueue(Packet p) {
            if (dead) return;
            if (!queue.offer(p)) {
                // 满了丢最旧：音频包只有几百字节，丢到"听得出"的程度说明链路已经坏了；
                // 绝不能反压编码器（那会把采集线程一起堵住 → AudioRecord 缓冲溢出 → 更糟）
                queue.poll();
                queue.offer(p);
                dropped++;
            }
        }

        void startWriter() {
            writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] header = new byte[17];
                    while (!dead) {
                        Packet p;
                        try {
                            p = queue.take();
                        } catch (InterruptedException e) {
                            break;
                        }
                        if (!write(header, p)) break;
                    }
                }
            }, "aud-writer");
            writer.setDaemon(true);
            writer.start();
        }

        /** 写一个包（头 17 字节 + 载荷）。返回 false = 连接已死（调用方退出写循环）。 */
        private boolean write(byte[] header, Packet p) {
            try {
                header[0] = (byte) p.type;
                putInt(header, 1, WIN_ID);
                putInt(header, 5, p.data.length);
                putLong(header, 9, p.ptsUs);
                out.write(header);
                out.write(p.data);
                out.flush();
                if (sent == 0) {
                    Log.i(TAG, "aud: 首包 type=" + p.type + " len=" + p.data.length + " pts=" + p.ptsUs);
                }
                sent++;
                return true;
            } catch (Throwable t) {
                dead = true;
                Log.i(TAG, "aud 写入失败 reason=" + t.getClass().getSimpleName() + " sent=" + sent);
                return false;
            }
        }

        void close() {
            dead = true;
            if (writer != null) writer.interrupt();
            try {
                socket.close();
            } catch (Throwable ignore) {
            }
            Log.i(TAG, "aud 连接关闭 sent=" + sent + " dropped=" + dropped);
        }
    }

    // ------------------------------------------------------------------ 采集 + 编码会话

    /**
     * 一次「采集 → 编码」的生命周期。
     *
     * <p>整个会话只有一个线程（读 PCM + 排空编码器输出）：音频没有关键帧、也没有"丢帧后重建"的语义，
     * 用 callback 模式反而多一层线程与队列。{@link AudioRecord#read} 会阻塞到一块 PCM 到齐（≈21ms），
     * 期间编码器输出缓冲最多堆几包，回到循环顶部就排空 —— 延迟上限 = 一块 PCM + 一包编码。
     */
    private static final class Session {
        private final String why;
        private volatile boolean running;
        /** 本会话走哪条通路（PCM 直通 / Opus 编码）：启动时读一次，中途不再变（变档 = 重开会话）。 */
        private boolean pcm;
        private AudioRecord record;
        private MediaCodec codec;
        private Thread thread;
        private long frames;
        private long bytes;

        Session(String why) {
            this.why = why;
        }

        boolean alive() {
            return running;
        }

        boolean start() {
            long t0 = System.currentTimeMillis();
            pcm = pcmEnabled();
            try {
                record = createRecord();
            } catch (Throwable t) {
                Log.e(TAG, "aud: on ok=0 reason=AudioRecord 建不出来 err="
                        + t.getClass().getSimpleName() + ":" + RemoteMain.oneLine(t.getMessage()), t);
                release("AudioRecord 建不出来");
                return false;
            }
            try {
                if (!pcm) {
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
                    MediaFormat fmt = MediaFormat.createAudioFormat(
                            MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNELS);
                    fmt.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                // 先 startRecording 再 codec.start()：采集通路打不开（被占用/策略拒绝）时立刻失败，
                // 不要让编码器先跑起来再发现没有输入
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("AudioRecord state=" + record.getRecordingState());
                }
                if (codec != null) codec.start();
            } catch (Throwable t) {
                Log.e(TAG, "aud: on ok=0 reason=采集/编码启动失败 err="
                        + t.getClass().getSimpleName() + ":" + RemoteMain.oneLine(t.getMessage()), t);
                release("启动失败");
                return false;
            }
            // PCM 档没有编码器产 CSD：格式头只能在这里自己造。必须在采集线程开跑（它可能立刻广播首帧）
            // **之前**落进 lastHeader 并发给已接入的连接，否则宿主的队列里第一包会是 type=4、被当 Opus
            // 喂给解码器 —— 就是这次要绕开的那个 Error 态。
            if (pcm) {
                byte[] header = pcmHeader(SAMPLE_RATE, CHANNELS);
                lastHeader = header;
                broadcast(new Packet(TYPE_CSD, 0, header));
                Log.i(TAG, "aud: pcm header bytes=" + header.length
                        + " rate=" + SAMPLE_RATE + " ch=" + CHANNELS);
            }
            running = true;
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "aud-enc");
            thread.setDaemon(true);
            thread.start();
            Log.i(TAG, "aud: on uid=" + android.os.Process.myUid()
                    + " src=REMOTE_SUBMIX rate=" + SAMPLE_RATE + " ch=" + CHANNELS
                    + (pcm ? " mode=pcm" : " mode=opus bitrate=" + BIT_RATE)
                    + " conns=" + connCount()
                    + " reason=" + why + " cost_ms=" + (System.currentTimeMillis() - t0)
                    + " note=整机输出被抽走，手机本机不再外放");
            return true;
        }

        /**
         * 建 AudioRecord。
         *
         * <p>API≥31 必须 {@code setContext}：没有 AttributionSource 时 REMOTE_SUBMIX 的 build() 直接抛；
         * 喂的是 {@code com.android.shell} 的 package context（uid 2000 才有 CAPTURE_AUDIO_OUTPUT）。
         */
        private static AudioRecord createRecord() {
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            AudioRecord.Builder b = new AudioRecord.Builder();
            if (Build.VERSION.SDK_INT >= 31) b.setContext(shellContext());
            b.setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX);
            b.setAudioFormat(fmt);
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            // 缓冲大小不影响延迟（延迟由 read 的块大小决定），给 8 倍是为了扛调度抖动
            if (min > 0) b.setBufferSizeInBytes(8 * min);
            return b.build();
        }

        /** 采集主循环（阻塞；{@code running=false} 或任一环出错就退出并走释放）。 */
        private void loop() {
            String end = "stopped";
            try {
                // 两条通路只差“读出来的 PCM 之后干什么”，释放/统计收尾完全一样，所以只分派不复制收尾
                end = pcm ? pumpPcm() : pumpOpus();
            } catch (Throwable t) {
                end = t.getClass().getSimpleName() + ":" + RemoteMain.oneLine(t.getMessage());
                if (running) Log.w(TAG, "aud: 采集/编码异常 reason=" + end, t);
            } finally {
                running = false;
                release("线程退出:" + end);
                Log.i(TAG, "aud: 采集线程退出 reason=" + end
                        + " frames=" + frames + " bytes=" + bytes);
                onSessionEnded(this);
            }
        }

        /**
         * PCM 直通：{@code AudioRecord.read} 出来的一块 PCM16 直接当一帧发（不建编码器）。
         *
         * <p>为什么要 {@code copyOf} 一份：包会被广播给多条连接、压在各自的有界队列里，内容必须不可变；
         * 复用同一块 byte[] 就得在出口再拷一次，不如在这里一次拷清。
         */
        private String pumpPcm() {
            byte[] buf = new byte[MAX_READ_SIZE];
            long captureFrames = 0;
            long logAtMs = System.currentTimeMillis();
            long logFrames = 0;
            long logBytes = 0;
            while (running) {
                int n = record.read(buf, 0, buf.length);
                if (n <= 0) {
                    // 采集通路死了（ERROR_DEAD_OBJECT/ERROR_INVALID_OPERATION）：退出 → 释放 →
                    // 宿主看门狗会发现长时间无包并重建（不能在这里自己重试：AudioRecord 已经不可用）
                    return "read n=" + n;
                }
                long pts = captureFrames * 1_000_000L / SAMPLE_RATE;
                captureFrames += n / (CHANNELS * BYTES_PER_SAMPLE);
                frames++;
                bytes += n;
                broadcast(new Packet(TYPE_FRAME, pts, java.util.Arrays.copyOf(buf, n)));
                long now = System.currentTimeMillis();
                long dt = now - logAtMs;
                if (dt >= PCM_LOG_INTERVAL_MS) {
                    // 5s 一行：真机验收靠它和宿主侧 pcm_bytes 对账（frames 不涨 = 采集卡住了）
                    Log.i(TAG, "aud: pcm frames=" + frames + " bytes=" + bytes
                            + " df=" + (frames - logFrames) + " db=" + (bytes - logBytes)
                            + " fps=" + ((frames - logFrames) * 1000 / dt)
                            + " last_len=" + n + " conns=" + connCount());
                    logAtMs = now;
                    logFrames = frames;
                    logBytes = bytes;
                }
            }
            return "stopped";
        }

        /** Opus 档（回滚通路，{@code debug.macdesk.aud_pcm 0}）：读 PCM → 编码器 → 一个 output buffer 一包。 */
        private String pumpOpus() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            // 采集侧 pts 队列：c2.android.opus.encoder 会把 pts 重写成"自己的样本计数"（scrcpy 的
            // AudioEncoder.fixTimestamp 就是为此写的），首包还有 lookahead。所以 pts 只能由**采集侧**
            // 按累计样本数算（frames*1e6/48000）排队，一个 output buffer 取一个 —— 宿主拿到的是
            // "这块 PCM 被采到的时刻"，不是编码器改写过的时间轴。
            ArrayDeque<Long> ptsQueue = new ArrayDeque<>();
            long captureFrames = 0;
            long lastPts = 0;
            while (running) {
                // ① 先排空编码器输出：一个 output buffer = 一个 Opus 包（不要再自己切帧）
                for (;;) {
                    int idx = codec.dequeueOutputBuffer(info, 0);
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (idx < 0) continue;
                    try {
                        ByteBuffer buf = codec.getOutputBuffer(idx);
                        if (buf != null && info.size > 0) {
                            byte[] data = new byte[info.size];
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            buf.get(data);
                            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                byte[] head = opusHead(data);
                                if (head != null) {
                                    lastHeader = head;
                                    Log.i(TAG, "aud: csd bytes=" + head.length + " raw=" + data.length);
                                    broadcast(new Packet(TYPE_CSD, 0, head));
                                }
                            } else {
                                Long queued = ptsQueue.poll();
                                long pts = queued != null ? queued
                                        : lastPts + 1_000_000L * 1024 / SAMPLE_RATE;
                                lastPts = pts;
                                frames++;
                                bytes += data.length;
                                broadcast(new Packet(TYPE_FRAME, pts, data));
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(idx, false);
                    }
                }
                // ② 再喂一块 PCM（read 阻塞 ≈21ms，正好给上面那步留出排空窗口）
                int in = codec.dequeueInputBuffer(10_000);
                if (in < 0) continue;
                ByteBuffer ib = codec.getInputBuffer(in);
                if (ib == null) {
                    codec.queueInputBuffer(in, 0, 0, lastPts, 0);
                    continue;
                }
                ib.clear();
                int n = record.read(ib, MAX_READ_SIZE);
                if (n <= 0) {
                    // 采集通路死了（ERROR_DEAD_OBJECT/ERROR_INVALID_OPERATION）：退出 → 释放 →
                    // 宿主看门狗会发现长时间无包并重建（不能在这里自己重试：AudioRecord 已经不可用）
                    return "read n=" + n;
                }
                long pts = captureFrames * 1_000_000L / SAMPLE_RATE;
                captureFrames += n / (CHANNELS * BYTES_PER_SAMPLE);
                ptsQueue.offer(pts);
                codec.queueInputBuffer(in, 0, n, pts, 0);
            }
            return "stopped";
        }

        void stop(String why) {
            running = false;
            Thread t = thread;
            thread = null;
            // 先 stop()（不是 release）：它会让阻塞中的 read() 立刻返回错误值，采集线程于是自己走到
            // finally 里释放 —— 比“先 join 再 release”快一个数量级（AUDIO off 要“立刻”生效：
            // 用户关掉最后一个窗口后马上会去听手机有没有恢复外放）。
            // 不在 read 还在飞行时 release 原生对象。
            AudioRecord r = record;
            if (r != null) {
                try {
                    if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop();
                } catch (Throwable ignore) {
                }
            }
            if (t != null) {
                t.interrupt();
                try {
                    t.join(800);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            // 线程没能退出来（可能正堵在 AudioRecord.read）时由这里兜底释放：
            // release() 是同步且幂等的，两条路都走到也只会释放一次
            release("stop:" + why);
            Log.i(TAG, "aud: off reason=" + why + " frames=" + frames + " bytes=" + bytes);
        }

        /**
         * 释放采集与编码器：<b>顺序固定</b>（先停编码器，再停+释放 AudioRecord）。
         *
         * <p>幂等：编码线程与 {@link #stop} 两条路都会调到这里，重复调用只释放一次。
         * {@code aud: release ok=1} 是"手机不会再哑"的对账锚点（ok=0 表示某个 release 抛了）。
         */
        private synchronized void release(String why) {
            MediaCodec c = codec;
            AudioRecord r = record;
            if (c == null && r == null) return;
            codec = null;
            record = null;
            int codecOk = 0;
            int recordOk = 0;
            if (c != null) {
                try {
                    c.stop();
                } catch (Throwable ignore) {
                }
                try {
                    c.release();
                    codecOk = 1;
                } catch (Throwable t) {
                    Log.w(TAG, "aud: 编码器 release 失败 err=" + t.getClass().getSimpleName());
                }
            }
            if (r != null) {
                try {
                    if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop();
                } catch (Throwable ignore) {
                }
                try {
                    r.release();
                    recordOk = 1;
                } catch (Throwable t) {
                    Log.w(TAG, "aud: AudioRecord release 失败 err=" + t.getClass().getSimpleName());
                }
            }
            boolean ok = (c == null || codecOk == 1) && (r == null || recordOk == 1);
            Log.i(TAG, "aud: release ok=" + (ok ? 1 : 0) + " codec=" + codecOk + " record=" + recordOk
                    + " reason=" + why);
        }
    }

    // ------------------------------------------------------------------ shell 上下文

    /**
     * 给 {@link AudioRecord.Builder#setContext} 用的 {@code com.android.shell} 上下文。
     *
     * <p>为什么不能直接用 {@link RemoteMain#ctx}（{@code createPackageContext("com.android.shell")}）：
     * AudioFlinger 校验的是 <b>AttributionSource</b>，而 createPackageContext 拿到的 Context 交出来的
     * attribution 里 packageName 仍是 {@code android}（app_process 的包名），于是 createRecord 直接以
     * {@code EX_SECURITY: invalid attr} 失败 —— 实测 API 36 上是
     * {@code aud: on ok=0 reason=AudioRecord 建不出来 ... UnsupportedOperationException: Cannot create AudioRecord}。
     * scrcpy 的 FakeContext 是同一个做法：packageName / opPackageName / attribution 三处一起改成
     * {@code com.android.shell} + {@link android.os.Process#SHELL_UID}。
     */
    private static synchronized android.content.Context shellContext() {
        if (shellCtx == null) shellCtx = new ShellContext(RemoteMain.ctx);
        return shellCtx;
    }

    private static final class ShellContext extends android.content.ContextWrapper {
        ShellContext(android.content.Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return "com.android.shell";
        }

        @Override
        public String getOpPackageName() {
            return "com.android.shell";
        }

        @Override
        public android.content.Context getApplicationContext() {
            return this;
        }

        @Override
        public android.content.AttributionSource getAttributionSource() {
            android.content.AttributionSource.Builder b =
                    new android.content.AttributionSource.Builder(android.os.Process.SHELL_UID);
            b.setPackageName("com.android.shell");
            return b.build();
        }
    }

    // ------------------------------------------------------------------ PCM 直通

    /** PCM 直通开关（默认 1）：读法同 {@link RemoteScreen#propInt}。每次开会话时读，改完重开音频面生效。 */
    private static boolean pcmEnabled() {
        return RemoteScreen.propInt(PROP_PCM, 1) != 0;
    }

    /**
     * PCM 档格式头：{@code "PCMS"} + int32 rate + int32 channels（大端，共 12 字节）。
     *
     * <p>为什么把采样率/声道一起发：宿主侧 AudioTrack 要按“设备实际采到什么”建。硬编码 48k/2ch
     * 在别的机型上会变成变调/变速，而且日志上看不出来 —— 宁可报不匹配也别静默错放。
     */
    private static byte[] pcmHeader(int rate, int channels) {
        byte[] h = new byte[12];
        System.arraycopy(PCM_MAGIC, 0, h, 0, PCM_MAGIC.length);
        putInt(h, 4, rate);
        putInt(h, 8, channels);
        return h;
    }

    // ------------------------------------------------------------------ Opus CSD 裁剪

    /**
     * 从编码器的 CSD 大块里裁出 OpusHead 段。
     *
     * <p>为什么必须裁：Android 给 Opus 的 csd-0 是 {@code AOPUSHDR|<OpusHead>|AOPUSDLY|…|AOPUSPRL|…}
     * （每段 = 8 字节 ID + 8 字节<b>本机字节序</b>长度 + 内容），整块塞进宿主 {@code csd-0} 解码器会拒；
     * 只有 OpusHead 那一段是标准 extradata（与 scrcpy {@code Streamer.fixOpusConfigPacket} 同做法）。
     */
    private static byte[] opusHead(byte[] raw) {
        if (raw == null || raw.length < 8) return null;
        if (raw.length >= 16 && startsWith(raw, 0, "AOPUSHDR")) {
            long size = ByteBuffer.wrap(raw, 8, 8).order(ByteOrder.nativeOrder()).getLong();
            if (size > 0 && size <= raw.length - 16) {
                byte[] head = new byte[(int) size];
                System.arraycopy(raw, 16, head, 0, head.length);
                return head;
            }
            Log.w(TAG, "aud: csd 段长度不合法 size=" + size + " raw=" + raw.length + " → 按魔数兜底");
        }
        // 兜底：直接给 OpusHead（或带别的前缀）时按魔数找段尾（下一段以 "AOPUS" 开头）
        int at = indexOf(raw, "OpusHead", 0);
        if (at < 0) {
            Log.w(TAG, "aud: csd 里找不到 OpusHead raw=" + raw.length + " → 这一包丢掉");
            return null;
        }
        int end = indexOf(raw, "AOPUS", at + 8);
        if (end < 0) end = raw.length;
        byte[] head = new byte[end - at];
        System.arraycopy(raw, at, head, 0, head.length);
        return head;
    }

    private static boolean startsWith(byte[] b, int off, String s) {
        if (b.length - off < s.length()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (b[off + i] != (byte) s.charAt(i)) return false;
        }
        return true;
    }

    private static int indexOf(byte[] b, String s, int from) {
        outer:
        for (int i = Math.max(0, from); i + s.length() <= b.length; i++) {
            for (int j = 0; j < s.length(); j++) {
                if (b[i + j] != (byte) s.charAt(j)) continue outer;
            }
            return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ 字节工具

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLong(byte[] b, int off, long v) {
        putInt(b, off, (int) (v >>> 32));
        putInt(b, off + 4, (int) v);
    }

    /** 逐字节读到 {@code \n}：握手行只有几十字节，且之后这条流上全是二进制，不能用缓冲读。 */
    private static String readLine(InputStream in, int max) throws Exception {
        byte[] buf = new byte[max];
        int n = 0;
        while (n < max) {
            int c = in.read();
            if (c < 0) return n == 0 ? null : new String(buf, 0, n, StandardCharsets.UTF_8);
            if (c == '\n') break;
            if (c != '\r') buf[n++] = (byte) c;
        }
        return new String(buf, 0, n, StandardCharsets.UTF_8);
    }

    private static void writeLine(OutputStream out, String line) {
        try {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignore) {
        }
    }
}
