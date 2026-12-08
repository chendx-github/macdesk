package com.macwin.app.remote;

import android.os.SystemClock;
import android.util.Log;

import com.macwin.app.adb.AdbClient;
import com.macwin.app.adb.AdbStream;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 宿主侧音频面客户端：一条到远端 {@code tcp:27933} 的裸流，拆包后交给 {@link RemoteAudioSink} 播放。
 *
 * <p>握手与视频面同款（同一 token）：
 * <pre>
 *   C&gt;S  AUDIO &lt;token&gt;\n
 *   S&gt;C  OK audio port=27933\n      # 之后这条流上只有二进制包
 *   S&gt;C  [1B type][4B winId][4B len][8B ptsUs] + payload   type: 3=CSD(OpusHead) 4=FRAME
 * </pre>
 *
 * <p>为什么音频要单独一条流（而不是复用视频流）：视频的大 IDR 会把同队列里的音频包堵在后面，
 * 听感是每几秒"断一下"；两条流在 adb 上是两条独立 A_OPEN，互不排队。
 *
 * <p>这个类只负责"拆包 + 交给 sink"，解码/播放全在 sink 自己的 HandlerThread 上 ——
 * 网络抖动不会饿死解码器，反过来解码慢也不会把读线程堵住（sink 内有界丢最旧）。
 */
public final class RemoteAudioClient {

    private static final String TAG = "MacDesk";

    /** 音频端口：必须与设备侧 {@code RemoteAudio.DEFAULT_PORT} 一致。 */
    public static final int PORT = 27933;

    private static final int HANDSHAKE_TIMEOUT_MS = 8000;

    /** 单包上限（防呆）：一个 Opus 包只有几百字节，头被读错时不要试图申请大内存。 */
    private static final int MAX_PACKET = 256 * 1024;

    private static final int TYPE_CSD = 3;
    private static final int TYPE_FRAME = 4;

    private final AdbClient client;
    private final String token;
    private final RemoteAudioSink sink = new RemoteAudioSink();

    private AdbStream stream;
    private Thread reader;
    private volatile boolean closed;
    private volatile String closeReason = "-";
    private volatile long frames;
    private volatile long configs;
    /** 建流时刻与最近一包的时刻（{@code elapsedRealtime}）：守护用它们判"长时间无包"。 */
    private final long openedAtMs = SystemClock.elapsedRealtime();
    private volatile long lastPacketAtMs = -1;

    public RemoteAudioClient(AdbClient client, String token) {
        this.client = client;
        this.token = token;
    }

    /** 建流 + 握手（阻塞）。返回后读线程已经开始收包。 */
    public void connect() throws IOException {
        stream = client.openStream("tcp:" + PORT, HANDSHAKE_TIMEOUT_MS);
        OutputStream out = stream.getOutputStream();
        out.write(("AUDIO " + token + "\n").getBytes(StandardCharsets.UTF_8));
        String ready = readLine(System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS);
        if (!ready.startsWith("OK ")) {
            // 服务端拒绝时会先回一行 ERR audio …（见 RemoteAudio.handle），原样带出去
            close();
            throw new IOException("远端音频面拒绝连接 line=" + ready);
        }
        Log.i(TAG, "raud: audio ready line=" + ready);
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "raud-reader");
        reader.setDaemon(true);
        reader.start();
    }

    public boolean isOpen() {
        return !closed && stream != null && stream.isOpen();
    }

    /** 解码器是否报过错：true 时宿主侧的守护会重启音频面（只有重建能恢复）。 */
    public boolean broken() {
        return sink.broken();
    }

    /** 收到的音频包总数（守护用它判"还在出声"）。 */
    public long frames() {
        return frames;
    }

    /** 距最近一包（还没收到过包则是建流时刻）的毫秒数。 */
    public long idleMs() {
        long since = lastPacketAtMs > 0 ? lastPacketAtMs : openedAtMs;
        return SystemClock.elapsedRealtime() - since;
    }

    public void close() {
        closed = true;
        AdbStream s = stream;
        stream = null;
        if (s != null) s.close();
        sink.release();
        Log.i(TAG, "raud: closed reason=" + closeReason + " frames=" + frames
                + " configs=" + configs);
    }

    // ------------------------------------------------------------------ 读线程

    private void readLoop() {
        // 先把流拓到局部变量：close() 会把 stream 置 null（它在 UI/看门狗线程上跑），
        // 直接读字段可能拿到 null → NPE 从 readLoop 逸出，读线程默默死掉（日志上只剩“没声”）。
        AdbStream stream0 = stream;
        if (stream0 == null) return;
        DataInputStream in = new DataInputStream(stream0.getInputStream());
        try {
            while (!closed) {
                int type;
                try {
                    type = in.readUnsignedByte();
                } catch (EOFException eof) {
                    closeReason = "eof";
                    break;
                }
                int winId = in.readInt();
                int len = in.readInt();
                long ptsUs = in.readLong();
                if (len < 0 || len > MAX_PACKET) {
                    // 长度不合法 = 流已经错位：继续读只会拿到垃圾（断开让上层重建）
                    closeReason = "bad_len:" + len;
                    Log.w(TAG, "raud: 包长度不合法 len=" + len + " type=" + type);
                    break;
                }
                byte[] data = new byte[len];
                in.readFully(data);
                lastPacketAtMs = SystemClock.elapsedRealtime();
                dispatch(type, winId, ptsUs, data);
            }
        } catch (Throwable t) {
            if (!closed) {
                closeReason = t.getClass().getSimpleName() + ":" + t.getMessage();
                Log.w(TAG, "raud: 读取失败 err=" + closeReason);
            }
        } finally {
            Log.i(TAG, "raud: reader 退出 reason=" + closeReason + " frames=" + frames
                    + " configs=" + configs);
            closed = true;
            AdbStream s = stream;
            if (s != null) s.close();
        }
    }

    private void dispatch(int type, int winId, long ptsUs, byte[] data) {
        if (type == TYPE_CSD) {
            configs++;
            sink.onCsd(data);
        } else if (type == TYPE_FRAME) {
            frames++;
            sink.onFrame(ptsUs, data);
        } else {
            Log.i(TAG, "raud: 未知包 type=" + type + " win=" + winId + " len=" + data.length);
        }
    }

    /**
     * 读一行握手应答。
     *
     * <p>逐字节读，不能用缓冲读：这条流上紧接着就是二进制包，缓冲会把包头吃掉。
     */
    private String readLine(long deadlineMs) throws IOException {
        InputStream in = stream.getInputStream();
        List<Byte> bytes = new ArrayList<>();
        while (true) {
            // 用「先看可读字节数再读」实现超时：AdbStream 的 read 没有超时，对端不回话会永久挂住
            if (stream.availableBytes() <= 0) {
                if (!stream.isOpen()) break;
                if (System.currentTimeMillis() > deadlineMs) {
                    throw new IOException("音频握手读超时（对端无应答）");
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("音频握手被中断", e);
                }
                continue;
            }
            int c = in.read();
            if (c < 0) break;
            if (c == '\n') break;
            if (c != '\r') bytes.add((byte) c);
            if (bytes.size() > 256) throw new IOException("音频握手行过长");
        }
        byte[] b = new byte[bytes.size()];
        for (int i = 0; i < b.length; i++) b[i] = bytes.get(i);
        return new String(b, StandardCharsets.UTF_8);
    }
}
