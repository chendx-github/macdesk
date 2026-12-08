package com.macwin.app.device;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.macwin.app.adb.AdbClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 设备表 + 连接管理（开始菜单「设备」tab 的唯一数据源）。
 *
 * <p>存两样东西：
 * <ul>
 *   <li><b>本机</b>：固定存在、不可删除，只用来在菜单里和远端并列显示（没有连接概念）；</li>
 *   <li><b>远端目标</b>：{@code host:port} 列表，持久化在 {@code settings} 的 {@code devices}（一行一台，
 *       字段用 {@code \u0001} 分隔 —— 与 {@code desk_icons}/{@code app_cfg} 同一套做法：
 *       SharedPreferences 只能存标量，多行文本比 JSON 少一层解析失败的可能）。</li>
 * </ul>
 *
 * <p><b>线程模型</b>：所有阻塞 IO（adb 连接、推 dex、列 App、开窗口）都排进单个后台线程
 * {@link #bg}。单线程不是偷懒：adb 侧的 openStream/写入是有序的，两条线程同时连同一台设备时
 * 服务端的 {@code OPEN} 会撞在同一个 SCREENS 表上（服务端已经加锁，但宿主侧"谁先谁后"仍需确定顺序）。
 * 也正因为串行，一次 {@code OPEN}（几百 ms 到几秒）期间的列表请求会排队 —— 这在 UI 上是可接受的
 * （列表本来就有 1~2 秒的加载态），比并发写坏 adb 连接便宜得多。
 */
public final class DeviceRegistry {

    private static final String TAG = "MacDesk";
    private static final String PREFS = "settings";
    private static final String KEY = "devices";
    private static final String SEP = "\u0001";

    /** 状态变化通知（主线程回调）：菜单要重画、窗口要换徽标。 */
    public interface Listener {
        void onDevicesChanged();
    }

    /** 打开远端窗口的结果回调（主线程）。 */
    public interface WindowCallback {
        void onOpened(RemoteWindow w);

        void onFailed(RemoteTarget t, String reason);
    }

    private static DeviceRegistry instance;

    public static synchronized DeviceRegistry get(Context c) {
        if (instance == null) instance = new DeviceRegistry(c);
        return instance;
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "device-io");
            t.setDaemon(true);      // 后台 IO 不阻止进程退出
            return t;
        }
    });

    /** 已保存的远端目标（主线程读写；字段本身 volatile）。 */
    private final List<RemoteTarget> targets = new ArrayList<>();
    /** target.key() → 运行时连接（只在 bg 线程上改，UI 线程不碰）。 */
    private final Map<String, DeviceLink> links = new LinkedHashMap<>();

    private Listener listener;
    private boolean changePending;

    // ---------------------------------------------------------------- USB（R9）

    /** USB 枚举快照（后台 device-io 线程写，UI 线程每帧读）。 */
    private volatile List<UsbDevices.Row> usbRows = Collections.emptyList();
    /** sticky {@code ACTION_USB_STATE} 的可读快照（区分"没插"与"本机自己是 USB device 模式"）。 */
    private volatile String usbState = "-";
    /** 0 个 USB 设备时的诊断行（非空 = 应显示）。 */
    private volatile String usbEmpty = "";
    /** 是否已经扫过（菜单没打开过就不扫，免得白花 binder 调用）。 */
    private volatile boolean usbScanned;
    /** 正在等系统授权弹窗的设备（{@code /dev/bus/usb/...}）；空串 = 没有等待。 */
    private volatile String usbPending = "";
    private volatile boolean usbScanInFlight;
    /** 扫描进行中又来了新的扫描请求（授权广播/插入事件）：当前这轮结束后必须补扫一次，不能丢。 */
    private volatile boolean usbRescanQueued;
    /**
     * "想连着"的 USB 目标（target.key()）：重枚举/拔出/授权丢失时保留用户意图，
     * 授权一到就自动重连；用户显式「断开」才移除。
     *
     * <p>跨线程：device-io 线程与广播接收线程（主线程）都会读写，所以是 synchronized set。
     */
    // ---- 「对端 adbd 静默」熔断（2026-11-29 探针分步实测得出）
    //
    // usb_probe 0/1/2/3 逐步实测：openDevice / claimInterface / releaseInterface / close
    // 四个动作**都不会**让手机重枚举；只有往 adb 端点**写一个 24B 的 A_CNXN**才会（devnum 必 +1，
    // 且可复现）。即对端 adbd 没在跑（手机没开 USB 调试 / 没点授权）时，我们写出的 CNXN
    // 没人读，gadget 那边 stall 一次就把 USB 连接重置 → 主机看到重枚举 → Android 的 USB host
    // 权限是绑在 UsbDevice 实例上的 → 变成“未授权” → 用户看到「掉 USB 要重新授权」。
    // 根因在对端状态，我们能做的是**不再无脑重试**：连续两次 0 字节回应就冷却一段时间。
    /** key → 连续「写 CNXN 后一个字节都没回」的次数。 */
    private final java.util.Map<String, Integer> silentAdbd =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** key → 静默冷却到期时刻（ms）：冷却期间拒绝重连（否则每次重试都把它打重枚举一次）。 */
    private final java.util.Map<String, Long> silentUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int SILENT_LIMIT = 2;
    private static final long SILENT_COOLDOWN_MS = 90_000L;
    /** key → 已经装填过几次冷却（用于指数退避）。 */
    private final java.util.Map<String, Integer> silentRounds =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.Set<String> usbReconnect =
            Collections.synchronizedSet(new java.util.LinkedHashSet<String>());
    /**
     * 最近 64 条 {@code usb: ...} 诊断行，只为自检断言"关键日志确实出现"。
     * 生产路径只写一条 Log.i，额外开销是一次有界入队。
     */
    private final List<String> usbLogRing = new ArrayList<>();
    /** {@code usb_connect} 探针等授权广播的结果（null = 还没收到）。 */
    private Boolean usbPermResult;
    private final Object usbPermLock = new Object();
    /** 授权等待上限：真机实测 request → granted 约 3.7s，但系统弹窗可以被用户晾很久。 */
    private static final long USB_PERMISSION_TIMEOUT_MS = 60000L;
    /**
     * "连接中"状态的最长存活时间。
     *
     * <p>为什么必须有：连接是后台线程里同步跑的，一旦某个协议等待没有上限（实测
     * `sync:` 的 A_OPEN 等 A_OKAY），线程永不返回，UI 上的状态就永远是"连接中" ——
     * 用户看到的是"一直卡住"，而日志里连一条错误都没有。
     */
    private static final long CONNECT_WATCHDOG_MS = 45000L;

    /**
     * 链路看门狗（1s）：把"会话是否还活着"的检查排到后台线程。
     *
     * <p>为什么必须有它：设备侧 server 是**单实例**的 —— 任何人（R5 探针、另一条链路、用户手动重启）
     * 在同一台设备上再 {@code bind()} 一次就会把它换掉，旧 session 的 video 流立刻 EOF，
     * 而 {@code RemoteSession} 自己不重连。没有这条看门狗，远端窗口会永久冻结在最后一帧
     * （实测症状：`reader 退出 reason=eof frames=10` 之后 `decoded` 再也不变）。
     */
    private final Runnable healthTick = new Runnable() {
        @Override
        public void run() {
            final List<DeviceLink> snapshot;
            synchronized (links) {
                snapshot = new ArrayList<>(links.values());
            }
            if (snapshot.isEmpty()) return;      // 没有连接就不排下一次（connect 成功时会重新排上）
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    for (DeviceLink l : snapshot) {
                        try {
                            l.healIfNeeded();
                            // 对端旋转不影响视频流/控制面（平台在屏内完成旋转），只能轮询；
                            // 没开窗口的链路会在里面直接 return（不发命令）
                            l.pollRotation();
                            // 全局音频的开关/守护（内部 2s 节拍）：有窗口就要有声，无窗口就不能抽走外放
                            l.audioTick();
                        } catch (Throwable t) {
                            Log.w(TAG, "rdevice: heal 异常 target=" + l.target.key()
                                    + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                        }
                    }
                }
            });
            main.postDelayed(this, 1000L);
        }
    };

    private DeviceRegistry(Context c) {
        this.ctx = c.getApplicationContext();
        RemoteIcons.init(this.ctx);
        load();
    }

    public void setListener(Listener l) {
        listener = l;
    }

    Context appContext() {
        return ctx;
    }

    // ------------------------------------------------------------------ 持久化

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void load() {
        targets.clear();
        String raw = prefs().getString(KEY, "");
        if (raw != null && !raw.isEmpty()) {
            for (String line : raw.split("\n")) {
                RemoteTarget t = RemoteTarget.decode(line);
                if (t == null) {
                    if (!line.trim().isEmpty()) Log.w(TAG, "rdevice: devices 行解析失败，跳过: " + line);
                    continue;
                }
                // ★ 2026-11-28：key 改成"序列号优先"之后，历史上按不同 pid 存下的同一台手机
                //   会算出同一个 key —— 这里按 key 去重，保留最后一条（最后一条最可能是有效的）。
                boolean dup = false;
                for (int i = 0; i < targets.size(); i++) {
                    if (targets.get(i).key().equals(t.key())) {
                        Log.i(TAG, "rdevice: devices 合并重复 target=" + t.key()
                                + "（旧行 pid=" + targets.get(i).pid + " 新行 pid=" + t.pid + "）");
                        targets.set(i, t);
                        dup = true;
                        break;
                    }
                }
                if (!dup) targets.add(t);
            }
        }
        Log.i(TAG, "rdevice: devices 载入 count=" + targets.size());
    }

    private void save() {
        StringBuilder sb = new StringBuilder();
        for (RemoteTarget t : targets) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(t.encode());
        }
        prefs().edit().putString(KEY, sb.toString()).apply();
        Log.i(TAG, "rdevice: devices 已保存 count=" + targets.size());
    }

    private void notifyChanged() {
        // 合并同一帧内的多次状态变化：连接过程中会有 CONNECTING→CONNECTED/FAILED 两次，
        // 每次 post 一条重画没有意义（菜单本来就要重画）
        if (changePending) return;
        changePending = true;
        main.post(new Runnable() {
            @Override
            public void run() {
                changePending = false;
                if (listener != null) listener.onDevicesChanged();
            }
        });
    }

    // ------------------------------------------------------------------ 增删查

    public List<RemoteTarget> targets() {
        return Collections.unmodifiableList(targets);
    }

    public RemoteTarget find(String hostPort) {
        if (hostPort == null) return null;
        String k = hostPort.trim();
        for (RemoteTarget t : targets) if (t.key().equals(k)) return t;
        return null;
    }

    /** 本机条目（菜单第一条）：型号 + Android 版本，纯展示。 */
    public String localTitle() {
        return "本机";
    }

    public String localSubtitle() {
        return Build.MODEL + " · Android " + Build.VERSION.RELEASE;
    }

    /**
     * 添加一台远端目标（不连接）。
     *
     * @param spec {@code ip:port}；省略端口时用 5555（adb 默认端口）
     * @return 已存在的就返回那一条（幂等：重复 add 不会出现两行）
     */
    public RemoteTarget add(String spec) {
        if (spec == null) return null;
        String s = spec.trim();
        if (s.isEmpty()) return null;
        String host = s;
        int port = 5555;
        int c = s.lastIndexOf(':');
        if (c > 0) {
            host = s.substring(0, c).trim();
            try {
                port = Integer.parseInt(s.substring(c + 1).trim());
            } catch (Throwable t) {
                Log.w(TAG, "rdevice: add 解析端口失败 spec=" + s);
                return null;
            }
        }
        if (host.isEmpty() || port <= 0 || port > 65535) return null;
        RemoteTarget old = find(host + ":" + port);
        if (old != null) {
            Log.i(TAG, "rdevice: add 已存在 target=" + old.key() + "（幂等，不重复添加）");
            return old;
        }
        RemoteTarget t = new RemoteTarget(host, port, host + ":" + port);
        targets.add(t);
        save();
        Log.i(TAG, "rdevice: add ok=1 target=" + t.key() + " total=" + targets.size());
        notifyChanged();
        return t;
    }

    /** 删除一台目标（连带断开 + 停设备侧 server）。 */
    public void remove(final RemoteTarget t) {
        if (t == null) return;
        targets.remove(t);
        save();
        bg.execute(new Runnable() {
            @Override
            public void run() {
                DeviceLink l;
                synchronized (links) {
                    l = links.remove(t.key());
                }
                if (l != null) l.close();
            }
        });
        Log.i(TAG, "rdevice: remove target=" + t.key() + " total=" + targets.size());
        notifyChanged();
    }

    // ------------------------------------------------------------------ 连接

    /** 连接（异步）：成功 → state=CONNECTED；失败 → state=FAILED + lastError 带远端 log 尾部。 */
    public void connect(final RemoteTarget t) {
        if (t == null) return;
        if (t.state == RemoteTarget.CONNECTING) return;
        // 已连接就直接返回。旧写法不判 CONNECTED：再进来一次会对**已占的 USB 接口再开一条连接**，
        // claimInterface 必然失败（接口已被自己持有）→ 一条本来好好的链路被自己判成 FAILED，
        // 连带把所有远端窗口关掉。实测：重复 connect_device 每次都把好链路打成 FAILED，
        // 表现为“USB 老掉”、窗口自己消失。真要重连请先 disconnect_device。
        if (t.state == RemoteTarget.CONNECTED) {
            Log.i(TAG, "connect skip=1 reason=已连接 target=" + t.key());
            return;
        }
        // 静默冷却：对端 adbd 不回话时不要再试 —— 每次写 CNXN 都会把它打重枚举一次，
        // 连带把 TV 侧的 USB 权限弄失效（用户看到“又要重新授权”）。
        Long until = silentUntil.get(t.key());
        if (until != null) {
            long left = until - System.currentTimeMillis();
            if (left > 0) {
                Log.w(TAG, "connect skip=1 reason=对端 adbd 静默冷却中 target=" + t.key()
                        + " 剩 " + (left / 1000) + "s（请在手机上确认 USB 调试已开启并已授权）");
                return;
            }
            silentUntil.remove(t.key());
        }
        t.state = RemoteTarget.CONNECTING;
        t.lastError = "-";
        if (t.isUsb()) usbReconnect.add(t.key());
        notifyChanged();
        // CONNECTING 的超时兜底：连接线程本身可能卡在某个阻塞读/写上（实测 adbd 收下 A_OPEN
        // 后不回 A_OKAY，push dex 永久等待 → 设备行永远"连接中"且没有任何报错）。
        // 这里只负责把**可见状态**拉回可操作，真正的解阻在协议层超时（AdbStream.write）。
        final RemoteTarget wt = t;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (wt.state != RemoteTarget.CONNECTING) return;
                wt.state = RemoteTarget.FAILED;
                wt.lastError = "连接超时（" + (CONNECT_WATCHDOG_MS / 1000)
                        + "s 内没完成，adbd 可能没回 A_OKAY）";
                Log.w(TAG, "rdevice: connect watchdog target=" + wt.key()
                        + " state=FAILED reason=超时");
                notifyChanged();
            }
        }, CONNECT_WATCHDOG_MS);
        bg.execute(new Runnable() {
            @Override
            public void run() {
                if (t.isUsb() && usbPreflight(t)) {
                    // 未授权（或设备不在列表）：状态已经落到 target 上，等授权广播自动继续
                    notifyChanged();
                    return;
                }
                DeviceLink l;
                synchronized (links) {
                    l = links.get(t.key());
                    if (l == null) {
                        l = new DeviceLink(ctx, t, bg);
                        links.put(t.key(), l);
                    }
                }
                long t0 = System.currentTimeMillis();
                try {
                    l.open();
                    t.state = RemoteTarget.CONNECTED;
                    t.lastSeenAt = System.currentTimeMillis();
                    t.lastError = "-";
                    if (t.isUsb()) usbReconnect.remove(t.key());
                    silentAdbd.remove(t.key());
                    silentUntil.remove(t.key());
                    silentRounds.remove(t.key());
                    Log.i(TAG, "rdevice: state target=" + t.key() + " state=CONNECTED"
                            + " cost_ms=" + (System.currentTimeMillis() - t0)
                            + " transport=" + t.transportName()
                            + " bus_dev=" + (t.busDev.isEmpty() ? "-" : t.busDev));
                    if (t.isUsb()) usbStateLog("连接", t.host, t.busDev, true, true);
                    startHealthWatchdog();
                } catch (Throwable e) {
                    synchronized (links) {
                        links.remove(t.key());
                    }
                    l.close();
                    t.state = RemoteTarget.FAILED;
                    t.lastError = e.getClass().getSimpleName() + ":" + e.getMessage();
                    if (t.isUsb()) {
                        usbReconnect.remove(t.key());
                        usbStateLog("连接失败", t.host, t.busDev, false, false);
                    }
                    // 对端“一声不响”→ 计一次静默；连续 SILENT_LIMIT 次就冷却。
                    // 只有“写出去后 0 字节”才算（这是 adbd 没在跑的特征）；其它错误（权限、claim 失败）不熔断。
                    if (t.isUsb()
                            && t.lastError.contains("包头首字节超时")) {
                        int n = silentAdbd.merge(t.key(), 1, new java.util.function.BiFunction<Integer, Integer, Integer>() {
                            @Override
                            public Integer apply(Integer a, Integer b) {
                                return a + b;
                            }
                        });
                        if (n >= SILENT_LIMIT) {
                            silentAdbd.put(t.key(), 0);
                            // 指数退避：90s → 180s → 360s → 720s（封顶 12 分钟）。
                            // 为什么要退避而不是固定 90s：实测 adbd 不回声时，每 90s 允许的 2 次重试
                            // 仍会把它打重枚举 2 次（7 分钟里 devnum 从 26 滑到 30）。对端状态不会自己
                            // 好，无谓重试只会持续作废 TV 侧的 USB 权限。
                            int round = silentRounds.merge(t.key(), 1, new java.util.function.BiFunction<Integer, Integer, Integer>() {
                                @Override
                                public Integer apply(Integer a, Integer b) {
                                    return a + b;
                                }
                            });
                            long cd = SILENT_COOLDOWN_MS << Math.min(3, Math.max(0, round - 1));
                            silentUntil.put(t.key(), System.currentTimeMillis() + cd);
                            t.lastError += "（对端 adbd 连续 " + n + " 次不回应 → 冷却 "
                                    + (cd / 1000) + "s，第 " + round + " 轮：请在手机上开启 USB 调试并授权；"
                                    + "仍不回应就检查手机端 adbd 是否真的在跑）";
                        }
                    }
                    Log.w(TAG, "rdevice: state target=" + t.key() + " state=FAILED"
                            + " cost_ms=" + (System.currentTimeMillis() - t0)
                            + " err=" + t.lastError);
                }
                notifyChanged();
            }
        });
    }

    /** 断开（异步）：停设备侧 server + 关两条 adb 连接；已保存的目标仍留在表里。 */
    public void disconnect(final RemoteTarget t) {
        if (t == null) return;
        t.state = RemoteTarget.IDLE;
        silentUntil.remove(t.key());
        silentAdbd.remove(t.key());
        silentRounds.remove(t.key());
        if (t.isUsb()) usbReconnect.remove(t.key());
        notifyChanged();
        bg.execute(new Runnable() {
            @Override
            public void run() {
                DeviceLink l;
                synchronized (links) {
                    l = links.remove(t.key());
                }
                if (l != null) l.close();
                if (t.isUsb()) usbStateLog("断开", t.host, t.busDev, false, false);
                Log.i(TAG, "rdevice: state target=" + t.key() + " state=IDLE（已断开）");
                notifyChanged();
            }
        });
    }

    /**
     * 调试：强制开关远端设备的全局音频（{@code --es audio on|off [--es target host:port]}）。
     *
     * <p>为什么要有它：正常规则是“有窗口才开”，而验收要分别验“设备侧采集真的出了声”和
     * “关掉之后手机恢复外放”— 这两件事都得能在不开关窗口的情况下单独触发（渲染见 DeviceLink.debugAudio）。
     */
    public void debugAudio(final String mode, final String spec) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                RemoteTarget only = (spec == null || spec.isEmpty() || "all".equals(spec)) ? null : find(spec);
                List<DeviceLink> snapshot;
                synchronized (links) {
                    snapshot = new ArrayList<>(links.values());
                }
                if (snapshot.isEmpty()) {
                    Log.w(TAG, "raud: debug ok=0 mode=" + mode + " reason=没有已连接的设备");
                    return;
                }
                for (DeviceLink l : snapshot) {
                    if (only != null && l.target != only) continue;
                    l.debugAudio(mode);
                }
            }
        });
    }

    /** 启动链路看门狗（重复调用无害：先撤再排）。 */
    private void startHealthWatchdog() {
        main.removeCallbacks(healthTick);
        main.postDelayed(healthTick, 1000L);
    }

    public boolean isConnected(RemoteTarget t) {
        return t != null && t.state == RemoteTarget.CONNECTED;
    }

    // ------------------------------------------------------------------ USB 重枚举（R13）

    /**
     * USB 连接前的预检：用**当前枚举结果**对账登记的 {@code bus_dev} 与权限。
     *
     * <p>为什么单独一步：真机实测设备会反复重枚举（{@code 005/004 → 005/006 → 005/007}），
     * 每次重枚举后旧实例的 USB 权限作废、旧的共享连接指向一个已经不存在的设备——
     * 直接拿旧 bus_dev 建连必然 {@code SocketTimeoutException}。
     *
     * <p>返回 true = 本次不要建连（已转入"等授权"或已判定设备不在列表）。
     */
    /** 当前枚举到几台带 adb 接口的设备（宽松匹配的"单设备启发式"要用）。 */
    private static int countAdbRows(List<UsbDevices.Row> rows) {
        int n = 0;
        for (UsbDevices.Row r : rows) if (r.adb) n++;
        return n;
    }

    private boolean usbPreflight(RemoteTarget t) {
        List<UsbDevices.Row> rows = UsbDevices.scan(ctx);
        boolean single = countAdbRows(rows) <= 1;
        UsbDevices.Row row = null;
        for (UsbDevices.Row r : rows) {
            if (UsbDevices.matchesRow(t, r, single)) {
                row = r;
                break;
            }
        }
        if (row == null) {
            t.state = RemoteTarget.FAILED;
            t.lastError = "USB 设备不在列表：" + t.key() + "（已拔出，或没有 adb 接口）";
            usbReconnect.remove(t.key());
            usbLog("usb: 连接失败 bus_dev=" + dash(t.busDev)
                    + " reason=设备不在枚举列表 target=" + t.key());
            usbStateLog("连接", t.host, t.busDev, false, false);
            return true;
        }
        int transition = usbApplyEnumeration(t, row, "连接前", false, false);
        // 只有 transition=1（已转入"等授权"）需要结束本次 connect；预检路径 auto=false，
        // 授权已就绪时 usbApplyEnumeration 返回 0，就在当前这次 connect 里继续。
        return transition == 1;
    }

    /**
     * 把一份枚举结果应用到所有已登记的 USB 目标（只处理"有目标的那几台"）。
     *
     * <p>每次重新枚举后都跑：重枚举 → 放旧连接 + 记住"想连着"；未授权 → 自动弹授权；
     * 授权到位 → 自动重连（不需要用户再点一次）。
     */
    private void usbReenumCheck(List<UsbDevices.Row> rows) {
        List<RemoteTarget> auto = new ArrayList<>();
        boolean single = countAdbRows(rows) <= 1;
        for (UsbDevices.Row r : rows) {
            if (!r.adb) continue;
            RemoteTarget t = find(r.targetKey());
            if (t == null) {
                // 序列号读不到 / pid 变了时 targetKey() 对不上，退回宽松匹配（见 UsbDevices.matchesRow）
                for (RemoteTarget c : targets) {
                    if (UsbDevices.matchesRow(c, r, single)) {
                        t = c;
                        break;
                    }
                }
            }
            if (t == null) {
                // 没有登记目标的 adb 行也要有"枚举"时机的一条（真机 grep 的第一跳）
                usbStateLog("枚举", r.targetKey(), r.busDev, r.granted, false);
                continue;
            }
            if (usbApplyEnumeration(t, r, "枚举", false, true) == 2) auto.add(t);
        }
        for (RemoteTarget t : auto) {
            Log.i(TAG, "usb: 自动重连 start target=" + t.key()
                    + " bus_dev=" + dash(t.busDev));
            connect(t);
        }
    }

    /**
     * 一条已登记 USB 目标看到"当前枚举结果"后的状态迁移（生产与自检共用同一条代码）。
     *
     * @param selfCheck true = 自检驱动：**不**真的去 {@code UsbManager.requestPermission}
     * @param auto      true = 枚举/授权回调驱动（授权到位就返回 2 让调用方自动重连）；
     *                  false = 用户点「连接」驱动的预检（继续当前这次 connect，不再另排一轮）
     * @return 0 = 无变化；1 = 已转入未授权并请求了授权；2 = 授权已就绪、应自动重连
     */
    private int usbApplyEnumeration(RemoteTarget t, UsbDevices.Row row, String why,
                                    boolean selfCheck, boolean auto) {
        String oldBus = t.busDev == null ? "" : t.busDev;
        String newBus = row.busDev;
        boolean reenum = !oldBus.isEmpty() && !newBus.isEmpty() && !oldBus.equals(newBus);
        boolean wanted = usbReconnect.contains(t.key());
        if (reenum) {
            if (t.state == RemoteTarget.CONNECTED || t.state == RemoteTarget.CONNECTING) {
                usbReconnect.add(t.key());
                wanted = true;
            }
            int refsBefore = releaseUsbLink(t, why);
            t.busDev = newBus;
            usbLog("usb: 重枚举 old=" + oldBus + " new=" + newBus
                    + " reauth=" + (row.granted ? 0 : 1)
                    + " reconnect=" + (wanted ? 1 : 0)
                    + " refs=" + refsBefore + "->0 why=" + why);
        } else if (oldBus.isEmpty()) {
            t.busDev = newBus;
        }
        // 记住最近一次枚举到的 vid:pid：未授权时序列号读不到、且手机复合配置会换 pid，
        // 宽松匹配（UsbDevices.matchesRow 第 2 级）就靠这两个值认人。
        t.lastVid = row.vid;
        t.lastPid = row.pid;
        if (!row.granted) {
            if (!wanted) {
                // 已保存但用户从没点过连接的设备：不在枚举时主动弹授权窗（那是骚扰）
                usbStateLog("枚举", t.host, newBus, false, false);
                return 0;
            }
            t.state = nextUsbState(reenum, false, wanted, t.state);
            t.lastError = "未授权：等待系统授权（授权后自动重连）";
            usbReconnect.add(t.key());
            usbStateLog("授权", t.host, newBus, false, false);
            if (!selfCheck) requestUsbPermission(row);
            return 1;
        }
        if (wanted) {
            usbReconnect.remove(t.key());
            if (auto) {
                // 这里**不**把 state 改成 CONNECTING：紧接着的 connect() 会置它，提前置会让
                // connect 的幂等 guard（"CONNECTING 就返回"）直接吃掉这次自动重连。
                usbLog("usb: 自动重连 target=" + t.key() + " bus_dev=" + dash(newBus)
                        + " permission=granted why=" + why);
                usbStateLog("授权", t.host, newBus, true, false);
                return 2;
            }
        }
        if (t.state == RemoteTarget.NEED_AUTH) {
            // 授权已恢复但用户显式断开过（usbReconnect 已移除）：回到"可连接"而不是停在未授权
            t.state = RemoteTarget.IDLE;
            t.lastError = "-";
        }
        usbStateLog("枚举", t.host, newBus, true,
                t.state == RemoteTarget.CONNECTED);
        return 0;
    }

    /**
     * 状态迁移的纯逻辑部分（自检直接断言它）：
     * 未授权一律落到 {@link RemoteTarget#NEED_AUTH}；授权到位且"想连着"就是自动重连。
     */
    static int nextUsbState(boolean reenum, boolean granted, boolean wanted, int current) {
        if (!granted) return RemoteTarget.NEED_AUTH;
        if (wanted) return RemoteTarget.CONNECTING;
        return current;
    }

    /**
     * 释放某台 USB 目标当前的共享连接：先 unshare（引用计数归零、登记表立刻消失），
     * 再收掉 {@link DeviceLink}（此时它的 shell/release 路径已经失败得很快，不会卡 15s 读超时）。
     *
     * <p>为什么不先 close 再 unshare：重枚举后旧连接已经在黑洞里，
     * {@code RemoteDeployer.stop()} 要发 shell 命令，会占住 device-io 线程直到超时；
     * 强制 unshare 之后所有门面立刻看到"连接已关闭"。
     *
     * @return 释放前该共享连接上的引用数（日志/自检对账用）
     */
    private int releaseUsbLink(RemoteTarget t, String why) {
        String key = AdbClient.shareKey(t.adbHost(), t.adbPort());
        int before = sharedRefs(key);
        AdbClient.unshare(key);
        DeviceLink l;
        synchronized (links) {
            l = links.remove(t.key());
        }
        if (l != null) l.close();
        int after = sharedRefs(key);
        usbLog("usb: 释放旧连接 why=" + why + " bus_dev=" + dash(t.busDev)
                + " key=" + key + " refs=" + before + "->" + after);
        usbStateLog("断开", t.host, t.busDev, false, false);
        return before;
    }

    /** 共享连接当前引用数（没有登记 = 0）；解析 {@code AdbClient.dumpShared()} 的调试串。 */
    private static int sharedRefs(String key) {
        String prefix = "key=" + key + " ";
        for (String s : AdbClient.dumpShared()) {
            if (!s.startsWith(prefix)) continue;
            int i = s.indexOf("refs=");
            if (i < 0) return 0;
            int j = i + "refs=".length();
            int k = j;
            while (k < s.length() && Character.isDigit(s.charAt(k))) k++;
            try {
                return Integer.parseInt(s.substring(j, k));
            } catch (Throwable ignore) {
                return 0;
            }
        }
        return 0;
    }

    /** 一条 {@code usb: state ...} 诊断行（枚举/授权/连接/断开四个时机共用同一格式）。 */
    private void usbStateLog(String moment, String host, String busDev,
                            boolean perm, boolean conn) {
        String key = AdbClient.shareKey(
                busDev == null || busDev.isEmpty() ? host : host + ":" + busDev, 0);
        usbLog("usb: state moment=" + moment
                + " bus_dev=" + dash(busDev)
                + " perm=" + (perm ? 1 : 0)
                + " conn=" + (conn ? 1 : 0)
                + " refs=" + sharedRefs(key));
    }

    /** {@code usb: ...} 日志同时进有界环形缓冲（自检用它断言"关键行确实打出来了"）。 */
    private void usbLog(String line) {
        Log.i(TAG, line);
        synchronized (usbLogRing) {
            usbLogRing.add(line);
            while (usbLogRing.size() > 64) usbLogRing.remove(0);
        }
    }

    private boolean usbLogSeen(String needle) {
        synchronized (usbLogRing) {
            for (String s : usbLogRing) if (s.contains(needle)) return true;
        }
        return false;
    }

    private static String dash(String s) {
        return s == null || s.isEmpty() ? "-" : s;
    }

    // ------------------------------------------------------------------ USB（R9）

    /** 最近一次的 USB 枚举快照（UI 线程读）。 */
    public List<UsbDevices.Row> usbRows() {
        return usbRows;
    }

    public String usbStateText() {
        return usbState;
    }

    /** 0 个 USB 设备时的诊断行（空串 = 不需要显示）。 */
    public String usbEmptyReason() {
        return usbEmpty;
    }

    public boolean usbScanned() {
        return usbScanned;
    }

    /** 正在等授权弹窗的设备名（空串 = 没有等待）。 */
    public String usbPendingDevice() {
        return usbPending;
    }

    /**
     * 重新枚举 USB 设备（异步，单线程 device-io；同一时刻只排一次）。
     *
     * <p>触发面全部是"系统告诉我们变了"：打开设备 tab、{@code USB_DEVICE_ATTACHED/DETACHED}、
     * 授权回调、连接/断开。**不靠定时轮询猜**——轮询既费电，又会让"插上后多久才出现"变成赌运气。
     */
    public void rescanUsb(final String why) {
        if (usbScanInFlight) {
            // 授权广播常与 attach 广播同时到达：丢掉这一轮会让"授权后自动重连"永远触发不了
            usbRescanQueued = true;
            Log.i(TAG, "usbscan: skip=1 reason=已有扫描在跑 why=" + why + " queued=1");
            return;
        }
        usbScanInFlight = true;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                List<UsbDevices.Row> rows = Collections.emptyList();
                String state = "-";
                String empty = "";
                try {
                    Log.i(TAG, "usbscan: start why=" + why
                            + " thread=" + Thread.currentThread().getName());
                    state = UsbDevices.usbState(ctx);
                    rows = UsbDevices.scan(ctx);
                    if (rows.isEmpty()) empty = UsbDevices.emptyReason(ctx, 0);
                } catch (Throwable t) {
                    empty = "USB 枚举失败：" + t.getClass().getSimpleName() + ":" + t.getMessage();
                    Log.w(TAG, "usbscan: ok=0 why=" + why + " err=" + empty);
                } finally {
                    usbScanInFlight = false;
                }
                // 先把"这一轮枚举结果"与登记值对账（重枚举/授权丢失/授权到位），再发布给 UI：
                // 否则 UI 会先看到新 bus_dev 的未授权行，而旧连接还挂在旧 bus_dev 上
                usbReenumCheck(rows);
                usbRows = rows;
                usbState = state;
                usbEmpty = empty;
                usbScanned = true;
                Log.i(TAG, "usbscan: done why=" + why + " devices=" + rows.size()
                        + " state=" + state + " empty=\"" + empty + "\""
                        + " thread=" + Thread.currentThread().getName());
                notifyChanged();
                if (usbRescanQueued) {
                    usbRescanQueued = false;
                    rescanUsb(why + "|queued");
                }
            }
        });
    }

    /** 已保存的 USB 目标（没保存过返回 null）。bus_dev 的回填与重枚举处理只在 {@link #usbReenumCheck}。 */
    public RemoteTarget findUsb(UsbDevices.Row row) {
        if (row == null) return null;
        return find(row.targetKey());
    }

    /**
     * 取一个 USB 行对应的目标，没有就建（**只在用户点「连接」时调**）。
     *
     * <p>为什么不在枚举时就建：扫描每插一下就跑一次，写进持久化会让"插过一下就不再拔"的设备
     * 永久占一行。
     */
    public RemoteTarget usbTargetFor(UsbDevices.Row row) {
        if (row == null || !row.adb) return null;
        RemoteTarget t = find(row.targetKey());
        if (t != null) {
            t.busDev = row.busDev;
            return t;
        }
        t = new RemoteTarget(row.vid, row.pid, row.serial, row.title());
        t.busDev = row.busDev;
        targets.add(t);
        save();
        Log.i(TAG, "rdevice: add usb ok=1 target=" + t.key() + " bus_dev=" + row.busDev
                + " total=" + targets.size());
        notifyChanged();
        return t;
    }

    /**
     * 调试夹具：把一行**已授权的 adb USB 设备**塞进枚举快照，并把对应目标标成 CONNECTED。
     *
     * <p>为什么需要它：模拟器 `host_supported=0`，枚举永远是 0 台，设备 tab 里根本没有 `KIND_USB` 行 ——
     * "点 USB 行有没有走到和 Wi-Fi 行同一条展开路径"这件事就完全无从验证。夹具只改内存
     * （不写持久化、不碰 UsbManager），`state=CONNECTED` 用来复现真机上"已连接"那一行的点击分派。
     *
     * <p>注意：任何一次真实重扫（{@code rescanUsb}）都会把夹具冲掉 —— 验证顺序必须是
     * 先 `devices_tab`、再夹具、然后点。
     */
    public RemoteTarget usbRowFixture(String spec) {
        if (spec == null || spec.trim().isEmpty()) return null;
        String[] f = spec.trim().split(":");
        if (f.length < 2) {
            Log.w(TAG, "usbtest: fixture ok=0 spec=" + spec + " reason=需要 vid:pid[:serial]");
            return null;
        }
        try {
            int vid = Integer.parseInt(f[0].trim(), 16);
            int pid = Integer.parseInt(f[1].trim(), 16);
            String serial = f.length > 2 ? f[2].trim() : "";
            UsbDevices.Row row = new UsbDevices.Row("/dev/bus/usb/999/001", vid, pid, serial,
                    "Fixture", "UsbDevice", "999-001", true, true, "0:0xff/0x42/0x01");
            RemoteTarget t = usbTargetFor(row);
            if (t == null) return null;
            t.state = RemoteTarget.CONNECTED;          // 复现真机"已连接"那一行（点行体 = 展开）
            t.lastError = "-";
            usbRows = Collections.singletonList(row);
            usbEmpty = "";
            usbScanned = true;
            Log.i(TAG, "usbtest: fixture ok=1 target=" + t.key()
                    + " device=" + row.deviceName + " state=CONNECTED devices=1");
            notifyChanged();
            return t;
        } catch (Throwable e) {
            Log.w(TAG, "usbtest: fixture ok=0 spec=" + spec
                    + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
            return null;
        }
    }

    /**
     * 调试/自动化入口：直接登记一台 USB 目标（{@code --es add_usb 18d1:4e11[:serial]}）。
     *
     * <p>为什么要这个入口：设备 tab 里的 USB 行来自实时枚举（模拟器永远枚举不到），
     * 但"USB 目标的持久化 + 建连失败路径（设备不在列表/未授权）"这两件事必须能验。
     *
     * @return 解析失败返回 null
     */
    public RemoteTarget addUsb(String spec) {
        if (spec == null || spec.trim().isEmpty()) return null;
        String[] f = spec.trim().split(":");
        if (f.length < 2) {
            Log.w(TAG, "rdevice: add usb ok=0 spec=" + spec + " reason=需要 vid:pid[:serial]（16 进制）");
            return null;
        }
        try {
            int vid = Integer.parseInt(f[0].trim(), 16);
            int pid = Integer.parseInt(f[1].trim(), 16);
            String serial = f.length > 2 ? f[2].trim() : "";
            RemoteTarget t = usbTargetFor(new UsbDevices.Row("/dev/bus/usb/000/000", vid, pid, serial,
                    "", "", "", true, true, "0:0xff/0x42/0x01"));
            Log.i(TAG, "rdevice: add usb ok=1 target=" + (t == null ? "-" : t.key())
                    + " total=" + targets.size());
            return t;
        } catch (Throwable e) {
            Log.w(TAG, "rdevice: add usb ok=0 spec=" + spec
                    + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
            return null;
        }
    }

    /** 请求 USB 授权（异步）：先置"等待授权"中间态，授权广播回来后自动刷新。 */
    public void requestUsbPermission(final UsbDevices.Row row) {
        if (row == null) return;
        if (row.deviceName.equals(usbPending)) {
            Log.i(TAG, "usbperm: skip=1 device=" + row.deviceName + " reason=已经在等授权");
            return;
        }
        usbPending = row.deviceName;
        notifyChanged();
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final boolean sent = UsbDevices.requestPermission(ctx, row.deviceName);
                if (!sent) {
                    usbPending = "";
                    notifyChanged();
                }
            }
        });
        // 上限兜底：广播丢了（有的 ROM 在"拒绝"时不发）不能永远停在"等待授权…"
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!row.deviceName.equals(usbPending)) return;
                usbPending = "";
                Log.w(TAG, "usbperm: timeout device=" + row.deviceName
                        + " wait_ms=" + USB_PERMISSION_TIMEOUT_MS + "（没收到授权广播）");
                notifyChanged();
            }
        }, USB_PERMISSION_TIMEOUT_MS);
    }

    /** 授权广播（宿主接收者转发；ACTION_USB_PERMISSION 由系统代发）。 */
    public void onUsbPermission(boolean granted, String deviceName) {
        Log.i(TAG, "usbperm: broadcast granted=" + (granted ? 1 : 0)
                + " device=" + (deviceName == null ? "-" : deviceName));
        usbPending = "";
        synchronized (usbPermLock) {
            usbPermResult = granted;
            usbPermLock.notifyAll();
        }
        String busDev = UsbDevices.busDev(deviceName);
        RemoteTarget hit = null;
        for (RemoteTarget t : targets) {
            if (t.isUsb() && busDev.equals(t.busDev)) {
                hit = t;
                break;
            }
        }
        usbStateLog("授权", hit == null ? "-" : hit.host, busDev, granted,
                hit != null && hit.state == RemoteTarget.CONNECTED);
        // 重新枚举 → usbReenumCheck（在 device-io 线程）看到 granted + 想连着 就会自动重连
        rescanUsb("permission granted=" + (granted ? 1 : 0));
    }

    /** 插上 USB 设备（宿主接收者转发 → 重新枚举，不靠轮询）。 */
    public void onUsbAttached(String deviceName) {
        Log.i(TAG, "usbscan: attach device=" + (deviceName == null ? "-" : deviceName));
        rescanUsb("attach");
    }

    /**
     * 拔掉/重枚举 USB 设备：保留"想连着"的意图，链路先释放，再重新枚举。
     *
     * <p>为什么不能直接 {@link #disconnect}：重枚举在系统广播里看起来就是"拔掉再插上"，
     * 而用户根本没拔线；把它当成拔出会让用户每掉一次就手动重点一次。所以这里只把状态落到
     * {@link RemoteTarget#NEED_AUTH} 并记下重连意图，等枚举/授权回来后自动继续。
     *
     * <p>为什么必须主动断：USB 没有 FIN，拔出后 bulk 读只是静默超时（{@link com.macwin.app.adb.BulkAdbTransport}
     * 要连续 4 次超时 ≈1 分钟才判拔），在那之前窗口会停在一张不动的画面上。
     */
    public void onUsbDetached(String deviceName) {
        Log.i(TAG, "usbscan: detach device=" + (deviceName == null ? "-" : deviceName));
        final String busDev = UsbDevices.busDev(deviceName);
        for (final RemoteTarget t : new ArrayList<>(targets)) {
            if (!t.isUsb() || !t.busDev.equals(busDev)) continue;
            boolean wasLive = t.state == RemoteTarget.CONNECTED
                    || t.state == RemoteTarget.CONNECTING;
            if (wasLive) {
                usbReconnect.add(t.key());
                t.state = RemoteTarget.NEED_AUTH;
                t.lastError = "USB 重枚举/拔出：等授权后自动重连";
            }
            Log.i(TAG, "rdevice: usb 拔出/重枚举 target=" + t.key() + " bus_dev=" + busDev
                    + " was_live=" + (wasLive ? 1 : 0) + " reconnect="
                    + (usbReconnect.contains(t.key()) ? 1 : 0));
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    releaseUsbLink(t, "拔出/重枚举");
                    usbStateLog("断开", t.host, t.busDev, false, false);
                    notifyChanged();
                }
            });
        }
        notifyChanged();
        rescanUsb("detach");
    }

    /**
     * {@code --ez adb_share_selfcheck true [--es share_host 127.0.0.1:5557]}：
     * 验证「共享连接」的引用计数与登记/注销（USB 上 admin 与 RemoteSession 必须共用一条连接）。
     *
     * <p>为什么能在没有 OTG 的机器上验：共享的是 {@code AdbTransport} 之上的 {@code AdbConnection}，
     * 与传输是 TCP 还是 USB 无关。这里用一条到**靶机 adbd** 的 SocketTransport 当替身，
     * 但登记用的 key 是合成的（{@code sharecheck:<hostPort>}），不会污染真实目标的连接。
     */
    public void adbShareSelfCheck(final String hostPort) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                adbShareSteps(hostPort == null || hostPort.isEmpty() ? "127.0.0.1:5557" : hostPort);
            }
        });
    }

    private void adbShareSteps(String spec) {
        String host = spec;
        int port = 5555;
        int c = spec.lastIndexOf(':');
        if (c > 0) {
            host = spec.substring(0, c);
            try {
                port = Integer.parseInt(spec.substring(c + 1).trim());
            } catch (Throwable ignore) {
            }
        }
        String key = "sharecheck:" + spec;      // 合成 key：不碰真实目标的登记
        java.net.Socket sock = null;
        com.macwin.app.adb.AdbClient a = null;
        com.macwin.app.adb.AdbClient b = null;
        try {
            sock = new java.net.Socket();
            sock.connect(new java.net.InetSocketAddress(host, port), 3000);
            sock.setSoTimeout(5000);
            com.macwin.app.adb.AdbTransport tr =
                    new com.macwin.app.adb.AdbTransport.SocketTransport(sock, "sharecheck:" + spec);
            a = AdbClient.openShared(ctx, tr, key, 0, 5000);
            Log.i(TAG, "adbshare: step=open refs_expected=1 shared=" + AdbClient.dumpShared().size());
            // 第二个门面必须命中登记表（不是新建连接）
            b = AdbClient.connect(ctx, key, 0, 5000);
            Log.i(TAG, "adbshare: step=second_client shared=" + AdbClient.dumpShared().size()
                    + " entries=" + AdbClient.dumpShared());
            String model = b.shell("getprop ro.product.model", 5000);
            Log.i(TAG, "adbshare: step=shell_via_shared out=\"" + oneLine(model) + "\"");
            b.close();
            Log.i(TAG, "adbshare: step=close_first entries=" + AdbClient.dumpShared());
            a.close();
            Log.i(TAG, "adbshare: step=close_second entries=" + AdbClient.dumpShared());
            AdbClient.unshare(key);
            Log.i(TAG, "adbshare: ok=1 entries_after_unshare=" + AdbClient.dumpShared().size());
            dropPhase(host, port, key);
        } catch (Throwable e) {
            Log.w(TAG, "adbshare: ok=0 err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        } finally {
            if (a != null) a.close();
            if (b != null) b.close();
            try {
                if (sock != null) sock.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 第二阶段：模拟"USB 被拔掉"。
     *
     * <p>要证明的是**死亡会传染**：底层传输一断，基于它的 {@code connect} 必须立刻抛出可读原因，
     * 不能返回一个"看起来还活着、永远读不到数据"的门面 —— 那种门面会让 DeviceLink 的 heal 与看门狗
     * 永远不触发（画面停在最后一帧，日志里什么都没有）。
     */
    private void dropPhase(String host, int port, String baseKey) {
        String key = baseKey + ":drop";
        java.net.Socket sock = null;
        AdbClient c = null;
        try {
            sock = new java.net.Socket();
            sock.connect(new java.net.InetSocketAddress(host, port), 3000);
            sock.setSoTimeout(5000);
            com.macwin.app.adb.AdbTransport tr =
                    new com.macwin.app.adb.AdbTransport.SocketTransport(sock, "sharecheck-drop");
            c = AdbClient.openShared(ctx, tr, key, 0, 5000);
            Log.i(TAG, "adbshare: step=drop_open entries=" + AdbClient.dumpShared());
            sock.close();          // ← 等价于 USB 拔出：传输立刻 EOF，读线程退出 → 连接关闭
            Thread.sleep(400);
            Log.i(TAG, "adbshare: step=drop closed_transport=1 entries=" + AdbClient.dumpShared());
            try {
                AdbClient.connect(ctx, key, 0, 3000);
                Log.w(TAG, "adbshare: step=drop result=unexpected_success（应当失败）");
            } catch (java.io.IOException e) {
                Log.i(TAG, "adbshare: step=drop ok=1 connect_err=\"" + e.getMessage() + "\"");
            } catch (Throwable t) {
                Log.w(TAG, "adbshare: step=drop result=unexpected_err="
                        + t.getClass().getSimpleName() + ":" + t.getMessage());
            }
        } catch (Throwable e) {
            Log.w(TAG, "adbshare: drop ok=0 err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        } finally {
            if (c != null) c.close();
            AdbClient.unshare(key);
            try {
                if (sock != null) sock.close();
            } catch (Throwable ignore) {
            }
            Log.i(TAG, "adbshare: drop done entries=" + AdbClient.dumpShared().size());
        }
    }

    /**
     * {@code --ez usb_selfcheck true}：把「不是 adb / 未授权 / 等待授权 / 已授权 / 已连接」五种行的
     * 最终文案打出来（模拟器造不出真 USB，真机很难随时造出"非 adb"设备）。
     */
    public void usbRowSelfCheck() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                for (String line : UsbDevices.selfCheckRows()) {
                    Log.i(TAG, "usbtext: " + line);
                }
                Log.i(TAG, "usbtext: done cases=" + UsbDevices.selfCheckRows().size()
                        + " thread=" + Thread.currentThread().getName());
                usbReenumSelfCheckSteps();
            }
        });
    }

    /**
     * 重枚举自检（{@code --ez usb_selfcheck true}）：三个 case，全部用现成的生产代码跑。
     *
     * <p>为什么能在没有 OTG 的模拟器上验：
     * <ul>
     *   <li>case 1 用**本机 loopback 上的假 adbd**（只回 A_CNXN）拿到一条 refs=1 的真实共享登记，
     *       再走 {@link #releaseUsbLink} 断言 unshare 后 refs=0 —— 验的是 AdbClient 的引用计数语义；</li>
     *   <li>case 2 用假枚举行驱动 {@link #usbApplyEnumeration}（selfCheck=true，不弹真授权窗），
     *       断言“重枚举 + 未授权 → NEED_AUTH → 授权到位 → 自动重连”；</li>
     *   <li>case 3 断言三条关键日志真的进了 {@link #usbLogRing}。</li>
     * </ul>
     * 输出 {@code usb: selfcheck ok=1 cases=3}。
     */
    private void usbReenumSelfCheckSteps() {
        synchronized (usbLogRing) {
            usbLogRing.clear();
        }
        boolean ok1 = usbSelfCheckReleaseOldConnection();
        boolean ok2 = usbSelfCheckNeedAuthThenReconnect();
        boolean ok3 = usbLogSeen("usb: state ") && usbLogSeen("usb: 重枚举 ")
                && usbLogSeen("usb: 自动重连 ");
        Log.i(TAG, "usb: selfcheck case=3 name=log_keywords state=" + usbLogSeen("usb: state ")
                + " reenum=" + usbLogSeen("usb: 重枚举 ")
                + " auto=" + usbLogSeen("usb: 自动重连 ") + " ok=" + (ok3 ? 1 : 0));
        Log.i(TAG, "usb: selfcheck ok=" + (ok1 && ok2 && ok3 ? 1 : 0) + " cases=3");
    }

    /** case 1：refs=1 → unshare 后 refs=0（用 loopback 上的假 adbd 得到一条真实登记）。 */
    private boolean usbSelfCheckReleaseOldConnection() {
        java.net.ServerSocket server = null;
        RemoteTarget t = new RemoteTarget(0x18d1, 0x4e11, "", "USB selfcheck");
        t.busDev = "005-006";
        String key = AdbClient.shareKey(t.adbHost(), t.adbPort());
        AdbClient facade = null;
        try {
            server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
            final java.net.ServerSocket ss = server;
            Thread adbd = new Thread(new Runnable() {
                @Override
                public void run() {
                    fakeAdbd(ss);
                }
            }, "usb-selfcheck-adbd");
            adbd.setDaemon(true);
            adbd.start();
            java.net.Socket sock = new java.net.Socket();
            sock.connect(new java.net.InetSocketAddress("127.0.0.1", server.getLocalPort()), 2000);
            sock.setSoTimeout(5000);
            com.macwin.app.adb.AdbTransport tr =
                    new com.macwin.app.adb.AdbTransport.SocketTransport(sock, "selfcheck-adbd");
            facade = AdbClient.openShared(ctx, tr, t.adbHost(), t.adbPort(), 5000);
            int refs0 = sharedRefs(key);
            int before = releaseUsbLink(t, "selfcheck");
            int refs1 = sharedRefs(key);
            boolean ok = refs0 == 1 && before == 1 && refs1 == 0 && before == refs0;
            Log.i(TAG, "usb: selfcheck case=1 name=release_old_connection key=" + key
                    + " refs=" + refs0 + "->" + refs1 + " ok=" + (ok ? 1 : 0));
            return ok;
        } catch (Throwable e) {
            Log.w(TAG, "usb: selfcheck case=1 name=release_old_connection ok=0 err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            return false;
        } finally {
            if (facade != null) facade.close();
            try {
                if (server != null) server.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /** case 2：重枚举（005-006 → 005-007）+ 未授权 → NEED_AUTH；授权到位 → 自动重连。 */
    private boolean usbSelfCheckNeedAuthThenReconnect() {
        RemoteTarget t = new RemoteTarget(0x18d1, 0x4e11, "", "USB selfcheck");
        t.busDev = "005-006";
        t.state = RemoteTarget.CONNECTED;
        UsbDevices.Row noPerm = new UsbDevices.Row("/dev/bus/usb/005/007", 0x18d1, 0x4e11, "",
                "Xiaomi", "Xiaomi_15_Pro", "005-007", true, false, "0:0xff/0x42/0x01");
        UsbDevices.Row granted = new UsbDevices.Row("/dev/bus/usb/005/007", 0x18d1, 0x4e11, "",
                "Xiaomi", "Xiaomi_15_Pro", "005-007", true, true, "0:0xff/0x42/0x01");
        try {
            int s1 = usbApplyEnumeration(t, noPerm, "selfcheck", true, true);
            boolean needAuth = s1 == 1 && t.state == RemoteTarget.NEED_AUTH
                    && usbReconnect.contains(t.key());
            int s2 = usbApplyEnumeration(t, granted, "selfcheck", true, true);
            boolean reconnect = s2 == 2 && !usbReconnect.contains(t.key())
                    && nextUsbState(false, true, true, RemoteTarget.NEED_AUTH)
                    == RemoteTarget.CONNECTING;
            boolean ok = needAuth && reconnect;
            Log.i(TAG, "usb: selfcheck case=2 name=need_auth_then_auto_reconnect"
                    + " old=005-006 new=" + t.busDev
                    + " state1=" + RemoteTarget.stateName(RemoteTarget.NEED_AUTH)
                    + " need_auth=" + (needAuth ? 1 : 0)
                    + " reconnect=" + (reconnect ? 1 : 0) + " ok=" + (ok ? 1 : 0));
            return ok;
        } finally {
            usbReconnect.remove(t.key());
        }
    }

    /** 最小假 adbd：读一个包（必须是 A_CNXN），回一个 A_CNXN 让 AdbConnection 握手成功。 */
    private static void fakeAdbd(java.net.ServerSocket server) {
        try (java.net.Socket sock = server.accept()) {
            java.io.DataInputStream in = new java.io.DataInputStream(sock.getInputStream());
            java.io.OutputStream out = sock.getOutputStream();
            byte[] header = new byte[com.macwin.app.adb.AdbPacket.HEADER_SIZE];
            in.readFully(header);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(header)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int cmd = b.getInt();
            b.getInt();
            b.getInt();
            int len = b.getInt();
            if (len > 0) in.readFully(new byte[len]);
            if (cmd != com.macwin.app.adb.AdbPacket.A_CNXN) return;
            byte[] payload = "device::usb-selfcheck\0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.write(com.macwin.app.adb.AdbPacket.encode(
                    com.macwin.app.adb.AdbPacket.A_CNXN,
                    com.macwin.app.adb.AdbPacket.A_VERSION, 4096, payload));
            out.flush();
            while (in.read() >= 0) {
                // 保持连接，直到 selfcheck 调 close()
            }
        } catch (Throwable ignore) {
        }
    }

    /** {@code --ez usb_connect true}：把 USB 建连的每一步（枚举→权限→claim→CNXN→shell）打出来。 */
    public void usbProbe(final String spec) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                probeUsbSteps(spec);
            }
        });
    }

    private void probeUsbSteps(String spec) {
        long t0 = System.currentTimeMillis();
        Log.i(TAG, "usbprobe: start spec=" + (spec == null || spec.isEmpty() ? "-" : spec));
        // 1) 枚举（完整清单，含不是 adb 的）
        List<UsbDevices.Row> rows = UsbDevices.scan(ctx);
        Log.i(TAG, "usbprobe: step=enumerate devices=" + rows.size()
                + " state=" + UsbDevices.usbState(ctx)
                + " host_supported=" + (UsbDevices.hostSupported(ctx) ? 1 : 0));
        for (UsbDevices.Row r : rows) Log.i(TAG, "usbprobe: inventory " + UsbDevices.describeFull(ctx, r));
        if (rows.isEmpty()) {
            Log.w(TAG, "usbprobe: ok=0 reason=" + UsbDevices.emptyReason(ctx, 0));
            return;
        }
        // 2) 选设备（spec 为空 = 第一个 adb 候选）
        String want = spec == null ? "" : spec.trim().toLowerCase(java.util.Locale.US);
        UsbDevices.Row pick = null;
        for (UsbDevices.Row r : rows) {
            if (!r.adb) continue;
            if (!want.isEmpty()
                    && !want.equals(RemoteTarget.usbId(r.vid, r.pid))
                    && !want.equals(r.deviceName)
                    && !want.equals(r.busDev)) continue;
            pick = r;
            if (r.granted) break;
        }
        if (pick == null) {
            Log.w(TAG, "usbprobe: ok=0 reason=没有匹配的 adb 设备 spec="
                    + spec + " adb_devices=0（" + UsbDevices.noAdbReason(rows.size()) + "）");
            return;
        }
        Log.i(TAG, "usbprobe: pick vid_pid=" + RemoteTarget.usbId(pick.vid, pick.pid)
                + " bus_dev=" + pick.busDev + " granted=" + (pick.granted ? 1 : 0));
        // 3) 权限（阻塞等广播，上限 60s；真机实测 3.7s）
        if (!pick.granted) {
            long w0 = System.currentTimeMillis();
            synchronized (usbPermLock) {
                usbPermResult = null;
            }
            boolean sent = UsbDevices.requestPermission(ctx, pick.deviceName);
            long deadline = System.currentTimeMillis() + USB_PERMISSION_TIMEOUT_MS;
            synchronized (usbPermLock) {
                while (usbPermResult == null) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    try {
                        usbPermLock.wait(Math.min(left, 1000L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            boolean granted = UsbDevices.hasPermission(ctx, pick.deviceName);
            Log.i(TAG, "usbprobe: step=permission sent=" + (sent ? 1 : 0)
                    + " granted=" + (granted ? 1 : 0)
                    + " wait_ms=" + (System.currentTimeMillis() - w0));
            if (!granted) {
                Log.w(TAG, "usbprobe: ok=0 reason=未授权（" + USB_PERMISSION_TIMEOUT_MS
                        + "ms 内没收到 granted=true 广播）");
                return;
            }
        } else {
            Log.i(TAG, "usbprobe: step=permission granted=1 skip=1 reason=已有权限");
        }
        // 4) claimInterface → CNXN → shell（复用 R8 的 AdbUsb/BulkAdbTransport/AdbConnection）
        com.macwin.app.adb.BulkAdbTransport transport = null;
        com.macwin.app.adb.AdbConnection conn = null;
        try {
            com.macwin.app.adb.AdbUsb.Candidate cand = null;
            for (com.macwin.app.adb.AdbUsb.Candidate c
                    : com.macwin.app.adb.AdbUsb.findCandidates(ctx)) {
                if (c.device.getDeviceName().equals(pick.deviceName)) {
                    cand = c;
                    break;
                }
            }
            if (cand == null) throw new java.io.IOException("findCandidates 里没有 " + pick.deviceName);
            long c0 = System.currentTimeMillis();
            transport = com.macwin.app.adb.AdbUsb.open(ctx, cand, 10000);
            Log.i(TAG, "usbprobe: step=claim ok=1 transport=" + transport.describe()
                    + " cost_ms=" + (System.currentTimeMillis() - c0));
            java.io.File keyFile = new java.io.File(ctx.getFilesDir(), "adbkey");
            conn = com.macwin.app.adb.AdbConnection.open(transport, transport.describe(), 0, 10000,
                    com.macwin.app.adb.AdbConnection.AdbKey.load(keyFile));
            Log.i(TAG, "usbprobe: step=cnxn ok=1 version=0x" + Integer.toHexString(conn.version())
                    + " peer_maxdata=" + conn.peerMaxData()
                    + " auth=" + (conn.authUsed() ? "required" : "skipped")
                    + " banner=" + oneLine(conn.banner()));
            com.macwin.app.adb.AdbStream s = conn.open("shell:getprop ro.product.model", 8000);
            String out;
            try {
                out = s.readAllText(8000, 16 * 1024);
            } finally {
                s.close();
            }
            Log.i(TAG, "usbprobe: step=shell ok=1 cmd=getprop_ro.product.model out=\""
                    + oneLine(out) + "\"");
            Log.i(TAG, "usbprobe: ok=1 cost_ms=" + (System.currentTimeMillis() - t0));
        } catch (Throwable e) {
            Log.w(TAG, "usbprobe: ok=0 cost_ms=" + (System.currentTimeMillis() - t0)
                    + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
        } finally {
            if (conn != null) {
                conn.close();          // 关连接会连带关 transport（含 releaseInterface）
            } else if (transport != null) {
                transport.close();
            }
        }
    }

    // ------------------------------------------------------------------ App 列表

    /**
     * 调试：读对端 server 的日志尾部（{@code --ez dump_remote_log true}）。
     *
     * <p>阻塞（走 adb shell），必须在后台线程调用；只读，不改变任何状态。
     */
    /** 调试：在对端跑 shell（阻塞，后台线程用）。 */
    /** 调试：取远端屏诊断行。 */
    public String remoteDiag(RemoteTarget t, int winId) {
        if (t == null) return "(无目标)";
        DeviceLink l;
        synchronized (links) {
            l = links.get(t.key());
        }
        if (l == null) return "(没有 link)";
        return l.remoteDiag(winId);
    }

    public String remoteShell(RemoteTarget t, String cmd) {
        if (t == null) return "(无目标)";
        DeviceLink l;
        synchronized (links) {
            l = links.get(t.key());
        }
        if (l == null) return "(没有 link)";
        return l.remoteShell(cmd);
    }

    /** 调试：把本机文件推到对端（sync: SEND），用于给对端装探针 APK。 */
    public String pushFile(RemoteTarget t, String localPath, String remotePath) {
        if (t == null) return "(无目标)";
        DeviceLink l;
        synchronized (links) {
            l = links.get(t.key());
        }
        if (l == null) return "(没有 link)";
        return l.pushLocalFile(localPath, remotePath);
    }

    public String remoteLog(RemoteTarget t) {
        if (t == null) return "(无目标)";
        DeviceLink l;
        synchronized (links) {
            l = links.get(t.key());
        }
        if (l == null) return "(没有 link)";
        return l.remoteLogTail();
    }

    /** 已缓存的 App 列表（没加载过返回空表）。 */
    public List<RemoteApp> apps(RemoteTarget t) {
        if (t == null) return Collections.emptyList();
        DeviceLink l;
        synchronized (links) {
            l = links.get(t.key());
        }
        if (l == null) return Collections.emptyList();
        return l.apps();
    }

    /** 加载 App 列表（异步，完成时 notifyChanged）。 */
    public void loadApps(final RemoteTarget t) {
        if (t == null || t.state != RemoteTarget.CONNECTED) return;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                DeviceLink l;
                synchronized (links) {
                    l = links.get(t.key());
                }
                if (l == null) return;
                try {
                    int n = l.listApps().size();
                    Log.i(TAG, "rdevice: apps ok=1 target=" + t.key() + " count=" + n);
                } catch (Throwable e) {
                    t.lastError = "列 App 失败 " + e.getClass().getSimpleName() + ":" + e.getMessage();
                    // 传输已经没了（USB 掉链 / 共享连接被关）：必须把状态降级，
                    // 否则设备行一直显示"已连接"，用户点的是一条死链，只能看到报错。
                    String m = String.valueOf(e.getMessage());
                    if (m.contains("连接已关闭") || m.contains("共享连接已断开")
                            || m.contains("Socket") || m.contains("EOF")) {
                        try {
                            l.close();      // 收掉死链（含共享连接注销），下一次连接会重建传输
                        } catch (Throwable ignore) {
                        }
                        t.state = RemoteTarget.IDLE;
                        Log.w(TAG, "rdevice: 传输已断 → 降级为未连接 target=" + t.key()
                                + " reason=" + t.lastError);
                        notifyChanged();
                    }
                    Log.w(TAG, "rdevice: apps ok=0 target=" + t.key() + " err=" + t.lastError);
                }
                notifyChanged();
                fetchIcons(l, t, l.apps());
            }
        });
    }

    // ------------------------------------------------------------------ App 图标

    /** 已排队/在跑的最新一轮图标任务号（按 target.key()）。只在该唯一后台线程上读写。 */
    private final Map<String, Integer> iconJobs = new HashMap<>();
    private int iconJobSeq;
    /** 每拉这么多个打一行进度（真机 80 个 App：一行一行打会把 logcat 刷满）。 */
    private static final int ICON_LOG_EVERY = 8;
    /**
     * 每一批拉这么多个就让出后台线程（真机 80 个 App 一轮要几秒：不能一次占住 device-io，
     * 否则用户马上点另一台设备时，那台的「列 App」要排在整轮图标后面）。
     */
    private static final int ICON_BATCH = 4;

    /**
     * 刷图标（串行）：一次只有一个 {@code ICON} 在飞，每个包最多试 1 次，**按 {@link #ICON_BATCH} 分批**
     * 重新排进 device-io 队列。
     *
     * <p><b>不阻塞列表/滚动/别的设备</b>：每拿到一个就 {@code notifyChanged()} 让菜单重画一格；
     * 拿不到就留白（Taskbar 画首字色块），完全不影响点 App 开窗口；一批（4 个，约 200ms）之后就把
     * 后台线程让出来，别的命令（换设备列 App、开窗口）可以插进来。
     *
     * <p><b>可中断</b>：新一轮 {@link #loadApps} 会把任务号加一（旧的下一批直接退出）；
     * 断开/重连把 {@code t.state} 改掉也会让它退出。通道断了（token 被 session bind 换掉）则整轮收手，
     * 不逐包重试。
     */
    private void fetchIcons(final DeviceLink l, final RemoteTarget t, final List<RemoteApp> list) {
        if (list.isEmpty()) return;
        final int job = ++iconJobSeq;
        iconJobs.put(t.key(), job);
        // [done, cached, fetched, fail]：跨批次累计（这个 map/数组都只在该唯一后台线程上读写）
        runIconBatch(l, t, list, job, 0, new int[4]);
    }

    private void runIconBatch(final DeviceLink l, final RemoteTarget t, final List<RemoteApp> list,
                              final int job, final int from, final int[] stat) {
        int i = from;
        for (; i < list.size() && i < from + ICON_BATCH; i++) {
            Integer cur = iconJobs.get(t.key());
            if (cur == null || cur != job || t.state != RemoteTarget.CONNECTED) {
                Log.i(TAG, "rdevice: icons abort target=" + t.key() + " done=" + stat[0]
                        + "/" + list.size() + " reason=新任务或已断开");
                return;
            }
            RemoteApp a = list.get(i);
            Bitmap hit = RemoteIcons.load(ctx, a.pkg);
            if (hit != null) {
                stat[1]++;
            } else {
                try {
                    byte[] png = l.iconPng(a.pkg);
                    Bitmap b = BitmapFactory.decodeByteArray(png, 0, png.length);
                    if (b == null) throw new IOException("decode 失败 bytes=" + png.length);
                    RemoteIcons.put(ctx, a.pkg, b);
                    stat[2]++;
                } catch (Throwable e) {
                    stat[3]++;
                    if (l.auxCtlBroken()) {
                        Log.w(TAG, "rdevice: icons abort target=" + t.key() + " done=" + stat[0]
                                + "/" + list.size() + " fail=" + stat[3] + " reason="
                                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                        return;
                    }
                }
            }
            stat[0]++;
            if (stat[0] % ICON_LOG_EVERY == 0 || stat[0] == list.size()) {
                Log.i(TAG, "rdevice: icons " + stat[0] + "/" + list.size() + " cache=" + stat[1]
                        + " fetch=" + stat[2] + " fail=" + stat[3]
                        + " disk=" + RemoteIcons.diskCount(ctx));
            }
            notifyChanged();    // 拿到新图标就刷一格；命中缓存/失败只是合并重画，代价可忽略
        }
        if (i < list.size()) {
            final int next = i;
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    runIconBatch(l, t, list, job, next, stat);
                }
            });
        }
    }

    // ------------------------------------------------------------------ 开窗口

    /**
     * 在远端设备上打开一个 App 窗口（异步：OPEN 要建 VD + am start，几百 ms 到几秒，绝不能占 UI 线程）。
     *
     * @param slotW/slotH 出生窗口的槽位估算（spec §8.1：VD = 槽位 / zoom 就在开窗这一次算对；
     *                    窗口矩形要等 OPEN 回来才生成，所以由调用方按出生几何估一份）
     * @param zoomPct     开窗就用的渲染缩放（per-app 配置；无配置 = 50）
     */
    public void openWindow(final RemoteTarget t, final RemoteApp app, final int slotW,
                           final int slotH, final int zoomPct, final WindowCallback cb) {
        if (t == null || app == null) return;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                DeviceLink l;
                synchronized (links) {
                    l = links.get(t.key());
                }
                if (l == null) {
                    postFail(cb, t, "设备未连接（先点「连接」）");
                    return;
                }
                try {
                    final RemoteWindow w = l.openWindow(app, slotW, slotH, zoomPct);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onOpened(w);
                        }
                    });
                } catch (final Throwable e) {
                    postFail(cb, t, e.getClass().getSimpleName() + ":" + e.getMessage());
                }
            }
        });
    }

    /**
     * 这台设备 VD 的**缺省**像素规格 {@code {w, h}}（= 设备原生按编码预算缩过的那一份）；
     * 没连上返回 {@code null}。
     *
     * <p>为什么 UI 要读它：开窗时 VD 的尺寸要按“出生槽位 / zoom”先算（spec §8.1），
     * 而“出生窗口”的宽高比是跟着对端规格走的（{@code spawnRemoteWindow} 同口径）。
     */
    public int[] vdSpec(RemoteTarget t) {
        if (t == null) return null;
        DeviceLink l;
        synchronized (links) {
            l = links.get(t.key());
        }
        if (l == null) return null;
        return new int[]{l.vdW(), l.vdH()};
    }

    private void postFail(final WindowCallback cb, final RemoteTarget t, final String why) {
        Log.w(TAG, "rdevice: open window ok=0 target=" + (t == null ? "-" : t.key()) + " err=" + why);
        main.post(new Runnable() {
            @Override
            public void run() {
                cb.onFailed(t, why);
            }
        });
    }

    /** 关窗（异步）：服务端 STOP（force-stop + 释放这块 VD）。会话保留，见 {@link #closeWindow} 的实现注释。 */
    public void closeWindow(final RemoteWindow w) {
        if (w == null) return;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                // 关掉最后一个窗口后**故意不断开 session / 不停设备侧 server**：
                // 没有屏时服务端不建编码器（不烧 CPU/带宽），而重连要重推 dex + 冷启动 1~2s。
                // 真正"停 server"是用户点「断开」这个显式动作（disconnect → DeviceLink.close）。
                w.close();
                Log.i(TAG, "rdevice: window closed win=" + w.winId + " pkg=" + w.app.pkg
                        + " device=" + w.device + "（session 保留，server 仍在）");
            }
        });
    }

    /**
     * 按窗口宽高比重建这块 VD（**显式动作**，会重启对端 App）。
     *
     * <p>为什么是 reopen 而不是 resize：服务端的 {@code RemoteScreen.resize} 直接把宽高丢掉
     * （见 {@code RemoteSession.setSize}），换规格只能 STOP → 用新规格 OPEN → 重新 am start。
     *
     * @param slotW/slotH 窗口当前的像素尺寸（用窗口外框，不是槽位：fit 模式的槽位 == 旧 VD 比例）
     * @param reason      日志里的来源（{@code profile} / {@code debug}）
     */
    public void reopenWindow(final RemoteWindow w, final int slotW, final int slotH, final String reason) {
        if (w == null) return;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    w.link.reopenWindow(w, slotW, slotH, reason == null ? "profile" : reason);
                } catch (Throwable e) {
                    Log.w(TAG, "remote: reopen ok=0 win=" + w.winId
                            + " err=" + e.getClass().getSimpleName() + ":" + e.getMessage());
                }
            }
        });
    }

    /** 日志里的单行化（远端 banner/shell 输出可能含换行）。 */
    private static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r", "").replace("\n", "\\n").trim();
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }
}
