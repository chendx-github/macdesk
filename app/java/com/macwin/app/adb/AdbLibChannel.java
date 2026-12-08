package com.macwin.app.adb;

import java.io.IOException;

/**
 * 把本仓的字节管 {@link AdbTransport}（USB bulk / TCP）适配成 AdbLib 的 {@link com.macwin.app.adblib.AdbChannel}。
 *
 * <p>为什么保留我们自己的 transport 而不用 AdbLib 的 {@code UsbChannel}/{@code TcpChannel}：
 * 我们这两条管里沉淀了真机踩过的细节（USB 读请求按端点单包对齐、ZLP 与取消的区分、空闲超时判定、
 * 拔出判据、TCP 共享连接），而分步探针已经证明**这些细节不是重枚举的原因**（open/claim/release/close 全清白）。
 * 所以这次换的是**协议层**（帧、认证、流复用，换成熟实现），字节层继续用我们验证过的。
 *
 * <p>写方向：AdbLib 的 {@code writex(AdbMessage)} 明确要求**头 + 载荷一次写出去**
 * （上游注释：分开写行为完全不同），所以这里拼成一整块再交给 transport。
 */
final class AdbLibChannel implements com.macwin.app.adblib.AdbChannel {

    private final AdbTransport transport;

    AdbLibChannel(AdbTransport transport) {
        this.transport = transport;
    }

    /** 只记第一次"读通道终止"的原因：AdbLib 的读线程一退出整条连接就死了，得知道为什么。 */
    private boolean loggedDeath;

    @Override
    public void readx(byte[] buffer, int length) throws IOException {
        int got = 0;
        while (got < length) {
            int n;
            try {
                n = transport.read(buffer, got, length - got);
            } catch (java.net.SocketTimeoutException idle) {
                // 我们的字节管带读超时（TCP SO_TIMEOUT / USB 切片），而 AdbLib 的读是**阻塞**语义：
                // 空闲超时不能当成断线继续往上抛，否则读线程一次空闲就退出、整条连接看起来直接死掉。
                continue;
            } catch (IOException dead) {
                if (!loggedDeath) {
                    loggedDeath = true;
                    android.util.Log.w("MacDesk", "adb: channel 读终止 got=" + got
                            + "/" + length + " transport=" + transport.describe(), dead);
                }
                throw dead;
            }
            if (n < 0) {
                if (!loggedDeath) {
                    loggedDeath = true;
                    android.util.Log.i("MacDesk", "adb: channel EOF got=" + got
                            + "/" + length + " transport=" + transport.describe());
                }
                throw new IOException("channel EOF got=" + got + "/" + length);
            }
            if (n == 0) continue;
            got += n;
        }
    }

    /**
     * 写锁：**所有** adb 报文必须一次原子地落到字节管上。
     *
     * <p>2026-11-29 真机实测（Xiaomi 15 Pro）：换到 AdbLib 后 App 播着视频直接 OOM 崩掉 ——
     * {@code OutOfMemoryError: Failed to allocate a 796309408 byte allocation}
     * at {@code AdbMessage.parseAdbMessage}。原因是 AdbLib 的 {@code AdbStream.write()} 直接调
     * {@code channel.writex(...)}，**没有任何串行化**；本仓同时有 ctl 命令 / 输入 / shell 三路在写，
     * 两个线程的报文在字节管上互相插队 → 帧错位 → 对端和我们自己的读线程都会把垃圾当长度解析。
     *
     * <p>旧的自研实现里 {@code AdbConnection.send()} 本来是 {@code synchronized} 的（有 writeLock），
     * 换库时把这层保护丢了，所以这里补回来。
     */
    private final Object writeLock = new Object();

    @Override
    public void writex(com.macwin.app.adblib.AdbMessage message) throws IOException {
        byte[] head = message.getMessage();
        byte[] payload = message.getPayload();
        if (payload == null || payload.length == 0) {
            synchronized (writeLock) {
                transport.write(head);
            }
            return;
        }
        byte[] all = new byte[head.length + payload.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(payload, 0, all, head.length, payload.length);
        synchronized (writeLock) {
            transport.write(all);
        }
    }

    @Override
    public void close() throws IOException {
        transport.close();
    }
}
