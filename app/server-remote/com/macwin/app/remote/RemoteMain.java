package com.macwin.app.remote;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * MacDesk 远端设备侧 server 入口：以 <b>shell(uid 2000)</b>（真机）或 adbd 自身身份（模拟器 userdebug 上是 root）
 * 运行，由宿主 MacDesk 通过 adb 推 dex 并 {@code app_process} 拉起，不需要 root / Shizuku / 安装 APK。
 *
 * <p>本轮（R4 硬化）有<b>控制面 + 视频面</b>：造可信虚拟屏（输出面 = H.264 编码器的输入面）、把 App 拉到那块屏、
 * 注入触摸/按键，并把码流从<b>独立端口</b>（默认 27932）以二进制包发给宿主（见 {@link RemoteVideo}）。
 *
 * <p>P1 又加了一条<b>全局音频面</b>（独立端口 27933，一台设备一路）：{@code AUDIO on|off} 控制采集/编码，
 * 包同样走二进制头（见 {@link RemoteAudio}）。它和视频面完全解耦：音频出问题不得影响画面。
 *
 * <p>连接模型：控制面一条 TCP（只 bind 127.0.0.1，默认 27901），宿主用 adb 的 {@code tcp:27901} 服务
 * 直连成一条裸双向流（R0 §5.2 纠偏：直连 adbd 没有 {@code host:forward:}，也不需要它）。
 * 握手是<b>两行</b>，第二行可缺省：
 * <pre>
 *   C&gt;S  TOKEN &lt;t&gt;                     # 首行，不对就回 ERR token 并断开
 *   S&gt;C  OK ready uid=.. pid=.. port=..
 *   C&gt;S  ROLE ctl|input|vid            # 缺省 / 超时 / 未知 → 一律按 ctl（R3 老客户端原样可用）
 *   S&gt;C  OK role &lt;role&gt;
 * </pre>
 * <ul>
 *   <li>{@code ROLE ctl}：文本行命令，<b>一行一问一答</b>，应答原样回显 {@code seq=<n>}（见 {@link Replies}）。</li>
 *   <li>{@code ROLE input}：同族命令，但<b>流水线</b>（成功不回应答），只回 {@code ERR ... seq=<n>} ——
 *       R5 的 60~120Hz 触摸靠它：一行等一个 A_WRTE+A_OKAY 的模型在真机 WiFi 20~60ms 往返下物理上跑不动。</li>
 *   <li>{@code ROLE vid}：这条流之后<b>全是二进制包</b>，走 {@link RemoteVideo#attach}。</li>
 * </ul>
 *
 * <p><b>二进制流绝对不能用 {@code BufferedReader} 读</b>：{@code readLine()} 会从 socket 预读 8KB 进它的
 * 私有缓冲，ROLE vid 之后紧跟的包头一旦被吃进去就再没有第二个入口能读出来，症状是"从第一帧就丢"。
 * 所以握手行（TOKEN / ROLE）统一用 {@link #readHandshakeLine} 逐字节读、有长度上限，分流之后要么交原始
 * {@code InputStream} 给二进制处理，要么才包 {@code BufferedReader} 做文本行。
 *
 * <p>为什么端口只 bind 127.0.0.1：这条流只可能来自 adbd（本地代理），bind 0.0.0.0 等于把设备端口
 * 暴露给同网段的任何人；token 只是第二道锁，不是唯一防线。
 */
public final class RemoteMain {

    static final String TAG = "MacDeskRemote";

    /**
     * 控制面端口。
     *
     * <p>为什么不是 27901：27901 是 MacDesk 宿主自己 legacy GuestServer（GuestServerProcess.PORT）
     * 的端口。目标设备上也装了 MacDesk 时，它的 GuestServer 正占着 27901，本服务 bind 会失败，
     * 宿主则连到那个 legacy 服务上 → 症状是「等远端 server 就绪超时 + 远端 server 拒绝连接」。
     * 真机 USB(OTG) 拓扑上踩到过，故挪到 27931。
     */
    static final int DEFAULT_PORT = 27931;

    /** 视频面端口（与控制面分开：am start 几百毫秒的往返不能把帧堵在后面）。 */
    static final int DEFAULT_VIDEO_PORT = RemoteVideo.DEFAULT_PORT;

    /**
     * 音频面端口（全局音，一台设备一路）。
     *
     * <p>为什么再单开一条：音频与视频共用队列时，一个大 IDR（60~120KB）就能把音频堵上几十毫秒
     * （听感是“断一下”）；两条独立 A_OPEN 才互不排队，见 {@link RemoteAudio} 的类注释。
     */
    static final int DEFAULT_AUDIO_PORT = RemoteAudio.DEFAULT_PORT;

    /**
     * 握手期读超时：连接建立后 N 秒内必须把 TOKEN（以及可选的 ROLE）行发完。
     *
     * <p>不设这个超时，同机任何有 INTERNET 权限的 App 都能开一堆连接、每条发一个永不换行的超长行，
     * 把线程数与堆无界撑大 —— token 校验发生在读完首行<b>之后</b>，属于未认证 DoS 面。
     */
    static final int HANDSHAKE_TIMEOUT_MS = 5000;

    /** 握手单行上限：正常的 TOKEN/ROLE 行几十字节，超过这个长度的一定不是协议流量。 */
    static final int HANDSHAKE_LINE_MAX = 512;

    /**
     * 授权串：宿主每次部署时随机生成并通过 {@code --token} 传入。
     * 空串直接拒绝启动 —— 没有 token 的"控制端口"等于把设备的建屏/注入能力开放给任何人。
     */
    static String token = "";

    /** winId → 一块虚拟屏。进程退出时虚拟屏随之销毁（VirtualDisplay 跟着 binder 死）。 */
    static final Map<Integer, RemoteScreen> SCREENS = new HashMap<>();

    static Context ctx;

    public static void main(String[] argv) {
        int port = DEFAULT_PORT;
        int vport = DEFAULT_VIDEO_PORT;
        for (int i = 0; i < argv.length - 1; i++) {
            // --sink：宿主显式指定像素通路（codec|imagereader|gl）。
            // 为什么需要它：真机上用 setprop 设 debug.macdesk.remote_sink 可能读不到
            // （app_process + 隐藏 API 反射在部分 ROM 上会被拦），命令行参数最可靠。
            if ("--sink".equals(argv[i])) RemoteSink.forceMode(argv[i + 1]); else if ("--port".equals(argv[i])) port = Integer.parseInt(argv[i + 1]);
            else if ("--vport".equals(argv[i])) vport = Integer.parseInt(argv[i + 1]);
            else if ("--token".equals(argv[i])) token = argv[i + 1];
        }
        if (token.isEmpty()) {
            Log.e(TAG, "拒绝启动 reason=缺少 --token（控制端口必须带授权串）");
            return;
        }
        // app_process 里没有 Activity，但 DisplayManager/InputManager 的回调都往主 Looper 上投递，
        // 不 prepare 的话某些路径会抛 "No Looper"。
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignore) {
        }

        ctx = systemContext();
        if (ctx == null) {
            Log.e(TAG, "拒绝启动 reason=拿不到 system context");
            return;
        }
        Log.i(TAG, "start uid=" + android.os.Process.myUid()
                + " pid=" + android.os.Process.myPid()
                + " port=" + port + " vport=" + vport
                + " aport=" + DEFAULT_AUDIO_PORT + " token=有 ctx=" + ctx.getPackageName());

        // 视频面/音频面先起来：宿主可能在控制面握手后立刻连它们
        RemoteVideo.start(vport);
        RemoteAudio.start(DEFAULT_AUDIO_PORT);

        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8);
            Log.i(TAG, "listen ok=1 addr=127.0.0.1:" + port);
            while (true) {
                final Socket s = server.accept();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(s);
                    }
                }, "conn");
                t.setDaemon(true);
                t.start();
            }
        } catch (Throwable t) {
            Log.e(TAG, "服务异常，退出", t);
        }
    }

    /**
     * 拿到可用的 system Context。
     *
     * <p>为什么不能直接用 {@code ActivityThread.systemMain().getSystemContext()}：{@code createVirtualDisplay}
     * 会校验"调用方包名 ↔ uid"，system context 的包名是 {@code android}，而我们 uid 是 shell(2000)
     * → 被拒。换成 {@code com.android.shell} 的 context 后两边一致（MacDesk 的
     * {@code GuestUserService} 用的是同一族手法）。
     */
    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getDeclaredMethod("systemMain").invoke(null);
            Method getSystemContext = at.getDeclaredMethod("getSystemContext");
            Context system = (Context) getSystemContext.invoke(thread);
            try {
                return system.createPackageContext("com.android.shell",
                        Context.CONTEXT_IGNORE_SECURITY | Context.CONTEXT_INCLUDE_CODE);
            } catch (Throwable t) {
                Log.w(TAG, "shell context 拿不到，退回 system context（建屏可能被包名校验拒绝）", t);
                return system;
            }
        } catch (Throwable t) {
            Log.e(TAG, "systemContext 失败", t);
            return null;
        }
    }

    /** 一条连接：按 TOKEN 行 →（可选）ROLE 行 → 分流成 ctl/input（文本）或 vid（二进制）。 */
    private static void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            // 握手期必须有读超时（见 HANDSHAKE_TIMEOUT_MS 的注释）；分流之后恢复成无限，长连接空闲是常态
            s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            String hello;
            try {
                hello = readHandshakeLine(in, HANDSHAKE_LINE_MAX);
            } catch (IOException e) {
                Log.w(TAG, "握手失败 reason=" + e.getClass().getSimpleName() + " detail=" + oneLine(e.getMessage()));
                writeLine(out, "ERR 握手行不可用 " + oneLine(e.getMessage()));
                return;
            }
            if (hello == null || !hello.startsWith("TOKEN ")) {
                Log.w(TAG, "握手失败 reason=首行不是 TOKEN hello=" + oneLine(hello));
                // 对端还在读的时候只关 socket，宿主只能看到 EOF，分不清"没这服务"还是"被拒"；
                // 明确回一行 ERR token，宿主才能把失败原因打到日志里（验收要求 ERR token 可见）
                writeLine(out, "ERR token 缺少 TOKEN 行");
                return;
            }
            String got = hello.substring("TOKEN ".length()).trim();
            if (!got.equals(token)) {
                Log.w(TAG, "握手失败 reason=token 不匹配 len=" + got.length());
                writeLine(out, "ERR token 不匹配");
                return;
            }
            writeLine(out, "OK ready uid=" + android.os.Process.myUid()
                    + " pid=" + android.os.Process.myPid() + " port=" + s.getLocalPort());

            // 第二行：ROLE（可缺省）。缺省/超时/不认识一律按 ctl —— R3 的宿主在 OK ready 之后
            // 直接发命令，那一行就是第一条命令，不能被误当成 ROLE 吃掉。
            String role = "ctl";
            String firstCmd = null;
            boolean roleExplicit = false;
            try {
                String roleLine = readHandshakeLine(in, HANDSHAKE_LINE_MAX);
                if (roleLine != null) {
                    if (roleLine.startsWith("ROLE ")) {
                        role = roleLine.substring("ROLE ".length()).trim();
                        roleExplicit = true;
                    } else {
                        firstCmd = roleLine;
                    }
                }
            } catch (SocketTimeoutException e) {
                // 老客户端（不带 ROLE）会先静默等第一条命令，超时是正常的
                Log.i(TAG, "role 缺省 reason=等 ROLE 行超时 ms=" + HANDSHAKE_TIMEOUT_MS);
            } catch (IOException e) {
                Log.w(TAG, "role 读取失败 reason=" + e.getClass().getSimpleName() + " → 按 ctl");
            }
            if (!"ctl".equals(role) && !"input".equals(role) && !"vid".equals(role)) {
                Log.w(TAG, "未知 ROLE role=" + oneLine(role) + " → 按 ctl");
                role = "ctl";
            }
            s.setSoTimeout(0);
            Log.i(TAG, "role ok=1 role=" + role + " explicit=" + (roleExplicit ? 1 : 0)
                    + " from=" + s.getRemoteSocketAddress());

            // 只有客户端真的发了 ROLE 行才回 OK role：缺省时多写一行会让 R3 客户端把这条 ack
            // 当成 PING 的应答，之后每条命令都读到上一条的应答（正是本轮的 poisoned 问题）
            if (roleExplicit && "vid".equals(role)) {
                // 二进制流：只回一行确认，之后这条流上不许再有任何按行读（见类注释）
                writeLine(out, "OK role vid binary=1 port=" + s.getLocalPort());
                RemoteVideo.attach(s, in, out);
                return;
            }

            boolean quiet = "input".equals(role);
            Replies reply = new Replies(out, quiet);
            if (roleExplicit) writeLine(out, "OK role " + role);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            if (firstCmd != null && !dispatch(firstCmd, reply)) return;
            String line;
            while ((line = reader.readLine()) != null) {
                if (!dispatch(line, reply)) {
                    // poisoned：这一行的命令可能只执行了一半，继续读后面的行会让"宿主读到的应答"
                    // 与"它发的命令"永久错位（宿主只按位置配对），症状是随机点错位置且没有日志线索。
                    Log.w(TAG, "ctl poisoned=1 role=" + role + " seq=" + reply.seq()
                            + " → 断开这条连接（宿主据此重连）");
                    return;
                }
            }
            Log.i(TAG, "ctl 断开 role=" + role + " screens=" + SCREENS.size()
                    + "（屏保留：CLOSE 语义是挂起，重启由宿主决定）");
        } catch (Throwable t) {
            Log.w(TAG, "连接异常", t);
        } finally {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 处理一行命令。
     *
     * @return false = 会话已 poisoned，调用方必须断开（不许再吃后面的行）
     */
    private static boolean dispatch(String raw, Replies reply) {
        String cmd = raw.trim();
        if (cmd.isEmpty()) return true;
        reply.setSeq(seqOf(cmd));
        String body = stripSeq(cmd);
        try {
            RemoteCtl.handle(body, reply);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "命令失败 cmd=" + oneLine(body), t);
            reply.send("ERR " + t.getClass().getSimpleName() + " " + oneLine(t.getMessage()));
            // input 流是流水线（成功压根不回应答），不存在"应答与本行错位"这回事，
            // 一条坏事件不该带走整条高频流；ctl 流是严格一问一答，只能 poisoned 断开。
            return reply.quiet();
        }
    }

    /** 从命令尾部取宿主给的 {@code seq=<n>}；没有（R3 老宿主）返回 -1。 */
    static int seqOf(String cmd) {
        int i = cmd.lastIndexOf(" seq=");
        if (i < 0) return -1;
        try {
            return Integer.parseInt(cmd.substring(i + " seq=".length()).trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 去掉 {@code seq=<n>} 尾巴，剩下的才是命令本体（见 {@link RemoteCtl.handle}）。 */
    static String stripSeq(String cmd) {
        int i = cmd.lastIndexOf(" seq=");
        return i < 0 ? cmd : cmd.substring(0, i).trim();
    }

    /**
     * 一条控制连接的应答出口。
     *
     * <p>{@code seq} 原样回显：宿主靠它判断"这条应答是不是我要的那条的"，而不是靠位置配对 ——
     * 一旦超时/丢行，位置配对会永久错位且完全无声。
     *
     * <p>{@code quiet}（ROLE input）：成功不回应答，只有 ERR 才回。输入是流水线：每行等一个
     * A_WRTE+A_OKAY 会把 R5 的触摸吞吐压到"往返延迟"上（真机 WiFi 20~60ms/次，60Hz 触摸 16.7ms/次）。
     */
    static final class Replies {
        private final BufferedWriter out;
        private final boolean quiet;
        private int seq = -1;

        Replies(OutputStream out, boolean quiet) {
            this.out = new BufferedWriter(
                    new OutputStreamWriter(out, StandardCharsets.UTF_8), 4096);
            this.quiet = quiet;
        }

        void setSeq(int s) {
            seq = s;
        }

        int seq() {
            return seq;
        }

        boolean quiet() {
            return quiet;
        }

        /** 一行应答（换行分隔的文本协议；写失败只是对端没了，不需要额外处理）。 */
        void send(String line) {
            boolean err = line.startsWith("ERR");
            if (quiet && !err) return;
            String s = seq >= 0 ? line + " seq=" + seq : line;
            try {
                out.write(s);
                out.write('\n');
                out.flush();
            } catch (Throwable t) {
                Log.w(TAG, "应答写入失败 line=" + oneLine(s) + " err=" + t.getClass().getSimpleName());
            }
        }
    }

    /**
     * 逐字节读一行握手行（不带任何预读缓冲）。
     *
     * <p>为什么不用 {@code BufferedReader.readLine()}：ROLE vid 之后同一条流上紧跟二进制包，
     * 缓冲预读会把包头留在它的私有缓冲里，再没有第二个入口能读出来（症状"从第一帧就丢"）。
     *
     * @return 行内容；{@code null} = 对端关闭或读超时且一个字节都没读到
     * @throws IOException 行超过 {@code max} 字节（调用方回 ERR 并断开）
     */
    private static String readHandshakeLine(InputStream in, int max) throws IOException {
        byte[] buf = new byte[max];
        int n = 0;
        while (true) {
            int c = in.read();
            if (c < 0) return n == 0 ? null : new String(buf, 0, n, StandardCharsets.UTF_8);
            if (c == '\n') break;
            if (c == '\r') continue;
            if (n >= max) throw new IOException("行过长 max=" + max);
            buf[n++] = (byte) c;
        }
        return new String(buf, 0, n, StandardCharsets.UTF_8);
    }

    /** 按行写（握手阶段用；分流之后的文本应答走 {@link Replies}）。 */
    private static void writeLine(OutputStream out, String line) {
        try {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignore) {
        }
    }

    /** 把多行/换行符压成一行：日志一行一条才能被 grep 干净命中。 */
    static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n").trim();
        return t.isEmpty() ? "-" : (t.length() > 300 ? t.substring(0, 300) + "..." : t);
    }
}
