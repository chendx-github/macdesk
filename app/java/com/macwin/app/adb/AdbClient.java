package com.macwin.app.adb;

import android.content.Context;
import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 宿主进程内的 adb 客户端门面：{@code connect()} 一条到设备 adbd 的连接，在上面开流、跑 shell。
 *
 * <p><b>连的是 adbd，不是 adb server</b>（R0 §5.2 纠偏）：所以只认
 * {@code shell:}/{@code exec:}/{@code tcp:}/{@code localabstract:} 这类**设备侧**服务；
 * {@code host:connect:} / {@code host:transport:} / {@code host:forward:} 是 adb server 的服务，
 * 发给 adbd 只会得到 A_CLSE，这里在开流前就挡掉并给出明确原因。
 *
 * <p>用法（远端 transport 的地基，R1 设计 §4.2）：
 * <pre>
 *   AdbClient c = AdbClient.connect(ctx, ip, 5555, 3000);
 *   String model = c.shell("getprop ro.product.model", 5000);
 *   AdbStream s = c.openStream("tcp:27901");   // 目标设备上的端口 = 一条裸双向流
 *   ...
 *   c.close();
 * </pre>
 *
 * <p>本类不做线程调度：所有方法都是阻塞 IO，调用方自己放到后台线程。
 *
 * <p><b>USB 目标为什么要"共享连接"</b>（{@link #openShared}）：adbd 的 USB gadget 只有
 * <b>一对</b> bulk IN/OUT 端点，两条 {@link AdbConnection} 各拉一条会互相偷包（字节流错位，
 * 症状与"设备没反应"一模一样）。而一台 USB 设备需要两条 adb 通道（admin 的短命令 +
 * {@code RemoteSession} 的控制面/视频/输入），所以在 USB 上**一条 AdbConnection 上多开流**是唯一
 * 正确形态 —— 这本来就是 adb 协议的形态（流按 local-id 复用）。
 */
public final class AdbClient implements Closeable {

    private static final String TAG = "MacDesk";

    /** 开流（A_OPEN→A_OKAY）的默认超时。 */
    public static final int OPEN_TIMEOUT_MS = 10000;

    /** shell 收集输出的默认上限，防呆（cat 大文件时不要吃满堆）。 */
    public static final int SHELL_MAX_BYTES = 256 * 1024;

    /** 密钥文件名，落在 {@code getFilesDir()}（私有目录，天然 0600）。 */
    private static final String KEY_FILE = "adbkey";

    private final AdbConnection conn;
    /** 非 null = 本对象是共享连接上的一个引用（见 {@link #openShared}）；close() 只减引用。 */
    private final Shared shared;
    /**
     * 本门面是否已经退过引用。
     *
     * <p>为什么必须记住：{@code close()} 会被写进 {@code finally}（DeviceLink 的断开/heal 路径
     * 可能在异常里二次调用）。没有这道闸，引用计数会变成负数 —— 表现是"另一个门面还在用，
     * 连接却被关掉了"，而日志里只看到 refs=-1。
     */
    private boolean sharedReleased;

    /** 共享连接登记表（key = {@link #shareKey}）；字段只在 {@code synchronized (SHARED)} 里改。 */
    private static final Map<String, Shared> SHARED = new HashMap<>();

    private AdbClient(AdbConnection conn) {
        this.conn = conn;
        this.shared = null;
    }

    private AdbClient(Shared s) {
        this.conn = s.conn;
        this.shared = s;
    }

    // ------------------------------------------------------------------ 共享连接（USB）

    /** 一条被共享的 AdbConnection + 引用计数。字段只在 {@code synchronized (SHARED)} 里改。 */
    private static final class Shared {
        final AdbConnection conn;
        final String key;
        final String desc;
        int refs;

        Shared(AdbConnection conn, String key, String desc) {
            this.conn = conn;
            this.key = key;
            this.desc = desc;
        }
    }

    /**
     * 共享连接的 key：USB 用 {@code usb:<vid>:<pid>:<serial>}（没有端口概念，port=0），
     * TCP 才是 {@code host:port}。
     *
     * <p><b>登记方与消费方必须算出一模一样的串</b>：{@code RemoteSession.bind()} 内部那句
     * {@code AdbClient.connect(host, adbPort)} 会用它查表，差一个字符就会去新建第二条连接
     * （USB 上等于两个 AdbConnection 抢同一对端点 → 偷包）。所以两边都只调本方法。
     */
    public static String shareKey(String host, int port) {
        return port <= 0 ? host : host + ":" + port;
    }

    /**
     * 用**已经打开的**传输建连，并登记为 {@code shareKey(host, port)} 上的共享连接。
     *
     * <p>返回的门面已经占了 1 个引用；之后 {@link #connect} 命中同一 key 时只会再 +1，
     * 不会新建连接。同一物理设备重复调用本方法（比如断了重连）会复用仍然活着的旧连接，
     * 刚打开的新传输直接关掉（{@code reason=reuse}）。
     */
    public static AdbClient openShared(Context ctx, AdbTransport transport, String host, int port,
                                       int timeoutMs) throws IOException {
        if (transport == null) throw new IOException("transport 为空");
        String key = shareKey(host, port);
        synchronized (SHARED) {
            Shared old = SHARED.get(key);
            if (old != null) {
                if (old.conn.isOpen()) {
                    // 复用而不是新建：USB 上第二条连接会抢同一对 bulk 端点
                    old.refs++;
                    Log.i(TAG, "adb: share reuse key=" + key + " refs=" + old.refs
                            + " desc=" + old.desc);
                    try {
                        transport.close();
                    } catch (Throwable ignore) {
                    }
                    return new AdbClient(old);
                }
                SHARED.remove(key);
                Log.i(TAG, "adb: share key=" + key + " 旧连接已关闭，丢弃 refs=" + old.refs);
            }
        }
        AdbConnection conn = AdbConnection.open(transport, host, port, timeoutMs, loadKey(ctx));
        Shared s = new Shared(conn, key, transport.describe());
        s.refs = 1;
        synchronized (SHARED) {
            SHARED.put(key, s);
        }
        Log.i(TAG, "adb: share open key=" + key + " refs=1 desc=" + s.desc
                + " version=0x" + Integer.toHexString(conn.version())
                + " peer_maxdata=" + conn.peerMaxData());
        return new AdbClient(s);
    }

    /**
     * 强制注销一条共享连接：登记表里立刻消失（之后 {@link #connect} 不再命中它），
     * 底层连接**立即关闭**，所有基于它的门面从这一刻起都表现为"流已关闭"。
     *
     * <p>为什么要"立即关"而不是等引用计数归零：拔出/断开的场景下留着连接只会得到
     * "看起来还活着、但永远读不到数据"的门面，上层 heal 与看门狗就永远不触发（黑洞）。
     */
    public static void unshare(String key) {
        Shared s;
        synchronized (SHARED) {
            s = SHARED.remove(key);
        }
        if (s == null) {
            Log.i(TAG, "adb: share unshare key=" + key + " known=0");
            return;
        }
        int refs;
        synchronized (SHARED) {
            refs = s.refs;
        }
        Log.i(TAG, "adb: share unshare key=" + key + " refs=" + refs + "（强制注销并关闭连接）");
        s.conn.close();
        Log.i(TAG, "adb: share release key=" + key + " refs=0 closed=1");
    }

    /** 登记表里这条 key 是否还挂着一条活着的共享连接（USB 开窗前必须查，见 DeviceLink.session）。 */
    public static boolean hasShared(String host, int port) {
        String key = shareKey(host, port);
        synchronized (SHARED) {
            Shared s = SHARED.get(key);
            return s != null && s.conn.isOpen();
        }
    }

    /** 调试口径：当前登记表快照（{@code eof=1} 说明连接已死但还挂着的门面没关干净）。 */
    public static List<String> dumpShared() {
        List<String> out = new ArrayList<>();
        synchronized (SHARED) {
            for (Shared s : SHARED.values()) {
                out.add("key=" + s.key + " refs=" + s.refs
                        + " eof=" + (s.conn.isOpen() ? 0 : 1) + " desc=" + s.desc);
            }
        }
        return out;
    }

    /**
     * 建连并完成握手。密钥首次使用时生成到 {@code getFilesDir()/adbkey}，之后复用。
     *
     * @param timeoutMs 连接 + 握手超时
     */
    public static AdbClient connect(Context ctx, String host, int port, int timeoutMs) throws IOException {
        if (host == null || host.isEmpty()) throw new IOException("host 为空");
        String key = shareKey(host, port);
        // 必须**先查登记表再校验端口**：USB 的 port 恒为 0（没有端口概念），
        // 先校验端口会让 USB 的每一次 connect 都抛"port 不合法"，等于永远命中不了共享连接
        // → 上层会去新建第二条连接（USB 上就是两个 AdbConnection 抢同一对 bulk 端点）。
        synchronized (SHARED) {
            Shared s = SHARED.get(key);
            if (s != null) {
                if (s.conn.isOpen()) {
                    // USB 目标：admin 与 RemoteSession 必须落在同一条 bulk 连接上（见类注释）
                    s.refs++;
                    Log.i(TAG, "adb: client share hit key=" + key + " refs=" + s.refs
                            + " desc=" + s.desc);
                    return new AdbClient(s);
                }
                SHARED.remove(key);
                // USB 路径：登记过就说明这条物理链路上次是活的，现在死了（多半是拔出/掉电）。
                // 直接给出可读原因，而不是退化成"usb:xxx 这个主机名解析不了"（那种日志会误导排查）。
                Log.w(TAG, "adb: client share key=" + key + " 连接已关闭（USB 可能已拔出）");
                throw new IOException("共享连接已断开（USB 设备可能已拔出）：key=" + key);
            }
        }
        if (port <= 0 || port > 65535) {
            // ★ USB 的 port 恒为 0，唯一合法的建连方式是 openShared（自带 transport）。
            //   登记表里没有这条 key = 共享连接已经被所有门面退完引用并关闭了。
            //   旧文案是 "port 不合法: 0"，用户看到的是 "0:不合法"，完全猜不到下一步该干什么。
            if (host != null && host.startsWith("usb:")) {
                throw new IOException("USB 共享连接已释放（需重连设备后再开窗口）：key=" + key);
            }
            throw new IOException("port 不合法: " + port);
        }
        AdbConnection conn = AdbConnection.open(host, port, timeoutMs, loadKey(ctx));
        AdbClient c = new AdbClient(conn);
        Log.i(TAG, "adb: client ready host=" + host + " port=" + port
                + " version=0x" + Integer.toHexString(conn.version())
                + " maxdata=" + conn.maxData() + " peer_maxdata=" + conn.peerMaxData());
        return c;
    }

    /**
     * 认证密钥（首次使用时生成到 {@code getFilesDir()/adbkey}，之后复用）。
     *
     * <p>密钥不可用仍然可以连"不需要认证的 adbd"（模拟器 {@code ro.adb.secure=0}），
     * 真机要认证时会在握手阶段给出明确失败，而不是连都连不上。
     */
    private static AdbConnection.AdbKey loadKey(Context ctx) {
        File keyFile = ctx == null ? null : new File(ctx.getFilesDir(), KEY_FILE);
        try {
            return AdbConnection.AdbKey.load(keyFile);
        } catch (IOException e) {
            Log.w(TAG, "adb: key 不可用，按无密钥连接 path="
                    + (keyFile == null ? "-" : keyFile.getAbsolutePath()), e);
            return null;
        }
    }

    public AdbStream openStream(String service) throws IOException {
        return openStream(service, OPEN_TIMEOUT_MS);
    }

    /**
     * 开一条设备侧服务流。
     *
     * @param service 形如 {@code shell:<cmd>}、{@code exec:<cmd>}、{@code tcp:<port>}、
     *                {@code localabstract:<name>}
     */
    public AdbStream openStream(String service, int timeoutMs) throws IOException {
        String kind = serviceKind(service);
        if (kind == null) {
            // 这条错误信息是本类存在的意义之一：host:* 发到 adbd 只会被 A_CLSE 拒绝，
            // 不给提示的话排查起来会以为是协议实现错了
            Log.w(TAG, "adb: open rejected service=" + service + " reason=不是设备侧服务");
            throw new IOException("不是设备侧 adb 服务: " + service
                    + "（host:* 属于 adb server，直连 adbd 只能用 shell:/exec:/tcp:/localabstract:）");
        }
        Log.i(TAG, "adb: open request kind=" + kind + " service=" + service + " timeout_ms=" + timeoutMs);
        return conn.open(service, timeoutMs);
    }

    /** 便捷方法：{@code shell:<cmd>}，读到 EOF 或超时，返回 UTF-8 文本（stdout+stderr 混流）。 */
    public String shell(String cmd, int timeoutMs) throws IOException {
        if (cmd == null || cmd.isEmpty()) throw new IOException("cmd 为空");
        AdbStream s = openStream("shell:" + cmd, timeoutMs);
        try {
            return s.readAllText(timeoutMs, SHELL_MAX_BYTES);
        } finally {
            s.close();
        }
    }

    public int version() {
        return conn.version();
    }

    public int maxData() {
        return conn.maxData();
    }

    public int peerMaxData() {
        return conn.peerMaxData();
    }

    public String banner() {
        return conn.banner();
    }

    public String host() {
        return conn.host();
    }

    public int port() {
        return conn.port();
    }

    public boolean isOpen() {
        return conn.isOpen();
    }

    /** 关掉**本门面**：独占连接直接关；共享连接只减引用，最后一个关掉才关底层传输。 */
    @Override
    public void close() {
        if (shared == null) {
            conn.close();
            return;
        }
        synchronized (SHARED) {
            if (sharedReleased) {
                Log.i(TAG, "adb: share release key=" + shared.key + " skip=1 reason=本门面已退过引用");
                return;
            }
            sharedReleased = true;
            shared.refs--;
            Log.i(TAG, "adb: share release key=" + shared.key + " refs=" + shared.refs);
            if (shared.refs > 0) return;
            SHARED.remove(shared.key);
        }
        // 出锁再关：conn.close() 会回调各条流的 onConnectionClosed，不能让它们摸登记表
        shared.conn.close();
        Log.i(TAG, "adb: share release key=" + shared.key + " refs=0 closed=1");
    }

    /**
     * 识别服务串种类。
     *
     * @return 种类名；{@code null} = 不是发给 adbd 的服务（含 host:*，见类注释）
     */
    static String serviceKind(String service) {
        if (service == null || service.isEmpty()) return null;
        if (service.startsWith("shell:") || service.startsWith("shell,")) return "shell";
        if (service.startsWith("exec:")) return "exec";
        if (service.startsWith("tcp:")) return "tcp";
        // sync：adbd 的设备侧服务（SEND/RECV/STAT），远端 server 的 dex 靠它推送（不属于 host:*）
        if (service.startsWith("sync:")) return "sync";
        if (service.startsWith("localabstract:") || service.startsWith("localreserved:")
                || service.startsWith("localfilesystem:")) return "local";
        if (service.startsWith("jdwp:")) return "jdwp";
        return null;
    }
}
