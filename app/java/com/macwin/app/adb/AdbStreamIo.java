package com.macwin.app.adb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * {@link AdbStream} 上的"有界读"补充工具。
 *
 * <p>为什么需要它：{@code AdbStream} 的 {@code InputStream.read()} 故意不带超时（见
 * {@code AdbStream.StreamInput}：长连接空闲是常态，超时会把正常等待当故障）。这对视频/长连接是对的，
 * 但对控制面是致命的 —— "发一条命令等一行应答"时，对端不回话就会把调用线程永久挂死。
 *
 * <p>所以这里统一用"先看 {@link AdbStream#availableBytes()} 再读"：有数据才真正读，没数据就按
 * {@link #POLL_MS} 轮询到截止时间。控制面每秒只有几十条命令，这点轮询开销可以忽略，换来的是
 * "每条命令都有上限、探针不会自己卡死"。
 */
final class AdbStreamIo {

    /** 轮询间隔：控制面命令的往返是毫秒级，2ms 足够细，也不会把 CPU 拉满。 */
    private static final int POLL_MS = 2;

    private AdbStreamIo() {
    }

    /**
     * 等到流上至少有一个字节可读。
     *
     * @return true = 有数据；false = 流已关闭且缓冲为空（调用方按 EOF 处理）
     * @throws IOException 超过截止时间仍无数据
     */
    private static boolean awaitData(AdbStream s, long deadlineMs, String what) throws IOException {
        while (s.availableBytes() <= 0) {
            if (!s.isOpen()) return false;
            if (System.currentTimeMillis() > deadlineMs) {
                throw new IOException(what + " 读超时（对端无应答）service=" + s.service());
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(what + " 被中断 service=" + s.service(), e);
            }
        }
        return true;
    }

    /** 读满 {@code len} 字节，EOF 视为错误（协议要求的字节没到齐 = 流错位，继续读只会拿到垃圾）。 */
    static void readFully(AdbStream s, byte[] buf, int off, int len, long deadlineMs, String what)
            throws IOException {
        int got = 0;
        while (got < len) {
            if (!awaitData(s, deadlineMs, what)) {
                throw new IOException(what + " 提前 EOF got=" + got + " want=" + len
                        + " service=" + s.service());
            }
            int n = s.getInputStream().read(buf, off + got, len - got);
            if (n < 0) {
                throw new IOException(what + " 提前 EOF got=" + got + " want=" + len
                        + " service=" + s.service());
            }
            got += n;
        }
    }

    /** 小端 32 位整数（adb 的 sync 协议与包头都是小端）。 */
    static int readIntLe(AdbStream s, long deadlineMs, String what) throws IOException {
        byte[] b = new byte[4];
        readFully(s, b, 0, 4, deadlineMs, what);
        return (b[0] & 0xff) | ((b[1] & 0xff) << 8) | ((b[2] & 0xff) << 16) | ((b[3] & 0xff) << 24);
    }

    static byte[] readBytes(AdbStream s, int len, long deadlineMs, String what, int maxBytes)
            throws IOException {
        if (len < 0 || len > maxBytes) {
            throw new IOException(what + " 长度不合法 len=" + len + " max=" + maxBytes);
        }
        byte[] b = new byte[len];
        readFully(s, b, 0, len, deadlineMs, what);
        return b;
    }

    /**
     * 读一行（{@code \n} 结尾，{@code \r} 去掉）：文本行协议的读取原语。
     *
     * @return 行内容；EOF 时返回已读到的内容（可能为空串）
     */
    static String readLine(AdbStream s, long deadlineMs, int maxBytes, String what)
            throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            if (!awaitData(s, deadlineMs, what)) {
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
            int c = s.getInputStream().read();
            if (c < 0) return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
            if (bos.size() > maxBytes) {
                throw new IOException(what + " 单行过长 max=" + maxBytes + " service=" + s.service());
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
