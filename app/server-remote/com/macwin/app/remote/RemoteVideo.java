package com.macwin.app.remote;

import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 视频面：一条<b>独立端口</b>（默认 27902）上的纯二进制帧流，按 winId 多路复用。
 *
 * <p>为什么与控制面（27901）分两条流：{@code am start} 这类命令要几百毫秒，帧排在它后面会把画面全堵住；
 * 两条流在 adb 上是两条独立的 A_OPEN，互不排队。
 *
 * <p>握手（与 ctl 同一 token）：
 * <pre>
 *   C&gt;S  VIDEO &lt;token&gt;\n          # 首行；不对就回 ERR 并断开
 *   S&gt;C  OK video port=27902\n     # 之后这条流上只有二进制包
 * </pre>
 * 包格式（大端）：
 * <pre>
 *   [1B type][4B winId][4B len][8B ptsUs] + payload      type: 1=CONFIG(CSD) 2=FRAME
 * </pre>
 *
 * <p><b>有界队列 + 丢最旧帧</b>（Qt 版这里是「在锁里直写 socket」，网络一慢就把编码器 drain 线程堵死，
 * MediaCodec 输出缓冲堆满 → 上游 VD 合成一起卡）：每连接一个 {@code ArrayBlockingQueue(2)} + 独立写线程。
 * <ul>
 *   <li>CONFIG（CSD）<b>永不丢</b>：入队前清空队列（宁可丢几帧），保证新连接/CSD 变更后第一包是它。
 *       每次编码器重建（= 换尺寸）CSD 的<b>代数</b>会 +1，写出口按代数重发 —— 于是宿主总能拿新 SPS/PPS
 *       重新 configure 解码器（旧行为“每连接只补一次”会把重建后的码流解成黑屏，
 *       {@code debug.macdesk.csd_regenerate=0} 可回到旧行为）。</li>
 *   <li>队列满 → 丢最旧帧并把该窗口标成 {@code dropUntilIdr}：H.264 不能随便丢单帧，
 *       丢一个 P 帧之后所有 P 帧都是垃圾，所以之后只放行 IDR；同时向编码器请求同步帧。</li>
 *   <li>编码器回调线程只做 {@code offer}，永不阻塞。</li>
 * </ul>
 */
final class RemoteVideo {

    static final String TAG = "MacDeskRemote";

    /** 视频面端口。与 legacy 的 JPEG/TCP 回滚路径（27901/27902 时代）彻底错开，见 RemoteMain.DEFAULT_PORT 注释。 */
    static final int DEFAULT_PORT = 27932;

    /** 包类型：1 = CONFIG（CSD/SPS+PPS），2 = FRAME。 */
    static final int TYPE_CONFIG = 1;
    static final int TYPE_FRAME = 2;

    /** 可调视频缓冲（帧）：默认 2 帧，尽量低延迟；用户可在 1..8 帧间实时调。 */
    private static volatile int queueFrames = 2;

    /** 握手期读超时（与控制面同款）：未认证的连接不能无限挂着一个线程。 */
    private static final int HANDSHAKE_TIMEOUT_MS = 5000;

    /** 握手行上限（`VIDEO <48 位 token>` 不到 60 字节）。 */
    private static final int HANDSHAKE_LINE_MAX = 256;

    private static final Object LOCK = new Object();
    private static final List<VidConn> CONNS = new ArrayList<>();

    /**
     * 每个窗口最近一次 CSD 的代数（{@link RemoteScreen} 每次编码器重建 +1）。
     *
     * <p>为什么要有它：CSD 去重旧逻辑是“每条连接只补一次”，换尺寸后 SPS/PPS 里的分辨率变了，
     * 宿主拿旧 CSD 解新码流永远是黑屏。所以写线程必须能区分“这份 CSD 我已经发过了”
     * 与“这是重建后的新 CSD，必须再发一次”。
     */
    private static final java.util.Map<Integer, Integer> CSD_GEN =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@code debug.macdesk.csd_regenerate}（默认 1）：0 = 回到“每连接只补一次 CSD”的旧行为。
     *
     * <p>1s 缓存：写线程每帧都会问一次，反射读属性不能放在帧路径上。
     */
    private static volatile boolean csdRegen = true;
    private static volatile long csdRegenAtMs;

    private static boolean csdRegenerate() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - csdRegenAtMs >= 1000L) {
            csdRegenAtMs = now;
            csdRegen = RemoteScreen.propInt("debug.macdesk.csd_regenerate", 1) != 0;
        }
        return csdRegen;
    }

    private static volatile int port = DEFAULT_PORT;

    private RemoteVideo() {
    }

    // ------------------------------------------------------------------ 监听

    static void start(int p) {
        port = p;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try (ServerSocket server = new ServerSocket()) {
                    server.setReuseAddress(true);
                    // 只 bind 回环：这条流只可能来自 adbd 的 tcp: 代理；bind 0.0.0.0 等于把码流
                    // 暴露给同网段任何人（token 只是第二道锁）
                    server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4);
                    Log.i(TAG, "video listen ok=1 addr=127.0.0.1:" + port);
                    startReaper();
                    while (true) {
                        final Socket s = server.accept();
                        Thread ct = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(s);
                            }
                        }, "vid-conn");
                        ct.setDaemon(true);
                        ct.start();
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "video 监听异常 port=" + port + " err=" + e.getClass().getSimpleName(), e);
                }
            }
        }, "vid-accept");
        t.setDaemon(true);
        t.start();
    }

    static int connCount() {
        synchronized (LOCK) {
            return CONNS.size();
        }
    }

    /** 全局调整每条视频连接的有界帧队列；扩容用于吸收短抖动，代价是增加最多 N 帧延迟。 */
    static int setQueueFrames(int requested) {
        int actual = Math.max(1, Math.min(8, requested));
        queueFrames = actual;
        VidConn[] snapshot;
        synchronized (LOCK) {
            snapshot = CONNS.toArray(new VidConn[0]);
        }
        for (VidConn c : snapshot) c.setQueueLimit(actual);
        Log.i(TAG, "video buffer frames=" + actual + " conns=" + snapshot.length);
        return actual;
    }

    /**
     * 僵尸连接清道夫：写线程在 socket 上堵死超过 {@link VidConn#WRITE_STALL_MS} 就踢掉这条连接。
     *
     * <p>为什么必须要有：宿主进程/网络断掉时，设备侧这条 loopback socket 可能<b>不会</b>立刻报错，
     * 写线程就永远堵在 {@code write()} 上；队列一直是满的 → 每帧都丢 → 每帧都去要 IDR →
     * 编码器 30fps 烧 CPU 产 IDR（实测断链后日志里是每 500ms 一个 60~120KB 的 IDR，永不停）。
     */
    private static void startReaper() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    VidConn[] snapshot;
                    synchronized (LOCK) {
                        snapshot = CONNS.toArray(new VidConn[0]);
                    }
                    for (VidConn c : snapshot) {
                        if (c.wedged()) {
                            Log.w(TAG, "video 写入堵塞 >" + VidConn.WRITE_STALL_MS + "ms，踢掉这条连接");
                            synchronized (LOCK) {
                                CONNS.remove(c);
                            }
                            c.close();
                        }
                    }
                }
            }
        }, "vid-reaper");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ 帧出口（编码器线程调用）

    /** CSD 变更/首次产出：广播给所有视频连接（永不丢弃）。 */
    static void onCsd(int winId, byte[] csd, int gen) {
        // 先记代数再广播：写线程靠它判“这一帧之前要不要先补一份新 CSD”
        CSD_GEN.put(winId, gen);
        broadcast(new Packet(winId, TYPE_CONFIG, 0, csd, true, gen));
    }

    /**
     * 编码器吐出一帧。
     *
     * @param key 是否 IDR（取自 {@code BUFFER_FLAG_KEY_FRAME}）。<b>只用于本类的丢帧恢复判断，
     *            不进包格式</b>——包头上只有 type/winId/len/ptsUs（见类注释）。
     */
    static void onFrame(int winId, long ptsUs, byte[] data, boolean key) {
        broadcast(new Packet(winId, TYPE_FRAME, ptsUs, data, key, 0));
    }

    private static void broadcast(Packet p) {
        VidConn[] targets;
        synchronized (LOCK) {
            if (CONNS.isEmpty()) return;
            targets = CONNS.toArray(new VidConn[0]);
        }
        for (VidConn c : targets) c.enqueue(p);
    }

    /** 该窗口缓存的 CSD（没有就 null）：写线程用它保证"任何一帧之前一定先发过 CSD"。 */
    private static byte[] csdFor(int winId) {
        RemoteScreen sc;
        synchronized (RemoteMain.class) {
            sc = RemoteMain.SCREENS.get(winId);
        }
        return sc == null ? null : sc.csd();
    }

    /** 丢帧之后向编码器要一个 IDR：不需要 IDR 的窗口别白要（IDR 明显更大）。 */
    private static void requestKeyFrame(int winId) {
        RemoteScreen sc;
        synchronized (RemoteMain.class) {
            sc = RemoteMain.SCREENS.get(winId);
        }
        if (sc != null) sc.requestKeyFrame();
    }

    // ------------------------------------------------------------------ 一条视频连接

    private static void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            // 握手期必须有读超时（同 RemoteMain）：否则一条不说话的连接就能占住一个线程
            s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            String hello = readLine(in, HANDSHAKE_LINE_MAX);
            if (hello == null || !hello.startsWith("VIDEO ")) {
                Log.w(TAG, "video 握手失败 reason=首行不是 VIDEO hello=" + RemoteMain.oneLine(hello));
                writeLine(out, "ERR video 缺少 VIDEO 行");
                s.close();
                return;
            }
            String got = hello.substring("VIDEO ".length()).trim();
            if (!got.equals(RemoteMain.token)) {
                // 与 ctl 一致：明确回一行 ERR 再关，宿主才能把「被拒」与「没服务」区分开
                Log.w(TAG, "video 握手失败 reason=token 不匹配 len=" + got.length());
                writeLine(out, "ERR video token 不匹配");
                s.close();
                return;
            }
            // 握手完成：之后是长连接二进制流，读超时会误伤正常空闲
            s.setSoTimeout(0);
            writeLine(out, "OK video port=" + port);
            Log.i(TAG, "video role ok=1 from=" + s.getRemoteSocketAddress());
            attach(s, in, out);
        } catch (Throwable t) {
            Log.i(TAG, "video 连接结束 reason=" + t.getClass().getSimpleName() + " conns=" + connCount());
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 已认证的一条二进制连接：挂进连接表、补 CSD、跑读循环（阻塞到连接结束）。
     *
     * <p>入口有两个：本端口的 {@code VIDEO <token>} 握手，和控制面端口上的 {@code ROLE vid}
     * （见 {@link RemoteMain#handle}）。两者都已经把握手行<b>逐字节</b>读完，这里之后的输入流上
     * 只有二进制包。<b>本类不得对输入流用 {@code BufferedReader}</b>：它的 8KB 预读会把包头吃掉。
     */
    static void attach(Socket s, InputStream in, OutputStream out) {
        VidConn conn = new VidConn(s, out);
        try {
            synchronized (LOCK) {
                CONNS.add(conn);
            }
            conn.startWriter();
            Log.i(TAG, "video 接入 from=" + s.getRemoteSocketAddress() + " conns=" + connCount());

            // 新连接必须先拿到 CSD（否则解 P 帧全是 non-existing PPS），再要一个 IDR 出首帧
            List<RemoteScreen> screens;
            synchronized (RemoteMain.class) {
                screens = new ArrayList<>(RemoteMain.SCREENS.values());
            }
            for (RemoteScreen sc : screens) {
                byte[] csd = sc.csd();
                if (csd != null && csd.length > 0) {
                    conn.enqueue(new Packet(sc.winId, TYPE_CONFIG, 0, csd, true, sc.csdGeneration()));
                    Log.i(TAG, "video 补发 csd win=" + sc.winId + " bytes=" + csd.length);
                }
                sc.requestKeyFrame();
            }

            // 读线程只管探测断开（这条流上客户端不发东西）：读到 EOF/异常就清理
            byte[] sink = new byte[256];
            while (in.read(sink) >= 0) {
                // 忽略客户端上行字节（协议里没有）
            }
        } catch (Throwable t) {
            Log.i(TAG, "video 连接结束 reason=" + t.getClass().getSimpleName() + " conns=" + connCount());
        } finally {
            synchronized (LOCK) {
                CONNS.remove(conn);
            }
            conn.close();
        }
    }

    /** 单个二进制包（同一对象广播给多条连接，内容不可变）。 */
    private static final class Packet {
        final int winId;
        final int type;
        final long ptsUs;
        final byte[] data;
        final boolean key;
        /** CSD 代数（只对 {@link #TYPE_CONFIG} 有意义；帧为 0）。 */
        final int csdGen;

        Packet(int winId, int type, long ptsUs, byte[] data, boolean key, int csdGen) {
            this.winId = winId;
            this.type = type;
            this.ptsUs = ptsUs;
            this.data = data;
            this.key = key;
            this.csdGen = csdGen;
        }
    }

    /** 一条视频连接：有界队列 + 写线程 + 丢帧状态。 */
    private static final class VidConn {
        private final Socket socket;
        private final OutputStream out;
        private final ArrayDeque<Packet> queue = new ArrayDeque<>();
        private volatile int queueLimit = queueFrames;
        /** 该窗口的码流已被破坏（丢过帧）：在下一个 IDR 之前不再放行。 */
        private final Set<Integer> dropUntilIdr = new HashSet<>();
        private volatile boolean dead;
        private Thread writer;
        private long sent;
        private long dropped;
        private long lastLogAt = System.currentTimeMillis();
        /** 一次 write 的开始时刻（0 = 当前没在写）：清道夫据此判断"堵死"。 */
        private volatile long writeStartedAt;
        /** 写堵塞多久算死（3s 足够盖住一次大 IDR 的传输，又不会让僵尸连接活太久）。 */
        static final long WRITE_STALL_MS = 3000;

        VidConn(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        void enqueue(Packet p) {
            if (dead) return;
            Set<Integer> needKf = null;
            synchronized (this) {
                if (p.type == TYPE_CONFIG) {
                    // CONFIG 永不丢：清空队列腾位置（被清掉的帧所属窗口要等 IDR 才能恢复）
                    Packet old;
                    while (!queue.isEmpty()) {
                        old = queue.removeFirst();
                        if (old.type == TYPE_FRAME) {
                            dropUntilIdr.add(old.winId);
                            if (needKf == null) needKf = new HashSet<>();
                            needKf.add(old.winId);
                        }
                    }
                    queue.addLast(p);
                    dropUntilIdr.remove(p.winId);
                } else if (dropUntilIdr.contains(p.winId) && !p.key) {
                    // 丢过帧的窗口只放行 IDR：H.264 丢一个 P 帧，后面的 P 帧全是垃圾
                    dropped++;
                    if (needKf == null) needKf = new HashSet<>();
                    needKf.add(p.winId);
                } else {
                    if (p.key) dropUntilIdr.remove(p.winId);
                    if (queue.size() >= queueLimit) {
                        // 队列满：丢最旧帧（客户端慢就是慢，绝不反压编码器）。
                        Packet oldest = queue.removeFirst();
                        if (oldest.type == TYPE_FRAME) {
                            dropUntilIdr.add(oldest.winId);
                            if (needKf == null) needKf = new HashSet<>();
                            needKf.add(oldest.winId);
                        }
                        if (!p.key) {
                            dropUntilIdr.add(p.winId);
                            if (needKf == null) needKf = new HashSet<>();
                            needKf.add(p.winId);
                        }
                        dropped++;
                    }
                    queue.addLast(p);
                }
                notifyAll();
            }
            // setParameters 不进上面的锁：编码器要求 IDR 是 binder 调用，没必要押住队列锁
            if (needKf != null) {
                for (Integer id : needKf) requestKeyFrame(id);
            }
            stats();
        }

        void startWriter() {
            writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] header = new byte[17];
                    // 已经给宿主发过 CSD 的窗口：**在写出口**上保证“第一帧之前必有 CONFIG”。
                    // 为什么不只靠 onOutputFormatChanged 那一次广播：实测出现过宿主收得到帧、
                    // 却始终没收到那次 CONFIG 的情况（画面永远黑）。CSD 是新连接解码的前提，
                    // 这种致命状态不能靠“那一次广播恰好赶上了”来保证。
                    // 值的含义：每个窗口“我最后发出去的 CSD 是第几代”（旧代码是“发过没有”的 Set）。
                    Map<Integer, Integer> csdSentGen = new HashMap<>();
                    while (!dead) {
                        Packet p;
                        synchronized (VidConn.this) {
                            while (queue.isEmpty() && !dead) {
                                try {
                                    VidConn.this.wait();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                            if (dead) return;
                            p = queue.removeFirst();
                        }
                        if (p.type == TYPE_FRAME) {
                            int want = csdGenOf(p.winId);
                            Integer sent = csdSentGen.get(p.winId);
                            // 默认（csd_regenerate=1）：代数变了就重发 —— 换尺寸后的新 SPS/PPS 必须让宿主重新 configure；
                            // =0：回到旧行为，每条连接只补一次
                            boolean need = csdRegenerate()
                                    ? (sent == null || sent < want)
                                    : (sent == null);
                            if (need) {
                                byte[] csd = csdFor(p.winId);
                                if (csd != null && csd.length > 0) {
                                    if (!writePacket(header, new Packet(p.winId, TYPE_CONFIG, 0, csd, true, want))) break;
                                    csdSentGen.put(p.winId, want);
                                    if (sent != null) {
                                        // 只在“重发”时打（首包已经有 video 首包那一行，不重复刷）
                                        Log.i(TAG, "video csd 重发 win=" + p.winId
                                                + " gen=" + want + " bytes=" + csd.length);
                                    }
                                }
                            }
                        } else if (p.type == TYPE_CONFIG) {
                            csdSentGen.put(p.winId, p.csdGen);
                        }
                        if (!writePacket(header, p)) break;
                    }
                }
            }, "vid-writer");
            writer.setDaemon(true);
            writer.start();
        }

        /** 该窗口当前 CSD 代数（没广播过 = 0）：写线程用它判断“手里这份 CSD 是不是新的”。 */
        private static int csdGenOf(int winId) {
            Integer g = CSD_GEN.get(winId);
            return g == null ? 0 : g;
        }

        /** 写一个包（头 17 字节 + 载荷）。返回 false = 连接已死（调用方退出写循环）。 */
        private boolean writePacket(byte[] header, Packet p) {
            try {
                // 大端：与宿主的 DataInputStream 一致（见类注释的包格式）
                header[0] = (byte) p.type;
                putInt(header, 1, p.winId);
                putInt(header, 5, p.data.length);
                putLong(header, 9, p.ptsUs);
                writeStartedAt = System.nanoTime();
                out.write(header);
                out.write(p.data);
                out.flush();
                writeStartedAt = 0;
                if (sent == 0) {
                    // 首包打一条：宿主侧"没收到 CONFIG"时能立刻分清是"没发"还是"没收"
                    Log.i(TAG, "video 首包 type=" + p.type + " win=" + p.winId
                            + " len=" + p.data.length);
                }
                sent++;
                return true;
            } catch (Throwable t) {
                dead = true;
                Log.i(TAG, "video 写入失败 reason=" + t.getClass().getSimpleName()
                        + " sent=" + sent + " dropped=" + dropped);
                return false;
            }
        }

        /** 每 5s 一条心跳：宿主慢不慢、丢没丢帧，光看宿主侧日志是看不出来的。 */
        private void stats() {
            long now = System.currentTimeMillis();
            if (now - lastLogAt < 5000) return;
            lastLogAt = now;
            int queued;
            synchronized (this) {
                queued = queue.size();
            }
            Log.i(TAG, "video stats sent=" + sent + " dropped=" + dropped
                    + " queue=" + queued + "/" + queueLimit + " conns=" + connCount());
        }

        /** 写线程堵在 socket 上超过 {@link #WRITE_STALL_MS} 就当这条连接已经死了。 */
        boolean wedged() {
            long since = writeStartedAt;
            return !dead && since > 0 && (System.nanoTime() - since) / 1_000_000L > WRITE_STALL_MS;
        }

        void setQueueLimit(int limit) {
            Set<Integer> needKf = new HashSet<>();
            synchronized (this) {
                queueLimit = limit;
                while (queue.size() > queueLimit) {
                    Packet old = queue.removeFirst();
                    if (old.type == TYPE_FRAME) {
                        dropUntilIdr.add(old.winId);
                        needKf.add(old.winId);
                    }
                }
                notifyAll();
            }
            for (Integer id : needKf) requestKeyFrame(id);
        }

        void close() {
            synchronized (this) {
                dead = true;
                notifyAll();
            }
            if (writer != null) writer.interrupt();
            try {
                socket.close();
            } catch (Throwable ignore) {
            }
            Log.i(TAG, "video 断开 sent=" + sent + " dropped=" + dropped + " conns=" + connCount());
        }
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

    /** 逐字节读到 {@code \n}：握手行只有几十字节，且之后这条流上全是二进制，不能用缓冲读（会吃掉包头）。 */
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
