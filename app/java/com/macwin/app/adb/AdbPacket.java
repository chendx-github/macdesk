package com.macwin.app.adb;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * adb 二进制包（24 字节包头 + 载荷）的编解码。
 *
 * <p>字节布局全部来自 R0 实测（`.pi/specs/macdesk-remote-devices/evidence/r0-adb-client-feasibility.md` §1.1），
 * 不要按旧文档改：
 * <pre>
 *   off  0  u32 command      4 个 ASCII 字符按小端读成 u32（"CNXN" = 0x4e584e43）
 *   off  4  u32 arg0         语义随 command
 *   off  8  u32 arg1         语义随 command
 *   off 12  u32 data_length  载荷长度（不含包头）
 *   off 16  u32 data_crc32   A_VERSION(0x01000001) 之后收发双方一律填 0
 *   off 20  u32 magic        = command ^ 0xffffffff，必须逐包校验
 * </pre>
 *
 * <p><b>为什么校验 magic 而不是 crc</b>：实测 adbd 在 A_CNXN/A_WRTE 里发来的 crc 恒为 0（R0 §1.5），
 * 拿它做校验会让真机全部收错；只有 magic 是可用的完整性判据，magic 不对说明字节流已经错位，
 * 这时继续解析只会把后面的包全读成垃圾。
 */
public final class AdbPacket {

    /** 协议版本：>= 它之后 crc 字段一律填 0。实测 adb 34 与本机 adbd 都用这个值。 */
    public static final int A_VERSION = 0x01000001;

    public static final int A_CNXN = 0x4e584e43; // "CNXN"
    public static final int A_AUTH = 0x48545541; // "AUTH"
    public static final int A_OPEN = 0x4e45504f; // "OPEN"
    public static final int A_OKAY = 0x59414b4f; // "OKAY"
    public static final int A_WRTE = 0x45545257; // "WRTE"
    public static final int A_CLSE = 0x45534c43; // "CLSE"
    public static final int A_STLS = 0x534c5453; // "STLS"

    /** A_AUTH.arg0：adbd 发来的 20B SHA-1 挑战。 */
    public static final int AUTH_TOKEN = 1;
    /** A_AUTH.arg0：本端回的 256B RSA 签名。 */
    public static final int AUTH_SIGNATURE = 2;
    /** A_AUTH.arg0：公钥交换（两个方向都用它）。 */
    public static final int AUTH_RSAPUBLICKEY = 3;

    public static final int HEADER_SIZE = 24;

    /**
     * 收包载荷上限。这不是协议语义（真实上限由 A_CNXN.arg1 协商），
     * 而是"流错位防护"：magic 恰好蒙对时，一个巨大的 length 会立刻吞掉几百 MB 堆。
     */
    public static final int MAX_PAYLOAD = 4 * 1024 * 1024;

    public final int command;
    public final int arg0;
    public final int arg1;
    public final int dataLength;
    public final int magic;

    /** 载荷。包头与载荷是分两次从 socket 读的（见 {@link AdbConnection}），所以这里可变。 */
    private byte[] payload;

    private AdbPacket(int command, int arg0, int arg1, int dataLength, int magic) {
        this.command = command;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.dataLength = dataLength;
        this.magic = magic;
    }

    public byte[] payload() {
        return payload;
    }

    public String payloadText() {
        if (payload == null || payload.length == 0) return "";
        int n = payload.length;
        while (n > 0 && payload[n - 1] == 0) n--; // adb 服务串/ banner 以 NUL 结尾
        return new String(payload, 0, n, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 只解 24 字节包头并校验 magic；载荷由调用方按 {@link #dataLength} 读完再 {@link #attachPayload}。 */
    public static AdbPacket decodeHeader(byte[] header) throws java.io.IOException {
        if (header == null || header.length < HEADER_SIZE) {
            throw new java.io.IOException("包头不足 " + HEADER_SIZE + "B: " + (header == null ? -1 : header.length));
        }
        ByteBuffer b = ByteBuffer.wrap(header, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        int command = b.getInt();
        int arg0 = b.getInt();
        int arg1 = b.getInt();
        int len = b.getInt();
        b.getInt(); // data_crc32：>= A_VERSION 一律 0，不校验
        int magic = b.getInt();

        if (magic != (command ^ 0xffffffff)) {
            throw new java.io.IOException("magic 校验失败: cmd=" + commandName(command)
                    + " magic=0x" + Integer.toHexString(magic)
                    + " expect=0x" + Integer.toHexString(command ^ 0xffffffff));
        }
        if (len < 0 || len > MAX_PAYLOAD) {
            throw new java.io.IOException("载荷长度不合理: cmd=" + commandName(command) + " len=" + len);
        }
        return new AdbPacket(command, arg0, arg1, len, magic);
    }

    void attachPayload(byte[] data) throws java.io.IOException {
        if (data == null || data.length != dataLength) {
            throw new java.io.IOException("载荷长度不符: expect=" + dataLength
                    + " actual=" + (data == null ? -1 : data.length));
        }
        this.payload = data;
    }

    public static byte[] encode(int command, int arg0, int arg1) {
        return encode(command, arg0, arg1, null);
    }

    public static byte[] encode(int command, int arg0, int arg1, byte[] data) {
        int len = data == null ? 0 : data.length;
        byte[] out = new byte[HEADER_SIZE + len];
        ByteBuffer b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(command);
        b.putInt(arg0);
        b.putInt(arg1);
        b.putInt(len);
        b.putInt(0); // crc 恒 0
        b.putInt(command ^ 0xffffffff);
        if (len > 0) b.put(data);
        return out;
    }

    public static String commandName(int command) {
        switch (command) {
            case A_CNXN: return "CNXN";
            case A_AUTH: return "AUTH";
            case A_OPEN: return "OPEN";
            case A_OKAY: return "OKAY";
            case A_WRTE: return "WRTE";
            case A_CLSE: return "CLSE";
            case A_STLS: return "STLS";
            default: {
                // 命令字是 4 个 ASCII 字符按小端读成 u32，未知命令也按同规则还原，便于查
                char[] c = new char[4];
                for (int i = 0; i < 4; i++) {
                    int v = (command >>> (i * 8)) & 0xff;
                    c[i] = (v >= 32 && v < 127) ? (char) v : '?';
                }
                return new String(c) + "(0x" + Integer.toHexString(command) + ")";
            }
        }
    }

    @Override
    public String toString() {
        return commandName(command) + " a0=" + arg0 + " a1=" + arg1 + " len=" + dataLength;
    }
}
