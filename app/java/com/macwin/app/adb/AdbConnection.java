package com.macwin.app.adb;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.crypto.Cipher;

/**
 * 一台设备的 adb 连接。
 *
 * <p><b>协议层已换成 cgutman/AdbLib</b>（BSD-3，见 {@code com.macwin.app.adblib}：AdbProtocol /
 * AdbMessage / AdbConnection / AdbStream / AdbCrypto，1356 行、零第三方依赖，另有一个 ★1005 的
 * 真机项目 ADB-OTG 用它跑 Android USB-OTG）。本类现在只剩三件事：
 * <ol>
 *   <li>把字节管 {@link AdbTransport} 适配成 AdbLib 的 {@code AdbChannel}（{@link AdbLibChannel}）；</li>
 *   <li>把本仓自己的密钥文件（{@code <filesDir>/adbkey}：magic + base64(X509) + base64(PKCS8)）
 *       交给 AdbLib 的 {@code AdbCrypto}；</li>
 *   <li>保持本仓原有的公开 API（{@link #open} / {@link #open(String, int)} / version / maxData /
 *       peerMaxData / banner / isOpen / close），让 AdbClient、AdbSync、RemoteDeployer、
 *       AdbStreamIo 一行都不用改。</li>
 * </ol>
 *
 * <p><b>为什么换（2026-11-29）</b>：自研的帧/认证/流复用约 2000 行，边界很多（maxdata 协商、
 * A_OKAY 门控、流 id 复用、CLSE 回声、签名模式）；换成成熟实现能少维护一大块。
 * <b>没换的部分</b>：USB 字节层（{@link AdbUsb} / {@link BulkAdbTransport}）仍是自研 —— 分步探针
 * 已证明那一层清白（open/claim/release/close 都不会让设备重枚举，只有写 CNXN 才会，
 * 且那是"对端 adbd 不在读"的表现，见 .pi/specs/macdesk-usb-reenum/findings-2026-11-29.md）。
 */
public final class AdbConnection implements Closeable {

    private static final String TAG = "MacDesk";

    /** 本仓历史上用 1MB 作为本地 maxdata；AdbLib 的 CNXN 用 256KB，这里只作为对外报告值。 */
    public static final int MAX_DATA = 1024 * 1024;

    /** 握手成功后把传输的空闲读超时切到这个值（与旧实现一致：空闲 ≠ 拔出）。 */
    private static final int IDLE_READ_TIMEOUT_MS = 15_000;

    private final AdbTransport transport;
    private final String host;
    private final int port;

    private com.macwin.app.adblib.AdbConnection lib;
    private volatile boolean closed;
    private int peerMaxData;
    private boolean authUsed;

    private AdbConnection(AdbTransport transport, String host, int port) {
        this.transport = transport;
        this.host = host == null ? "?" : host;
        this.port = port;
    }

    /**
     * 建 TCP 连接并完成握手（A_CNXN / 必要时 A_AUTH）。
     *
     * @param timeoutMs 连接超时与握手等待上限
     * @param key       认证用密钥（{@code null} 表示不需要认证）
     */
    public static AdbConnection open(String host, int port, int timeoutMs, AdbKey key) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
        } catch (IOException e) {
            closeQuietly(s);
            Log.w(TAG, "adb: connect ok=0 host=" + host + " port=" + port
                    + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
            throw e;
        }
        Log.i(TAG, "adb: connect ok=1 host=" + host + " port=" + port);
        AdbTransport transport;
        try {
            transport = new AdbTransport.SocketTransport(s, host + ":" + port);
        } catch (IOException e) {
            closeQuietly(s);
            throw e;
        }
        return open(transport, host, port, timeoutMs, key);
    }

    /**
     * 用任意传输建连（USB-OTG 走这里）。
     *
     * @param host      日志里显示的对端标识（USB 传 transport 的 label）
     * @param port      日志里显示的对端端口（USB 无此概念，传 0）
     * @param timeoutMs 握手等待上限（超时报 "等包头首字节超时"，DeviceRegistry 的静默熔断靠它识别）
     */
    public static AdbConnection open(AdbTransport transport, String host, int port,
                                     int timeoutMs, AdbKey key) throws IOException {
        if (transport == null) throw new IOException("transport 为空");
        AdbConnection c = new AdbConnection(transport, host, port);
        try {
            c.handshake(timeoutMs, key);
            // 握手完成后切到空闲读超时：空闲不是拔出（旧实现同口径）
            try {
                c.setReadTimeout(IDLE_READ_TIMEOUT_MS);
            } catch (Throwable ignore) {
            }
        } catch (IOException e) {
            c.close();
            Log.w(TAG, "adb: handshake ok=0 host=" + host + " port=" + port
                    + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
            throw e;
        }
        return c;
    }

    /**
     * 换读超时。为什么按类型分发而不是放进 {@link AdbTransport} 接口：读超时是"策略"不是传输语义
     * （TCP 是 SO_TIMEOUT，USB 是自己切片的超时），两条实现的含义并不完全等价。
     */
    private void setReadTimeout(int ms) throws IOException {
        if (transport instanceof AdbTransport.SocketTransport) {
            ((AdbTransport.SocketTransport) transport).setReadTimeoutMs(ms);
        } else if (transport instanceof BulkAdbTransport) {
            ((BulkAdbTransport) transport).setReadTimeoutMs(ms);
        }
    }

    private void handshake(int timeoutMs, AdbKey key) throws IOException {
        try {
            com.macwin.app.adblib.AdbCrypto crypto = key == null ? null
                    : com.macwin.app.adblib.AdbCrypto.fromKeyPair(
                            key.pair(), new com.macwin.app.adblib.AndroidBase64());
            if (crypto == null) {
                // AdbLib 没有"无认证"模式：它一定会在需要时抛 AUTH；给一把临时密钥也算合规行为
                crypto = com.macwin.app.adblib.AdbCrypto.generateAdbKeyPair(
                        new com.macwin.app.adblib.AndroidBase64());
            }
            lib = com.macwin.app.adblib.AdbConnection.create(new AdbLibChannel(transport), crypto);
            lib.connect(timeoutMs);
            peerMaxData = lib.getMaxData();
            authUsed = key != null;
            Log.i(TAG, "adb: cnxn ok=1(adblib) host=" + host + " peer_maxdata=" + peerMaxData
                    + " transport=" + transport.describe());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("握手被中断", e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("拿不到 RSA 算法（生成临时密钥失败）: " + e.getMessage(), e);
        }
    }

    /** 打开一条流（控制面每条命令都要有上限，所以这里带超时）。 */
    public AdbStream open(String service, int timeoutMs) throws IOException {
        if (closed || lib == null) throw new IOException("连接已关闭 host=" + host);
        if (!lib.isConnected()) {
            // AdbLib 的读线程退出后 connectAttempted 会被置 false，直接 open() 会抛
            // IllegalStateException("connect() must be called first") —— 对排查毫无帮助。
            // 这里先判一次活，给出可行动的结论（上层据此重连）。
            throw new IOException("连接已断开（adblib 读线程已退出）host=" + host
                    + " service=" + service);
        }
        try {
            com.macwin.app.adblib.AdbStream s = lib.open(service, timeoutMs);
            return new AdbStream(s, service, peerMaxData);
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IOException("service 编码失败: " + service, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等 A_OKAY 被中断 service=" + service, e);
        } catch (RuntimeException re) {
            // AdbLib 在"连接还没握手成功"时会抛 IllegalStateException("connect() must be called first")。
            // 这里把它转成 IOException 并把状态/栈打出来：既让上层按"连接有问题"处理（可重连），
            // 也方便定位是谁在用一个没握手的连接。
            Log.w(TAG, "adb: open 失败 service=" + service
                    + " lib_connected=" + (lib != null && lib.isConnected())
                    + " closed=" + closed + " open=" + isOpen(), re);
            throw new IOException("打开流失败(" + service + "): " + re.getMessage(), re);
        }
    }

    public int version() {
        return 0x01000001;
    }

    public int maxData() {
        return MAX_DATA;
    }

    public int peerMaxData() {
        return peerMaxData;
    }

    /** AdbLib 不暴露对端 banner；保留该访问器只为兼容既有日志调用点。 */
    public String banner() {
        return "adblib";
    }

    public boolean authUsed() {
        return authUsed;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public boolean isOpen() {
        return !closed && lib != null && lib.isConnected();
    }

    @Override
    public void close() {
        closed = true;
        com.macwin.app.adblib.AdbConnection l = lib;
        lib = null;
        if (l != null) {
            try {
                l.close();
            } catch (Throwable t) {
                Log.w(TAG, "adb: close 失败 host=" + host, t);
            }
        }
        try {
            transport.close();
        } catch (Throwable ignore) {
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            if (s != null) s.close();
        } catch (IOException ignore) {
        }
    }

    // ------------------------------------------------------------------ 密钥

    public static final class AdbKey {

        private static final String FILE_MAGIC = "macdesk-adbkey-v1";

        /** adb 的公钥"名字"字段只用于人眼识别，不参与校验。 */
        private static final String KEY_NAME = "macdesk@android";

        /** PKCS#1 v1.5 + SHA-1 的 DigestInfo 前缀：token 本身就是摘要，不能再哈希一次。 */
        private static final byte[] DI_SHA1 = {
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        };

        private static final BigInteger TWO_32 = BigInteger.ONE.shiftLeft(32);
        private static final BigInteger TWO_4096 = BigInteger.ONE.shiftLeft(4096);

        private final KeyPair pair;
        private final byte[] blob;
        private boolean signModeLogged;

        private AdbKey(KeyPair pair) {
            this.pair = pair;
            this.blob = buildPublicKeyBlob((RSAPublicKey) pair.getPublic());
        }

        /** 读已有密钥；不存在或读坏就生成一把新的并落盘。 */
        public static AdbKey load(File file) throws IOException {
            if (file != null && file.isFile()) {
                try {
                    AdbKey k = read(file);
                    Log.i(TAG, "adb: key loaded path=" + file.getAbsolutePath()
                            + " blob=" + k.blob.length + "B");
                    return k;
                } catch (Exception e) {
                    Log.w(TAG, "adb: key 读取失败，重新生成 path=" + file.getAbsolutePath(), e);
                }
            }
            AdbKey k = generate();
            if (file != null) {
                try {
                    write(file, k);
                    Log.i(TAG, "adb: key generated path=" + file.getAbsolutePath()
                            + " blob=" + k.blob.length + "B");
                } catch (IOException e) {
                    // 落盘失败不影响本次连接（内存里还有密钥），只是下次要重新生成
                    Log.w(TAG, "adb: key 落盘失败 path=" + file.getAbsolutePath(), e);
                }
            }
            return k;
        }

        public byte[] publicKeyBlob() {
            return blob.clone();
        }

        /** A_AUTH(RSAPUBLICKEY) 的载荷：{@code base64(blob) + " " + name + "\0"}。 */
        public byte[] publicKeyPayload() {
            String b64 = Base64.encodeToString(blob, Base64.NO_WRAP);
            return (b64 + " " + KEY_NAME + "\0").getBytes(StandardCharsets.UTF_8);
        }

        /**
         * 用 20B token 当 SHA-1 摘要做 PKCS#1 v1.5 签名，输出恒 256B。
         *
         * <p>为什么不用 {@code SHA1withRSA}：那条 API 会对入参**再**做一次 SHA-1，
         * 而 adbd 要的是"token 直接当摘要"，再哈希一次签名必然验不过（R0 §2.1）。
         */
        public byte[] sign(byte[] token) throws GeneralSecurityException {
            if (token == null || token.length != 20) {
                throw new GeneralSecurityException("token 必须是 20B 的 SHA-1 摘要: "
                        + (token == null ? -1 : token.length));
            }
            byte[] input = new byte[DI_SHA1.length + token.length];
            System.arraycopy(DI_SHA1, 0, input, 0, DI_SHA1.length);
            System.arraycopy(token, 0, input, DI_SHA1.length, token.length);
            try {
                Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                c.init(Cipher.ENCRYPT_MODE, pair.getPrivate());
                byte[] sig = c.doFinal(input);
                logSignMode("cipher", sig.length);
                return sig;
            } catch (GeneralSecurityException | RuntimeException e) {
                // 个别 Provider 不允许"私钥做 ENCRYPT_MODE"，用 NONEwithRSA 喂同一段 PKCS#1 输入
                Signature s = Signature.getInstance("NONEwithRSA");
                s.initSign(pair.getPrivate());
                s.update(input);
                byte[] sig = s.sign();
                logSignMode("nonewithrsa", sig.length);
                return sig;
            }
        }

        private void logSignMode(String mode, int bytes) {
            if (signModeLogged) return;
            signModeLogged = true;
            Log.i(TAG, "adb: auth sign mode=" + mode + " bytes=" + bytes);
        }

        // -------------------------------------------------------------- 内部

        private static AdbKey generate() throws IOException {
            try {
                KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                kpg.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4));
                Log.i(TAG, "adb: key generating bits=2048");
                return new AdbKey(kpg.generateKeyPair());
            } catch (GeneralSecurityException e) {
                throw new IOException("生成 RSA 密钥失败: " + e.getMessage(), e);
            }
        }

        private static void write(File file, AdbKey k) throws IOException {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("创建目录失败: " + parent.getAbsolutePath());
            }
            String text = FILE_MAGIC + "\n"
                    + Base64.encodeToString(k.pair.getPublic().getEncoded(), Base64.NO_WRAP) + "\n"
                    + Base64.encodeToString(k.pair.getPrivate().getEncoded(), Base64.NO_WRAP) + "\n";
            FileOutputStream fo = new FileOutputStream(file);
            try {
                fo.write(text.getBytes(StandardCharsets.UTF_8));
                fo.getFD().sync();
            } finally {
                fo.close();
            }
        }

        private static AdbKey read(File file) throws Exception {
            List<String> lines = new ArrayList<>();
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = r.readLine()) != null && lines.size() < 3) lines.add(line.trim());
            } finally {
                r.close();
            }
            if (lines.size() < 3 || !FILE_MAGIC.equals(lines.get(0))) {
                throw new IOException("密钥文件格式不符: " + file.getAbsolutePath());
            }
            KeyFactory kf = KeyFactory.getInstance("RSA");
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(lines.get(1), Base64.DEFAULT)));
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(lines.get(2), Base64.DEFAULT)));
            return new AdbKey(new KeyPair(pub, priv));
        }

        /** 524B = u32 64 | u32 n0inv | n[256] | rr[256] | u32 65537，全部小端。 */
        private static byte[] buildPublicKeyBlob(RSAPublicKey pub) {
            BigInteger n = pub.getModulus();
            int e = pub.getPublicExponent().intValue();
            if (n.bitLength() != 2048) {
                Log.w(TAG, "adb: key 模数不是 2048 位 bits=" + n.bitLength() + "，公钥结构体可能不被接受");
            }
            ByteBuffer b = ByteBuffer.allocate(8 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(64);                       // modulus_size_words = 2048/32
            b.putInt(n0inv(n));
            b.put(toLeFixed(n, 256));
            b.put(toLeFixed(TWO_4096.mod(n), 256)); // rr = 2^4096 mod n
            b.putInt(e);
            return b.array();
        }

        /** n0inv = -(n^-1 mod 2^32) mod 2^32。 */
        private static int n0inv(BigInteger n) {
            return n.mod(TWO_32).modInverse(TWO_32).negate().mod(TWO_32).intValue();
        }

        /** BigInteger 是大端，adb 结构体是小端，长度固定 256B（前导 0 与符号位都要照顾）。 */
        private static byte[] toLeFixed(BigInteger v, int len) {
            byte[] be = v.toByteArray();
            byte[] out = new byte[len];
            int copy = Math.min(be.length, len);
            for (int i = 0; i < copy; i++) {
                out[i] = be[be.length - 1 - i];
            }
            return out;
        }
    
        /** 供 AdbLib 的 AdbCrypto 用：拿回 KeyPair（协议层已交给 AdbLib，签名不再由本类做）。 */
        KeyPair pair() {
            return pair;
        }
}
    @Override
    public String toString() {
        return String.format(Locale.US, "AdbConnection{%s:%d transport=%s peer_maxdata=%d open=%s}",
                host, port, transport.describe(), peerMaxData, isOpen());
    }
}
