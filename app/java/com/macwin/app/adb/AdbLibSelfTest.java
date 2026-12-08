package com.macwin.app.adb;

import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * AdbLib 协议栈自检：**不需要真手机**。
 *
 * <p>为什么需要它：2026-11-29 把协议层换成了 cgutman/AdbLib，但真机（Redmi K40）adbd 不回话，
 * 只能验证"失败路径"；握手成功后的 A_OPEN/A_OKAY/A_WRTE/A_CLSE 一条都没跑到。
 * 这里起一个**假 adbd**（只实现一条 shell 流），用**我们自己上层的 AdbClient** 去连，
 * 从而在没有设备的情况下验证：CNXN 握手 → A_OPEN → A_OKAY → A_WRTE 数据 → A_CLSE 收尾。
 *
 * <p>跑法（TV 上，dex 在 APK 里）：
 * <pre>
 *   CLASSPATH=$(pm path com.macwin.app | sed 's/package://') app_process /system/bin \
 *       com.macwin.app.adb.AdbLibSelfTest
 * </pre>
 * 输出以 {@code SELFTEST } 开头的行；最后一行 {@code SELFTEST DONE ok=1|0}。
 */
public final class AdbLibSelfTest {

    private static final String TAG = "MacDesk";

    private static final int CNXN = 0x4e584e43;
    private static final int AUTH = 0x48545541;
    private static final int OPEN = 0x4e45504f;
    private static final int OKAY = 0x59414b4f;
    private static final int CLSE = 0x45534c43;
    private static final int WRTE = 0x45545257;

    public static void main(String[] args) {
        boolean ok = false;
        try {
            ok = run();
        } catch (Throwable t) {
            Log.e(TAG, "SELFTEST 异常", t);
            System.out.println("SELFTEST exception=" + t);
        }
        System.out.println("SELFTEST DONE ok=" + (ok ? 1 : 0));
        // app_process 不会自己退（我们可能起了非 daemon 线程），显式退出
        try {
            Thread.sleep(200L);
        } catch (InterruptedException ignore) {
        }
        System.exit(ok ? 0 : 1);
    }

    private static boolean run() throws Exception {
        final ServerSocket server = new ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"));
        final int port = server.getLocalPort();
        System.out.println("SELFTEST fake-adbd listening port=" + port);

        Thread fake = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    serveOne(server);
                } catch (Throwable t) {
                    System.out.println("SELFTEST fake-adbd error=" + t);
                } finally {
                    try {
                        server.close();
                    } catch (IOException ignore) {
                    }
                }
            }
        }, "fake-adbd");
        fake.setDaemon(true);
        fake.start();

        AdbConnection.AdbKey key = AdbConnection.AdbKey.load(
                new java.io.File("/data/local/tmp/selftest-adbkey"));
        System.out.println("SELFTEST key loaded=" + (key != null));

        AdbConnection conn = AdbConnection.open("127.0.0.1", port, 8000, key);
        System.out.println("SELFTEST handshake ok=1 peer_maxdata=" + conn.peerMaxData()
                + " open=" + conn.isOpen());
        AdbStream s = conn.open("shell:echo hi", 5000);
        System.out.println("SELFTEST opened local=" + s.localId() + " remote=" + s.remoteId());
        String out = s.readAllText(5000, 64 * 1024);
        s.close();
        System.out.println("SELFTEST shell_out=" + out.replace("\n", "\\n"));
        boolean ok1 = out.contains("hi");
        System.out.println("SELFTEST case1_read_ok=" + (ok1 ? 1 : 0));

        // 用例 2：写方向（我们的 StreamOutput → AdbLib write → 等 A_OKAY → 对端回显 → pump → read）
        AdbStream echo = conn.open("shell:cat", 5000);
        byte[] ping = "ping123".getBytes(StandardCharsets.UTF_8);
        echo.getOutputStream().write(ping);
        echo.getOutputStream().flush();
        String echoed = echo.readAllText(5000, 4096);
        echo.close();
        boolean ok2 = echoed.contains("ping123");
        System.out.println("SELFTEST case2_echo=" + echoed.replace("\n", "\\n")
                + " ok=" + (ok2 ? 1 : 0));
        conn.close();
        boolean ok = ok1 && ok2;
        System.out.println("SELFTEST match_ok=" + (ok ? 1 : 0));
        return ok;
    }

    /** 假 adbd：读 CNXN → 回 CNXN；读 OPEN → OKAY + WRTE("hi\n") + CLSE。 */
    private static void serveOne(ServerSocket server) throws IOException {
        Socket s = server.accept();
        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        byte[] hdr = new byte[24];
        byte[] buf = new byte[64 * 1024];
        int nextRemoteId = 6;
        int echoClientLocal = -1;
        int echoRemoteId = -1;
        // 注意用 s.isClosed() 而不是 while(true)：后者会让后面的收尾代码被 javac 判为 unreachable
        while (!s.isClosed()) {
            in.readFully(hdr);
            ByteBuffer b = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int cmd = b.getInt(), a0 = b.getInt(), a1 = b.getInt();
            int len = b.getInt(), crc = b.getInt(), magic = b.getInt();
            if (len < 0 || len > 1024 * 1024) throw new IOException("bad len=" + len);
            if (len > 0) in.readFully(buf, 0, len);
            String payload = len > 0 ? new String(buf, 0, len, StandardCharsets.UTF_8) : "";
            System.out.println("SELFTEST adbd recv cmd=0x" + Integer.toHexString(cmd)
                    + " a0=" + a0 + " a1=" + a1 + " len=" + len
                    + (len > 0 && len < 64 ? " p=" + payload.replace("\n", "\\n") : ""));
            if (cmd == CNXN) {
                // 回 CNXN：a0=version，a1=maxdata
                write(out, CNXN, 0x01000001, 16384, "device::selftest".getBytes(StandardCharsets.UTF_8));
            } else if (cmd == OPEN) {
                // a0 = 客户端的 local id；对端 id 自增分配（OKAY/WRTE/CLSE 的 arg0 是对端 id，arg1 是它的 id）
                int remoteId = ++nextRemoteId;
                echoClientLocal = -1;
                write(out, OKAY, remoteId, a0, null);
                if (payload.contains("echo hi")) {
                    write(out, WRTE, remoteId, a0, "hi\n".getBytes(StandardCharsets.UTF_8));
                    write(out, CLSE, remoteId, a0, null);
                    out.flush();
                    System.out.println("SELFTEST adbd served OPEN(one-shot) service=" + payload);
                } else {
                    // 回显流：把客户端 id 记下来，收到 WRTE 就回 OKAY + 同样的载荷
                    echoClientLocal = a0;
                    echoRemoteId = remoteId;
                    out.flush();
                    System.out.println("SELFTEST adbd served OPEN(echo) service=" + payload);
                }
            } else if (cmd == WRTE && echoClientLocal > 0) {
                // 客户端写过来：先给 A_OKAY（否则它下一次 write 会等），再把载荷回显回去
                write(out, OKAY, echoRemoteId, a0, null);
                write(out, WRTE, echoRemoteId, a0, payload.getBytes(StandardCharsets.UTF_8));
                out.flush();
                System.out.println("SELFTEST adbd echo len=" + len);
            } else if (cmd == CLSE) {
                System.out.println("SELFTEST adbd recv CLSE a0=" + a0 + " a1=" + a1);
            } else if (cmd == AUTH) {
                // 不要求认证：直接回 CNXN（真实 adbd 在未授权时会先 AUTH，这里跳过）
                write(out, CNXN, 0x01000001, 16384, "device::selftest".getBytes(StandardCharsets.UTF_8));
            }
        }
        // 读一会儿再关，避免过早 RST 打断客户端收尾
        try {
            Thread.sleep(300L);
        } catch (InterruptedException ignore) {
        }
        try {
            s.close();
        } catch (IOException ignore) {
        }
    }

    private static void write(OutputStream out, int cmd, int a0, int a1, byte[] payload)
            throws IOException {
        int len = payload == null ? 0 : payload.length;
        ByteBuffer b = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd).putInt(a0).putInt(a1).putInt(len).putInt(crc(payload)).putInt(cmd ^ 0xffffffff);
        if (len > 0) b.put(payload);
        out.write(b.array());
        out.flush();
    }

    /**
     * adb 的经典校验和 = **载荷字节逐个相加**（不是 CRC32！）。
     *
     * <p>踩过：一开始用 CRC32，AdbLib 的 {@code validateMessage} 直接判假 → 它会把整包丢掉继续读，
     * 客户端就一路等到超时，看着像“对端不回话”。
     */
    private static int crc(byte[] data) {
        if (data == null || data.length == 0) return 0;
        int sum = 0;
        for (byte b : data) sum += (b & 0xff);
        return sum;
    }
}
