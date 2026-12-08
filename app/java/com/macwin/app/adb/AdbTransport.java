package com.macwin.app.adb;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * adb 连接的字节管道：只负责"收发字节"，不碰协议语义。
 *
 * <p><b>为什么抽出这层</b>（R0 §0 路线 C）：{@link AdbConnection} 原来直接持有 {@link Socket}，
 * 而 USB-OTG 是 {@code UsbDeviceConnection} 上的两条 bulk 端点，根本没有 Socket。但 24B 包头、
 * A_CNXN 握手、A_AUTH 认证、A_OPEN/A_OKAY/A_WRTE/A_CLSE 流复用对两者是**完全一样**的，
 * 所以只把"怎么收发字节"抽出来，协议层与上层（{@link AdbStream}/{@link AdbClient}）零改动。
 *
 * <p><b>读超时语义（关键，别改成"阻塞到有数据"）</b>：{@link AdbConnection} 靠读超时区分
 * "对端空闲"（包头首字节没来 = 正常）与"字节流错位"（包头/载荷读到一半断了 = 判死连接）。
 * 所以实现必须在**自己的读超时到点时抛 {@link SocketTimeoutException}**，不能返回 0 也不能一直阻塞：
 * TCP 侧靠 {@code SO_TIMEOUT} 天然满足，USB 侧靠 {@code bulkTransfer} 的 timeout 参数模拟。
 *
 * <p><b>为什么接口只有这 4 个方法</b>：读超时是"策略"不是"传输语义"（TCP 用 SO_TIMEOUT、
 * USB 用 bulk 调用的 timeout 参数，两者无法统一成一次读的参数），所以由各实现的
 * {@code setReadTimeoutMs(int)} 自己暴露，{@link AdbConnection} 在建连时按类型分发一次。
 * 这样协议层不必为"调超时"多依赖一个接口方法。
 */
public interface AdbTransport {

    /**
     * 读最多 {@code len} 字节。
     *
     * @return 读到的字节数（&gt;0）；-1 = 对端正常 EOF
     * @throws SocketTimeoutException 本端读超时到点（不是错误，是"暂时没数据"的信号）
     */
    int read(byte[] buf, int off, int len) throws IOException;

    /** 写完整一批字节；写不完就抛异常，不要返回"写了多少"。 */
    void write(byte[] data) throws IOException;

    /** 关闭底层连接；可重复调用，不能抛异常（调用点常在 catch/finally 里）。 */
    void close();

    /** 日志与报错用的身份串，如 {@code tcp:127.0.0.1:5555} / {@code usb:18d1:4ee7}。 */
    String describe();

    /**
     * TCP 传输：一个已连接的 {@link Socket} 的薄包装。
     *
     * <p>放在本文件里而不是单独开文件，是因为它只有 30 行、且除了 {@link AdbConnection} 没人用；
     * 边界上"新增文件"要克制。
     */
    final class SocketTransport implements AdbTransport {

        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final String label;

        public SocketTransport(Socket socket, String label) throws IOException {
            this.socket = socket;
            this.label = label;
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            return in.read(buf, off, len);
        }

        @Override
        public void write(byte[] data) throws IOException {
            out.write(data);
            out.flush();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (Throwable ignore) {
                // 关闭失败没有补救手段：连接对象已经是垃圾了
            }
        }

        @Override
        public String describe() {
            return "tcp:" + label;
        }

        /** 与改造前 {@code Socket.setSoTimeout} 完全等价（含抛 IOException 的语义）。 */
        public void setReadTimeoutMs(int ms) throws IOException {
            socket.setSoTimeout(ms);
        }
    }
}
