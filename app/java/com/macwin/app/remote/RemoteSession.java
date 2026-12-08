package com.macwin.app.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.macwin.app.GuestInput;
import com.macwin.app.Mirror;
import com.macwin.app.adb.AdbClient;
import com.macwin.app.adb.RemoteDeployer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一台<b>远端 adb 设备</b>的画面会话：把「连 adb → 推 dex/起 server → 控制面握手 → 视频面握手」
 * 串成一条可复用的缝。
 *
 * <p>对上层只暴露两样东西：<b>{@link Surface} + 生命周期方法</b>（方法名沿用 R1 设计 §4.2 的
 * {@code GuestTransport} 草案）。上层（窗口层）不需要知道像素是虚拟屏直连还是 H.264 解出来的 ——
 * 这与本地 AIDL 的 {@code GuestServiceClient} 是同一个接缝，R5/R6 起把它换成接口实现即可。
 *
 * <p>链路（每一步都打 {@code rvideo: key=value}，方便只用 logcat 对账）：
 * <pre>
 *   AdbClient.connect(host, adbPort)                 → rvideo: connect ok=1
 *   pushDex + verifyDex + start(server, token)       → remote: ...（RemoteDeployer 打的）
 *   tcp:27901 + TOKEN 握手                            → rvideo: ctl ok=1
 *   tcp:27902 + VIDEO 握手                            → rvideo: video ok=1
 *   tcp:27933 + AUDIO 握手（全局音频，按需 AUDIO on|off） → raud: stream ok=1
 *   OPEN/KEYFRAME/...                                 → rvideo: ctl cmd=.. reply=..
 * </pre>
 *
 * <p>R16：几何已可改（{@code RESIZE}，服务端真重建编码器，见 {@link #resize}）；旋转仍由对端 VD 决定。
 *
 * <p><b>R5：本类同时是 {@link Mirror} + {@link GuestInput} 的远端实现</b>，与 {@code SurfaceMirror}（本机）
 * 同一个接缝 —— 上层（{@code VirtualAppDisplay}/探针）不知道输入是被 AIDL 注入还是被文本协议送去了另一台设备。
 * 语义差异逐条对齐如下（差异都写在实现处，改行为前先读那张表）：
 * <table border=1>
 *   <tr><th>能力</th><th>本机 SurfaceMirror</th><th>远端（本类）</th></tr>
 *   <tr><td>点击</td><td>DOWN 注入 + 20ms 后 UP（或 shell tap）</td>
 *       <td>服务端 {@code TAP}（原子 DOWN+UP，同步模式 2）—— R3-H 的结论：只有同步注入不会隔一次失效</td></tr>
 *   <tr><td>拖动</td><td>{@code injectTouch} 0/1/2</td><td>{@code TOUCH} 0/1/2（走 ROLE input 流水线）</td></tr>
 *   <tr><td>多指</td><td>{@code injectTouchMulti} 的 3/4</td>
 *       <td>协议收 MotionEvent 原值 5/6 —— <b>3→5、4→6 只在本类 touchMulti 取反一次</b></td></tr>
 *   <tr><td>键盘通道</td><td>{@code setKeyMode} 0=注入 1=uhid</td>
 *       <td>协议 {@code KMODE} 0=uhid 1=注入（相反）—— 取反只在 {@link #setKeyMode} 一处；本轮无 uhid，实际恒为注入</td></tr>
 *   <tr><td>滚轮</td><td>{@code injectMouse} action 4，vs 原样</td><td>{@code MOUSE} action 4，vs 原样（方向基准同一处：宿主 wheelSign）</td></tr>
 *   <tr><td>挂起</td><td>{@code client.suspend()} 只记状态，<b>不发命令</b></td>
 *       <td>真发 {@code CLOSE}：编码器降到 5fps 并丢帧（屏与输入面保留，否则 task 迁主屏）</td></tr>
 *   <tr><td>几何</td><td>{@code vd.resize(w,h,dpi)} 原子</td>
 *       <td>{@code RESIZE}：服务端真重建编码器 + 重发 CSD，失败已整体回滚 → 如实回 ERR</td></tr>
 * </table>
 */
public final class RemoteSession implements Mirror, GuestInput {

    private static final String TAG = "MacDesk";

    private static final int CONNECT_TIMEOUT_MS = 5000;
    /** 起进程到能握手之间的上限（app_process 冷启动 + dex 首次校验）。 */
    private static final int READY_DEADLINE_MS = 20000;

    private final Context ctx;
    private final String host;
    private final int adbPort;

    private final Object ctlLock = new Object();
    private final Map<Integer, ScreenState> screens = new LinkedHashMap<>();

    /**
     * {@link Mirror}/{@link GuestInput} 是<b>单窗口</b>接口（本机一块屏一个 {@code SurfaceMirror}）。
     * 本会话是一台设备多窗口，所以要把“当前这一块”显式绑上来：没绑时所有单窗口调用都直接失败并打日志，
     * 不允许猜一个窗口出来（猜错 = 点到别的窗口上，而且日志里看不出来）。
     */
    private volatile int win = -1;

    /** 单窗口接口登记的几何（-1 = 还没登记）；真正生效的几何在 {@link ScreenState}。 */
    private volatile int geomW = -1, geomH = -1, geomDpi = -1;

    private volatile boolean mousePassthrough;
    /** uhid 鼠标的绝对锚点与按钮位：远端没有 uhid，只能退回绝对坐标（见 {@link #mouseUhid}）。 */
    private float uhidX = -1f, uhidY = -1f;
    private int uhidButtons;
    private boolean uhidFallbackLogged;
    /** 宿主接口的键盘通道值（0=注入 1=uhid），线上值见 {@link #setKeyMode}。 */
    private volatile int keyMode;

    /** 注入计数与最近一条命令：浮层/日志对账用，不参与控制流。 */
    private final AtomicLong injections = new AtomicLong();
    private volatile String lastInject = "-";
    private volatile int lastInjectSeq = -1;
    private final Handler main = new Handler(Looper.getMainLooper());

    /**
     * 输入发送器（单线程、<b>有序</b>）。
     *
     * <p>为什么不能就在调用线程里发：{@link GuestInput} 的方法由 UI 线程调用（{@code onTouchEvent}），
     * 而远端输入是 socket 写 —— 主线程上写 socket 直接 {@code NetworkOnMainThreadException}，
     * 实测症状就是“手指按下去没任何反应，只有一行 W 日志”（R5 踩过，连一次点击都没生效过）。
     * 必须是<b>单线程</b>：DOWN/MOVE/UP 保序，用线程池并发发会让 UP 抢到 DOWN 前面，整段手势作废。
     */
    private final ExecutorService inputQueue = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "remote-input");
                    t.setDaemon(true);
                    return t;
                }
            });

    /**
     * 控制面命令发送器（单线程；与输入分开是因为 TAP/KEY 要等应答，最坏 30s 超时，
     * 不能把 60Hz 触摸堵在它后面）。
     */
    private final ExecutorService ctlQueue = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "remote-ctl-inject");
                    t.setDaemon(true);
                    return t;
                }
            });

    private AdbClient client;
    private RemoteDeployer.Ctl ctl;
    private RemoteDeployer.Input input;
    private RemoteVideoClient video;

    /**
     * 全局音频的第 3 条流（一台设备一路，见 {@link RemoteAudioClient}）。
     *
     * <p>它只负责「管道」：是否真的采集/编码由设备侧的 {@code AUDIO on|off} 控制（设备侧不采集时
     * 这条流上是安静的）。所以生命周期分成两截：流在 {@link #bind()} 建、{@link #release()} 关；
     * 采/停由 {@link #audioOn()} / {@link #audioOff()} 发命令（哪些窗口要开由 {@code DeviceLink} 决定）。
     */
    private RemoteAudioClient audio;
    /** 音频面的建/关互斥：看门狗（device-io 线程）与 {@code bind()} 都可能进来。 */
    private final Object audioLock = new Object();
    private volatile boolean audioOn;
    private String token = "";

    /**
     * 本次会话持有的设备侧 token。
     *
     * <p>为什么要暴露：{@code bind()} 会生成**新 token** 并重启设备侧 server（见 bind 的注释），
     * 同一个 {@link com.macwin.app.device.DeviceLink} 上的辅助控制面如果不跟着换 token，
     * 后续每条命令都会收到 "ERR token 不匹配"（实测：开窗后列 App / 取图标全部失败）。
     */
    public String token() {
        return token;
    }
    private int generation;
    private volatile boolean released;

    /** 一块窗口在服务端的规格与状态（重连/重建时的唯一凭据）。 */
    public static final class ScreenState {
        public final int winId;
        public int w;
        public int h;
        public int dpi;
        public int userId;
        public int displayId = -1;
        public String pkg = "";
        public String activity = "";
        public boolean suspended;

        ScreenState(int winId, int w, int h, int dpi, String pkg, String activity, int userId) {
            this.winId = winId;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.pkg = pkg;
            this.activity = activity;
            this.userId = userId;
        }
    }

    public RemoteSession(Context ctx, String host, int adbPort) {
        this.ctx = ctx;
        this.host = host;
        this.adbPort = adbPort;
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 建连（阻塞，调用方放后台线程）：adb → 推 dex/起 server → 控制面 → 视频面。
     *
     * <p>为什么会重推 dex：每次会话换一把随机 token，旧进程必须被替换，否则连上的是持有旧 token 的进程；
     * 顺带保证远端跑的是这一版 dex。
     */
    public void bind() throws IOException {
        // 允许"断了再绑"（链路抖动时调用方会先 release 再 bind 把整条链重建一遍）
        released = false;
        long t0 = System.currentTimeMillis();
        client = AdbClient.connect(ctx, host, adbPort, CONNECT_TIMEOUT_MS);
        Log.i(TAG, "rvideo: connect ok=1 host=" + host + " port=" + adbPort
                + " peer_maxdata=" + client.peerMaxData()
                + " cost_ms=" + (System.currentTimeMillis() - t0));

        token = RemoteDeployer.newToken();
        byte[] dex = RemoteDeployer.readDexAsset(ctx);
        RemoteDeployer.pushDex(client, dex);
        RemoteDeployer.verifyDex(client, dex);
        int pid = RemoteDeployer.start(client, token);
        if (pid <= 0) {
            throw new IOException("远端 server 没起来（pid=0），日志见下：\n" + RemoteDeployer.logTail(client));
        }

        long t1 = System.currentTimeMillis();
        try {
            ctl = RemoteDeployer.waitReady(client, token, READY_DEADLINE_MS);
        } catch (IOException e) {
            // 「ERR token 不匹配」= 上一条链路留下的旧 server 还占着端口，它先应答了。
            // RemoteDeployer.start() 虽然会先 stop，但进程退出到端口释放之间有窗口期；
            // 这里必须重试一次，否则一次正常开窗会被判 FAILED（模拟器实测：开第二个窗口必现）。
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (!m.contains("ERR token")) throw e;
            Log.w(TAG, "rvideo: ctl 撞到旧 server（ERR token）→ 杀掉重起一次 host=" + host);
            RemoteDeployer.stop(client);
            try {
                Thread.sleep(400L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw e;
            }
            token = RemoteDeployer.newToken();
            int pid2 = RemoteDeployer.start(client, token);
            if (pid2 <= 0) {
                throw new IOException("远端 server 没起来（pid=0，重试后），日志见下：\n"
                        + RemoteDeployer.logTail(client));
            }
            ctl = RemoteDeployer.waitReady(client, token, READY_DEADLINE_MS);
        }
        Log.i(TAG, "rvideo: ctl ok=1 pid=" + pid + " port=" + RemoteDeployer.PORT
                + " cost_ms=" + (System.currentTimeMillis() - t1));

        // 输入面走独立流（ROLE input）并在 bind 时就建好：R5 的触摸只能走流水线，
        // 不能和 OPEN/LAUNCH 这种几百毫秒的命令抢同一条"一行一问一答"的控制面。
        long t1b = System.currentTimeMillis();
        input = RemoteDeployer.connectInput(client, token, READY_DEADLINE_MS);
        Log.i(TAG, "rvideo: input ok=1 port=" + RemoteDeployer.PORT
                + " cost_ms=" + (System.currentTimeMillis() - t1b));

        long t2 = System.currentTimeMillis();
        video = new RemoteVideoClient(client, token);
        video.setKeyFrameRequester(new H264VideoSink.KeyFrameRequester() {
            @Override
            public void requestKeyFrame(int winId) {
                try {
                    RemoteSession.this.requestKeyFrame(winId);
                } catch (Throwable t) {
                    Log.w(TAG, "rvideo: 请求 IDR 失败 win=" + winId + " err=" + t.getMessage());
                }
            }
        });
        video.connect();
        Log.i(TAG, "rvideo: video ok=1 port=" + RemoteVideoClient.PORT
                + " cost_ms=" + (System.currentTimeMillis() - t2));
        generation++;

        // 第 3 条流（全局音频）：建流失败**不能**让 bind 失败 —— 一台没有 Opus 编码器/采集被占用的
        // 设备仍然要能开窗口看画面。失败只打日志，等 AUDIO on 时再懒重建（见 audioOn）。
        synchronized (audioLock) {
            try {
                RemoteAudioClient a = new RemoteAudioClient(client, token);
                a.connect();
                audio = a;
                Log.i(TAG, "raud: stream ok=1 port=" + RemoteAudioClient.PORT);
            } catch (Throwable t) {
                audio = null;
                Log.w(TAG, "raud: stream ok=0 port=" + RemoteAudioClient.PORT + " err=" + describe(t));
            }
        }
    }

    /** 一行设备侧诊断（{@code DIAG <win>}）：编码器/CSD/输出面/帧数。0 帧排查只能靠它。 */
    public String diag(int winId) throws IOException {
        String line = ctl("DIAG " + winId);
        if (!line.startsWith("OK diag")) throw new IOException("DIAG 应答不认识 line=" + line);
        return line.substring("OK diag".length()).trim();
    }

    public boolean isConnected() {
        // ★ 2026-11-28：还要看控制面。设备侧 server 被杀 / ctl 被 poison 之后，video 流可能还挂着
        //   （或者反过来），只看 video 会误判"还连着"，上层就不会 heale，用户看到的是"图片不动 + 点 App 报错"。
        return !released && ctl != null && ctl.isUsable() && video != null && video.isOpen();
    }

    /** 控制面不可用的原因（健康时为 {@code -}）：日志/提示用。 */
    public String ctlState() {
        return ctl == null ? "null" : ctl.closeReason();
    }

    /** 连接世代：每次 {@link #bind()} 成功 +1（调用方据此决定要不要重新交 Surface）。 */
    public int generation() {
        return generation;
    }

    /**
     * 收尾：关视频流、停远端 server、关 adb。
     *
     * <p>顺序不能反：视频流是独立 A_OPEN 的流，先关它，再停进程，最后关 adb 连接；
     * 反过来会让 adbd 侧的流挂在已断的连接上，下次连同一端口要等 adb 侧的清理。
     */
    public synchronized void release() {
        if (released) return;
        released = true;
        if (video != null) video.close();
        // 不管本地标记 audioOn 怎么写的，只要控制面还活着就**尽力发**一次 AUDIO off（而不是只在
        // audioOn=true 时发）：本地标记在重启/失败路径上可能已经先被置 false，而设备侧还在采集 ——
        // 那意味着手机整机被抽走外放（用户听到的是“关窗后手机一直没声”）。两道保险都要留：
        // 这一句是主动的那道，设备侧的“最后一条连接断开就停采集”是被动的那道。
        if (ctl != null && ctl.isUsable()) {
            try {
                String reply = ctl("AUDIO off");
                Log.i(TAG, "raud: off before release local_on=" + (audioOn ? 1 : 0)
                        + " reply=" + oneLine(reply));
            } catch (Throwable t) {
                Log.w(TAG, "raud: off before release ok=0 err=" + describe(t));
            }
            audioOn = false;
        }
        if (audio != null) audio.close();
        if (input != null) {
            try {
                input.close();
            } catch (Throwable ignore) {
            }
            input = null;
        }
        synchronized (ctlLock) {
            if (ctl != null) {
                try {
                    ctl.close();
                } catch (Throwable ignore) {
                }
                ctl = null;
            }
        }
        if (client != null) {
            RemoteDeployer.stop(client);
            try {
                client.close();
            } catch (Throwable ignore) {
            }
            client = null;
        }
        Log.i(TAG, "rvideo: release ok=1 generation=" + generation);
    }

    // ------------------------------------------------------------------ 全局音频（第 3 条流）

    /**
     * 打开全局音频（幂等）：流不在就先重建，再发 {@code AUDIO on}。
     *
     * <p>为什么“重开流”与“发命令”必须一起做：设备侧的采集只由 {@code AUDIO on} 控制，流只是管道 ——
     * 流断过（reader EOF）之后设备侧什么都不知道，只重开流不会出声；反过来，命令重复到达在设备侧
     * 是幂等的（见设备侧 {@code RemoteAudio.enable}），所以看门狗可以放心重发。
     *
     * @return 设备侧是否确认开起来了（false = 调用方应退避重试）
     */
    public boolean audioOn() {
        if (released || client == null) return false;
        synchronized (audioLock) {
            if (audio == null || !audio.isOpen()) {
                if (audio != null) audio.close();
                try {
                    RemoteAudioClient a = new RemoteAudioClient(client, token);
                    a.connect();
                    audio = a;
                    Log.i(TAG, "raud: stream ok=1 port=" + RemoteAudioClient.PORT + " reason=重建");
                } catch (Throwable t) {
                    audio = null;
                    Log.w(TAG, "raud: stream ok=0 port=" + RemoteAudioClient.PORT + " err=" + describe(t));
                    return false;
                }
            }
        }
        try {
            String reply = ctl("AUDIO on");
            audioOn = reply.startsWith("OK");
            // 设备侧把 enabled/conns/frames/bytes 一并回在应答里（RemoteAudio.state）：
            // “有窗口但没声”时分得清是没开采集、没连接，还是采集在跑但没包。
            if (audioOn) {
                Log.i(TAG, "raud: on ok=1 reply=" + oneLine(reply));
            } else {
                Log.w(TAG, "raud: on ok=0 reply=" + oneLine(reply));
            }
            return audioOn;
        } catch (Throwable t) {
            Log.w(TAG, "raud: on ok=0 err=" + describe(t));
            return false;
        }
    }

    /**
     * 关掉全局音频：先 {@code AUDIO off}（让设备侧停采集 + 释放 AudioRecord，手机恢复外放），再关流。
     *
     * <p>顺序不能反：流先断的话设备侧会走“最后一条连接断开就停采集”的兜底（也能停），
     * 但那条路没有应答，宿主就无法在日志里确认“off 已生效”。
     */
    public void audioOff() {
        audioOn = false;
        if (!released && ctl != null) {
            try {
                String reply = ctl("AUDIO off");
                Log.i(TAG, "raud: off reply=" + oneLine(reply));
            } catch (Throwable t) {
                Log.w(TAG, "raud: off 命令失败 err=" + describe(t));
            }
        }
        RemoteAudioClient a;
        synchronized (audioLock) {
            a = audio;
            audio = null;
        }
        if (a != null) a.close();
    }

    /** 宿主认为音频在跑（设备侧确认过 {@code OK audio on}）。 */
    public boolean isAudioOn() {
        return audioOn;
    }

    /** 音频流（管道）是否还活着：false = 读线程已退出，需要重建。 */
    public boolean isAudioStreamOpen() {
        RemoteAudioClient a = audio;
        return a != null && a.isOpen();
    }

    /** 宿主侧解码器是否报过错（true = 只能重建音频面）。 */
    public boolean audioBroken() {
        RemoteAudioClient a = audio;
        return a != null && a.broken();
    }

    /** 已经收到的音频包数（看门狗用它判“还在出声”）。 */
    public long audioFrames() {
        RemoteAudioClient a = audio;
        return a == null ? 0 : a.frames();
    }

    /** 距上一个音频包的毫秒数（-1 = 流都没建起来）。 */
    public long audioIdleMs() {
        RemoteAudioClient a = audio;
        return a == null ? -1 : a.idleMs();
    }

    // ------------------------------------------------------------------ 屏

    /**
     * 建屏（等价 AIDL {@code createDisplay} + {@code launch}）：服务端建可信虚拟屏 + {@code am start}。
     *
     * @return displayId；-1 = 失败（失败会把应答原文打进日志）
     */
    public int createDisplay(int id, int w, int h, int dpi, String pkg, String activity, int userId)
            throws IOException {
        // 先把解码出口建好再接 CSD：否则先到的 CONFIG 会因为"没有这个 winId"被丢掉，
        // 然后就只能等 CSD 变更（永远不会发生）→ 永远黑窗
        video.sink(id, w, h);
        String reply = ctl("OPEN " + id + " " + w + " " + h + " " + dpi + " " + pkg + " " + activity
                + " " + userId);
        if (!reply.startsWith("OK ")) {
            throw new IOException("OPEN 失败 reply=" + reply);
        }
        int displayId = intField(reply, "display", -1);
        ScreenState st;
        synchronized (screens) {
            st = new ScreenState(id, w, h, dpi, pkg, activity, userId);
            st.displayId = displayId;
            screens.put(id, st);
        }
        Log.i(TAG, "rvideo: open ok=1 win=" + id + " display=" + displayId
                + " " + w + "x" + h + "@" + dpi + " pkg=" + pkg + "/" + activity
                + " user=" + userId + " " + (reply.contains("reused=1") ? "reused=1" : "reused=0"));
        return displayId;
    }

    public int displayIdOf(int id) {
        synchronized (screens) {
            ScreenState st = screens.get(id);
            return st == null ? -1 : st.displayId;
        }
    }

    /**
     * 改这块屏的像素/密度：{@code RESIZE <win> <w> <h> <dpi>}。
     *
     * <p><b>这是真事务，不是改个字段</b>：服务端会建新编码器 → 换 VD 输出面 → {@code vd.resize} →
     * 启动新编码器 → 重发 CSD（失败整体回滚到旧尺寸）。所以本方法会阻塞 100~500ms（编码器重建），
     * <b>只能在后台线程调</b>（{@code RemoteWindow} 把它排到**本设备那条** resize 线程上，
     * 见 {@code DeviceLink.submitResize}：同一条连接串行，不同设备互不阻塞）。
     *
     * <p>返回 {@code null} 的含义：设备侧要么不支持（旧版 dex 回 {@code ERR unknown}）、要么回滚失败
     * （{@code reason=…_rollback_…}）。屏此时仍是旧尺寸 —— 宿主据此把该窗口的 resize/dpi/zoom
     * 能力从 LIVE 降级成 REOPEN（见 {@code RemoteWindow.caps()}），而不是假装成功。
     *
     * @return {@code {w, h, dpi}} = 设备**实际**落下的规格（它会把尺寸夹进合法域、把 dpi 夹到 640，
     *         也可能只是改了密度）；{@code null} = 失败（屏与设备侧都已回滚到旧规格）
     */
    public int[] resize(int id, int w, int h, int dpi) {
        long t0 = System.currentTimeMillis();
        try {
            String reply = ctl("RESIZE " + id + " " + w + " " + h + " " + dpi);
            if (!reply.startsWith("OK ")) {
                Log.w(TAG, "rvideo: resize ok=0 win=" + id + " req=" + w + "x" + h + "@" + dpi
                        + " reply=" + oneLine(reply));
                return null;
            }
            // 按服务端回报的**实际**值记账（服务端会把尺寸夹进合法域，甚至只改密度）
            int[] got = resizeEcho(reply, w, h, dpi);
            synchronized (screens) {
                ScreenState st = screens.get(id);
                if (st != null) {
                    st.w = got[0];
                    st.h = got[1];
                    st.dpi = got[2];
                }
            }
            Log.i(TAG, "rvideo: resize win=" + id + " req=" + w + "x" + h + "@" + dpi
                    + " real=" + got[0] + "x" + got[1] + "@" + got[2]
                    + " display=" + intField(reply, "display", -1)
                    + " csd_resend=" + intField(reply, "csd_resend", 0)
                    + " cost_ms=" + (System.currentTimeMillis() - t0));
            return got;
        } catch (Throwable t) {
            Log.w(TAG, "rvideo: resize ok=0 win=" + id + " req=" + w + "x" + h + "@" + dpi
                    + " err=" + describe(t));
            return null;
        }
    }

    /** 从 {@code OK resize <win> <w>x<h>@<dpi> …} 里取实际规格（拿不到就用请求值）。 */
    private static int[] resizeEcho(String reply, int rw, int rh, int rdpi) {
        String[] f = reply.trim().split("\\s+");
        for (String tok : f) {
            if (tok.indexOf('x') <= 0 || tok.indexOf('@') < 0) continue;
            String[] a = tok.split("[x@]");
            if (a.length != 3) continue;
            try {
                return new int[]{Integer.parseInt(a[0]), Integer.parseInt(a[1]),
                        Integer.parseInt(a[2])};
            } catch (Throwable ignore) {
            }
        }
        return new int[]{rw, rh, rdpi};
    }

    /**
     * 强制转屏：{@code ROTATE <win> <-1|0|1>}（-1 = 跟随 App / 0 = 竖屏 / 1 = 横屏）。
     *
     * <p>为什么排进控制面队列而不是直接 {@link #ctl}：面板「方向」是从 UI 线程点下来的，而对端要跑
     * 两条 {@code cmd window}（各一次 shell 往返，失败还要降级 {@code settings put}）才回话，
     * 在 UI 线程上等就是 ANR。应答由队列线程读，成败证据在
     * {@code rinput: send … cmd="ROTATE …" reply=OK rotate … via=cmd|settings} 那一行。
     *
     * <p>命令串由设备侧 {@code RemoteScreen.rotate} 发，与宿主 {@code VirtualAppDisplay.rotate}
     * 逐字一致（spec §8.2）；这里只负责“把意图送到对端那块屏”。
     */
    public void rotate(int id, int mode) {
        Log.i(TAG, "rvideo: rotate win=" + id + " mode=" + mode + " display=" + displayIdOf(id));
        enqueueCtl("ROTATE " + id + " " + mode);
    }

    /** 动态调码率（bps），不重建虚拟屏；服务端通过 MediaCodec.setParameters 应用。 */
    public void setVideoBitrate(int id, int bps) {
        enqueueCtl("BITRATE " + id + " " + bps);
    }

    /** 调视频出口缓冲帧数（全局），1..8；扩大缓冲会增加最多 N 帧时延。 */
    public void setVideoBufferFrames(int frames) {
        enqueueCtl("VIDEOQ " + frames);
    }

    public boolean serverHas(int id) {
        synchronized (screens) {
            ScreenState st = screens.get(id);
            return st != null && st.displayId > 0;
        }
    }

    public List<Integer> windows() {
        synchronized (screens) {
            return new ArrayList<>(screens.keySet());
        }
    }

    // ------------------------------------------------------------------ 视频面

    /**
     * 交上消费端 Surface（= TextureView 的 SurfaceTexture 的 Surface）。
     *
     * <p>这里就是"视频面的抽象点就是 Surface 本身"：本地实现会把它交给
     * {@code VirtualDisplay.setSurface}，远端实现把它交给解码器的输出 —— 对上层是同一件事。
     */
    public void setSurface(int id, Surface consumer) throws IOException {
        video.sink(id).attach(consumer);
        Log.i(TAG, "rvideo: surface attach ok=1 win=" + id + " surface=" + (consumer != null ? 1 : 0));
        // 解码器刚建好时它可能落在 GOP 中间：要一个 IDR 才能立刻出画面（首帧看门狗也走这条路）
        requestKeyFrame(id);
    }

    public void clearSurface(int id) {
        H264VideoSink s = video == null ? null : video.sink(id);
        if (s != null) s.detach();
        Log.i(TAG, "rvideo: surface detach win=" + id);
    }

    /** 主动要一个 IDR（首帧看门狗/解码器重建/丢帧恢复）。 */
    public void requestKeyFrame(int id) throws IOException {
        if (released || ctl == null) return;
        String reply = ctl("KEYFRAME " + id);
        if (!reply.startsWith("OK ")) {
            Log.w(TAG, "rvideo: keyframe 失败 win=" + id + " reply=" + reply);
        }
    }

    /** 视频面统计（日志对账用）。 */
    public String videoStats(int id) {
        H264VideoSink s = video == null ? null : video.sink(id);
        if (s == null) return "win=" + id + " sink=0";
        return "win=" + id + " decoded=" + s.decodedFrames() + " dropped=" + s.droppedFrames()
                + " bytes=" + s.bytesIn() + " crop=" + s.cropWidth() + "x" + s.cropHeight()
                + " first_frame_at=" + s.firstFrameAtMs();
    }

    /** 探针用的数值采样入口（R5 起上层应只用 {@link #videoStats}）。 */
    public H264VideoSink sink(int id) {
        return video == null ? null : video.sink(id);
    }

    // ------------------------------------------------------------------ 挂起 / 恢复

    /**
     * 单窗口挂起开关（{@link Mirror}/{@link GuestInput} 这一侧的生命周期语义）。
     *
     * <p><b>这是远端与本机最大的语义差异</b>：本机 {@code guestClient.suspend(id)} 只记状态、
     * <b>不发任何命令</b>（屏与输出面都保留，解绑输出面会让 SurfaceFlinger 永久停合成）；
     * 远端必须真发 {@code CLOSE}，否则远端编码器会一直 30fps 烧 CPU 与带宽（挂起一个窗口后它还在跑）。
     *
     * <p>服务端的挂起语义：编码器<b>不停</b>（输入面不能停，见 {@code RemoteScreen} 类注释），
     * 只把帧率降到 5fps 并丢掉所有编码帧 —— 所以宿主看到的 fps 会掉到 ~0（一个包都不发）。
     * 恢复时 {@code RESUME} 把帧率调回 30fps 并补一个 IDR（挂起期间解码器没收到任何 CSD/帧，可能已经饿死）。
     */
    public void suspendMode(boolean on) throws IOException {
        if (on) {
            suspend(win);
        } else {
            resume(win);
        }
    }

    /**
     * 文本注入：{@code TEXT <win> <b64utf8>}（服务端用 KeyCharacterMap 逐字注入）。
     *
     * <p>为什么不让宿主自己逐字发 {@code KEY}：一段中文在 VIRTUAL_KEYBOARD 的 KeyCharacterMap 上
     * 根本没有可用的键序列，只有设备侧拼好的 {@link android.view.KeyCharacterMap#getEvents} 才能拿到
     * 组合事件。CJK 仍不保证能成功，服务端会回 {@code ERR text … reason=unmappable}（已打到日志）。
     *
     * <p>走控制面队列（不占调用线程）：{@link #text} 直接从 UI 线程被调（面板「文本」）。
     */
    public void text(int id, String s) {
        if (s == null || s.isEmpty()) return;
        String b64 = android.util.Base64.encodeToString(
                s.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        Log.i(TAG, "rinput: text win=" + id + " chars=" + s.length() + " b64_len=" + b64.length());
        enqueueCtl("TEXT " + id + " " + b64);
    }

    /** 关窗挂起：服务端编码器保留但降到 5fps 并丢帧（不释放屏 —— 屏一放 task 就迁主屏）。 */
    public void suspend(int id) throws IOException {
        String reply = ctl("CLOSE " + id);
        setSuspended(id, true);
        Log.i(TAG, "rvideo: suspend win=" + id + " reply=" + reply);
    }

    public void resume(int id) throws IOException {
        String reply = ctl("RESUME " + id);
        setSuspended(id, false);
        Log.i(TAG, "rvideo: resume win=" + id + " reply=" + reply);
    }

    public boolean isSuspended(int id) {
        synchronized (screens) {
            ScreenState st = screens.get(id);
            return st != null && st.suspended;
        }
    }

    private void setSuspended(int id, boolean on) {
        synchronized (screens) {
            ScreenState st = screens.get(id);
            if (st != null) st.suspended = on;
        }
    }

    // ------------------------------------------------------------------ App

    /** 把 App 拉到这块屏。pkg/act/userId 变了一律重发 OPEN（服务端会释放旧屏重建，等同换 App）。 */
    public void launch(int id, String pkg, String activity, int userId) throws IOException {
        ScreenState st;
        synchronized (screens) {
            st = screens.get(id);
        }
        if (st == null) {
            throw new IOException("还没建屏 win=" + id);
        }
        if (!st.pkg.equals(pkg) || !st.activity.equals(activity) || st.userId != userId) {
            createDisplay(id, st.w, st.h, st.dpi, pkg, activity, userId);
            return;
        }
        String reply = ctl("LAUNCH " + id);
        Log.i(TAG, "rvideo: launch win=" + id + " pkg=" + pkg + " reply=" + reply);
    }

    /** 真·重启 App（服务端 force-stop + am start + 补 CSD/IDR）。 */
    public void relaunch(int id) throws IOException {
        Log.i(TAG, "rvideo: relaunch win=" + id + " reply=" + ctl("LAUNCH " + id));
        requestKeyFrame(id);
    }

    /**
     * 结束这块屏上的 App。
     *
     * <p>服务端的 {@code STOP} 是"先 force-stop 屏上 App 再释放屏"（与 R1 设计一致）——
     * 远端没有"只停 App 保留屏"的命令，所以这里连屏一起收掉（Draft 里对这一点的告警照旧成立）。
     */
    public void stopApp(int id) throws IOException {
        String reply = ctl("STOP " + id);
        Log.i(TAG, "rvideo: stop win=" + id + " reply=" + reply);
    }

    /** 真销毁：停 App + 释放屏 + 释放解码器。 */
    public void destroy(int id) {
        try {
            if (ctl != null) {
                Log.i(TAG, "rvideo: destroy win=" + id + " reply=" + ctl("STOP " + id));
            }
        } catch (Throwable t) {
            Log.w(TAG, "rvideo: destroy 命令失败 win=" + id + " err=" + t.getMessage());
        }
        synchronized (screens) {
            screens.remove(id);
        }
        if (video != null) video.removeSink(id);
    }

    // ================================================================== Mirror（单窗口画面接缝）

    /**
     * 把 {@link Mirror}/{@link GuestInput} 这套单窗口接口绑到某块屏上（多窗口时必须先绑）。
     *
     * <p>为什么不默认第一块屏：绑错窗口不会有任何报错，只会“点了没反应”或点到另一个 App 上，
     * 日志里也看不出差 —— 所以宁可不提供缺省值。
     */
    public void bindWindow(int winId) {
        this.win = winId;
        Log.i(TAG, "rinput: bind win=" + winId + " has_screen=" + (screen() != null ? 1 : 0));
    }

    /** 当前绑定的窗口（-1 = 没绑）。 */
    public int boundWindow() {
        return win;
    }

    /** 注入计数（浮层/日志对账用）。 */
    public long injectionCount() {
        return injections.get();
    }

    /** 最近一条输入命令（含线上参数；控制面命令带应答摘要）。 */
    public String lastInjection() {
        return lastInject + " seq=" + lastInjectSeq;
    }

    private ScreenState screen() {
        synchronized (screens) {
            return screens.get(win);
        }
    }

    /**
     * 登记几何。
     *
     * <p>远端没有“先建空屏再拉 App”这回事：{@code OPEN} 必须同时带 pkg/activity（服务端要立刻
     * {@code am start}）。所以这里<b>不建屏</b>，建屏仍走 {@link #createDisplay}；本方法只在窗口已存在
     * 且密度变了时补一条 {@code DPI}。
     */
    @Override
    public void start(int w, int h, int dpi, boolean publicDisplay) {
        geomW = w;
        geomH = h;
        geomDpi = dpi;
        ScreenState st = screen();
        Log.i(TAG, "rinput: mirror start win=" + win + " " + w + "x" + h + "@" + dpi
                + " public=" + (publicDisplay ? 1 : 0) + " open=" + (st != null ? 1 : 0));
        if (st != null && dpi > 0 && st.dpi != dpi) setDpi(dpi);
    }

    /**
     * 改像素尺寸（{@link Mirror} 接缝）：排到控制面队列后走 {@link #resize}。
     *
     * <p>为什么不在这里等应答：这是 {@code Mirror} 接口（探针也会调），调用方可能是 UI 线程，
     * 而（编码器重建）是 100~500ms 的阻塞往返。
     */
    @Override
    public void setSize(int w, int h) {
        final ScreenState st = screen();
        final int cw = st != null ? st.w : geomW;
        final int ch = st != null ? st.h : geomH;
        final int cdpi = st != null ? st.dpi : Math.max(0, geomDpi);
        final int winId = win;
        geomW = w;
        geomH = h;
        if (w == cw && h == ch) return;
        if (cdpi <= 0) {
            Log.w(TAG, "rinput: resize ok=0 win=" + winId + " req=" + w + "x" + h
                    + " reason=no_dpi");
            return;
        }
        enqueueCtlTask(new Runnable() {
            @Override
            public void run() {
                resize(winId, w, h, cdpi);
            }
        });
    }

    /** 只改密度：{@code vd.resize(w,h,dpi)}，像素不变 → 不重建编码器，安全。 */
    @Override
    public void setDpi(int dpi) {
        geomDpi = dpi;
        ScreenState st = screen();
        if (dpi <= 0) return;
        if (st == null) {
            Log.i(TAG, "rinput: dpi 只记值 win=" + win + " dpi=" + dpi + " reason=尚未建屏");
            return;
        }
        if (st.dpi == dpi) return;
        final int winId = win;
        final ScreenState target = st;
        // 控制面命令要等应答（socket 往返），不能占调用线程；成功后才改状态 —— 失败时 describe() 不能骗人
        enqueueCtlTask(new Runnable() {
            @Override
            public void run() {
                try {
                    String reply = ctl("DPI " + winId + " " + dpi);
                    target.dpi = dpi;
                    lastInject = "DPI " + winId + " " + dpi;
                    lastInjectSeq = -1;
                    Log.i(TAG, "rinput: dpi win=" + winId + " dpi=" + dpi
                            + " ok=1 reply=" + oneLine(reply));
                } catch (Throwable t) {
                    Log.w(TAG, "rinput: dpi win=" + winId + " dpi=" + dpi
                            + " ok=0 err=" + describe(t));
                }
            }
        });
    }

    @Override
    public boolean hasFrame() {
        H264VideoSink s = sink(win);
        return s != null && s.firstFrameAtMs() > 0;
    }

    /** 纹理模式：像素由解码器直接写进 TextureView 的 BufferQueue，canvas 上一个像素都不画。 */
    @Override
    public void drawInto(Canvas c, RectF slot) {
    }

    @Override
    public String describe() {
        ScreenState st = screen();
        H264VideoSink s = sink(win);
        StringBuilder sb = new StringBuilder("远端 ").append(host).append(':').append(adbPort)
                .append(" win=").append(win);
        if (st != null) {
            sb.append(" display=").append(st.displayId)
                    .append(' ').append(st.w).append('×').append(st.h).append('@').append(st.dpi)
                    .append(" pkg=").append(st.pkg);
        } else {
            sb.append(" 未建屏");
        }
        if (geomW > 0 && st != null && (geomW != st.w || geomH != st.h)) {
            sb.append(" req=").append(geomW).append('×').append(geomH).append("(resize 未生效)");
        }
        if (s != null) {
            sb.append(" decoded=").append(s.decodedFrames())
                    .append(" dropped=").append(s.droppedFrames())
                    .append(" first_frame=").append(s.firstFrameAtMs() > 0 ? 1 : 0);
        }
        sb.append(" inject=").append(injections.get());
        return sb.toString();
    }

    // ================================================================== GuestInput（输入接缝）

    /**
     * 发一条输入命令（{@code ROLE input} 流水线：不读应答，只由专责读线程收 {@code ERR}）。
     *
     * <p>为什么不走 {@link #ctl}：控制面是严格一行一问一答（一条命令一个 A_WRTE+A_OKAY 往返），
     * 触摸是 60~120Hz，真机 WiFi 20~60ms 往返物理上跑不动；而且 {@code OPEN}/{@code LAUNCH} 这种
     * 几百毫秒的命令会把后面的输入全堵在同一线程里。
     */
    private void sendInput(String cmd) throws IOException {
        RemoteDeployer.Input in = input;
        if (released || in == null) throw new IOException("输入面未连接");
        in.send(cmd);
        lastInject = cmd;
        lastInjectSeq = (int) in.sent();
        long n = injections.incrementAndGet();
        // 每条都打会把 logcat 淹掉（60Hz），前几条与每 25 条各一条足够对账
        if (n <= 5 || n % 25 == 0) {
            Log.i(TAG, "rinput: send n=" + n + " seq=" + in.sent() + " cmd=\"" + cmd + "\"");
        }
    }

    /** 发一条控制面命令（有应答，能看见服务端的注入结果 ok=）。 */
    private boolean sendCtl(String cmd) {
        try {
            String reply = ctl(cmd);
            lastInject = cmd + " → " + oneLine(reply);
            lastInjectSeq = -1;
            injections.incrementAndGet();
            Log.i(TAG, "rinput: send n=" + injections.get() + " cmd=\"" + cmd
                    + "\" reply=" + oneLine(reply));
            return true;
        } catch (Throwable t) {
            lastInject = cmd + " → 失败";
            lastInjectSeq = -1;
            Log.w(TAG, "rinput: send ok=0 cmd=\"" + cmd + "\" err=" + describe(t));
            return false;
        }
    }

    /**
     * 把一条输入命令排进 {@link #inputQueue}（调用线程立刻返回，UI 线程安全）。
     *
     * @return false = 还没连上（命令没进队列）
     */
    private boolean enqueueInput(final String cmd) {
        return enqueueInput(cmd, false);
    }

    /**
     * @param logAlways 手势边界（DOWN、UP、POINTER_DOWN、POINTER_UP、滚轮）每条都打；
     *                  MOVE 不打（60Hz 会把 logcat 淹掉）。
     *                  验收要“10 次点击的序号日志”，靠的就是这个：每条边界日志带 n= 与线上 seq=。
     */
    private boolean enqueueInput(final String cmd, final boolean logAlways) {
        final RemoteDeployer.Input in = input;
        if (released || in == null) {
            Log.w(TAG, "rinput: send ok=0 cmd=\"" + cmd + "\" err=输入面未连接");
            return false;
        }
        inputQueue.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    sendInput(cmd);
                    if (logAlways) {
                        Log.i(TAG, "rinput: sent n=" + injections.get()
                                + " seq=" + in.sent() + " cmd=\"" + cmd + "\"");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "rinput: send ok=0 cmd=\"" + cmd + "\" err=" + describe(t));
                }
            }
        });
        return true;
    }

    /** 把一条控制面命令排进 {@link #ctlQueue}（TAP/KEY 要等应答，不能占用调用线程）。 */
    private void enqueueCtl(final String cmd) {
        if (released || ctl == null) {
            Log.w(TAG, "rinput: send ok=0 cmd=\"" + cmd + "\" err=控制面未连接");
            return;
        }
        enqueueCtlTask(new Runnable() {
            @Override
            public void run() {
                sendCtl(cmd);
            }
        });
    }

    /** 排一个任意控制面任务（状态更新要跟着应答走，所以不能只给字符串）。 */
    private void enqueueCtlTask(Runnable task) {
        if (released) return;
        ctlQueue.execute(task);
    }

    /**
     * 合成一次点击：直接走服务端的 {@code TAP}（原子 DOWN+UP，注入模式 2 = WAIT_FOR_FINISH）。
     *
     * <p>为什么不像本机那样发 DOWN/UP 两条：R3-H 踩过“隔一次失效”，根因就是异步注入丢事件；
     * 服务端 {@code RemoteInject.tap} 用的就是修好后的同步模式，而且一条命令不会因为丢行变成半截手势。
     */
    @Override
    public void tap(float x, float y) {
        enqueueCtl("TAP " + win + " " + x + " " + y);
    }

    /**
     * 合成一次滑动：本机走 shell 的 {@code input -d <id> swipe}，远端没有这条命令
     * （也不想为它加一条服务端“自己算插值”的命令），所以由宿主按 ~60Hz 逐帧发 TOUCH。
     *
     * <p>downTime 全程共用同一值：不共用的话 App 会把整段拖动当两次独立手势。
     * 放 daemon 线程发：拖动时长到 300ms 以上，绝不能在 UI 线程上睡。
     */
    @Override
    public void swipe(float x1, float y1, float x2, float y2, int durMs) {
        final int winId = win;
        final int dur = Math.max(60, durMs);
        final int steps = Math.max(2, Math.min(40, dur / 16));
        final long down = SystemClock.uptimeMillis();
        Log.i(TAG, "rinput: swipe win=" + winId
                + " from=" + Math.round(x1) + "," + Math.round(y1)
                + " to=" + Math.round(x2) + "," + Math.round(y2)
                + " dur_ms=" + dur + " steps=" + steps);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                if (!enqueueInput("TOUCH " + winId + " 0 " + x1 + " " + y1 + " " + down)) return;
                for (int i = 1; i <= steps; i++) {
                    float f = i / (float) steps;
                    float x = x1 + (x2 - x1) * f;
                    float y = y1 + (y2 - y1) * f;
                    if (!enqueueInput("TOUCH " + winId + " 1 " + x + " " + y + " " + down)) return;
                    try {
                        Thread.sleep(Math.max(1, dur / steps));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                enqueueInput("TOUCH " + winId + " 2 " + x2 + " " + y2 + " " + down);
            }
        }, "rinput-swipe");
        t.setDaemon(true);
        t.start();
    }

    /** 真实手指/鼠标拖动：action 0=down 1=move 2=up（走高频的 input 流水线）。 */
    @Override
    public void touch(int action, float x, float y, long downTime) {
        if (enqueueInput("TOUCH " + win + " " + action + " " + x + " " + y + " " + downTime,
                action != 1)) {
            if (action != 1) {
                Log.i(TAG, "rinput: touch win=" + win + " act=" + action
                        + " at=" + Math.round(x) + "," + Math.round(y));
            }
        }
    }

    /**
     * 多指：<b>3→5、4→6 的唯一取反点</b>。
     *
     * <p>两边枚举：
     * <ul>
     *   <li>宿主接口 {@link GuestInput#touchMulti}（= AIDL {@code injectTouchMulti}）：
     *       <b>3 = POINTER_DOWN，4 = POINTER_UP</b>（这是 MacDesk 自己定的，见接口注释）；</li>
     *   <li>协议 {@code MULTI}（= Qt 版 {@code Inject.touchMulti}）：MotionEvent 原值
     *       <b>5 = ACTION_POINTER_DOWN，6 = ACTION_POINTER_UP</b>；服务端收到 3/4 直接回 false。</li>
     * </ul>
     * 所以只在这里换一次：{@code 3→5}、{@code 4→6}，其它（0/1/2）原样。服务端不许再翻一次，
     * 否则双指会退化成“永远只有一根手指”，而且不会报错。
     */
    @Override
    public void touchMulti(int action, int actionIndex, int[] pointerIds,
                           float[] xs, float[] ys, long downTime) {
        int wire;
        switch (action) {
            case 3:
                wire = 5;   // 宿主 POINTER_DOWN(3) → MotionEvent ACTION_POINTER_DOWN(5)
                break;
            case 4:
                wire = 6;   // 宿主 POINTER_UP(4)   → MotionEvent ACTION_POINTER_UP(6)
                break;
            case 0:
            case 1:
            case 2:
                wire = action;
                break;
            default:
                Log.w(TAG, "rinput: touchMulti 丢弃 reason=未知 action " + action);
                return;
        }
        int n = Math.min(pointerIds == null ? 0 : pointerIds.length,
                Math.min(xs == null ? 0 : xs.length, ys == null ? 0 : ys.length));
        if (n == 0) {
            Log.w(TAG, "rinput: touchMulti 丢弃 reason=没有指针");
            return;
        }
        StringBuilder sb = new StringBuilder("MULTI ").append(win).append(' ').append(wire)
                .append(' ').append(actionIndex).append(' ').append(downTime);
        for (int i = 0; i < n; i++) {
            sb.append(' ').append(pointerIds[i]).append(':').append(xs[i]).append(':').append(ys[i]);
        }
        if (enqueueInput(sb.toString(), wire != 1)) {
            Log.i(TAG, "rinput: multi win=" + win + " aidl_action=" + action
                    + " wire_action=" + wire + " idx=" + actionIndex + " n=" + n);
        }
    }

    /**
     * 鼠标：{@code passthrough=true} 时 hover/按下/拖动/滚轮全按真鼠标注入；
     * false（默认，与设置面板的「触摸」档一致）时降级成触摸语义 —— 与本机 {@code SurfaceMirror.mouse} 同一套规则：
     * down/up → 触摸 DOWN/UP，滚轮 → 真 {@code ACTION_SCROLL}，hover/move 丢掉。
     *
     * <p>滚轮方向基准：{@code vscroll} 原样送进服务端的 {@code AXIS_VSCROLL}（正值 = 滚轮往外推 = 内容上滚）。
     * “滚轮方向”这个设置已经在宿主 {@code DesktopView.wheelSign()} 里取过反（默认 Windows 档 = 不取反），
     * 所以这里和本机 AIDL 路径一样，<b>不许再取反一次</b>。
     */
    @Override
    public void mouse(int action, float x, float y, int buttonState, int meta,
                      float vscroll, float hscroll) {
        if (mousePassthrough) {
            enqueueInput("MOUSE " + win + " " + action + " " + x + " " + y + " "
                    + buttonState + " " + meta + " " + vscroll + " " + hscroll);
            return;
        }
        switch (action) {
            case 1:
                enqueueInput("TOUCH " + win + " 0 " + x + " " + y + " "
                        + SystemClock.uptimeMillis());
                break;
            case 2:
                enqueueInput("TOUCH " + win + " 2 " + x + " " + y + " "
                        + SystemClock.uptimeMillis());
                break;
            case 4:
                enqueueInput("MOUSE " + win + " 4 " + x + " " + y + " 0 " + meta
                        + " " + vscroll + " " + hscroll, true);
                Log.i(TAG, "rinput: wheel win=" + win + " vs=" + vscroll + " hs=" + hscroll
                        + " dir=" + (vscroll > 0 ? "up/content_back" : "down/content_fwd"));
                break;
            default:
                // hover/move：VD 里没有指针，丢弃（与本机触摸档一致）
                break;
        }
    }

    /** 键盘：{@code code} 单击（DOWN + 20ms 后 UP，按下时长与本机 TAP_HOLD_MS 一致）。 */
    @Override
    public void key(int code) {
        enqueueCtl("KEY " + win + " 0 " + code);
        // UP 也排进同一个控制面队列：队列有序，所以 DOWN 一定先落地（慢一点也不会变成“只按下没抬起”）
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                enqueueCtl("KEY " + win + " 1 " + code);
            }
        }, 20L);
    }

    /** action 0=DOWN 1=UP（带修饰键）：与本机一样直接发，不等 20ms。 */
    @Override
    public void keyInject(int action, int keyCode, int meta) {
        enqueueCtl("KEY " + win + " " + action + " " + keyCode + " " + meta);
    }

    /**
     * 异步/同步切换：远端<b>恒为流水线异步</b>（{@code ROLE input} 成功不回应答），这里只记录并打日志，
     * 不能假装它改了行为。
     */
    @Override
    public void sendAsync(boolean async) {
        Log.i(TAG, "rinput: sendAsync on=" + (async ? 1 : 0)
                + " note=远端输入面恒为流水线异步（成功不回应答，只有 ERR 回）");
    }

    @Override
    public void setMousePassthrough(boolean on) {
        if (mousePassthrough == on) return;
        mousePassthrough = on;
        Log.i(TAG, "rinput: mousePassthrough on=" + (on ? 1 : 0) + " win=" + win);
    }

    /**
     * 鼠标事件（**按真鼠标注入**，不看 {@link #mousePassthrough}）。
     *
     * <p>为什么需要这个入口：{@code mousePassthrough} 是**会话级**状态（一台设备一条会话、上面多个窗口），
     * 而远端窗口的"输入方式"是**窗口级**的。窗口 A 选鼠标、窗口 B 选触摸时，共用的 passthrough 只会被
     * 最后设置的那个决定 —— A 的按下就会退化成 TOUCH，而日志上什么也看不出来。所以窗口级的选择必须走
     * 这个不依赖共享开关的入口（{@code RemoteWindow} 的 touchDown/touchMove/touchUp 用它）。
     *
     * <p>与 {@link #mouse} 的区别只在"不降级"：动作编号、滚轮方向、不做二次取反都一样。
     */
    public void mouseInject(int action, float x, float y, int buttonState, int meta,
                            float vscroll, float hscroll) {
        enqueueInput("MOUSE " + win + " " + action + " " + x + " " + y + " "
                + buttonState + " " + meta + " " + vscroll + " " + hscroll);
    }

    /**
     * uhid 真鼠标：远端本轮<b>没有</b> uhid（{@code RemoteScreen} 只建屏+编码，Qt 版 {@code Uhid} 未 vendor）。
     * 所以固定退回绝对坐标 {@link #mouse}（只给相对增量的宿主自己维护锚点，与本机 {@code SurfaceMirror.mouseUhid}
     * 的兜底分支同一手法）。不退回的话「真鼠标」这一档在远端完全没有鼠标。
     */
    @Override
    public void mouseUhid(int buttons, float dx, float dy, float vscroll, float hscroll) {
        if (!uhidFallbackLogged) {
            uhidFallbackLogged = true;
            Log.w(TAG, "rinput: uhid 不可用 fallback=MOUSE win=" + win + " reason=远端无 Uhid");
        }
        ScreenState st = screen();
        int vw = st != null ? st.w : geomW;
        int vh = st != null ? st.h : geomH;
        if (uhidX < 0f || uhidY < 0f) {
            uhidX = vw / 2f;
            uhidY = vh / 2f;
        }
        uhidX = Math.max(0f, Math.min(vw - 1f, uhidX + dx));
        uhidY = Math.max(0f, Math.min(vh - 1f, uhidY + dy));
        if (vscroll != 0f || hscroll != 0f) {
            mouse(4, uhidX, uhidY, buttons, 0, vscroll, hscroll);
        } else if (buttons != uhidButtons) {
            int changed = buttons ^ uhidButtons;
            uhidButtons = buttons;
            mouse((buttons & changed) != 0 ? 1 : 2, uhidX, uhidY, buttons, 0, 0f, 0f);
        } else {
            mouse(3, uhidX, uhidY, buttons, 0, 0f, 0f);
        }
    }

    /**
     * 键盘通道：<b>枚举取反的唯一处</b>。
     *
     * <p>宿主接口 {@link GuestInput#setKeyMode}：<b>0 = 注入（默认）、1 = uhid 真键盘</b>；
     * 协议 {@code KMODE}（Qt 版 {@code Ctl.java}）：<b>0 = uhid、1 = 注入</b> —— 两者相反。
     * 所以线上值 = {@code 1 - mode}，并且只在这里换一次（服务端不许再翻）。
     *
     * <p>本轮<b>不发 KMODE 命令</b>：服务端没有 uhid 键盘（裁剪清单里明确），发一条永远只能生效一半的
     * 命令比不发更糟；这里改成“记下宿主意图 + 打日志说明实际走注入”，等 uhid 上远端时再把这一行接上线。
     */
    @Override
    public void setMouseScheme(String scheme) {
        // 远端注入走 app/server-remote/RemoteInject.java（另一份代码），这里的进程级
        // 鼠标语义只作用于本机虚拟屏；远端要改语义得改那份代码。
        android.util.Log.i("MacDeskRemote", "鼠标语义（远端不适用）scheme=" + scheme);
    }

    @Override
    public void setKeyMode(int mode) {
        keyMode = mode;
        int wire = mode == 1 ? 0 : 1;   // ← 唯一的取反点：AIDL 0=注入/1=uhid ↔ KMODE 0=uhid/1=注入
        Log.i(TAG, "rinput: keyMode host=" + mode + " wire=" + wire
                + " effective=inject win=" + win + " reason=远端无 uhid 键盘（不发 KMODE）");
    }

    /** 当前键盘通道意图（0=注入 1=uhid；远端恒走注入，见 {@link #setKeyMode}）。 */
    public int keyMode() {
        return keyMode;
    }

    /** 通知栏：远端没有对应命令（Qt 版 {@code NOTIF} 未 vendor），本轮不假装成功。 */
    @Override
    public void notif() {
        Log.w(TAG, "rinput: notif ok=0 win=" + win + " reason=协议无 NOTIF（等 R6 补命令）");
    }

    /** 真·重启 App：服务端 {@code LAUNCH} = force-stop + am start + 补 CSD/IDR。 */
    @Override
    public void relaunch() {
        try {
            relaunch(win);
        } catch (Throwable t) {
            Log.w(TAG, "rinput: relaunch ok=0 win=" + win + " err=" + describe(t));
        }
    }

    /**
     * 结束这块屏上的 App。
     *
     * <p>语义差异：本机只 {@code am force-stop}（屏留着），远端 {@code STOP} 是“先 force-stop 再释放屏”
     * —— 远端没有“只停 App 保留屏”的命令，所以点一次就等于把窗口收掉（与 R1 设计的告警一致）。
     */
    @Override
    public void stopApp() {
        try {
            stopApp(win);
        } catch (Throwable t) {
            Log.w(TAG, "rinput: stopApp ok=0 win=" + win + " err=" + describe(t));
        }
    }

    // ------------------------------------------------------------------ 控制面

    /**
     * 发一条**辅助控制命令**（目前是设备 tab 的 {@code APPS}/{@code ICON}），返回应答行。
     *
     * <p>为什么走这条会话：会话已经 bind 过（用户开过窗口）时，设备侧 server 的 token 属于这条会话，
     * 其它连接拿旧 token 只会被拒 —— 所以这些命令必须<b>借这条会话自己的 ctl 流</b>发，
     * 不能另开连接（USB 上更是只有一对 bulk 端点，另开就是抢端点）。
     * 串行化由 {@link #ctl(String)} 的锁保证；解析交给调用方（{@code DeviceLink}）。
     */
    public String ctlLine(String cmd) throws IOException {
        return ctl(cmd);
    }

    /** 一条控制命令（串行化：视频解码线程也会发 KEYFRAME，不能和别的命令抢同一行应答）。 */
    private String ctl(String cmd) throws IOException {
        synchronized (ctlLock) {
            if (ctl == null) throw new IOException("控制面未连接 cmd=" + cmd);
            String reply = ctl.send(cmd);
            Log.i(TAG, "rvideo: ctl cmd=\"" + cmd + "\" reply=" + oneLine(reply));
            return reply;
        }
    }

    private static int intField(String line, String key, int def) {
        if (line == null) return def;
        String pat = key + "=";
        int i = line.indexOf(pat);
        if (i < 0) return def;
        int j = i + pat.length();
        int k = j;
        while (k < line.length() && !Character.isWhitespace(line.charAt(k))) k++;
        try {
            return Integer.parseInt(line.substring(j, k));
        } catch (Throwable t) {
            return def;
        }
    }

    private static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n").trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    /** 异常压成一行（日志里必须能 grep 到原因，不能只有堆栈）。 */
    private static String describe(Throwable t) {
        String msg = t.getMessage();
        return t.getClass().getSimpleName() + ":" + (msg == null ? "-" : msg.replace('\n', ' '));
    }
}
