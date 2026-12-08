package com.macwin.app.adb;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * 一条 adb 流。**协议层（帧、A_OKAY 门控、A_WRTE 重组、CLSE）已交给 cgutman/AdbLib**，
 * 本类只做三件事：
 * <ol>
 *   <li>把 AdbLib 的「按包交付」（{@code AdbStream.read()} 每次返回一个 A_WRTE 载荷）
 *       泵成字节流（一个 pump 线程 + 队列），这样上层拿到的仍是连续字节流；</li>
 *   <li>保留原有的带超时读语义（{@link #readAllText} / {@code readInternal} 的 -1=EOF、-2=超时），
 *       {@link AdbStreamIo}、{@code AdbSync}、{@code RemoteDeployer} 一行都不用改；</li>
 *   <li>写方向按 {@link #WRITE_CHUNK} 分片（AdbLib 的 write 会等 A_OKAY，语义与旧实现一致）。</li>
 * </ol>
 *
 * <p>为什么要在中间加一个 pump 线程：AdbLib 的读是阻塞式的、且以"包"为单位，没有流式
 * {@code read(len, timeout)}；而本仓的控制面需要"每条命令都有上限"（见 {@link AdbStreamIo} 的注释）。
 */
public final class AdbStream implements Closeable {

    private static final String TAG = "MacDesk";

    /** 单次 A_WRTE 的最大载荷（旧实现同值；AdbLib 的 write 内部也会等 A_OKAY 再发下一包）。 */
    public static final int WRITE_CHUNK = 64 * 1024;

    private final com.macwin.app.adblib.AdbStream lib;
    private final String service;
    private final int peerMaxData;
    private final Thread pump;

    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private byte[] cursor;
    private int cursorOff;
    private int queuedBytes;

    private boolean closed;      // 本端已 close
    private boolean peerClosed;  // 对端 CLSE / 连接断开 / pump 退出

    private long bytesIn;
    private long bytesOut;

    AdbStream(com.macwin.app.adblib.AdbStream lib, String service, int peerMaxData) {
        this.lib = lib;
        this.service = service;
        this.peerMaxData = peerMaxData > 0 ? peerMaxData : WRITE_CHUNK;
        this.pump = new Thread(new Runnable() {
            @Override
            public void run() {
                pumpLoop();
            }
        }, "adb-stream-" + lib.getLocalId());
        this.pump.setDaemon(true);
        this.pump.start();
    }

    /** 把 AdbLib 的"按包读"泵成"字节流"：阻塞在 lib.read()，来了就进队列并唤醒读者。 */
    private void pumpLoop() {
        while (true) {
            byte[] data;
            try {
                data = lib.read();
            } catch (IOException e) {
                break;                       // 对端 CLSE / 连接断开
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                Log.w(TAG, "adb: stream pump 异常 local_id=" + lib.getLocalId()
                        + " service=" + service, t);
                break;
            }
            if (data == null) continue;
            synchronized (this) {
                if (closed) break;
                chunks.add(data);
                queuedBytes += data.length;
                bytesIn += data.length;
                notifyAll();
            }
        }
        synchronized (this) {
            peerClosed = true;
            notifyAll();
        }
        Log.i(TAG, "adb: stream peer_close local_id=" + lib.getLocalId()
                + " remote_id=" + lib.getRemoteId() + " service=" + service + " in=" + bytesIn);
    }

    // ------------------------------------------------------------------ 元信息

    public int localId() {
        return lib.getLocalId();
    }

    public int remoteId() {
        return lib.getRemoteId();
    }

    public String service() {
        return service;
    }

    public synchronized boolean isOpen() {
        return !closed && !peerClosed;
    }

    public synchronized int availableBytes() {
        return queuedBytes + (cursor == null ? 0 : cursor.length - cursorOff);
    }

    public long bytesIn() {
        return bytesIn;
    }

    public long bytesOut() {
        return bytesOut;
    }

    // ------------------------------------------------------------------ 关闭

    @Override
    public void close() {
        boolean send;
        synchronized (this) {
            if (closed) return;
            closed = true;
            send = true;
            notifyAll();
        }
        if (send) {
            try {
                lib.close();                 // AdbLib 会发 A_CLSE（并对已关的流幂等）
            } catch (IOException e) {
                Log.w(TAG, "adb: stream close 发 CLSE 失败 local_id=" + localId(), e);
            }
        }
        Log.i(TAG, "adb: stream close local_id=" + localId() + " remote_id=" + remoteId()
                + " service=" + service + " in=" + bytesIn + " out=" + bytesOut);
    }

    // ------------------------------------------------------------------ 读

    /**
     * 一次有界等待地读。
     *
     * @param timeoutMs &lt;= 0 表示无限等（仍然会被 {@link #close()} 唤醒）
     * @return 读到的字节数；-1 = 流已关闭；-2 = 等到超时仍无数据
     */
    private int readInternal(byte[] buf, int off, int len, long timeoutMs) throws IOException {
        if (len == 0) return 0;
        long deadline = timeoutMs <= 0 ? Long.MAX_VALUE : System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (this) {
            while (true) {
                if (cursor == null && !chunks.isEmpty()) {
                    cursor = chunks.poll();
                    cursorOff = 0;
                }
                if (cursor != null) {
                    int n = Math.min(len, cursor.length - cursorOff);
                    System.arraycopy(cursor, cursorOff, buf, off, n);
                    cursorOff += n;
                    queuedBytes -= n;
                    if (cursorOff >= cursor.length) {
                        cursor = null;
                        cursorOff = 0;
                    }
                    return n;
                }
                if (closed || peerClosed) return -1;
                long waitMs = 0;
                if (deadline != Long.MAX_VALUE) {
                    waitMs = (deadline - System.nanoTime()) / 1_000_000L;
                    if (waitMs <= 0) return -2;
                }
                try {
                    wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("读流被中断 local_id=" + localId(), e);
                }
            }
        }
    }

    /**
     * 读到 EOF / 关闭 / 超时为止，返回 UTF-8 文本。
     *
     * <p>为什么给"整体超时"而不是靠 socket 超时：{@code shell:} 这类流的 EOF 由对端 CLSE 决定，
     * 对端不关（命令卡住）时只有本端的期限能兜住，否则调用线程永远回不来。
     */
    public String readAllText(int timeoutMs, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        boolean timedOut = false;
        while (bos.size() < maxBytes) {
            long leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (leftMs <= 0) {
                timedOut = true;
                break;
            }
            int n = readInternal(buf, 0, Math.min(buf.length, maxBytes - bos.size()), leftMs);
            if (n < 0) {
                timedOut = (n == -2);
                break;
            }
            bos.write(buf, 0, n);
        }
        byte[] all = bos.toByteArray();
        Log.i(TAG, "adb: stream read_all local_id=" + localId() + " service=" + service
                + " bytes=" + all.length + " timeout=" + (timedOut ? 1 : 0) + " limit=" + maxBytes);
        return new String(all, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 写

    private void sendChunk(byte[] b, int off, int len) throws IOException {
        synchronized (this) {
            if (closed || peerClosed) {
                throw new IOException("流已关闭 local_id=" + localId() + " service=" + service);
            }
        }
        byte[] payload = new byte[len];
        System.arraycopy(b, off, payload, 0, len);
        try {
            // AdbLib 内部会等 A_OKAY 再发，语义与旧实现的 writeReady 门控一致
            lib.write(payload);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等 A_OKAY 被中断 local_id=" + localId(), e);
        }
        synchronized (this) {
            bytesOut += len;
        }
    }

    // ------------------------------------------------------------------ 视图

    private final class StreamInput extends InputStream {
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = readInternal(one, 0, 1, 0);
            return n < 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException("b");
            if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
            int n = readInternal(b, off, len, 0);
            return n < 0 ? -1 : n;
        }

        @Override
        public int available() {
            return availableBytes();
        }

        @Override
        public void close() {
            AdbStream.this.close();
        }
    }

    private final class StreamOutput extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException("b");
            if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
            int chunk = Math.min(WRITE_CHUNK, peerMaxData);
            if (chunk <= 0) chunk = WRITE_CHUNK;
            while (len > 0) {
                int n = Math.min(len, chunk);
                sendChunk(b, off, n);
                off += n;
                len -= n;
            }
        }

        @Override
        public void flush() {
            // 每个 A_WRTE 都直接落端点，没有本地缓冲可刷
        }

        @Override
        public void close() {
            AdbStream.this.close();
        }
    }

    private final StreamInput in = new StreamInput();
    private final StreamOutput out = new StreamOutput();

    public InputStream getInputStream() {
        return in;
    }

    public OutputStream getOutputStream() {
        return out;
    }

    @Override
    public String toString() {
        return "AdbStream{local=" + localId() + " remote=" + remoteId() + " service=" + service
                + " open=" + isOpen() + " in=" + bytesIn + " out=" + bytesOut + "}";
    }
}
