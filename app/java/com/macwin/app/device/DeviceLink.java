package com.macwin.app.device;

import android.content.Context;
import android.util.Log;

import com.macwin.app.adb.AdbClient;
import com.macwin.app.adb.AdbUsb;
import com.macwin.app.adb.BulkAdbTransport;
import com.macwin.app.adb.RemoteDeployer;
import com.macwin.app.remote.RemoteAudioClient;
import com.macwin.app.remote.RemoteSession;

import java.io.IOException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 一台已保存远端目标的**运行时连接**：adb 连接 + 设备侧 server + （懒建的）{@link RemoteSession}。
 *
 * <p>两条 adb 连接，各有明确职责，不要合并：
 * <ul>
 *   <li>{@link #admin} —— 用来跑 {@code shell:} 命令（列 App、读 wm size/density）以及推 dex/起 server/停 server。
 *       它是<b>短命令</b>通道，命令行一问答就结束。</li>
 *   <li>{@link RemoteSession} —— 长连接（控制面 + 输入面 + 视频面），只在真的要开窗口时才 bind。</li>
 * </ul>
 * 合并成一条会让"列 App 的 shell 流"和"控制面一行一问一答"抢同一条 adb 连接，R5 已经把这条坑写进
 * {@code RemoteDeployer.Ctl} 的注释里（控制面对流是严格一问一答，插一条 shell 就永久错位）。
 *
 * <p>所有方法都在 {@link DeviceRegistry} 的单个后台线程上调用（阻塞 IO），除了 {@code session} 的
 * 只读访问。窗口输入不走这里（见 {@link RemoteWindow}）。
 */
final class DeviceLink {

    private static final String TAG = "MacDesk";

    /**
     * 远端 VD 的长边上限。
     *
     * <p>★ 2026-11-29 修正：原来是 1600，结果**把 1920×1080 / 2560×1440 这些最常见的分辨率全部
     * 静默压成 1600×900**（面板上写着 1600×900，用户会以为"根本没有 1080p 这一档"）。
     * 那个 1600 的来历是"两块窗口同时解码 1080×2400 太重"，但它限制的是**边长**而不是面积 ——
     * 1080p 面积只有 2.07M，和 1600×900（1.44M）是同一量级，长边却刚好超线。
     *
     * <p>现在放宽到 2560：2560×1440(3.69M)、1920×1080(2.07M)、1600×2560(4.10M) 都能真生效。
     * 真机上如果某台设备编不出来，现象是 RESIZE 回 ERR + 该窗口自动降级成 REOPEN（日志可见），
     * 也可以用 {@code debug.macdesk.remote_max_side} / {@code remote_max_px} 调回旧值做 A/B。
     */
    private static final int VD_MAX_SIDE = propInt("debug.macdesk.remote_max_side", 2560);
    private static final int VD_MAX_PIXELS = propInt("debug.macdesk.remote_max_px", 4_200_000);

    /** 反射读属性（远端预算要在真机上可 A/B，不为它单独重启一次编译）。 */
    private static int propInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            int v = Integer.parseInt(String.valueOf(get.invoke(null, key, String.valueOf(def))).trim());
            return v > 0 ? v : def;
        } catch (Throwable t) {
            return def;
        }
    }
    /** USB 的握手超时（bulk 读参数 + 等待 adbd 应答；真机实测 <1s）。 */
    private static final int USB_HANDSHAKE_TIMEOUT_MS = 10000;

    private final Context ctx;
    final RemoteTarget target;

    /**
     * 设备 io 线程（{@link DeviceRegistry} 的那条单线程）。
     *
     * <p>为什么要传进来：受控 reopen（换 VD 规格）会重建整条会话，**必须与 heal/open/close 串行**，
     * 否则两条重建链会互抢设备侧 server（新 token 配旧进程 = 全链路 EOF）。而 reopen 的触发点是 UI
     * （面板里点"应用"），UI 线程不能做阻塞的 bind（{@code NetworkOnMainThreadException}），所以
     * 窗口只能把任务排回这条同一个线程，不能自建线程池。
     */
    private final java.util.concurrent.ExecutorService io;

    private AdbClient admin;
    private String token = "";
    private int serverPid;
    private RemoteSession session;

    /** 设备原生分辨率/密度（远端 VD 由它按比例缩出来）。 */
    private int nativeW = 1080, nativeH = 1920, nativeDpi = 320;
    /**
     * 远端 VD 规格：**一次定好、全程不变**（远端不支持 resize，见 RemoteSession.setSize）。
     *
     * <p>为什么要 {@code volatile}：写方是 device-io 线程的 {@link #readGeometry()}，
     * 而 UI 线程会通过 {@code DeviceRegistry.vdSpec} → {@link #vdW()} 读它去算**出生槽位**
     * （spec §8.1：开窗就用 {@code vd = 槽位/zoom}）。没有 happens-before 时首次连接边界上
     * UI 可能读到初值 720×1280 → 算出来的 VD 比例错一档。
     */
    private volatile int vdW = 720, vdH = 1280, vdDpi = 280;

    /** 已分配的 winId（从 1 起，与探针同一约定）；服务端按 winId 建屏。 */
    private int nextWinId = 1;

    /**
     * 开窗就按 zoom 算 VD（spec §8.1）的开关：{@code debug.macdesk.remote_zoom_open}，默认 1。
     * 0 → 回到旧行为（按设备规格建屏，第一帧再按“现有 VD/槽位”反推 zoom）。
     */
    static final boolean ZOOM_OPEN =
            com.macwin.app.GuestBackend.debugFlag("debug.macdesk.remote_zoom_open", true);

    /** 这台设备上开着的窗口（winId → 窗口）：会话被整条重建时要逐个把屏重开。 */
    private final java.util.Map<Integer, RemoteWindow> openWindows = new java.util.LinkedHashMap<>();

    /**
     * heal（自动重连）状态。
     *
     * <p>为什么要 heal：<b>任何人</b>在同一台设备上再 {@code bind()} 一次（R5 的探针、
     * 另一个进程、甚至用户手动重启 server）都会替换设备侧进程 —— 旧 session 的 video/ctl/input
     * 三条流立刻 EOF，而 {@code RemoteSession} 自己没有重连（探针那边是探针自己写了个 relink 循环）。
     * 桌面窗口要是没有 heal，就会永久冻结在最后一帧上（实测：`reader 退出 reason=eof frames=10`，
     * 之后 `decoded` 再也不动）。
     */
    private int healAttempts;
    private long healNotBefore;
    /** "已放弃"只打一次日志（看门狗 1s 一跳，否则放弃之后每秒刷一行）。 */
    private boolean healGaveUp;
    /** 上限：连续失败这么多次就不再自动重试（避免和另一条会话无限互踢），用户重开窗口/重连即重新计数。 */
    private static final int MAX_HEAL = 6;
    private static final long HEAL_BACKOFF_MS = 1000L;
    private static final long HEAL_BACKOFF_MAX_MS = 8000L;

    private List<RemoteApp> apps = new ArrayList<>();

    // ------------------------------------------------------------------ 全局音频（一台设备一路）

    /** 音频守护节拍：2s 一跳（比 heal 的 1s 稀疏；重启音频本身要几十到几百毫秒，没必要更密）。 */
    private static final long AUDIO_TICK_MS = 2000L;
    /**
     * 超过这么久一个音频包都没有就判“音频流死了”。
     *
     * <p>为什么是 5s：即使手机没有任何 App 在放音，REMOTE_SUBMIX 也会持续交出静音样本、编码器每 21ms
     * 出一个包，所以“安静”不等于“无包”；真的无包就是采集/解码/链路某一环卡住了。不能更短：
     * 音频面刚开/刚重启时第一包要等编码器吐 CONFIG+首帧（实测几十到几百毫秒），门限太短会把
     * “还在启动”误判成“卡死”→ off/on 反复重建（听感上是每 2s 一下“咔”）。
     */
    private static final long AUDIO_IDLE_MS = 5000L;
    /** 连续重启上限：到了就放弃并只打一次日志（没有 Opus 编码器的设备不能被无限重试刷爆 logcat）。 */
    private static final int MAX_AUDIO_RESTART = 3;
    private static final long AUDIO_RETRY_BACKOFF_MS = 1000L;
    /** 退避上限：1s → 2s → 4s（第 4 次就到了上限，与 MAX_AUDIO_RESTART 对齐）。 */
    private static final long AUDIO_RETRY_BACKOFF_MAX_MS = 4000L;

    /** {@code --es audio on}：调试强制开（没有窗口也开，用于单独验设备侧采集/放音）。 */
    private boolean audioForced;
    /** 上一跳算出来的期望态：只用来保证 0→1 / 1→0 的日志各只打一次。 */
    private boolean audioWanted;
    private long audioTickAt;
    private long audioLastFrames;
    private long audioNotBefore;
    private int audioRestarts;
    private boolean audioGaveUp;

    DeviceLink(Context ctx, RemoteTarget target, java.util.concurrent.ExecutorService io) {
        this.ctx = ctx;
        this.target = target;
        this.io = io;
    }

    // ------------------------------------------------------------------ 连 / 断

    /**
     * 建连：adb → 推 dex → 起 server → 控制面就绪 → 读设备原生几何。
     *
     * <p>失败时把<b>设备侧日志尾部</b>拼进异常信息（{@link RemoteDeployer#logTail}）：
     * "连不上"这三个字对排查没有任何用，真正的原因（dex 校验失败 / app_process 崩 / 端口占用）只在那边。
     */
    void open() throws IOException {
        long t0 = System.currentTimeMillis();
        admin = openAdmin();
        try {
            byte[] dex = RemoteDeployer.readDexAsset(ctx);
            RemoteDeployer.pushDex(admin, dex);
            RemoteDeployer.verifyDex(admin, dex);
            token = RemoteDeployer.newToken();
            serverPid = RemoteDeployer.start(admin, token);
            if (serverPid <= 0) {
                throw new IOException("设备侧 server 没起来 pid=0，日志尾部：\n" + RemoteDeployer.logTail(admin));
            }
            RemoteDeployer.Ctl ctl;
            try {
                ctl = RemoteDeployer.waitReady(admin, token, 20000);
            } catch (IOException e) {
                // 「ERR token 不匹配」= 上一条链路（或探针）留下的旧进程还在监听 27901，它先应答了。
                // start() 已经按名字杀过它，但进程退到端口释放之间有一段窗口期；这里**必须重试一次**，
                // 否则一次正常连接会被判成 FAILED（实测：同一台靶机连第二次就报这个，用户看到"连不上"）。
                if (e.getMessage() == null || !e.getMessage().contains("ERR token")) throw e;
                Log.w(TAG, "rdevice: ready 撞到旧进程（ERR token）→ 杀掉重起一次 target=" + target.key());
                RemoteDeployer.stop(admin);
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                token = RemoteDeployer.newToken();
                serverPid = RemoteDeployer.start(admin, token);
                if (serverPid <= 0) {
                    throw new IOException("设备侧 server 没起来 pid=0（重试后），日志尾部：\n"
                            + RemoteDeployer.logTail(admin));
                }
                ctl = RemoteDeployer.waitReady(admin, token, 20000);
            }
            Log.i(TAG, "rdevice: connect ok=1 target=" + target.key() + " pid=" + serverPid
                    + " port=" + RemoteDeployer.PORT + " token_len=" + token.length()
                    + " cost_ms=" + (System.currentTimeMillis() - t0));
            // 控制面这条流只用来确认"server 就绪"：马上关掉，免得和后面 RemoteSession 的 ctl 抢
            try {
                ctl.close();
            } catch (Throwable ignore) {
            }
            readGeometry();
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException(t.getClass().getSimpleName() + ":" + t.getMessage(), t);
        }
    }

    /**
     * 建 admin 连接（两条传输的分岔点，全仓就这一处）。
     *
     * <p>USB 走 {@link AdbUsb#open}：枚举 → 权限复查 → claimInterface → {@link BulkAdbTransport}，
     * 然后交给 {@link AdbClient#openShared} 登记成共享连接 —— 因为 adbd 的 USB gadget 只有
     * <b>一对</b> bulk 端点，admin 与 {@code RemoteSession} 必须在**同一条** AdbConnection 上
     * 开两条流；第二条连接会抢同一对端点（互相偷包）。
     *
     * <p>失败原因必须能直接告诉用户下一步点哪里（未授权 / 已拔出 / 没有 adb 接口），
     * 这三句会原样进 {@code target.lastError} 并显示在设备行上。
     */
    private AdbClient openAdmin() throws IOException {
        if (!target.isUsb()) {
            return AdbClient.connect(ctx, target.host, target.port, 5000);
        }
        if (!UsbDevices.hostSupported(ctx)) {
            throw new IOException("本机不支持 USB host 模式（android.hardware.usb.host），无法接管 OTG 设备");
        }
        AdbUsb.Candidate cand = null;
        for (AdbUsb.Candidate c : AdbUsb.findCandidates(ctx)) {
            if (UsbDevices.matches(target, c.device)) {
                cand = c;
                break;
            }
        }
        if (cand == null) {
            throw new IOException("USB 设备不在列表：" + target.key()
                    + "（已拔出，或没有 class=0xff/0x42/0x01 的 adb 接口）");
        }
        if (!cand.isGranted(ctx)) {
            throw new IOException("USB 未授权：" + target.key()
                    + "（在设备 tab 里点这台设备的「授权」）");
        }
        // 共享连接的 key 带 bus-dev：同型号且没有序列号的两台设备必须区分开（真机实测 serial=?）
        String nowBus = UsbDevices.busDev(cand.device.getDeviceName());
        if (!target.busDev.isEmpty() && !target.busDev.equals(nowBus)) {
            // 预检（DeviceRegistry.usbPreflight）之后到真正 open 之间又重枚举了一次：
            // 旧连接已经在预检里 unshare 过，这里只把登记值跟到最新，避免用错误的 key 建共享连接
            Log.w(TAG, "usb: 重枚举(连接时补充) old=" + target.busDev + " new=" + nowBus
                    + " reauth=0 reconnect=1 target=" + target.key());
        }
        target.busDev = nowBus;
        BulkAdbTransport transport = AdbUsb.open(ctx, cand, USB_HANDSHAKE_TIMEOUT_MS);
        AdbClient c = AdbClient.openShared(ctx, transport, target.adbHost(), target.adbPort(),
                USB_HANDSHAKE_TIMEOUT_MS);
        Log.i(TAG, "rdevice: usb admin ok=1 target=" + target.key()
                + " share_key=" + AdbClient.shareKey(target.adbHost(), target.adbPort())
                + " bus_dev=" + target.busDev
                + " transport=" + transport.describe());
        return c;
    }


    /** 设备原生分辨率/密度 → 远端 VD 规格（等比缩到 VD_MAX_SIDE/VD_MAX_PIXELS 以内，密度同步缩）。 */
    private void readGeometry() {
        try {
            String size = admin.shell("wm size", 6000);
            String dens = admin.shell("wm density", 6000);
            Log.i(TAG, "rdevice: geometry raw target=" + target.key()
                    + " size=\"" + oneLine(size) + "\" density=\"" + oneLine(dens) + "\"");
            int[] wh = parseSize(size);
            if (wh != null) {
                nativeW = wh[0];
                nativeH = wh[1];
            }
            int d = parseDensity(dens);
            if (d > 0) nativeDpi = d;
        } catch (Throwable t) {
            Log.w(TAG, "rdevice: geometry 读取失败 target=" + target.key()
                    + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage() + " 用缺省 " + nativeW + "x" + nativeH + "@" + nativeDpi);
        }
        float f = 1f;
        int mx = Math.max(nativeW, nativeH);
        if (mx > VD_MAX_SIDE) f = VD_MAX_SIDE / (float) mx;
        long px = (long) Math.round(nativeW * f) * Math.round(nativeH * f);
        if (px > VD_MAX_PIXELS) f *= (float) Math.sqrt((double) VD_MAX_PIXELS / px);
        vdW = Math.max(2, Math.round(nativeW * f / 2f) * 2);      // 偶数：编码器按 4:2:0 对齐
        vdH = Math.max(2, Math.round(nativeH * f / 2f) * 2);
        vdDpi = Math.max(120, Math.round(nativeDpi * f));
        Log.i(TAG, "rdevice: vd 规格 target=" + target.key()
                + " vd=" + vdW + "x" + vdH + "@" + vdDpi + " native=" + nativeW + "x" + nativeH + "@" + nativeDpi
                + " scale=" + String.format(java.util.Locale.US, "%.3f", f));
    }

    private static int[] parseSize(String s) {
        if (s == null) return null;
        // "Physical size: 1080x2400"（可能还有一行 "Override size:"，覆盖值优先）
        int[] out = null;
        for (String line : s.split("\n")) {
            int i = line.indexOf(':');
            if (i < 0) continue;
            String v = line.substring(i + 1).trim();
            int x = v.indexOf('x');
            if (x <= 0) continue;
            try {
                int w = Integer.parseInt(v.substring(0, x).trim());
                int h = Integer.parseInt(v.substring(x + 1).trim());
                if (w > 0 && h > 0) out = new int[]{w, h};
            } catch (Throwable ignore) {
            }
        }
        return out;
    }

    private static int parseDensity(String s) {
        if (s == null) return -1;
        int out = -1;
        for (String line : s.split("\n")) {
            int i = line.indexOf(':');
            if (i < 0) continue;
            try {
                out = Integer.parseInt(line.substring(i + 1).trim());
            } catch (Throwable ignore) {
            }
        }
        return out;
    }

    /** 关掉这台的运行态：停设备侧 server（不留僵尸）+ 关两条连接。 */
    void close() {
        if (auxCtl != null) {
            try {
                auxCtl.close();
            } catch (Throwable ignore) {
            }
            auxCtl = null;
        }
        RemoteSession s = session;
        session = null;
        // 断开前先把音频关掉（顺序无先后但语义要对）：AUDIO off 让设备侧停采集 + 释放 AudioRecord，
        // 手机立刻恢复外放；即使这条命令没来得及发，设备侧还有“最后一条连接断开就停采集”的兜底
        // （见 RemoteAudio.disconnect）—— 手机整机变哑是不可接受的事故，两道保险都要留。
        audioForced = false;
        audioWanted = false;
        if (s != null && s.isConnected()) {
            // 链路还活着才值得发这一句（死链上 ctl 会等到超时，把“断开”按钮卡住 30s）；
            // 链路已经断了的话，下面 release() 关流就等于设备侧的“最后一条连接断开 → 停采集”。
            try {
                if (s.isAudioOn()) s.audioOff();
            } catch (Throwable t) {
                Log.w(TAG, "raud: off 失败（断开路径） target=" + target.key() + " err=" + t.getMessage());
            }
        }
        if (s != null) {
            try {
                s.release();          // 里面会 RemoteDeployer.stop(client) + 关 adb
            } catch (Throwable t) {
                Log.w(TAG, "rdevice: session release 失败 target=" + target.key() + " err=" + t.getMessage());
            }
        }
        if (admin != null) {
            try {
                RemoteDeployer.stop(admin);
            } catch (Throwable ignore) {
            }
            try {
                admin.close();
            } catch (Throwable ignore) {
            }
            admin = null;
        }
        if (target.isUsb()) {
            // 共享连接的唯一出口（USB）：两个门面都关掉之后必须注销登记，
            // 否则下一次 connect 会命中一条死连接（看起来登记着、实际上读不到任何数据）。
            AdbClient.unshare(AdbClient.shareKey(target.adbHost(), target.adbPort()));
        }
        // 链路已经没了：还开着的窗口必须告诉宿主关掉（否则用户看到的是永远定格的画面 +
        // 一个点不动的任务栏按钮）。这里只发通知，不动 openWindows 表 —— 收表由窗口自己的
        // 关闭流程（DesktopView → release()）完成。
        java.util.List<RemoteWindow> lost;
        synchronized (openWindows) {
            lost = new ArrayList<>(openWindows.values());
        }
        for (RemoteWindow w : lost) {
            Log.i(TAG, "rdevice: link_lost → 通知窗口关闭 target=" + target.key() + " win=" + w.winId);
            w.notifyLinkLost();
        }
        Log.i(TAG, "rdevice: disconnect ok=1 target=" + target.key() + " pid=" + serverPid
                + " transport=" + target.transportName() + " windows_notified=" + lost.size());
    }

    // ------------------------------------------------------------------ 会话 / 窗口

    /**
     * 懒建 {@link RemoteSession}。
     *
     * <p><b>注意</b>：{@code bind()} 会重推 dex 并重启设备侧 server（新 token），所以第一次开窗口时
     * 会看到 server pid 变化 —— 这是设计，不是 bug：登录态/已开屏都在设备侧进程里，换 token 必须换进程。
     * 因此**只能有一份 session**，第二个窗口只是同一 session 上的另一个 winId。
     */
    private RemoteSession session() throws IOException {
        if (session != null && session.isConnected()) return session;
        if (session != null) {
            // 旧会话已断（视频流 EOF 之后没人 heal 过，比如所有窗口都关掉了）：
            // 必须显式收尾，否则它的 adb 连接 + 3 条流线程会一直挂着（每开一次新窗口泄漏一套）。
            try {
                session.release();
            } catch (Throwable t) {
                Log.w(TAG, "rdevice: 旧会话收尾失败 target=" + target.key() + " err=" + t.getMessage());
            }
            session = null;
        }
        // USB 用 adbHost()/adbPort()（带 bus-dev）—— 必须与 AdbClient.openShared 登记的
        // shareKey 完全一致，差一个字符就会变成"新建第二条连接"（USB 上等于两个连接抢同一对端点）
        //
        // ★ 2026-11-28（真机实测）：共享连接在**最后一个门面关掉**时会被注销并关闭
        //   （AdbClient.close refs=0 → SHARED.remove + conn.close）。把所有窗口都关掉之后
        //   admin 也退完了引用，于是再开窗时只剩一条 "usb:… + port 0" 的路径 →
        //   connect 抛 `port 不合法: 0`，用户看到的是设备行报 "0:不合法"，而设备仍显示"已连接"。
        //   这里必须先**重建 USB 传输**（重新枚举 + claim + openShared）再建会话。
        if (target.isUsb() && !AdbClient.hasShared(target.adbHost(), target.adbPort())) {
            Log.w(TAG, "rdevice: USB 共享连接已释放（所有窗口关过）→ 重建传输再开会话 target="
                    + target.key());
            if (admin != null) {
                try {
                    admin.close();
                } catch (Throwable ignore) {
                }
                admin = null;
            }
            admin = openAdmin();
        }
        RemoteSession s = new RemoteSession(ctx, target.adbHost(), target.adbPort());
        s.bind();
        session = s;
        adoptSessionToken(s.token(), "bind");
        Log.i(TAG, "rdevice: session bind ok=1 target=" + target.key()
                + " generation=" + s.generation() + "（设备侧 server 已换 pid）");
        return s;
    }

    synchronized List<RemoteApp> apps() {
        return apps;
    }

    /**
     * 列设备上可启动的 App（pkg + activity + **目标设备本地化的 label**）。
     *
     * <p>走设备侧 {@code APPS} 命令分页拉（每页 {@link #APPS_PAGE} 条）：标签必须在**目标设备**上取
     * （{@code PackageManager.getApplicationLabel}），宿主拿本机的包表查不到对端的 App，
     * 而按包名末段截断会得到 {@code browser/camera/contacts} 这种英文段 —— 用户要的是「浏览器/相机/联系人」。
     * 协议字段用 {@code \u0001}、记录用 {@code \u0002}，因为中文 label 里可能有空格。
     *
     * <p>排序：与本机开始菜单一致，用 {@code Collator.getInstance(Locale.CHINA)} 按 label 排
     * （不用 {@code String.compareTo} 的 UTF-16 序）。服务端只负责枚举，不排序。
     */
    List<RemoteApp> listApps() throws IOException {
        List<RemoteApp> out = new ArrayList<>();
        int offset = 0;
        int total = -1;
        while (offset >= 0 && out.size() < APPS_MAX) {
            String line = ctlLine("APPS " + offset + " " + APPS_PAGE);
            // OK apps <total> <next|-1> [<pkg>\u0001<activity>\u0001<label>(\u0002…)]
            int p3 = -1;
            for (int i = 0, from = 0; i < 3; i++) {
                p3 = line.indexOf(' ', from);
                if (p3 < 0) throw new IOException("APPS 应答不认识 line=" + line);
                from = p3 + 1;
            }
            String[] head = line.substring(0, p3).split(" ");
            if (head.length != 3 || !"OK".equals(head[0]) || !"apps".equals(head[1])) {
                throw new IOException("APPS 应答不认识 line=" + line);
            }
            String rest = line.substring(p3 + 1);          // "<next> [<rec>…]"
            int sp4 = rest.indexOf(' ');
            String nextTok = sp4 < 0 ? rest : rest.substring(0, sp4);
            String payload = sp4 < 0 ? "" : rest.substring(sp4 + 1);
            int next;
            try {
                total = Integer.parseInt(head[2]);
                next = Integer.parseInt(nextTok);
            } catch (Throwable t) {
                throw new IOException("APPS 应答头不合法 line=" + line);
            }
            if (next >= 0 && next <= offset) {
                // 服务端不前进 = 协议坏了：不能在这里无限翻页把 device-io 线程占死
                throw new IOException("APPS 分页不前进 offset=" + offset + " next=" + next);
            }
            offset = next;
            if (!payload.isEmpty()) {
                for (String rec : payload.split("\u0002")) {
                    if (rec.isEmpty()) continue;
                    String[] f = rec.split("\u0001", 3);
                    if (f.length < 3 || f[0].isEmpty()) continue;
                    String pkg = f[0];
                    String act = f[1];
                    String label = f[2];
                    out.add(new RemoteApp(pkg, act, label));
                    if (out.size() >= APPS_MAX) break;
                }
            }
        }
        final Collator coll = Collator.getInstance(Locale.CHINA);
        Collections.sort(out, new Comparator<RemoteApp>() {
            @Override
            public int compare(RemoteApp a, RemoteApp b) {
                int c = coll.compare(a.label, b.label);
                return c != 0 ? c : a.pkg.compareTo(b.pkg);
            }
        });
        synchronized (this) {
            apps = out;
        }
        Log.i(TAG, "rdevice: apps target=" + target.key() + " count=" + out.size()
                + " total=" + total + " sort=label(first=" + (out.isEmpty() ? "-" : out.get(0).label)
                + ") has_settings=" + (hasPkg("com.android.settings") ? 1 : 0));
        // 验收采样：证明 label 真的来自对端 PackageManager（真机 zh-CN 应是「浏览器/相机/联系人」）
        for (int i = 0; i < Math.min(3, out.size()); i++) {
            Log.i(TAG, "rdevice: apps sample=" + out.get(i).pkg + " label=" + out.get(i).label);
        }
        return out;
    }

    private boolean hasPkg(String pkg) {
        for (RemoteApp a : apps) if (a.pkg.equals(pkg)) return true;
        return false;
    }

    // ------------------------------------------------------------------ 辅助控制面（APPS / ICON）

    /** 清单分页大小（与服务端 {@code RemoteApps.PAGE} 一致：一行 8192 字节，20 条中文记录足够小）。 */
    private static final int APPS_PAGE = 20;
    /** 清单上限（与服务端 {@code RemoteApps.MAX_APPS} 一致）。 */
    private static final int APPS_MAX = 80;

    /**
     * 辅助控制面流（{@code APPS}/{@code ICON} 一问一答）。
     *
     * <p>为什么不用 {@link #session()} 的 ctl：看 App 列表时窗口一个都没开，session 还没 bind；
     * 而 {@code session()} 的 bind 会<b>重推 dex、重启设备侧 server</b>（token 换新），为了列 App/拉图标去
     * bind 等于把用户已经开着的窗口全打断。所以这些命令走 {@code admin} 上另开的一条 ctl 流：
     * Wi-Fi 是同一台设备的又一条 TCP 流，USB 是 {@code AdbClient.openShared} 那条连接上的多路复用流
     * —— 两种传输都<b>不新建 adb 连接</b>（USB gadget 只有一对 bulk 端点，新建连接会互相偷包）。
     *
     * <p>会话已经 bind 之后设备侧 token 属于会话，此时改借会话自己的 ctl 流（{@link RemoteSession#ctlLine}）。
     */
    private RemoteDeployer.Ctl auxCtl;
    /** 非空 = 这条辅助通道已经不可用（token 过期/服务端没起）：调用方整轮收手，不逐条重试。 */
    private String auxCtlFail = "";

    /** 辅助通道是否已断（单条命令失败不算断：那是服务端回的 ERR）。 */
    boolean auxCtlBroken() {
        return !auxCtlFail.isEmpty();
    }

    /**
     * 采纳会话刚生成的新 token。
     *
     * <p>{@code RemoteSession.bind()} 每次都用**新 token** 重启设备侧 server，所以本链路上那条
     * 辅助控制面（{@link #auxCtl}）手里的是旧 token，继续用只会被拒（"ERR token 不匹配"）。
     * 这里就地把它作废，下一条 {@link #ctlLine} 会用新 token 重连。
     */
    private void adoptSessionToken(String newToken, String why) {
        if (newToken == null || newToken.isEmpty() || newToken.equals(token)) return;
        Log.i(TAG, "rdevice: 采纳会话 token why=" + why + " target=" + target.key()
                + "（旧辅助控制面作废，下条命令用新 token 重连）");
        token = newToken;
        auxCtlFail = "";
        RemoteDeployer.Ctl old = auxCtl;
        auxCtl = null;
        if (old != null) {
            try {
                old.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 发一条辅助命令（只在 device-io 线程上调用，串行：一次一条）。 */
    private String ctlLine(String cmd) throws IOException {
        RemoteSession s = session;
        if (s != null && s.isConnected()) {
            try {
                return s.ctlLine(cmd);
            } catch (IOException e) {
                // ★ 2026-11-28（用户要求：会话断了要自动重建）：
                //   控制面还健康 = 服务端回的 ERR（业务失败），直接抛；
                //   控制面已经不健康（poisoned / 对端关）→ 整条重建后再试一次。
                if (s.isConnected()) throw e;
                Log.w(TAG, "rdevice: 控制面已断（" + s.ctlState() + "）→ 自动重建会话 target="
                        + target.key() + " cmd=\"" + cmd + "\" err=" + e.getMessage());
                rebuildSession("ctl " + e.getMessage());
                return ctlLine(cmd);            // 重建后重试一次（再失败就向上报）
            }
        }
        if (!auxCtlFail.isEmpty()) {
            throw new IOException("控制面不可用 reason=" + auxCtlFail);
        }
        if (auxCtl == null) {
            try {
                auxCtl = RemoteDeployer.connect(admin, token, "ctl", 8000);
            } catch (IOException e) {
                auxCtlFail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw e;
            }
            Log.i(TAG, "rdevice: aux ctl ok=1 target=" + target.key() + " role=ctl");
        }
        try {
            return auxCtl.send(cmd);
        } catch (IOException e) {
            // 读超时/EOF 之后这条流已经 poisoned（见 RemoteDeployer.Ctl）：换新流也没用，
            // 因为设备侧 server 可能已经被 session bind 换掉（旧 token 只会一直被拒）
            auxCtlFail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            try {
                auxCtl.close();
            } catch (Throwable ignore) {
            }
            auxCtl = null;
            throw e;
        }
    }

    /**
     * 确保 USB 共用连接还登记着；已被释放（refs 归零被关）就先重建传输。
     *
     * <p>★ 2026-11-28（真机实测）：共用连接在**最后一个门面关掉**时会被注销并关闭
     * （{@code AdbClient.close} refs=0 → SHARED.remove + conn.close）。所有窗口关过后再开窗，
     * 就只剩一条 {@code usb:… + port 0} 的路径 → 报 {@code port 不合法: 0}（用户看到的 "0:不合法"）。
     * 所以开窗前 / 重建会话前都必须先过这一步。
     */
    private void ensureUsbShare() throws IOException {
        if (!target.isUsb()) return;
        if (AdbClient.hasShared(target.adbHost(), target.adbPort())) return;
        Log.w(TAG, "rdevice: USB 共享连接已释放 → 重建传输 target=" + target.key());
        if (admin != null) {
            try {
                admin.close();
            } catch (Throwable ignore) {
            }
            admin = null;
        }
        admin = openAdmin();
    }

    /**
     * 取一个 App 的图标 PNG（只在 device-io 线程上调用，串行：一次一个包）。
     *
     * @throws IOException 这个包取不到（服务端 ERR）或通道已断（见 {@link #auxCtlBroken()}）
     */
    byte[] iconPng(String pkg) throws IOException {
        String line = ctlLine("ICON " + pkg);
        // OK icon <pkg> <bytes> <base64>
        String[] f = line.split(" ", 5);
        if (f.length < 5 || !"OK".equals(f[0])) throw new IOException("ICON 应答不认识 line=" + line);
        int want;
        try {
            want = Integer.parseInt(f[3]);
        } catch (Throwable t) {
            throw new IOException("ICON 应答长度不合法 line=" + f[3]);
        }
        byte[] png = android.util.Base64.decode(f[4], android.util.Base64.NO_WRAP);
        if (want != png.length) {
            throw new IOException("ICON 长度不符 pkg=" + pkg + " want=" + want + " got=" + png.length);
        }
        return png;
    }

    /**
     * 在这台设备上开一个窗口：分配 winId → 服务端建可信 VD + am start。
     *
     * <p><b>VD 的像素按 zoom 算</b>（spec §8.1）：{@code vd = clampSpec(出生槽位 / zoom)}，
     * 与本机 {@code VirtualAppDisplay} 同一个公式（VD = 槽位/zoom）。为什么不沿用设备原生缩出来的
     * {@link #vdW}/{@link #vdH}：那份规格跟窗口尺寸无关（1080×1920 的屏恒得 720×1600），于是
     * 50% 缩放的窗口里只有一半内容，而面板显示的"渲染缩放"是第一帧反推出来的怪值。
     *
     * <p>窗口矩形在 OPEN 这一瞬还没生成（OPEN 是“点 App 行”发起的异步动作），所以 {@code slotW/slotH}
     * 是 {@code DesktopView.remoteBirthSlot} 按出生几何算的估算。估偏了不会卡住：第一帧
     * {@code RemoteWindow.layout} 会拿真实槽位反算，锁定分辨率关闭时补一次 LIVE RESIZE
     * （不重启对端 App，日志有 {@code remote: resize 开始/完成}）。
     *
     * <p>回滚开关 {@code debug.macdesk.remote_zoom_open=0} → 按旧的设备规格建屏，zoom 由第一帧反推。
     *
     * @param slotW/slotH 出生窗口的槽位估算（像素，{@code <8} 视为未知 → 走旧行为）
     * @param zoomPct     开窗用的缩放百分比（per-app 配置；无配置就是 50）
     */
    RemoteWindow openWindow(RemoteApp app, int slotW, int slotH, int zoomPct) throws IOException {
        RemoteSession s = session();
        int id = nextWinId++;
        long t0 = System.currentTimeMillis();
        int zoom = Math.max(com.macwin.app.GuestBackend.ZOOM_MIN,
                Math.min(com.macwin.app.GuestBackend.ZOOM_MAX, zoomPct));
        boolean zoomOpen = ZOOM_OPEN && slotW >= 8 && slotH >= 8;
        // 不要写回 vdW/vdH：那是**设备级**缺省规格（其它窗口/受控 reopen 的起点），窗口自己的规格在 w 上
        int vw = vdW, vh = vdH;
        if (zoomOpen) {
            float k = zoom / 100f;
            int[] c = clampSpec(Math.round(slotW / k), Math.round(slotH / k));
            vw = c[0];
            vh = c[1];
        }
        s.createDisplay(id, vw, vh, vdDpi, app.pkg, app.activity, 0);
        RemoteWindow w = new RemoteWindow(this, s, id, vw, vh, vdDpi, app, target.label);
        if (zoomOpen) w.seedZoomOnOpen(zoom, slotW, slotH);
        synchronized (openWindows) {
            openWindows.put(id, w);
        }
        Log.i(TAG, "rdevice: open window target=" + target.key() + " win=" + id
                + " pkg=" + app.pkg + " act=" + app.activity + " vd=" + vw + "x" + vh + "@" + vdDpi
                + " slot_est=" + slotW + "x" + slotH + " zoom=" + zoom + "%"
                + " path=" + (zoomOpen ? "zoom_open" : "legacy_vd")
                + " cost_ms=" + (System.currentTimeMillis() - t0));
        // 窗口数 0→1：这台设备的全局音频开起来（规则与守护见 audioSync）
        audioSync("开窗");
        return w;
    }

    /** 窗口关掉后从表里摘掉（关窗自己会调）。 */
    void forgetWindow(RemoteWindow w) {
        boolean empty;
        synchronized (openWindows) {
            openWindows.remove(w.winId);
            empty = openWindows.isEmpty();
        }
        // 1→0 必须“立刻”关（用户会马上去听手机有没有恢复外放），而关窗这条路径在 UI 线程上，
        // 不能在这里发 ctl（socket 写 → NetworkOnMainThreadException），所以排回 device-io 线程。
        // io 是单线程：这一条一定排在当前开/关链之后执行，不会被其它操作插队。
        if (empty) {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    audioSync("关窗");
                }
            });
        }
    }

    // ------------------------------------------------------------------ resize 队列（每设备一条线程）

    /** 一条待发的 RESIZE（同一窗口只留**最新**一条，见 {@link #submitResize}）。 */
    private static final class ResizeJob {
        final RemoteWindow win;
        final int w, h, dpi;
        final long queuedAtMs;

        ResizeJob(RemoteWindow win, int w, int h, int dpi) {
            this.win = win;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.queuedAtMs = android.os.SystemClock.uptimeMillis();
        }
    }

    /** 待发队列：按 winId 去重（写入保持首次入队顺序 → 不同窗口之间先来先做）。 */
    private final java.util.LinkedHashMap<Integer, ResizeJob> resizePending =
            new java.util.LinkedHashMap<>();
    /** 本设备的 resize 线程（懒建，daemon）。 */
    private Thread resizeThread;

    /**
     * 把一次 RESIZE 排进**本设备自己**的 resize 线程（spec §8.3）。
     *
     * <p>为什么不能再用宿主级单线程：那样两台设备同时改分辨率会被排成 A→B 的串行
     * （总耗时 ≈ sum），而在用户看来那是两件互不相关的事（验收 A11）。
     *
     * <p>为什么仍是“一台设备一条线程”而不是一个窗口一条：同一条连接的控制面是<b>严格一问一答</b>的
     * seq 协议（{@code RemoteSession.ctl} 的锁就是这个约束），并发只会让应答串位。
     *
     * <p>为什么同一窗口只留最新：拖动/滑条会连发一大批目标尺寸，每个中间值都没意义，
     * 而每发一条都要让对端重建一次编码器（100~500ms 空窗）。丢弃只在**还没开始**的那一段生效 ——
     * 已经在跑的那一条不会被打断（打断就是“屏在事务中间”，比慢一点危险得多）。
     *
     * <p>输入面不经过这条队列：{@code TOUCH}/{@code MOUSE} 走 {@code ROLE input} 独立流 + 独立线程，
     * 也不拿 ctl 锁 → resize 再慢也不会顶住拖拽/悬停（验收 A12）。
     * 注：{@code TAP}/{@code KEY} 需要应答，仍走控制面队列（与 resize 同队串行）—— 这也是 A12
     * 的判据只写 TOUCH/MOUSE 的原因。
     */
    void submitResize(RemoteWindow w, int rw, int rh, int rdpi) {
        synchronized (resizePending) {
            resizePending.put(w.winId, new ResizeJob(w, rw, rh, rdpi));
            if (resizeThread == null) {
                resizeThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        resizeLoop();
                    }
                }, "remote-resize-" + target.key());
                resizeThread.setDaemon(true);
                resizeThread.start();
            }
            resizePending.notifyAll();
        }
    }

    /** resize 线程主循环：取一条（同窗口已是最新）→ 串行跑完 → 再取。 */
    private void resizeLoop() {
        try {
            while (true) {
                ResizeJob job;
                synchronized (resizePending) {
                    while (resizePending.isEmpty()) {
                        try {
                            resizePending.wait();
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                    java.util.Iterator<ResizeJob> it = resizePending.values().iterator();
                    job = it.next();
                    it.remove();
                }
                long waited = android.os.SystemClock.uptimeMillis() - job.queuedAtMs;
                synchronized (openWindows) {
                    if (!openWindows.containsKey(job.win.winId)) {
                        // 排队期间窗口已经关了：服务端那块屏已随 STOP 一起收掉，再发 RESIZE 只会换来一条
                        // ERR（还会把这个已经不存在的窗口标成 resizeBroken）
                        Log.i(TAG, "remote: resize 跳过 win=" + job.win.winId
                                + " reason=window_closed cost_ms=" + waited);
                        continue;
                    }
                }
                try {
                    job.win.runResize(job.w, job.h, job.dpi, waited);
                } catch (Throwable t) {
                    Log.w(TAG, "remote: resize ok=0 win=" + job.win.winId
                            + " req=" + job.w + "x" + job.h + "@" + job.dpi
                            + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                }
            }
        } finally {
            // 线程不管因为什么退出（Error / 中断），都必须把句柄清掉：否则下次 submitResize
            // 看到 resizeThread != null 就永不再建线程，之后所有 RESIZE 静默丢掉且没有一行日志。
            final int pending;
            synchronized (resizePending) {
                resizeThread = null;
                pending = resizePending.size();
            }
            Log.i(TAG, "remote: resize 线程退出 target=" + target.key() + " pending=" + pending
                    + "（下次提交会重建线程）");
        }
    }

    // ------------------------------------------------------------------ 换 VD 规格 / 对端旋转

    /**
     * 按窗口当前宽高比重建这块屏（**显式动作**：等于把对端 App 重启一遍）。
     *
     * <p>像素面积不变、密度不变，只把宽高比换成窗口的（偶数对齐 + 夹到服务端的合法域）：
     * 重建后 fit/crop 等价（VD 比例 == 窗口比例），画面 1:1。
     *
     * <p>绝不在拖动/动画里自动调（拖动只改视口，见 {@code remote: resize window-only}）。
     */
    void reopenWindow(RemoteWindow w, int slotW, int slotH, String reason) {
        int[] spec = vdSpecForAspect(slotW, slotH, w.vdW, w.vdH);
        doReopen(w, spec[0], spec[1], w.dpi, reason, " slot=" + slotW + "x" + slotH);
    }

    /**
     * 显式规格重建（面板「改分辨率 / 密度」）：w/h 夹到服务端合法域、dpi 夹到 72..960。
     *
     * <p>只在设备 io 线程上调（由 {@link #queueReopenSpec} 排进来）。
     */
    void reopenSpec(RemoteWindow w, int nw, int nh, int nd, String reason) {
        doReopen(w, nw, nh, nd, reason, "");
    }

    /**
     * 把一次受控 reopen 排到设备 io 线程（**任意线程可调**：面板/广播都从 UI 线程来）。
     *
     * <p>为什么不自建线程：重建会话必须与 heal/open/close 串行（同一个设备侧 server 只能有一个主人），
     * 这条串行队列就是 {@link DeviceRegistry} 的 {@code device-io} 单线程（构造时传进来的 {@code io}）。
     */
    void queueReopenSpec(final RemoteWindow w, final int nw, final int nh, final int nd,
                         final String reason) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    reopenSpec(w, nw, nh, nd, reason);
                } catch (Throwable t) {
                    Log.w(TAG, "remote: reopen ok=0 reason=" + reason + " win=" + w.winId
                            + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                }
            }
        });
    }

    /**
     * 换 VD 规格的**公共落地**：先把新规格写进窗口（重建链按 {@code w.vdW/vdH/dpi} 建屏），
     * 再整条重建会话。
     *
     * <p>为什么三种来源（按窗口比例 {@code profile}/{@code debug}、面板显式规格 {@code spec}）
     * 共用这一条：服务端的视频面按**连接**去重 CSD（{@code RemoteVideo} 的 {@code csdSent}），
     * 同一个 winId 在一条连接上只发一次 CONFIG。同会话换屏之后新解码器永远等不到 CSD → 永久 0 帧
     * （实测：dest 后 {@code dropped=36 decoded=0}，服务端却一直在 {@code encoder idr}）。
     * 所以换规格只能换连接，而换连接就等于整条会话重建（{@link #rebuildSession}）。
     *
     * <p>副作用（必须日志里说清楚）：视频连接是**每设备一条**，所以该设备上所有窗口都会被重开一遍，
     * 对端 App 会被重启。
     */
    private void doReopen(RemoteWindow w, int reqW, int reqH, int reqDpi, String reason,
                          String extra) {
        int ow = w.vdW, oh = w.vdH, od = w.dpi;
        int[] c = clampSpec(reqW, reqH);
        int nd = clampDpi(reqDpi);
        if (c[0] == ow && c[1] == oh && nd == od) {
            Log.i(TAG, "remote: reopen skip=1 reason=" + reason + " win=" + w.winId
                    + " vd=" + ow + "x" + oh + "@" + od + extra + "（规格没变，不动 App）");
            return;
        }
        int n;
        synchronized (openWindows) {
            n = openWindows.size();
        }
        // 新规格先落到窗口上：紧接着的重建链用 w.vdW/vdH/dpi 建屏（见 RemoteWindow.rebindSession）
        w.applyVdSpec(c[0], c[1], nd);
        Log.i(TAG, "remote: reopen reason=" + reason + " old=" + ow + "x" + oh + "@" + od
                + " new=" + c[0] + "x" + c[1] + "@" + nd + " win=" + w.winId
                + " pkg=" + w.app.pkg + extra
                + " windows_reopened=" + n
                + (c[0] == reqW && c[1] == reqH && nd == reqDpi ? ""
                        : " clamped=" + reqW + "x" + reqH + "@" + reqDpi)
                + "（STOP 旧屏 → 新规格 OPEN → 重新 am start：会重启该 App；视频连接每设备一条，"
                + "该设备窗口一起重建）");
        try {
            rebuildSession(reason);
        } catch (Throwable t) {
            Log.w(TAG, "remote: reopen ok=0 reason=" + reason + " win=" + w.winId
                    + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    /**
     * VD 像素规格的合法域：长边 ≤ {@link #VD_MAX_SIDE}、像素 ≤ {@link #VD_MAX_PIXELS}，
     * 宽高按 4:2:0 偶数对齐。
     *
     * <p>为什么 UI 也要用它（{@link RemoteWindow#clampSpec} 转出）：面板里的分辨率预设是"手机屏尺寸"，
     * 直接拿去建屏会超预算（实测超预算那一档编不出来，画面 0 帧）。夹与不夹必须在面板上看得见，
     * 否则用户选了 1080×1920 却得到另一个尺寸而不知道。
     */
    static int[] clampSpec(int w, int h) {
        int nw = Math.max(2, w), nh = Math.max(2, h);
        int mx = Math.max(nw, nh);
        if (mx > VD_MAX_SIDE) {
            double f = VD_MAX_SIDE / (double) mx;
            nw = (int) Math.round(nw * f);
            nh = (int) Math.round(nh * f);
        }
        if ((long) nw * nh > VD_MAX_PIXELS) {
            double f = Math.sqrt(VD_MAX_PIXELS / ((double) nw * nh));
            nw = (int) Math.round(nw * f);
            nh = (int) Math.round(nh * f);
        }
        return new int[]{Math.max(2, Math.round(nw / 2f) * 2), Math.max(2, Math.round(nh / 2f) * 2)};
    }

    /**
     * dpi 合法域：**必须与设备侧同一口径**（{@code RemoteScreen.clampDpi} = 72..640）。
     *
     * <p>受控 reopen 走的是 {@code OPEN}，设备侧那边不夹 dpi；如果宿主允许 960，面板就能把对端屏
     * 建到 680（而 {@code RESIZE} 路径又会被设备夹到 640）—— 同一个"密度"两个结果，且本地字段记的
     * 是设备未生效的值。
     */
    private static int clampDpi(int d) {
        return Math.max(72, Math.min(640, d));
    }

    /**
     * 窗口像素比 → VD 像素规格：保持像素面积与密度，只换宽高比。
     *
     * <p>为什么要保持面积：远端 VD 的像素量上限是编码/解码预算（{@link #VD_MAX_PIXELS}），
     * 换比例不应该顺带把码率/功耗抬上去。
     */
    private static int[] vdSpecForAspect(int aw, int ah, int ow, int oh) {
        if (aw < 8 || ah < 8) return new int[]{ow, oh};
        double aspect = aw / (double) ah;
        long area = (long) ow * oh;
        int w = (int) Math.round(Math.sqrt(area * aspect));
        int h = (int) Math.round(area / (double) Math.max(1, w));
        return clampSpec(w, h);
    }

    private long lastRotPollAt;
    /** 轮询间隔：{@code dumpsys display} 是“重”命令（一次几十到几百 ms），1s 一跳太快。 */
    /**
     * 轮询对端旋转的间隔（ms）。
     *
     * <p>★ 2026-11-28（真机实测）：<b>2s 太激进</b>。每次轮询都要在手机上
     * fork 一个 {@code sh -c dumpsys display | grep …}（输出 6.2KB），
     * 开窗前链路空闲所以看不出来；一开窗口就是每 2 秒一次 dumpsys ——
     * HyperOS 上这既是 CPU 突发、也是链路上的持续流量，与"一用就掉链"的时间点吻合。
     * 改成默认 8s，且可用 {@code debug.macdesk.remote_rot_poll_ms} 调（0 = 完全关掉做 A/B）。
     */
    private static final long ROT_POLL_MS = readRotPollMs();

    private static long readRotPollMs() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, "debug.macdesk.remote_rot_poll_ms", "8000");
            long ms = Long.parseLong(String.valueOf(v).trim());
            return ms < 0 ? 8000L : ms;
        } catch (Throwable t) {
            return 8000L;
        }
    }

    /**
     * 轮询对端 VD 的 rotation（只对**已经开着窗口**的设备发命令）。
     *
     * <p>为什么要走 {@code dumpsys display}：rotation 是平台侧的属性（App 请求横屏 → 平台把这块
     * VD 转成 1600×720），既不进视频流也不进控制面。服务端把屏命名为 {@code MacDeskRemote<winId>}
     * （{@code RemoteScreen} 的 {@code VirtualDisplayConfig.Builder}），所以按名字就能把
     * {@code rotation=1/3} 精确对到窗口上。
     *
     * <p>{@code mOverrideDisplayInfo} 才是生效值：{@code DisplayDeviceInfo} 里的 rotation 对虚拟屏
     * 恒为 0（实测：`wm user-rotation -d 122 lock 1` 之后只有 mOverride/real 变成 1600×720）。
     */
    void pollRotation() {
        if (admin == null) return;
        final java.util.List<RemoteWindow> wins;
        synchronized (openWindows) {
            if (openWindows.isEmpty()) return;
            wins = new ArrayList<>(openWindows.values());
        }
        long now = System.currentTimeMillis();
        if (ROT_POLL_MS <= 0) return;                 // 0 = 关掉轮询（A/B 用）
        if (now - lastRotPollAt < ROT_POLL_MS) return;
        lastRotPollAt = now;
        // ★ 2026-11-28（实测这是"一用就掉链"的主因）：原来每 2s 在手机上 fork 一次
        //   `sh -c dumpsys display | grep MacDeskRemote`（6.2KB 输出）。A/B 结果：
        //     关掉轮询 → 80s 稳态流 + resize + 点滑 + 最大化/还原 + 改密度 + 拉 App 列表 = **0 次断链**
        //     保留 2s 轮询 → 仅"连上 + 开一个窗口"就 **+1 次断链**
        //   改成向设备侧要一个廉价值（`ROT <win>` 只读 DisplayManager 缓存，应答 ~20 字节）。
        RemoteSession s = session;
        if (s == null || !s.isConnected()) return;
        String out;
        try {
            out = s.ctlLine("ROT " + wins.get(0).winId);
        } catch (Throwable t) {
            Log.w(TAG, "remote: rotation poll ok=0 target=" + target.key()
                    + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            return;
        }
        if (out == null || !out.startsWith("OK rot")) return;
        // OK rot <win> <rot>：每个窗口各问一次（这是廉价调用，多窗口也只是几个 20 字节应答）
        for (RemoteWindow w : wins) {
            try {
                String line = s.ctlLine("ROT " + w.winId);
                if (line == null || !line.startsWith("OK rot")) continue;
                // 协议是 `OK rot <win> <rotation>`（见 RemoteCtl 的 ROT 分支）——
                // 这里**不能**用 intField(line, "rot")：那套是给 `rotation 1` 这种「key 紧跟数字」
                // 的格式写的，碰到 "OK rot 2 1" 时 key 后面是空格 → 直接返回 -1，
                // 于是「对端已经转成横屏、我们永远当没转」——这就是横屏不触发的真因。
                int rot = -1;
                String[] f = line.trim().split(" ");
                if (f.length >= 4) {
                    try {
                        rot = Integer.parseInt(f[3].trim());
                    } catch (Throwable ignore) {
                        rot = -1;
                    }
                }
                if (rot < 0) continue;
                if (w.setPeerRot(rot)) {
                    Log.i(TAG, "remote: rotation target=" + target.key() + " win=" + w.winId
                            + " rot=" + rot + " via=ctl");
                }
            } catch (Throwable t) {
                Log.w(TAG, "remote: rotation poll ok=0 target=" + target.key()
                        + " win=" + w.winId + " err=" + t.getClass().getSimpleName());
                return;
            }
        }
    }

    /** 从一行 DisplayInfo 里取 {@code rotation N}（-1 = 没找到）。 */
    private static int intField(String line, String key) {
        int i = line.indexOf(key);
        if (i < 0) return -1;
        int j = i + key.length();
        int k = j;
        while (k < line.length() && Character.isDigit(line.charAt(k))) k++;
        if (k == j || k - j > 3) return -1;
        try {
            return Integer.parseInt(line.substring(j, k));
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 日志对账用的 {@code real WxH}（旋转后平台报的逻辑尺寸）。 */
    private static String realOf(String line) {
        int i = line.indexOf("real ");
        if (i < 0) return "-";
        int j = line.indexOf(',', i);
        return j < 0 ? "-" : line.substring(i + 5, j).trim().replace(" ", "");
    }

    // ------------------------------------------------------------------ 全局音频：开关 + 守护

    /**
     * 全局音频的对账/守护（每 2s 一跳，跑在 {@link DeviceRegistry} 的 device-io 线程上）。
     *
     * <p>规则（用户口径）：这台设备<b>只要有任意一个</b>远端窗口开着就开音频，最后一个窗口关掉就关。
     * 另外三条守护都是“手机整机变哑”这个事故面逼出来的：
     * <ol>
     *   <li>流断了/长时间没包 → <b>只</b>重启音频面（不能连带重建整个会话：那会把这台设备上所有窗口的
     *       App 重启一遍，代价完全不成比例）；</li>
     *   <li>会话被 heal/换规格重建之后，新会话上的音频要自己重新打开（本方法下一跳就会发现）；</li>
     *   <li>没有窗口了但音频还开着 → 一定关掉（{@code AUDIO off} 会让设备侧释放 AudioRecord，手机恢复外放）。</li>
     * </ol>
     * <p>为什么要 {@code synchronized}：本方法的入口有两条线程 —— {@code openWindow} 在 DeviceRegistry
     * 的 {@code bg} 上、{@code audioTick}/{@code forgetWindow} 在 {@code io} 上。不加锁时两个线程可以
     * 同时看到“没开着”并各发一次 off+on，设备侧于是被反复重建（听感是“开两个窗口时声音一直闪”）。
     */
    private synchronized void audioSync(String trigger) {
        RemoteSession s = session;
        int n;
        synchronized (openWindows) {
            n = openWindows.size();
        }
        boolean want = audioForced || n > 0;
        if (!want) {
            boolean was = audioWanted;
            audioWanted = false;
            audioRestarts = 0;
            audioGaveUp = false;
            audioLastFrames = 0;
            // 判据看“设备侧真的还开着”，而不是只看本地标记：万一本地标记在某次重建/异常里丢了，
            // 无窗口还开着音频就是手机永久无声（本方法存在的意义就是兜住这一格）。
            if (s != null && (was || s.isAudioOn())) {
                s.audioOff();
                Log.i(TAG, "raud: off target=" + target.key()
                        + " reason=" + (n == 0 ? "没有窗口" : "已强制关") + " windows=" + n);
            }
            return;
        }
        if (s == null) {
            // 还没建会话：等开窗时的 session()（或 heal）把会话建起来，下一跳自然会开音频
            audioWanted = false;
            return;
        }
        if (!s.isConnected()) {
            // 整条链路坏了：由 heal 负责重建（重建完会再调一次本方法）。**不能**自己 bind：
            // 那会与 heal/受控 reopen 抢同一个设备侧 server（见 healIfNeeded 的注释）。
            audioWanted = false;
            return;
        }
        audioWanted = true;
        if (!s.isAudioOn() || !s.isAudioStreamOpen()) {
            if (audioGaveUp) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (now < audioNotBefore) return;
            boolean ok = s.audioOn();
            if (ok) {
                audioLastFrames = s.audioFrames();
                audioRestarts = 0;
                Log.i(TAG, "raud: on target=" + target.key() + " windows=" + n
                        + " trigger=" + trigger + " port=" + RemoteAudioClient.PORT);
            } else {
                // 失败也计入同一份尝试计数（之前只数 restart、open 失败可以无限重试）：
                // 对端没有 Opus 编码器/采集被占用时，1s 一次刷日志对真机验收毫无帮助。
                audioRestarts++;
                audioNotBefore = now + audioBackoffMs();
                Log.w(TAG, "raud: on ok=0 target=" + target.key() + " windows=" + n
                        + " trigger=" + trigger + " attempt=" + audioRestarts
                        + " retry_in_ms=" + audioBackoffMs());
                audioGiveUpIfNeeded(s);
            }
            return;
        }
        // 已经在放：没有新包、或宿主解码器报过错，都说明某一环卡死了
        if (s.audioBroken()) {
            restartAudio(s, "解码器错");
            return;
        }
        long frames = s.audioFrames();
        if (frames > audioLastFrames) {
            audioLastFrames = frames;
            audioRestarts = 0;
            return;
        }
        long idle = s.audioIdleMs();
        if (idle < AUDIO_IDLE_MS) return;
        restartAudio(s, "无包 " + idle + "ms");
    }

    /**
     * 只重启音频面：{@code AUDIO off} → 重开流 + {@code AUDIO on}，视频/控制面一行不碰。
     *
     * <p>为什么要 off 再 on（而不是直接再发一次 on）：on 在设备侧是幂等的（已经在采就只回状态），
     * 所以单发 on 救不了“采集卡死但线程还活着”这种状态；先 off（停采集 + 释放 AudioRecord）
     * 再 on（重建 AudioRecord + 编码器）才是真的重建。
     */
    private void restartAudio(RemoteSession s, String reason) {
        if (audioRestarts >= MAX_AUDIO_RESTART) {
            if (!audioGaveUp) {
                audioGaveUp = true;
                Log.w(TAG, "raud: restart 放弃 target=" + target.key() + " attempts=" + audioRestarts
                        + " reason=连续重启上限（对端可能没有 Opus 编码器 / 采集被其它进程占用）");
            }
            return;
        }
        audioRestarts++;
        Log.i(TAG, "raud: restart target=" + target.key() + " attempt=" + audioRestarts
                + " reason=" + reason + " windows=" + windowCount());
        s.audioOff();
        if (s.audioOn()) {
            audioLastFrames = s.audioFrames();
        } else {
            audioNotBefore = android.os.SystemClock.uptimeMillis() + audioBackoffMs();
            audioGiveUpIfNeeded(s);
        }
    }

    /** 第 n 次尝试的退避：1s → 2s → 4s（指数，封顶 {@link #AUDIO_RETRY_BACKOFF_MAX_MS}）。 */
    private long audioBackoffMs() {
        int shift = Math.max(0, Math.min(audioRestarts - 1, 3));
        return Math.min(AUDIO_RETRY_BACKOFF_MS << shift, AUDIO_RETRY_BACKOFF_MAX_MS);
    }

    /**
     * 连续失败到上限就放弃（只打一次日志），并<b>把音频面关掉</b>。
     *
     * <p>为什么放弃时要 off：放弃只是不再重启，采集可不会自己停 —— 窗口还开着、流还挂着的话，
     * 手机整机的外放就一直被 REMOTE_SUBMIX 抽走（用户听到的是“远端没声音，手机也哑了”）。
     * 所以“不再重启”必须等于“把外放还给手机”（设备侧收到 off 会释放 AudioRecord）。
     */
    private void audioGiveUpIfNeeded(RemoteSession s) {
        if (audioGaveUp || audioRestarts < MAX_AUDIO_RESTART) return;
        audioGaveUp = true;
        Log.w(TAG, "raud: restart 放弃 target=" + target.key() + " attempts=" + audioRestarts
                + " reason=连续重启上限（对端可能没有 Opus 编码器 / 采集被其它进程占用 /"
                + " 本机没有可用解码器）→ 关掉音频面，把外放还给手机");
        try {
            s.audioOff();
        } catch (Throwable t) {
            Log.w(TAG, "raud: off ok=0（放弃重启路径） target=" + target.key()
                    + " err=" + t.getClass().getSimpleName());
        }
    }

    /** 2s 节拍的入口（{@link DeviceRegistry} 的 healthTick 每 1s 调一次，这里自己压到 2s）。 */
    void audioTick() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - audioTickAt < AUDIO_TICK_MS) return;
        audioTickAt = now;
        try {
            audioSync("tick");
        } catch (Throwable t) {
            Log.w(TAG, "raud: tick 异常 target=" + target.key()
                    + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    /**
     * 调试入口（{@code --es audio on|off}）：强制开关这台设备的全局音频，跳过“有窗口才开”的规则。
     *
     * <p>为什么需要：验收要分别验“设备侧采集真的出了声”和“关掉之后手机恢复外放”，
     * 这两件事都得能在不开关窗口的情况下单独触发；没有窗口时 watch dog 默认会把音频关掉，
     * 所以强制态必须是一个显式开关，而不是“再发一次 on”。
     */
    void debugAudio(String mode) {
        if ("on".equals(mode)) {
            audioForced = true;
        } else if ("off".equals(mode)) {
            audioForced = false;
        } else {
            Log.w(TAG, "raud: debug ok=0 target=" + target.key() + " mode=" + mode
                    + "（只接受 on|off）");
            return;
        }
        if (session == null) {
            Log.w(TAG, "raud: debug ok=0 target=" + target.key() + " audio=" + mode
                    + " reason=会话未建立（先开一个窗口）");
            return;
        }
        audioTickAt = 0L;                       // 状态变化要立刻生效，不等 2s 节拍
        audioNotBefore = 0L;
        audioGaveUp = false;
        audioRestarts = 0;
        audioSync("debug:" + mode);
        Log.i(TAG, "raud: debug target=" + target.key() + " audio=" + mode
                + " windows=" + windowCount() + " forced=" + (audioForced ? 1 : 0));
    }

    private int windowCount() {
        synchronized (openWindows) {
            return openWindows.size();
        }
    }

    // ------------------------------------------------------------------ 自动重连（heal）

    /**
     * 会话断了就整条重建，并把还开着的窗口逐个重开。
     *
     * <p>触发面（都是"设备侧 server 被换掉"这一件事）：
     * <ul>
     *   <li>R5 探针 / 另一条会话在同一台设备上 {@code bind()}（最常见，实测就是它）；</li>
     *   <li>设备侧进程被系统杀掉、adb 连接抖动；</li>
     *   <li>控制面 poisoned（一行一问一答被别的东西打乱）。</li>
     * </ul>
     *
     * <p>为什么检测用 {@code session.isConnected()} 就够：它要求 ctl 与 video 两条流都还在
     * （{@code RemoteVideoClient.isOpen()} 在 reader EOF 时立刻变 false）。reader 一 EOF，
     * 画面就永久停在最后一帧 —— 这正是要修的症状。
     *
     * <p>在 {@link DeviceRegistry} 的后台线程上调用（与 open/close 串行）。
     */
    void healIfNeeded() {
        RemoteSession s = session;
        boolean hasWindows;
        synchronized (openWindows) {
            hasWindows = !openWindows.isEmpty();
        }
        if (s == null || !hasWindows) return;          // 没有窗口就不用管（下次开窗会自己 session()）
        if (s.isConnected()) {
            if (healAttempts > 0) {
                Log.i(TAG, "rdevice: heal 已恢复 target=" + target.key()
                        + " attempts=" + healAttempts + " windows=" + openWindows.size());
            }
            healAttempts = 0;
            healNotBefore = 0L;
            return;
        }
        long now = System.currentTimeMillis();
        if (now < healNotBefore) return;
        if (healAttempts >= MAX_HEAL) {
            // 只在"刚放弃"那一次打日志：看门狗每秒都会走到这里，否则 logcat 会被刷满
            if (!healGaveUp) {
                healGaveUp = true;
                Log.w(TAG, "rdevice: heal 放弃 target=" + target.key() + " attempts=" + healAttempts
                        + " reason=连续失败上限（另一条会话可能一直在抢同一台设备的 server）");
                target.lastError = "画面中断：重连失败（" + healAttempts + " 次）";
            }
            return;
        }
        healGaveUp = false;
        healAttempts++;
        long t0 = now;
        Log.w(TAG, "rdevice: link_down target=" + target.key() + " attempt=" + healAttempts
                + " windows=" + openWindows.size() + " reason=session 不可用（video/ctl 流已断）");
        RemoteSession ns;
        try {
            ns = rebuildSession("heal");
        } catch (Throwable t) {
            long delay = Math.min(HEAL_BACKOFF_MAX_MS, HEAL_BACKOFF_MS * (1L << Math.min(3, healAttempts)));
            healNotBefore = System.currentTimeMillis() + delay;
            target.lastError = "重连失败 " + t.getClass().getSimpleName() + ":" + t.getMessage();
            Log.w(TAG, "rdevice: heal ok=0 target=" + target.key() + " attempt=" + healAttempts
                    + " retry_in_ms=" + delay + " err=" + target.lastError);
            return;
        }
        healNotBefore = 0L;
        target.lastError = "-";
        target.lastSeenAt = System.currentTimeMillis();
        int total;
        synchronized (openWindows) {
            total = openWindows.size();
        }
        Log.i(TAG, "rdevice: heal ok=1 target=" + target.key() + " attempt=" + healAttempts
                + " cost_ms=" + (System.currentTimeMillis() - t0)
                + " generation=" + ns.generation() + " windows_reopened=" + total + "/" + total);
    }

    /**
     * 整条会话重建：release 旧会话 → bind 新会话 → 把还开着的窗口按**各自当前的规格**重开一遍。
     *
     * <p>为什么 heal 与受控 reopen（换 VD 规格）共用这一条：服务端的视频面按**连接**去重 CSD
     * （{@code RemoteVideo} 的 {@code csdSent}），同一个 winId 在一条连接上只发一次 CONFIG。
     * 所以"同一会话里 destroy + createDisplay"换来的新解码器永远等不到 CSD → 永久 0 帧（实测）。
     * 换规格只能换连接，而换连接就等于整条会话重建（视频/控制面/输入面三条流都是每设备一条）。
     *
     * <p>也在用户主动换屏规格时调：按窗口比例重建（{@code reason=profile|debug}）与
     * 面板里显式改分辨率/密度（{@code reason=spec}）都走 {@link #doReopen} → 这里。
     *
     * @return 新会话（调用方可能要读 generation）
     */
    private RemoteSession rebuildSession(String reason) throws IOException {
        RemoteSession old = session;
        // 旧会话整条收掉：它的流全死了（或我们要换连接），留着只会一直报错。release() 会顺带停
        // 设备侧进程，而紧接着的 bind() 又会起一个新进程 —— 新 token 必须配新进程。
        if (old != null) {
            try {
                old.release();
            } catch (Throwable t) {
                Log.w(TAG, "rdevice: rebuild 旧会话收尾失败 target=" + target.key()
                        + " reason=" + reason + " err=" + t.getMessage());
            }
        }
        session = null;
        // ★ 2026-11-28：辅助 ctl 的"已坏"标记必须清掉。它一旦置位就代表"这轮别试了"，
        //   但重建后 token 已换，旧结论必然过期 —— 不清就会出现"重建成功但设备 tab 永远报
        //   控制面不可用"（实测就是这么卡的）。
        if (auxCtl != null) {
            try {
                auxCtl.close();
            } catch (Throwable ignore) {
            }
            auxCtl = null;
        }
        auxCtlFail = "";
        // USB：共享连接可能已经因为"窗口全关"被释放 → 先重建传输，否则 bind 里只剩 port=0 的 TCP 路径
        ensureUsbShare();
        RemoteSession ns = new RemoteSession(ctx, target.adbHost(), target.adbPort());
        ns.bind();
        session = ns;
        adoptSessionToken(ns.token(), "rebuild");
        int reopened = 0;
        java.util.List<RemoteWindow> wins;
        synchronized (openWindows) {
            wins = new ArrayList<>(openWindows.values());
        }
        for (RemoteWindow w : wins) {
            try {
                w.rebindSession(ns);
                reopened++;
            } catch (Throwable t) {
                Log.w(TAG, "rdevice: 窗口重开失败 win=" + w.winId + " reason=" + reason
                        + " err=" + t.getMessage());
            }
        }
        Log.i(TAG, "rdevice: session rebuild reason=" + reason + " target=" + target.key()
                + " generation=" + ns.generation() + " windows_reopened=" + reopened + "/" + wins.size());
        // 新会话上的音频流是刚建的（还没 AUDIO on）：把本地状态清零，由下面这次同步把音频重新拉起来。
        // 不依赖“下一跳看门狗”是为了不让窗口已经有画面、却静音最多 2s。
        audioWanted = false;
        audioLastFrames = 0;
        audioRestarts = 0;
        audioGaveUp = false;
        audioSync("rebuild:" + reason);
        return ns;
    }

    /**
     * 调试：把对端 server 的日志尾部读回来（{@code --ez dump_remote_log true}）。
     *
     * <p>为什么需要：真机上出现「首帧之后不再有包」这类问题时，宿主的日志只能证明"对端没发"，
     * 发不出的原因只在设备侧（编码器/表面/CSD）—— 而 adb 只在宿主进程里，手工没法读。
     * 只读、只在 device-io 线程外的调试入口调用。
     */
    /**
     * 调试：在对端跑一条 shell 命令并拿回输出（{@code --es remote_cmd "..."}）。
     *
     * <p>为什么需要：15 Pro（HyperOS）上远端窗口 0 帧，对端 server 连 CSD 都没有 ——
     * 宿主只能证明"对端没发"，编码器/GL 为什么没产帧只能在设备侧查，而设备侧只有这条 adb。
     */
    /** 调试：取一块远端屏的设备侧诊断行（{@code --ez remote_diag true}）。 */
    String remoteDiag(int winId) {
        RemoteSession s = session;
        if (s == null || !s.isConnected()) return "(会话不可用)";
        try {
            return s.diag(winId);
        } catch (Throwable t) {
            return "(失败: " + t.getClass().getSimpleName() + " " + t.getMessage() + ")";
        }
    }

    String remoteShell(String cmd) {
        if (admin == null) return "(admin 未建)";
        try {
            return admin.shell(cmd, 20000);
        } catch (Throwable t) {
            return "(失败: " + t.getClass().getSimpleName() + " " + t.getMessage() + ")";
        }
    }

    /**
     * 调试：把本机（宿主）文件推到对端 —— 只给「给对端装探针」这类验收动作使用。
     *
     * <p>走 {@code sync: SEND}（和推 server dex 同一条路），推完用 {@code STAT} 对帐大小，
     * 再 {@code chmod 644}（adbd 落盘权限偶尔是 000，后续 pm install 会报读不到）。
     */
    String pushLocalFile(String localPath, String remotePath) {
        if (admin == null) return "(admin 未建)";
        try {
            java.io.File f = new java.io.File(localPath);
            if (!f.isFile()) return "(本机读不到) " + localPath;
            byte[] data = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int off = 0;
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n <= 0) break;
                    off += n;
                }
            } finally {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
            long t0 = System.currentTimeMillis();
            com.macwin.app.adb.AdbSync.send(admin, remotePath, data, 0, 120000);
            com.macwin.app.adb.AdbSync.FileStat st =
                    com.macwin.app.adb.AdbSync.stat(admin, remotePath, 20000);
            admin.shell("chmod 644 " + remotePath, 20000);
            return "push ok remote=" + remotePath + " bytes=" + st.size
                    + " local=" + data.length + " match=" + (st.size == data.length)
                    + " cost_ms=" + (System.currentTimeMillis() - t0);
        } catch (Throwable t) {
            return "(失败: " + t.getClass().getSimpleName() + " " + t.getMessage() + ")";
        }
    }

    String remoteLogTail() {
        if (admin == null) return "(admin 未建)";
        try {
            return com.macwin.app.adb.RemoteDeployer.logTail(admin);
        } catch (Throwable t) {
            return "(失败: " + t.getClass().getSimpleName() + " " + t.getMessage() + ")";
        }
    }

    int vdW() {
        return vdW;
    }

    int vdH() {
        return vdH;
    }

    int vdDpi() {
        return vdDpi;
    }

    private static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r", "").replace("\n", "\\n").trim();
        return t.length() > 160 ? t.substring(0, 160) + "…" : t;
    }
}
