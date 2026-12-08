package com.macwin.app.remote;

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 宿主侧视频面客户端：一条到远端 {@code tcp:27902} 的裸流，按包头发给对应窗口的 {@link H264VideoSink}。
 *
 * <p>握手与控制面同款（同一 token）：
 * <pre>
 *   C&gt;S  VIDEO &lt;token&gt;\n
 *   S&gt;C  OK video port=27902\n     # 之后这条流上只有二进制包
 *   S&gt;C  [1B type][4B winId][4B len][8B ptsUs] + payload      type: 1=CONFIG(CSD) 2=FRAME
 * </pre>
 *
 * <p>一条视频流按 winId 多路复用（一设备一条，N 个窗口共用）：Qt 版"一窗口一进程一个 sid"的机制在这里不需要，
 * 但包里的 winId 保留，因为 CONFIG 与帧都得知道属于哪个解码器。
 *
 * <p>为什么读线程里不做解码以外的事：这条线程只做"拆包 + 交给 sink"，sink 的解码在它自己的 HandlerThread 上，
 * 所以网络抖动不会把解码器饿死，反之亦然。
 */
public final class RemoteVideoClient {

    private static final String TAG = "MacDesk";

    /**
     * 视频端口：必须与设备侧 {@code RemoteVideo.DEFAULT_PORT} 一致。
     *
     * <p>已从 27902 剔到 27932：目标设备上也装了 MacDesk 时，它的 legacy JPEG/TCP 路径
     * （27901/27902 时代）会占住这两个端口。真机 USB 拓扑上实测踩到过。
     */
    public static final int PORT = 27932;

    private static final int HANDSHAKE_TIMEOUT_MS = 8000;

    /** 单包上限（防呆）：长度字段被读错时不要试图申请一大块内存。 */
    private static final int MAX_PACKET = 4 * 1024 * 1024;

    private static final int TYPE_CONFIG = 1;
    private static final int TYPE_FRAME = 2;

    private final AdbClient client;
    private final String token;
    private final Map<Integer, H264VideoSink> sinks = new HashMap<>();

    private AdbStream stream;
    private Thread reader;
    private volatile boolean closed;
    private volatile String closeReason = "-";
    private volatile long frames;
    private volatile long configs;

    private H264VideoSink.KeyFrameRequester keyFrameRequester =
            new H264VideoSink.KeyFrameRequester() {
                @Override
                public void requestKeyFrame(int winId) {
                }
            };

    public RemoteVideoClient(AdbClient client, String token) {
        this.client = client;
        this.token = token;
    }

    public void setKeyFrameRequester(H264VideoSink.KeyFrameRequester r) {
        if (r != null) keyFrameRequester = r;
    }

    /** 建流 + 握手（阻塞）。握手成功返回后，读线程已经开始收包。 */
    public void connect() throws IOException {
        stream = client.openStream("tcp:" + PORT, HANDSHAKE_TIMEOUT_MS);
        OutputStream out = stream.getOutputStream();
        out.write(("VIDEO " + token + "\n").getBytes(StandardCharsets.UTF_8));
        String ready = readLine(System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS);
        if (!ready.startsWith("OK ")) {
            // 服务端拒绝时会先回一行 ERR video ...（见 RemoteVideo.handle），原样带出去
            close();
            throw new IOException("远端视频面拒绝连接 line=" + ready);
        }
        Log.i(TAG, "rvideo: video ready line=" + ready);
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "rvideo-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** 取（必要时创建）一块窗口的解码出口。w/h 只是 configure 的尺寸提示，真实尺寸以流里为准。 */
    public H264VideoSink sink(int winId, int w, int h) {
        synchronized (sinks) {
            H264VideoSink s = sinks.get(winId);
            if (s == null) {
                s = new H264VideoSink(winId, w, h);
                s.setKeyFrameRequester(keyFrameRequester);
                sinks.put(winId, s);
            }
            return s;
        }
    }

    public H264VideoSink sink(int winId) {
        synchronized (sinks) {
            return sinks.get(winId);
        }
    }

    public void removeSink(int winId) {
        H264VideoSink s;
        synchronized (sinks) {
            s = sinks.remove(winId);
        }
        if (s != null) s.release();
    }

    public void close() {
        closed = true;
        AdbStream s = stream;
        stream = null;
        if (s != null) s.close();
        synchronized (sinks) {
            for (H264VideoSink sink : sinks.values()) sink.release();
            sinks.clear();
            // 注意：sink.release() 只释放解码器，**不**释放 Surface —— 那是 TextureView 的东西
        }
        Log.i(TAG, "rvideo: video closed reason=" + closeReason + " frames=" + frames
                + " configs=" + configs);
    }

    public boolean isOpen() {
        return !closed && stream != null && stream.isOpen();
    }

    // ------------------------------------------------------------------ 读线程

    private void readLoop() {
        DataInputStream in = new DataInputStream(stream.getInputStream());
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
                    // 长度不合法 = 流已经错位，继续读只会拿到垃圾（宁可断开让上层重建）
                    closeReason = "bad_len:" + len;
                    Log.w(TAG, "rvideo: 包长度不合法 len=" + len + " win=" + winId + " type=" + type);
                    break;
                }
                byte[] data = new byte[len];
                in.readFully(data);
                dispatch(type, winId, ptsUs, data);
            }
        } catch (Throwable t) {
            if (!closed) {
                closeReason = t.getClass().getSimpleName() + ":" + t.getMessage();
                Log.w(TAG, "rvideo: 读取失败 err=" + closeReason);
            }
        } finally {
            Log.i(TAG, "rvideo: reader 退出 reason=" + closeReason + " frames=" + frames
                    + " configs=" + configs);
            closed = true;
            AdbStream s = stream;
            if (s != null) s.close();
        }
    }

    private void dispatch(int type, int winId, long ptsUs, byte[] data) {
        if (frames + configs <= 5) {
            // 前几包全打：串流对不上号时（比如"CONFIG 丢了但帧照收"），只有包头日志能定案
            Log.i(TAG, "rvideo: pkt type=" + type + " win=" + winId + " len=" + data.length
                    + " pts=" + ptsUs);
        }
        if (type == TYPE_CONFIG) {
            configs++;
            H264VideoSink sink;
            synchronized (sinks) {
                sink = sinks.get(winId);
            }
            if (sink == null) {
                // CSD 可能先于 OPEN 的应答到达（服务端在连接建立时就补发已缓存 CSD）：
                // 没有对应窗口就丢掉，等 OPEN 时据此创建 sink
                Log.i(TAG, "rvideo: 丢弃未知窗口的 CONFIG win=" + winId + " bytes=" + data.length);
                return;
            }
            Log.i(TAG, "rvideo: config win=" + winId + " bytes=" + data.length);
            sink.onCsd(data);
        } else if (type == TYPE_FRAME) {
            frames++;
            H264VideoSink sink;
            synchronized (sinks) {
                sink = sinks.get(winId);
            }
            if (sink == null) return;
            sink.onFrame(ptsUs, data);
        } else {
            Log.i(TAG, "rvideo: 未知包 type=" + type + " win=" + winId + " len=" + data.length);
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
                    throw new IOException("视频握手读超时（对端无应答）");
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("视频握手被中断", e);
                }
                continue;
            }
            int c = in.read();
            if (c < 0) break;
            if (c == '\n') break;
            if (c != '\r') bytes.add((byte) c);
            if (bytes.size() > 256) throw new IOException("视频握手行过长");
        }
        byte[] b = new byte[bytes.size()];
        for (int i = 0; i < b.length; i++) b[i] = bytes.get(i);
        return new String(b, StandardCharsets.UTF_8);
    }
}
