package com.macwin.app.adb;

import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * adb {@code sync:} 服务的最小实现：{@code STAT} / {@code SEND} / {@code RECV}。
 *
 * <p>为什么需要它：宿主要把设备侧 server 的 dex 推到 {@code /data/local/tmp}，而 adbd 只认
 * {@code sync:} 这条二进制协议（{@code shell:} 里没有可用的 adb 命令，设备上也不该有 adb 二进制）。
 * 协议本身很小：每条消息是一个 8 字节头 {@code id[4] + size(小端 u32)}，路径就跟着 {@code size} 字节走。
 *
 * <p><b>为什么每块 DATA 都要读应答</b>：adbd 每收一块都会回 {@code OKAY}/{@code FAIL}。只写不读的话
 * 这些应答会堆在流里，下一条消息就会和上一块的应答错位 —— 表现出来是"文件传了一半就 FAIL"。
 *
 * <p>块大小取 32KB：单块必须小于 A_CNXN 协商的 maxdata（同步块要额外带 8 字节头），
 * 也要给同一条 adb 连接上其它流留出带宽。
 */
public final class AdbSync {

    private static final String TAG = "MacDesk";

    private static final byte[] ID_STAT = {'S', 'T', 'A', 'T'};
    private static final byte[] ID_SEND = {'S', 'E', 'N', 'D'};
    private static final byte[] ID_RECV = {'R', 'E', 'C', 'V'};
    private static final byte[] ID_DATA = {'D', 'A', 'T', 'A'};
    private static final byte[] ID_DONE = {'D', 'O', 'N', 'E'};
    private static final byte[] ID_OKAY = {'O', 'K', 'A', 'Y'};
    private static final byte[] ID_FAIL = {'F', 'A', 'I', 'L'};

    /** 单块数据上限（远小于 64KB 的 A_WRTE 上限，避免和同连接的其它流抢窗口）。 */
    private static final int DATA_CHUNK = 32 * 1024;

    /** adbd 的路径上限（file_sync_service 的 kMaxPathLength=1024）。 */
    private static final int PATH_MAX = 1024;

    /** SEND 附带的文件 mode（十进制 0644）：dex 只要求可读，宿主之后的 chmod 只是兜底。 */
    private static final int SEND_MODE = 0644;

    private AdbSync() {
    }

    /** 远端文件属性：{@code size} 用来对账"推上去的字节数对不对"。 */
    public static final class FileStat {
        public final int mode;
        public final long size;
        public final long time;

        FileStat(int mode, long size, long time) {
            this.mode = mode;
            this.size = size;
            this.time = time;
        }

        @Override
        public String toString() {
            return "FileStat{mode=0o" + Integer.toOctalString(mode) + " size=" + size + " time=" + time + "}";
        }
    }

    /**
     * {@code STAT <path>}。
     *
     * @throws IOException 文件不存在时 adbd 回 {@code FAIL}（例如 "No such file or directory"）
     */
    public static FileStat stat(AdbClient client, String path, int timeoutMs) throws IOException {
        checkPath(path);
        AdbStream s = client.openStream("sync:", timeoutMs);
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            writeMsg(s, ID_STAT, path.getBytes(StandardCharsets.UTF_8));
            byte[] hdr = new byte[16];
            AdbStreamIo.readFully(s, hdr, 0, 16, deadline, "sync STAT");
            if (isId(hdr, 0, ID_FAIL)) {
                throw new IOException("sync STAT 失败 path=" + path + " " + failMessage(s, le(hdr, 8), deadline));
            }
            if (!isId(hdr, 0, ID_STAT)) {
                throw new IOException("sync STAT 应答不是 STAT: " + new String(hdr, 0, 4, StandardCharsets.UTF_8));
            }
            FileStat st = new FileStat(le(hdr, 4), le(hdr, 8) & 0xffffffffL, le(hdr, 12) & 0xffffffffL);
            Log.i(TAG, "adb sync: stat ok=1 path=" + path + " mode=0o" + Integer.toOctalString(st.mode)
                    + " size=" + st.size);
            return st;
        } finally {
            s.close();
        }
    }

    /**
     * {@code SEND <path>} + 若干 {@code DATA} + {@code DONE}。
     *
     * @param mtimeSeconds 远端文件的修改时间（秒）；0 表示用当前时间
     * @return 远端记录的大小（字节）
     */
    public static long send(AdbClient client, String path, byte[] data, long mtimeSeconds, int timeoutMs)
            throws IOException {
        checkPath(path);
        AdbStream s = client.openStream("sync:", timeoutMs);
        long deadline = System.currentTimeMillis() + timeoutMs;
        long t0 = System.currentTimeMillis();
        try {
            // SEND 的载荷不是裸路径，而是 "<path>,<mode>"（十进制 mode）：
            // Android 11+ 的 adbd 会把 ID_SEND 当成 ID_SEND_V1 解析，只给路径会直接回
            // "missing , in ID_SEND_V1"。mode 取 0644：远端 shell 的 app_process 要能读这份 dex。
            String spec = path + "," + SEND_MODE;
            writeMsg(s, ID_SEND, spec.getBytes(StandardCharsets.UTF_8));
            // 分步日志（定位「sync 拿不到 A_OKAY」卡在哪一条消息上）：只打 4 行，成本可忽略
            Log.i(TAG, "adb sync: send step=sent_SEND path=" + path
                    + " spec_bytes=" + spec.getBytes(StandardCharsets.UTF_8).length
                    + " peers_maxdata=" + client.peerMaxData());
            // 现代 adbd 的 v1 SEND **不**回"已受理"：只在 DONE 之后回一条 OKAY/FAIL。
            // （实测 API 36：SEND 后无应答，每块 DATA 后也无应答，DONE 后才出 OKAY；
            //   去掉逗号的 SEND 则立刻回 FAIL "missing , in ID_SEND_V1"。）
            // 老 adbd 会每块回 OKAY，这里一律不读中间应答：真正的判据是 DONE 那条应答
            // 加 RemoteDeployer.pushDex 里的 STAT 对账。
            int off = 0;
            int blocks = 0;
            while (off < data.length) {
                int n = Math.min(DATA_CHUNK, data.length - off);
                writeMsg(s, ID_DATA, data, off, n);
                off += n;
                blocks++;
                if (blocks == 1) {
                    Log.i(TAG, "adb sync: send step=sent_DATA1 bytes=" + n
                            + " offset=" + off + "/" + data.length + " blocks=" + blocks);
                }
            }
            byte[] done = new byte[4];
            putLe(done, 0, mtimeSeconds > 0 ? mtimeSeconds : System.currentTimeMillis() / 1000);
            Log.i(TAG, "adb sync: send step=sent_DATA_done blocks=" + blocks
                    + " bytes=" + off + "/" + data.length);
            writeMsg(s, ID_DONE, done);
            Log.i(TAG, "adb sync: send step=sent_DONE waiting_okay=1");
            expectOkay(s, deadline, "sync DONE " + path);
            Log.i(TAG, "adb sync: send step=got_DONE_okay");
            Log.i(TAG, "adb sync: send ok=1 path=" + path + " bytes=" + data.length
                    + " blocks=" + blocks + " chunk=" + DATA_CHUNK
                    + " cost_ms=" + (System.currentTimeMillis() - t0));
            return data.length;
        } finally {
            s.close();
        }
    }

    /**
     * {@code RECV <path>}：把远端文件读回来（用来逐字节核对刚推上去的 dex 没被截断）。
     *
     * @param maxBytes 读回上限（防御：远端给出离谱的 DATA 长度会直接吃掉堆）
     */
    public static byte[] recv(AdbClient client, String path, int maxBytes, int timeoutMs) throws IOException {
        checkPath(path);
        AdbStream s = client.openStream("sync:", timeoutMs);
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            writeMsg(s, ID_RECV, path.getBytes(StandardCharsets.UTF_8));
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            while (true) {
                int id = AdbStreamIo.readIntLe(s, deadline, "sync RECV");
                int size = AdbStreamIo.readIntLe(s, deadline, "sync RECV");
                if (id == idInt(ID_DATA)) {
                    if (bos.size() + size > maxBytes) {
                        throw new IOException("sync RECV 超过上限 path=" + path
                                + " size=" + (bos.size() + size) + " max=" + maxBytes);
                    }
                    byte[] chunk = AdbStreamIo.readBytes(s, size, deadline, "sync RECV data", maxBytes);
                    bos.write(chunk);
                } else if (id == idInt(ID_DONE)) {
                    break;
                } else if (id == idInt(ID_FAIL)) {
                    throw new IOException("sync RECV 失败 path=" + path + " " + failMessage(s, size, deadline));
                } else {
                    throw new IOException("sync RECV 未知应答 id=0x" + Integer.toHexString(id) + " size=" + size);
                }
            }
            byte[] all = bos.toByteArray();
            Log.i(TAG, "adb sync: recv ok=1 path=" + path + " bytes=" + all.length);
            return all;
        } finally {
            s.close();
        }
    }

    // ------------------------------------------------------------------ 内部

    private static void checkPath(String path) throws IOException {
        if (path == null || path.isEmpty()) throw new IOException("sync 路径为空");
        byte[] b = path.getBytes(StandardCharsets.UTF_8);
        if (b.length > PATH_MAX) throw new IOException("sync 路径过长 len=" + b.length + " max=" + PATH_MAX);
    }

    /** 写一条 8 字节头 + 载荷（载荷可为空）。 */
    private static void writeMsg(AdbStream s, byte[] id, byte[] payload) throws IOException {
        writeMsg(s, id, payload, 0, payload.length);
    }

    private static void writeMsg(AdbStream s, byte[] id, byte[] payload, int off, int len) throws IOException {
        // ★ 头 + 载荷必须**一次**写出去（= 落在同一个 A_WRTE 里），这是 2026-11-29 真机定死的一条。
        //
        // 为什么（Xiaomi 15 Pro USB，19:57 复现）：adb 的 adbd 是 **delayed ack** ——
        // 只有当流的使用者（这里是 adbd 的 file_sync_service）把这条消息的字节读完之后，
        // adbd 才回 A_OKAY。而我们的写方向是「写一条 A_WRTE → 等 A_OKAY → 再写下一条」。
        // 一旦把「8 字节头」和「载荷」拆成两个 A_WRTE：服务读完头就要读载荷，而载荷在下一个
        // A_WRTE 里；我们在等头的 ack，adbd 在等载荷 —— 双方互等，永久卡死。
        //
        // 实测症状正是这样：SEND(38B)、4 块 DATA(124392B) 都正常写完，
        // 最后一条 DONE（头 8B + 载荷 4B，拆成了两个 A_WRTE）再也没拿到 A_OKAY，
        // 连接就永久停在"连接中"（旧代码在那里无限等待，见 AdbStream.write 的超时注释）。
        // shell: 不受影响，因为它只有一条消息、一次写完 —— 这也是"只有 sync 卡"的原因。
        byte[] buf = new byte[8 + len];
        System.arraycopy(id, 0, buf, 0, 4);
        putLe(buf, 4, len);
        if (len > 0) System.arraycopy(payload, off, buf, 8, len);
        s.getOutputStream().write(buf);
        // AdbStream 内部按 maxdata 分包并等 A_OKAY，没有本地缓冲要刷
    }

    private static void expectOkay(AdbStream s, long deadlineMs, String what) throws IOException {
        int id = AdbStreamIo.readIntLe(s, deadlineMs, what);
        if (id == idInt(ID_OKAY)) return;
        int size = AdbStreamIo.readIntLe(s, deadlineMs, what + " (fail-size)");
        if (id == idInt(ID_FAIL)) {
            throw new IOException(what + " 失败: " + failMessage(s, size, deadlineMs));
        }
        throw new IOException(what + " 未知应答 id=0x" + Integer.toHexString(id) + " size=" + size);
    }

    private static String failMessage(AdbStream s, int size, long deadlineMs) throws IOException {
        if (size <= 0 || size > 4096) return "(无消息 size=" + size + ")";
        byte[] msg = AdbStreamIo.readBytes(s, size, deadlineMs, "sync FAIL 消息", 4096);
        return new String(msg, StandardCharsets.UTF_8).trim();
    }

    private static boolean isId(byte[] b, int off, byte[] id) {
        for (int i = 0; i < 4; i++) {
            if (b[off + i] != id[i]) return false;
        }
        return true;
    }

    private static int le(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    /** 把 4 字节消息 id 读成小端整数（{@code DATA} 之类定长 id 的比较用）。 */
    private static int idInt(byte[] id) {
        return le(id, 0);
    }

    private static void putLe(byte[] b, int off, long v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >> 8) & 0xff);
        b[off + 2] = (byte) ((v >> 16) & 0xff);
        b[off + 3] = (byte) ((v >> 24) & 0xff);
    }
}
