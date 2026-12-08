package com.macwin.app.device;

import java.util.Locale;

/**
 * 一台远端设备的目标（Wi-Fi 的 host:port，或 USB-OTG 的 vid:pid[:serial] + 展示名 + 连接状态）。
 *
 * <p>两种传输共用同一个模型，不另起一套并行结构：上层（设备 tab / 开窗 / 输入 / 关窗 / heal）
 * 只认 {@link RemoteTarget}，传输差异只在 {@link DeviceLink} 建连那一处出现。
 *
 * <p>状态是**可变**的、由 {@link DeviceRegistry} 在后台线程推进，UI 每帧只读：所以状态字段全部
 * volatile，且不在绘制路径里做任何同步。持久化只存传输标识 + {@code label}（状态是运行时的东西，
 * 存了会让"上次连上了"变成"这次也显示已连接"的假象）。
 */
public final class RemoteTarget {

    public static final int IDLE = 0;         // 只登记，没连
    public static final int CONNECTING = 1;   // 正在连（adb → 推 dex → 起 server → 控制面就绪）
    public static final int CONNECTED = 2;    // server 就绪，可以列 App / 开窗口
    public static final int FAILED = 3;       // 失败，原因在 lastError
    /**
     * USB 未授权（或重枚举后旧授权作废）：等系统授权广播，授权到达后自动继续连接。
     *
     * <p>为什么单独一个状态而不是复用 {@link #FAILED}：重枚举不是"失败"，插着线就不用用户管 ——
     * 状态要能让设备行显示"未授权/等待授权"，而不是把一串失败原因糊在副标题上。
     */
    public static final int NEED_AUTH = 4;

    /** Wi-Fi / adb-over-TCP：{@code host:port}，走 {@code AdbClient.connect}。 */
    public static final int TRANSPORT_TCP = 0;
    /** USB-OTG：{@code vid:pid} 直连 adbd 的 bulk 端点，走 {@code AdbUsb.open}。 */
    public static final int TRANSPORT_USB = 1;

    public final int transport;
    /** TCP 的 IP/host；USB 时是稳定标识 {@code usb:<vid>:<pid>[:<serial>]}（也直接当 key 用）。 */
    public final String host;
    /** TCP 的 adb 端口；USB 没有端口概念，恒为 0。 */
    public final int port;
    /** USB 的 VID/PID；TCP 恒为 -1。 */
    public final int vid;
    public final int pid;

    /**
     * 最近一次**成功枚举到**的 vid:pid（可随时间变化，仅用于匹配）。
     *
     * <p>为什么需要：USB 未授权时 {@code getSerialNumber()} 读不到（{@code serial=?}），
     * 而手机的复合配置会换 idProduct（实测 18d1:2d01 ↔ 18d1:4e11）——
     * 这时既不能按序列号、也不能按构造时的 vid:pid 认人，只能按"上次见过的 pid"认。
     */
    public volatile int lastVid = -1;
    public volatile int lastPid = -1;

    /** USB 序列号；空串 = 设备描述符里没有（真机实测小米 15 Pro 就是没有）或没有读权限。 */
    public final String serial;

    /**
     * 本次枚举到的 {@code busnum-devnum}（如 {@code 005-004}），**不持久化**。
     *
     * <p>为什么需要它：真机实测 USB 侧拿不到序列号（{@code serial=?}），只靠 vid:pid 时，
     * 同型号两台设备会算出同一个 key。运行时唯一标识必须带上 bus-dev，否则两台物理设备会被
     * 当成同一台 → 共用一条 adb 连接 → 两个 AdbConnection 抢同一对 bulk 端点（互相偷包）。
     */
    public volatile String busDev = "";

    /** 展示名（用户可改；缺省是 host:port 或 "USB 设备 vid:pid"）。 */
    public String label;

    public volatile int state = IDLE;
    /** 失败原因（含远端 log 尾部）；"-" = 没有错误。 */
    public volatile String lastError = "-";
    public volatile long lastSeenAt;

    public RemoteTarget(String host, int port, String label) {
        this.transport = TRANSPORT_TCP;
        this.host = host;
        this.port = port;
        this.vid = -1;
        this.pid = -1;
        this.serial = "";
        this.label = label == null || label.isEmpty() ? host + ":" + port : label;
    }

    public RemoteTarget(int vid, int pid, String serial, String label) {
        this.transport = TRANSPORT_USB;
        this.vid = vid;
        this.pid = pid;
        this.serial = serial == null ? "" : serial.trim();
        this.host = usbKey(vid, pid, this.serial);
        this.port = 0;
        this.label = label == null || label.isEmpty() ? "USB " + usbId(vid, pid) : label;
    }

    public boolean isUsb() {
        return transport == TRANSPORT_USB;
    }

    public String transportName() {
        return transport == TRANSPORT_USB ? "USB" : "WLAN";
    }

    /** {@code 18d1:4e11}（日志/文案用的短标识）。 */
    public static String usbId(int vid, int pid) {
        return String.format(Locale.US, "%04x:%04x", vid, pid);
    }

    /**
     * USB 设备的稳定 key：{@code usb:<vid>:<pid>[:<serial>]}。
     *
     * <p><b>没有序列号时会退化</b>成 {@code usb:<vid>:<pid>} —— 那时两台同型号设备会撞同一个 key
     * （持久化上只能混淆，运行时靠 {@link #busDev} 区分；见字段注释）。
     */
    public static String usbKey(int vid, int pid, String serial) {
        // ★ 2026-11-28（真机实测）：**序列号优先**，vid:pid 不进 key。
        //   原因：小米机在"USB 用途 / 复合配置"切换时 idProduct 会变（实测 18d1:2d01 ↔ 18d1:4e11），
        //   把 pid 写进 key 的后果是同一台手机在设备表里裂成 2~3 行，而且"当前这一行"往往不是
        //   那个 state=已连接 的旧行 → 点它拿不到 App 列表、也连不上（用户实测就是这么"用不了"）。
        //   序列号是稳定的（2797e550 / 6a19a37c），vid:pid 只用于展示。
        String sr = serial == null ? "" : serial.trim();
        if (!sr.isEmpty()) return "usb:s:" + sr.replace(':', '_').replace(' ', '_');
        return "usb:" + usbId(vid, pid);   // 真拿不到序列号（未授权时）只能退化成 vid:pid
    }

    /**
     * 唯一键：USB = {@link #usbKey}；TCP = {@code host:port}（端口是 adb 端口，不会两台共用）。
     *
     * <p>同时是持久化的一行、以及 {@code links}/{@code apps} 的索引。
     */
    public String key() {
        return port <= 0 ? host : host + ":" + port;
    }

    /**
     * 传给 adb 层（{@code AdbClient} / {@code RemoteSession}）的 host：USB 带上 bus-dev。
     *
     * <p>{@code AdbClient.shareKey(host, port)} 会拿它当共享连接的 key —— 也就是
     * {@link #key()} + 运行时 busDev。**登记方（DeviceLink）与消费方（RemoteSession 内部的
     * connect）必须都从本方法取**，差一个字符就会变成"新建第二条连接"。
     */
    public String adbHost() {
        if (!isUsb()) return host;
        return busDev == null || busDev.isEmpty() ? host : host + ":" + busDev;
    }

    /** 传给 adb 层的 port：USB 恒为 0（{@code shareKey} 会因此退化成"只有 host"）。 */
    public int adbPort() {
        return isUsb() ? 0 : port;
    }

    public boolean connected() {
        return state == CONNECTED;
    }

    public static String stateName(int s) {
        switch (s) {
            case CONNECTING: return "连接中";
            case CONNECTED: return "已连接";
            case FAILED: return "失败";
            case NEED_AUTH: return "未授权";
            default: return "未连接";
        }
    }

    /**
     * 一行持久化：TCP = {@code host SEP port SEP label}；USB = {@code usb SEP vid SEP pid SEP serial SEP label}
     * （SEP = \u0001，与 desk_icons/app_cfg 同一风格）。
     *
     * <p>USB 行以字面量 {@code usb} 开头：TCP 行第一段是 host，而 {@code usb} 这种单段主机名
     * 不可能带端口（TCP 行至少两段），所以两种行不会互相误解析。
     */
    String encode() {
        String clean = label.replace('\u0001', ' ').replace('\n', ' ');
        if (isUsb()) {
            return "usb" + '\u0001' + vid + '\u0001' + pid + '\u0001'
                    + serial.replace('\u0001', ' ') + '\u0001' + clean;
        }
        return host + '\u0001' + port + '\u0001' + clean;
    }

    /**
     * 解析一行持久化记录；不合法返回 null（不抛：坏数据只跳过这一行，不能把整个设备表清空）。
     */
    static RemoteTarget decode(String line) {
        if (line == null || line.isEmpty()) return null;
        String[] f = line.split("\u0001");
        if (f.length < 2) return null;
        try {
            if ("usb".equals(f[0])) {
                if (f.length < 4) return null;
                int vid = Integer.parseInt(f[1].trim());
                int pid = Integer.parseInt(f[2].trim());
                if (vid < 0 || pid < 0) return null;
                String serial = f[3].trim();
                String label = f.length > 4 ? f[4] : "";
                return new RemoteTarget(vid, pid, serial, label);
            }
            int port = Integer.parseInt(f[1].trim());
            if (port <= 0 || port > 65535) return null;
            String label = f.length > 2 ? f[2] : "";
            return new RemoteTarget(f[0].trim(), port, label);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public String toString() {
        return key() + "(" + transportName() + "," + stateName(state) + ")";
    }
}
