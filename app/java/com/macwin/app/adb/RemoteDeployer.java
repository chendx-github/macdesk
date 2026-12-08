package com.macwin.app.adb;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * 远端设备侧 server 的<b>部署通道</b>：推 dex → 起进程 → 握手 → 发文本命令。
 *
 * <p>整条链路只用 adbd 的设备侧服务（R0 §5.2 纠偏）：{@code sync:} 传文件、{@code shell:} 起进程、
 * {@code tcp:<port>} 直连 server 端口。**不需要 {@code adb forward}**，也就不需要在目标机上存在
 * adb server（Android 上本来就没有）。
 *
 * <p>进程怎么起（与 Qt 版 androdesk 同款，取舍都有原因）：
 * <pre>
 *   CLASSPATH=/data/local/tmp/macdesk-remote.dex setsid app_process /system/bin \
 *       --nice-name=macdesk-remote com.macwin.app.remote.RemoteMain --token &lt;t&gt; \
 *       &lt;/dev/null &gt;&gt;/data/local/tmp/macdesk-remote.log 2&gt;&amp;1 &amp;
 * </pre>
 * <ul>
 *   <li><b>必须 setsid</b>：{@code nohup} 还挂在 adb shell 的会话里，{@code adb shell} 会一直不返回；
 *       setsid 让子进程脱离会话（同时也躲开 pty 的 SIGHUP）。</li>
 *   <li>三个标准流全部重定向/丢弃，否则 adbd 要等管道 EOF，命令照样挂着不返回。</li>
 *   <li>日志写 {@code /data/local/tmp/macdesk-remote.log}：起不来时宿主能把它读出来打印，
 *       而不是只看到一个"连不上"。</li>
 * </ul>
 *
 * <p>本类所有方法都是阻塞 IO，调用方自己放到后台线程（探针走 daemon 线程）。
 */
public final class RemoteDeployer {

    private static final String TAG = "MacDesk";

    /**
     * 设备侧 server 的固定端口（与 {@code RemoteMain.DEFAULT_PORT} 一致）。
     *
     * <p>为什么是 27931 而不是 27901：27901 被本项目**宿主自己的** legacy GuestServer
     * （{@code GuestServerProcess.PORT}）占着。若目标设备上也装了 MacDesk，它的 GuestServer
     * 正在 27901 监听，远端 server 就 bind 不上，而宿主连到的是那个 legacy 服务 →
     * 表现为「等远端 server 就绪超时 + 远端 server 拒绝连接（line 为空）」。
     * 真机 TV(host) + Xiaomi15(触机) 的 USB 拓扑上实测踩到过这个坑。
     */
    public static final int PORT = 27931;

    /**
     * 远端像素通路档位，随启动命令以 {@code --sink} 传给设备侧。
     *
     * <p>为什么由宿主决定而不是让设备侧自己 setprop：真机上 {@code app_process} 读
     * {@code debug.*} 属性可能被拦（隐藏 API 反射），命令行参数最可靠。
     *
     * <p><b>2026-11-29 改为 codec（原来的默认是 gl）</b>，依据是 ADT-3 + Xiaomi 15 Pro 的实测
     * （同一探针源、同一最大化窗口，只换通路）：
     * <ul>
     *   <li>{@code codec}（VD → 编码器输入面直连）：上屏 43.6–49.7fps，编码 drop 计数停止增长；</li>
     *   <li>{@code gl}：上屏 42.3–43.9fps，drop 持续增长（2s 内 25→79）；</li>
     *   <li>{@code imagereader}：完全不出帧（{@code rgbfps=0}），已实测不可用。</li>
     * </ul>
     * 早期“真机上 codec 直连 0 帧”的结论只在特定 ROM/编码器组合上成立；要回退用
     * {@code am broadcast -a com.macwin.app.DEBUG --es remote_sink gl}。
     */
    public static volatile String sinkMode = "codec";

    /** 推上去的 dex 路径。 */
    public static final String DEX_PATH = "/data/local/tmp/macdesk-remote.dex";

    /** 远端日志路径（起进程时重定向到这里，失败时读它）。 */
    public static final String LOG_PATH = "/data/local/tmp/macdesk-remote.log";

    /** APK 里 vendor 进来的 server dex（build.sh 打包）。 */
    private static final String ASSET_NAME = "macdesk-remote.dex";

    /** 设备侧入口类（{@code app/server-remote/com/macwin/app/remote/RemoteMain.java}）。 */
    private static final String MAIN_CLASS = "com.macwin.app.remote.RemoteMain";

    /** {@code --nice-name}：进程名，{@code pidof}/{@code ps} 靠它找（≤15 字符，不会被截断）。 */
    private static final String PROC_NAME = "macdesk-remote";

    private static final int PUSH_TIMEOUT_MS = 120000;
    private static final int SHELL_TIMEOUT_MS = 8000;
    /** 控制命令的读超时：{@code OPEN} 里带 {@code am start -W}，最慢的冷启动也在几秒内。 */
    private static final int CTL_TIMEOUT_MS = 30000;
    /** 单行应答上限：协议是文本行，超过这个长度一定不是正常应答。 */
    private static final int LINE_MAX = 8192;

    private RemoteDeployer() {
    }

    // ------------------------------------------------------------------ dex 与推送

    /** 读 APK assets 里的 server dex。 */
    public static byte[] readDexAsset(Context ctx) throws IOException {
        try (InputStream in = ctx.getAssets().open(ASSET_NAME)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            byte[] all = bos.toByteArray();
            Log.i(TAG, "remote: dex asset ok=1 name=" + ASSET_NAME + " bytes=" + all.length);
            return all;
        } catch (IOException e) {
            throw new IOException("APK 里没有 assets/" + ASSET_NAME + "（build.sh 的 server dex 步骤没跑？）", e);
        }
    }

    /** {@code sync: SEND} 推 dex，并用 {@code STAT} 对账大小。 */
    public static long pushDex(AdbClient client, byte[] dex) throws IOException {
        long t0 = System.currentTimeMillis();
        AdbSync.send(client, DEX_PATH, dex, 0, PUSH_TIMEOUT_MS);
        AdbSync.FileStat st = AdbSync.stat(client, DEX_PATH, SHELL_TIMEOUT_MS);
        // dex 只要可读即可，但 adbd 落盘的权限偶发是 000（老 adb 的 umask 坑）→
        // 之后 app_process 打不开 dex 只会报 "ClassNotFoundException"，很难往权限上想
        client.shell("chmod 644 " + DEX_PATH, SHELL_TIMEOUT_MS);
        if (st.size != dex.length) {
            throw new IOException("推送后大小不一致 remote=" + st.size + " local=" + dex.length);
        }
        Log.i(TAG, "remote: push ok=1 path=" + DEX_PATH + " bytes=" + st.size
                + " cost_ms=" + (System.currentTimeMillis() - t0));
        return st.size;
    }

    /**
     * 用 {@code sync: RECV} 把远端 dex 读回来比 CRC32。
     *
     * <p>为什么不只看 {@code STAT} 的 size：一次半途断掉的 SEND 也可能把 DONE 之前的字节数报对，
     * 只有内容对得上才说明"推上去的确实是这份 dex"。
     *
     * @return 读回来的字节数；不匹配时抛异常（带两侧 crc）
     */
    public static int verifyDex(AdbClient client, byte[] dex) throws IOException {
        byte[] back = AdbSync.recv(client, DEX_PATH, dex.length + 4096, PUSH_TIMEOUT_MS);
        CRC32 local = new CRC32();
        local.update(dex);
        CRC32 remote = new CRC32();
        remote.update(back);
        boolean match = back.length == dex.length && local.getValue() == remote.getValue();
        Log.i(TAG, "remote: verify ok=" + (match ? 1 : 0) + " bytes=" + back.length
                + " crc_local=" + Long.toHexString(local.getValue())
                + " crc_remote=" + Long.toHexString(remote.getValue()));
        if (!match) {
            throw new IOException("远端 dex 与本地不一致 len_local=" + dex.length + " len_remote=" + back.length
                    + " crc_local=" + Long.toHexString(local.getValue())
                    + " crc_remote=" + Long.toHexString(remote.getValue()));
        }
        return back.length;
    }

    // ------------------------------------------------------------------ 起停进程

    /** 随机 token：宿主每次部署都换一把，避免旧进程残留还能被新会话连上。 */
    public static String newToken() {
        byte[] b = new byte[12];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(24);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    /** 远端 server 的 pid；0 = 没在跑。 */
    public static int pid(AdbClient client) {
        try {
            String out = client.shell("pidof " + PROC_NAME, SHELL_TIMEOUT_MS).trim();
            if (out.isEmpty()) return 0;
            String first = out.split("\\s+")[0];
            return Integer.parseInt(first);
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 起 server 进程（先把上一轮的杀掉）。
     *
     * <p>为什么先杀：旧进程还占着 27901 的话，新进程 bind 直接失败，而宿主连上的是<b>旧进程</b> ——
     * token 已经换了，于是看到"token 不匹配"，真正的原因（旧进程没死）反而被盖住。
     *
     * @return 进程 pid；0 = 没起来（调用方应读日志）
     */
    public static int start(AdbClient client, String token) throws IOException {
        stop(client);
        String cmd = "rm -f " + LOG_PATH
                + "; CLASSPATH=" + DEX_PATH
                + " setsid /system/bin/app_process /system/bin --nice-name=" + PROC_NAME + " "
                + MAIN_CLASS + " --port " + PORT + " --token " + token
                + " --sink " + sinkMode
                + " </dev/null >>" + LOG_PATH + " 2>&1 & sleep 1";
        // 末尾的 `sleep 1` 不是装饰：adbd 在 shell 进程退出时会 kill 掉它的**进程组**，
        // 而 setsid 是在子进程里才生效的 —— 外层 shell 立刻退出的话，子进程还没完成 setsid
        // 就被 killpg 带走（实测：`cmd &` 时 app_process 一个字节都没写、pidof 永远是空；
        // 加 `& sleep 1` 后进程稳定存活）。host 侧 `adb shell` 之所以不需要，是因为它走
        // shell_v2+raw，adbd 不做这套进程组清理。
        long t0 = System.currentTimeMillis();
        String out = client.shell(cmd, SHELL_TIMEOUT_MS);
        Log.i(TAG, "remote: start sh ok=1 out=" + oneLine(out) + " cost_ms=" + (System.currentTimeMillis() - t0));
        // shell 命令返回只代表 setsid 派生了子进程，子进程从 fork 到 exec 成 app_process 还要几十毫秒，
        // 立刻 pidof 会拿到空（实测：44ms 时看到 pid=0，1s 后进程就在了）
        int pid = 0;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            pid = pid(client);
            if (pid > 0) break;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Log.i(TAG, "remote: start pid=" + pid + " log=" + LOG_PATH);
        return pid;
    }

    /** 结束远端 server 进程，并等端口真的空出来（port 还占着的情况下重连会连到将死的进程）。 */
    public static void stop(AdbClient client) {
        int pid = pid(client);
        if (pid <= 0) {
            Log.i(TAG, "remote: stop skipped=1 reason=没有进程");
            return;
        }
        try {
            client.shell("kill " + pid, SHELL_TIMEOUT_MS);
        } catch (Throwable t) {
            Log.w(TAG, "remote: kill 失败 pid=" + pid, t);
        }
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && pid(client) == pid) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Log.i(TAG, "remote: stop pid=" + pid + " alive=" + (pid(client) == pid ? 1 : 0));
    }

    /**
     * 读远端诊断信息：日志文件（app_process 自己的 stderr，如崩溃栈）+ logcat 里本服务的行。
     *
     * <p>为什么两处都要：{@code Log.i} 走的是 logcat，重定向文件里只有 stderr/stdout；
     * 反过来，进程如果在 ART 初始化阶段就挂了，连 logcat 都来不及写，那残骸只会在文件里。
     */
    public static String logTail(AdbClient client) {
        StringBuilder sb = new StringBuilder();
        sb.append("[file] ").append(tail(client, "tail -n 40 " + LOG_PATH));
        sb.append("\n[logcat] ").append(tail(client, "logcat -d -t 40 -s MacDeskRemote"));
        // ★ 2026-11-28：某些 ROM（HyperOS 实测）用 `-s TAG` 拿不到 app_process 的日志，
        //   改再抓一条"宽 grep"（不带 -s，让 logcat 自己筛），失败就明说，别安静地返回空。
        sb.append("\n[logcat-grep] ").append(tail(client,
                "logcat -d -t 400 | grep -aiE 'MacDeskRemote|RemoteMain|macdesk-remote' | tail -40"));
        return sb.toString();
    }

    private static String tail(AdbClient client, String cmd) {
        try {
            String out = client.shell(cmd, SHELL_TIMEOUT_MS);
            return out == null || out.trim().isEmpty() ? "(空)" : out.trim();
        } catch (Throwable t) {
            return "(读取失败: " + t.getClass().getSimpleName() + " " + t.getMessage() + ")";
        }
    }

    // ------------------------------------------------------------------ 控制面会话

    /** 手握手并建一条 {@code ROLE ctl} 控制会话。 */
    public static Ctl connect(AdbClient client, String token, int timeoutMs) throws IOException {
        return connect(client, token, null, timeoutMs);
    }

    /**
     * 连 27901 并完成 TOKEN（+ 可选 ROLE）握手。
     *
     * @param role {@code null} = 不发 ROLE 行（R3 老客户端的形状：设备侧缺省就当 ctl，向后兼容）；
     *             否则 ctl / input / vid（见设备侧 {@code RemoteMain.handle}）
     */
    public static Ctl connect(AdbClient client, String token, String role, int timeoutMs)
            throws IOException {
        AdbStream s = client.openStream("tcp:" + PORT, timeoutMs);
        boolean ok = false;
        try {
            long deadline = System.currentTimeMillis() + timeoutMs;
            OutputStream out = s.getOutputStream();
            out.write(("TOKEN " + token + "\n").getBytes(StandardCharsets.UTF_8));
            String ready = AdbStreamIo.readLine(s, deadline, LINE_MAX, "ctl ready");
            if (!ready.startsWith("OK ")) {
                // 服务端拒绝时会先回一行 ERR ...（见 RemoteMain.handle），把它原样带出去，
                // 否则宿主只知道"连上了但没握手成功"，分不清是 token 错还是服务端没准备好
                throw new IOException("远端 server 拒绝连接 line=" + ready);
            }
            String roleAck = "-";
            if (role != null) {
                out.write(("ROLE " + role + "\n").getBytes(StandardCharsets.UTF_8));
                roleAck = AdbStreamIo.readLine(s, deadline, LINE_MAX, "ctl role " + role);
                if (!roleAck.startsWith("OK role ")) {
                    throw new IOException("远端拒绝 ROLE role=" + role + " line=" + roleAck);
                }
            }
            ok = true;
            Log.i(TAG, "remote: ctl ready=1 role=" + (role == null ? "(缺省=ctl)" : role)
                    + " line=" + ready + " role_ack=" + roleAck);
            return new Ctl(s, ready);
        } finally {
            if (!ok) s.close();
        }
    }

    /**
     * 建一条 {@code ROLE input} 输入面会话（与 ctl 分开的独立流）。
     *
     * <p>为什么要独立流：控制面是严格一行一问一答，每行一个 A_WRTE+A_OKAY；而输入是高频（60~120Hz）
     * 且只有一个方向的语义，「发一行等一个应答」会把吞吐卡在往返延迟上，而且 {@code OPEN}/{@code LAUNCH}
     * 这类几百毫秒的命令会把后面的输入事件全堵在同一线程里。
     */
    public static Input connectInput(AdbClient client, String token, int timeoutMs) throws IOException {
        // Ctl 只是握手产物：流的归属直接交给 Input（Input.close() 关的就是这条流，无需再 close Ctl）
        return new Input(connect(client, token, "input", timeoutMs).stream());
    }

    /**
     * 起完进程后轮询到能握手为止（进程从 exec 到 bind 之间有一段空档）。
     *
     * <p>遇到 {@code ERR token} 立刻失败退出：那是"旧进程还在/参数不对"，重试只会一直错到超时，
     * 把真正原因埋掉。
     */
    public static Ctl waitReady(AdbClient client, String token, int deadlineMs) throws IOException {
        long deadline = System.currentTimeMillis() + deadlineMs;
        IOException last = null;
        int attempts = 0;
        while (System.currentTimeMillis() < deadline) {
            attempts++;
            try {
                return connect(client, token, "ctl", Math.min(5000, deadlineMs));
            } catch (IOException e) {
                last = e;
                if (e.getMessage() != null && e.getMessage().contains("ERR token")) throw e;
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new IOException("等远端 server 就绪超时 " + deadlineMs + "ms attempts=" + attempts
                + " last=" + (last == null ? "-" : last.getMessage()));
    }

    /**
     * 一条控制面文本会话：每行命令都有一条应答（{@code OK ...} / {@code ERR ...}）。
     *
     * <p>三条铁律（R5/R6 的失败全都不允许静默）：
     * <ul>
     *   <li><b>{@code ERR} 抛异常</b>：否则调用方会把 "包不存在 / 屏没建好 / 未知命令" 当成功，
     *       症状是"点了没反应也不报错"。</li>
     *   <li><b>{@code seq} 对账</b>：宿主给每条命令带上 {@code seq=<n>}，设备侧原样回显。仅靠位置配对时，
     *       一旦某条命令读超时（{@code OPEN} 冷启动 >30s），应答会在流里滞后，之后每条命令都读到
     *       <b>上一条</b>的应答，永久错位且没有任何日志线索。</li>
     *   <li><b>错位即 poisoned</b>：读超时 / 读到 EOF / seq 不匹配之后，这条会话再发任何命令都直接抛，
     *       逼上层重连 —— 不能让它"看起来还能用"。</li>
     * </ul>
     * 读应答有超时（见 {@link AdbStreamIo}），否则对端不回话会把调用线程挂死。
     * 方法全部 {@code synchronized}：R5 必然是多线程（输入线程 + UI/解码线程）共用一个会话，
     * 不同步会让两个线程的"写一行 + 读一行"互相穿插，应答配错调用方。
     */
    public static final class Ctl implements Closeable {
        private final AdbStream stream;
        private final String ready;
        private volatile boolean closed;
        private volatile String closeReason = "-";
        /** 命令序号：只在 {@link #send} 里递增，由它自己的锁保护。 */
        private int seq;

        private Ctl(AdbStream stream, String ready) {
            this.stream = stream;
            this.ready = ready;
        }

        /** 握手那行（{@code OK ready uid=.. pid=.. port=..}）。 */
        public String ready() {
            return ready;
        }

        public AdbStream stream() {
            return stream;
        }

        /** 会话已经不能再用（poisoned 或被关闭）的原因；- 表示正常。 */
        public String closeReason() {
            return closeReason;
        }

        /** 这条控制面还能不能用（poisoned / 已关闭 → false）。调用方据此决定是否整条重建会话。 */
        public boolean isUsable() {
            return !closed;
        }

        /**
         * 发一条命令，返回应答行（已剥掉 {@code seq=} 尾巴）。
         *
         * @throws IOException 会话已 poisoned / 读超时 / 应答错位 / 服务端回 {@code ERR ...}
         */
        public synchronized String send(String cmd) throws IOException {
            if (closed) throw new IOException("控制连接不可用 reason=" + closeReason);
            int want = ++seq;
            long deadline = System.currentTimeMillis() + CTL_TIMEOUT_MS;
            OutputStream out = stream.getOutputStream();
            try {
                out.write((cmd + " seq=" + want + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                poison("写失败 cmd=" + cmd + " err=" + e.getMessage());
                throw new IOException("控制连接写失败 cmd=\"" + cmd + "\"（已 poisoned，需重连）", e);
            }
            String raw;
            try {
                raw = AdbStreamIo.readLine(stream, deadline, LINE_MAX, "ctl " + cmd);
            } catch (IOException e) {
                // 超时 = 应答还在路上：不能当"没回应"接着发下一条，否则它会在后面的命令里被读到
                poison("读超时 cmd=" + cmd + " err=" + e.getMessage());
                throw new IOException("控制面读超时 cmd=\"" + cmd + "\"（已 poisoned，需重连）", e);
            }
            if (raw.isEmpty()) {
                poison("对端关闭 cmd=" + cmd);
                throw new IOException("控制连接被对端关闭 cmd=\"" + cmd + "\"");
            }
            int got = seqOf(raw);
            String line = stripSeq(raw);
            Log.i(TAG, "remote: cmd=\"" + cmd + "\" seq=" + want
                    + " reply_seq=" + (got < 0 ? "-" : String.valueOf(got))
                    + " reply=" + oneLine(line));
            if (got >= 0 && got != want) {
                poison("seq 不匹配 want=" + want + " got=" + got);
                throw new IOException("控制面应答错位 cmd=\"" + cmd + "\" want_seq=" + want
                        + " reply=" + oneLine(line) + "（已 poisoned，需重连）");
            }
            if (line.startsWith("ERR")) {
                // 服务端的 ERR 是"这条命令没成"：不能当返回值给上层（F6：失败被当成功的唯一入口）
                throw new IOException("命令失败 cmd=\"" + cmd + "\" reply=" + oneLine(line));
            }
            return line;
        }

        /** 发一条命令，要求应答以 {@code prefix} 开头；否则抛异常（带实际应答）。 */
        public String sendExpect(String cmd, String prefix) throws IOException {
            String line = send(cmd);
            if (!line.startsWith(prefix)) {
                throw new IOException("命令失败 cmd=\"" + cmd + "\" reply=" + line);
            }
            return line;
        }

        /** 标 poisoned 并关流：之后的 send 全部立刻失败，由上层决定重连。 */
        private void poison(String reason) {
            closeReason = reason;
            closed = true;
            try {
                stream.close();
            } catch (Throwable ignore) {
            }
            Log.w(TAG, "remote: ctl poisoned=1 seq=" + seq + " reason=" + oneLine(reason));
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            closeReason = "closed";
            stream.close();
        }
    }

    /**
     * 一条输入面文本会话（{@code ROLE input}）：<b>流水线</b> —— 每条命令发出去不等应答。
     *
     * <p>设备侧成功时不回应答（一行一个应答会把 R5 的 60~120Hz 触摸卡在往返延迟上），只在出错时回
     * {@code ERR ... seq=<n>}。所以这里必须有一条<b>专责读线程</b>把那些 ERR 读出来打日志 —— 不读的话
     * 错误会堆在流的接收缓冲里，而且没人知道哪一条事件被丢掉了。
     */
    public static final class Input implements Closeable {
        private final AdbStream stream;
        private final Thread reader;
        private volatile boolean closed;
        private volatile long sent;
        private volatile long errors;
        private int seq;

        private Input(AdbStream stream) {
            this.stream = stream;
            this.reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    readErrors();
                }
            }, "remote-input-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        /** 发一行输入命令（不等应答）。 */
        public synchronized void send(String cmd) throws IOException {
            if (closed) throw new IOException("输入连接已关闭");
            int n = ++seq;
            try {
                stream.getOutputStream().write((cmd + " seq=" + n + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                closed = true;
                throw new IOException("输入连接写失败 cmd=\"" + cmd + "\"", e);
            }
            sent++;
        }

        public long sent() {
            return sent;
        }

        public long errors() {
            return errors;
        }

        public boolean isOpen() {
            return !closed && stream.isOpen();
        }

        /** 专责读线程：输入流上只会有 ERR 行；阻塞读是对的（关闭流会把它打断）。 */
        private void readErrors() {
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(stream.getInputStream(), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = in.readLine()) != null) {
                    errors++;
                    Log.w(TAG, "remote: input err line=" + oneLine(line));
                }
            } catch (Throwable t) {
                if (!closed) Log.w(TAG, "remote: input reader 退出 err=" + t.getClass().getSimpleName());
            } finally {
                closed = true;
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            stream.close();
            Log.i(TAG, "remote: input closed sent=" + sent + " errors=" + errors);
        }
    }

    // ------------------------------------------------------------------ 小工具

    /** 从应答尾部取设备侧回显的 {@code seq=<n>}；没有（R3 老服务端）返回 -1。 */
    static int seqOf(String line) {
        int i = line.lastIndexOf(" seq=");
        if (i < 0) return -1;
        try {
            return Integer.parseInt(line.substring(i + " seq=".length()).trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 去掉 {@code seq=<n>} 尾巴：上层（探针/会话）看到的应答与加 seq 之前完全一致。 */
    static String stripSeq(String line) {
        int i = line.lastIndexOf(" seq=");
        return i < 0 ? line : line.substring(0, i);
    }

    static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n").trim();
        return t.length() > 400 ? t.substring(0, 400) + "..." : t;
    }
}
