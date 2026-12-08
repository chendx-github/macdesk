package com.macwin.app.device;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import com.macwin.app.adb.AdbUsb;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * USB-OTG 的「设备 tab 数据源」：枚举 {@link UsbManager#getDeviceList()}，把**每一个物理 USB 设备**
 * 翻成一行（含不是 adb 的），并把"为什么看不到设备"这件事变成可读文案。
 *
 * <p><b>为什么不是 adb 的设备也要出一行</b>：用户插上 OTG 之后的问题是"我插的东西到底认没认出来"。
 * 只列 adb 候选时，插个 U 盘/键鼠/摄像头会得到一片空白，用户无法区分"没识别"和"不是 adb 设备"。
 *
 * <p>本类只做"读"与"请求授权"，全部是阻塞调用（binder / 权限弹窗），**必须在后台线程调用**
 * （{@link DeviceRegistry} 的 device-io 单线程上）。
 */
public final class UsbDevices {

    private static final String TAG = "MacDesk";

    private static final int ADB_CLASS = AdbUsb.ADB_INTERFACE_CLASS;
    private static final int ADB_SUBCLASS = AdbUsb.ADB_INTERFACE_SUBCLASS;
    private static final int ADB_PROTOCOL = AdbUsb.ADB_INTERFACE_PROTOCOL;

    private UsbDevices() {
    }

    /** 一个物理 USB 设备的快照（后台线程生成，主线程只读）。 */
    public static final class Row {

        /** {@code /dev/bus/usb/005/004}：重新查找 UsbDevice 对象与请求授权时的定位串。 */
        public final String deviceName;
        public final int vid;
        public final int pid;
        /** 空串 = 描述符里没有序列号，或没有权限读（真机实测小米 15 Pro 两种都没有）。 */
        public final String serial;
        public final String manufacturer;
        public final String product;
        /** {@code 005-004}：运行时唯一标识（同型号无序列号的两台靠它区分）。 */
        public final String busDev;
        /** 是否有 class=0xff/subclass=0x42/proto=0x01 的 adb 接口。 */
        public final boolean adb;
        /** {@link UsbManager#hasPermission} 的结果（只有 adb 设备才需要）。 */
        public final boolean granted;
        /** 接口三元组摘要，如 {@code 0:0x08/0x06/0x50}（多接口用空格分隔）。 */
        public final String interfaces;

        Row(String deviceName, int vid, int pid, String serial, String manufacturer,
            String product, String busDev, boolean adb, boolean granted, String interfaces) {
            this.deviceName = deviceName;
            this.vid = vid;
            this.pid = pid;
            this.serial = serial == null ? "" : serial;
            this.manufacturer = manufacturer == null ? "" : manufacturer;
            this.product = product == null ? "" : product;
            this.busDev = busDev == null ? "" : busDev;
            this.adb = adb;
            this.granted = granted;
            this.interfaces = interfaces == null ? "" : interfaces;
        }

        /** 与 {@link RemoteTarget#key()} 一致的身份串（adb 设备才能建成目标）。 */
        public String targetKey() {
            return RemoteTarget.usbKey(vid, pid, serial);
        }

        /** {@code USB · Xiaomi Xiaomi_15_Pro (18d1:4e11)}：用户靠厂商/型号/VID:PID 认设备。 */
        public String title() {
            String who = who();
            return "USB · " + (who.isEmpty() ? "未知设备" : who)
                    + " (" + RemoteTarget.usbId(vid, pid) + ")";
        }

        /** 厂商 + 型号（去重、下划线换空格；都读不到时给空串）。 */
        public String who() {
            String m = manufacturer.replace('_', ' ').trim();
            String p = product.replace('_', ' ').trim();
            if (m.isEmpty()) return p;
            if (p.isEmpty()) return m;
            if (p.equalsIgnoreCase(m)) return m;
            return m + " " + p;
        }

        /** 非 adb 设备的原因（灰显那一行的副标题）。 */
        public String notAdbReason() {
            return "无 adb 接口（需 " + String.format(Locale.US, "0x%02x/0x%02x/0x%02x",
                    ADB_CLASS, ADB_SUBCLASS, ADB_PROTOCOL) + "）· "
                    + hint(interfaces) + " · " + interfaces;
        }

        @Override
        public String toString() {
            return "Row{" + RemoteTarget.usbId(vid, pid) + " bus_dev=" + busDev
                    + " adb=" + (adb ? 1 : 0) + " granted=" + (granted ? 1 : 0) + "}";
        }
    }

    // ------------------------------------------------------------------ 枚举

    /** 宿主有没有 USB host 能力（没有就没法枚举 OTG 设备，空列表不能当成"没插"）。 */
    public static boolean hostSupported(Context ctx) {
        return ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST);
    }

    public static UsbManager manager(Context ctx) {
        return (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
    }

    /**
     * 枚举当前所有 USB 设备（不区分是不是 adb）。
     *
     * <p>不抛异常：极少数 ROM 的 {@code getDeviceList()} 会抛 SecurityException，那种情况下
     * 返回空表并由 {@link #emptyReason} 说明（空白页对排查毫无用处）。
     */
    public static List<Row> scan(Context ctx) {
        UsbManager mgr = manager(ctx);
        if (mgr == null) {
            Log.w(TAG, "usbscan: ok=0 reason=系统没有 UsbManager");
            return Collections.emptyList();
        }
        Map<String, UsbDevice> devices;
        try {
            devices = mgr.getDeviceList();
        } catch (Throwable e) {
            Log.w(TAG, "usbscan: ok=0 reason=getDeviceList 抛异常 err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            return Collections.emptyList();
        }
        List<Row> out = new ArrayList<>();
        if (devices == null) return out;
        for (UsbDevice d : devices.values()) {
            boolean granted = false;
            try {
                granted = mgr.hasPermission(d);
            } catch (Throwable ignore) {
            }
            String serial = "";
            if (granted) {
                try {
                    serial = d.getSerialNumber() == null ? "" : d.getSerialNumber();
                } catch (Throwable ignore) {
                    // 有的 ROM 即使有权限也不给序列号
                }
            }
            boolean adb = AdbUsb.findAdbInterface(d) != null;
            Row r = new Row(d.getDeviceName(), d.getVendorId(), d.getProductId(), serial,
                    safe(d.getManufacturerName()), safe(d.getProductName()),
                    busDev(d.getDeviceName()), adb, granted, interfaceSummary(d));
            out.add(r);
        }
        Log.i(TAG, "usbscan: ok=1 devices=" + out.size()
                + " adb=" + countAdb(out) + " granted=" + countGranted(out)
                + " host_supported=" + (hostSupported(ctx) ? 1 : 0));
        for (Row r : out) {
            Log.i(TAG, "usbscan: device vid_pid=" + RemoteTarget.usbId(r.vid, r.pid)
                    + " bus_dev=" + (r.busDev.isEmpty() ? "-" : r.busDev)
                    + " adb=" + (r.adb ? 1 : 0) + " granted=" + (r.granted ? 1 : 0)
                    + " ifaces=[" + r.interfaces + "]"
                    + " manufacturer=" + orDash(r.manufacturer)
                    + " product=" + orDash(r.product)
                    + " serial=" + (r.serial.isEmpty() ? "?" : r.serial)
                    // 链路速率：12Mbps = 插在 USB1.1 口/劣质线，视频一跑就会掉链（真机踩过）
                    + " speed_mbps=" + linkSpeedMbps(r.busDev)
                    + (linkSpeedMbps(r.busDev) > 0 && linkSpeedMbps(r.busDev) < 200 ? " ⚠低速链路" : ""));
        }
        return out;
    }

    private static int countAdb(List<Row> rows) {
        int n = 0;
        for (Row r : rows) if (r.adb) n++;
        return n;
    }

    private static int countGranted(List<Row> rows) {
        int n = 0;
        for (Row r : rows) if (r.adb && r.granted) n++;
        return n;
    }

    /** 在设备列表里按 {@code /dev/bus/usb/...} 重新取 UsbDevice（快照里的对象可能已经过期）。 */
    public static UsbDevice find(Context ctx, String deviceName) {
        UsbManager mgr = manager(ctx);
        if (mgr == null || deviceName == null) return null;
        try {
            Map<String, UsbDevice> list = mgr.getDeviceList();
            if (list == null) return null;
            for (UsbDevice d : list.values()) {
                if (deviceName.equals(d.getDeviceName())) return d;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /**
     * 目标是不是这个物理设备。
     *
     * <p>判定顺序：vid/pid 必须一致；目标有序列号时才比序列号（拿不到序列号的 ROM 上
     * {@code getSerialNumber()} 会抛 SecurityException，那时按 vid/pid 认，同型号多台由
     * {@link RemoteTarget#busDev} 在运行时区分）。
     */
    /**
     * 读 USB 链路的协商速率（Mbps，读不到返回 -1）。
     *
     * <p>为什么要读：ADT-3 有三个控制器（xhci=USB3 / ehci=USB2 / ohci=USB1.1），
     * 插到 OHCI 口时内核会写 {@code not running at top speed; connect to a high speed hub}，
     * 实测 {@code speed=12}（USB 1.1）。12Mbps 带不动我们的视频流 + adb 突发，
     * 表现就是用户说的"一用就断"。这个值世界可读（无需 root），所以扫描时顺手取来打进日志。
     *
     * @param busDev 形如 {@code 004-003}：总线号用十进制、设备号用十进制，sysfs 里是 {@code 4-1}
     */
    /**
     * 把一份枚举行和已登记目标对起来（比 {@link #matches} 宽一档）。
     *
     * <p>三级判据，从严到宽：
     * <ol>
     *   <li>两边都有序列号 → 只比序列号（pid 会随复合配置变，不能比）；</li>
     *   <li>枚举行没有序列号（未授权读不到）→ 比"上次见过的 vid:pid"；</li>
     *   <li>还不行且**当前只有一台 adb 设备** → 就当它是（单设备启发式）；
     *       这条是"重枚举后权限被收回 → 我们认不出 → 用户只能手动重新授权"的死结的解。</li>
     * </ol>
     */
    public static boolean matchesRow(RemoteTarget t, Row r, boolean singleAdb) {
        if (t == null || r == null || !t.isUsb() || !r.adb) return false;
        String mine = t.serial == null ? "" : t.serial.trim();
        String rowS = r.serial == null ? "" : r.serial.trim();
        if (!mine.isEmpty() && !rowS.isEmpty()) return rowS.equals(mine);
        if (t.lastVid == r.vid && t.lastPid == r.pid) return true;
        if (t.vid == r.vid && t.pid == r.pid) return true;
        return singleAdb && !mine.isEmpty();
    }

    public static int linkSpeedMbps(String busDev) {
        if (busDev == null || !busDev.contains("-")) return -1;
        String[] p = busDev.split("-");
        if (p.length != 2) return -1;
        int bus, dev;
        try {
            bus = Integer.parseInt(p[0]);
            dev = Integer.parseInt(p[1]);
        } catch (Throwable t) {
            return -1;
        }
        // 注意：**不能**直接把 bus-devnum 拼成 sysfs 路径 —— sysfs 用的是"端口路径"
        // （例如 `4-1`），跟 /dev/bus/usb/004/003 的 devnum 不是一回事（实测拼 `4-3` 读不到）。
        // 只能扫一遍，按 busnum+devnum 对出来。
        java.io.File[] dirs = new java.io.File("/sys/bus/usb/devices").listFiles();
        if (dirs == null) return -1;
        for (java.io.File dir : dirs) {
            try {
                if (readInt(new java.io.File(dir, "busnum")) != bus) continue;
                if (readInt(new java.io.File(dir, "devnum")) != dev) continue;
                java.io.File f = new java.io.File(dir, "speed");
                if (!f.canRead()) return -2;             // -2 = 找到了设备但没权限读（SELinux/权限）
                return Math.round(readFloat(f));
            } catch (Throwable ignore) {
            }
        }
        return -1;                                        // -1 = 没对上（设备可能已拔出）
    }

    private static int readInt(java.io.File f) throws java.io.IOException {
        return Integer.parseInt(readLine(f).trim());
    }

    private static float readFloat(java.io.File f) throws java.io.IOException {
        return Float.parseFloat(readLine(f).trim());
    }

    private static String readLine(java.io.File f) throws java.io.IOException {
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
        try {
            String s = r.readLine();
            return s == null ? "" : s;
        } finally {
            try {
                r.close();
            } catch (Throwable ignore) {
            }
        }
    }

    public static boolean matches(RemoteTarget t, UsbDevice d) {
        if (t == null || d == null || !t.isUsb()) return false;
        // ★ 序列号优先（pid 会在 USB 复合配置切换时变，见 RemoteTarget.usbKey 的注释）：
        //   两边都有序列号时只比序列号；拿不到序列号（未授权时读不到）才退回 vid:pid。
        String ds = null;
        try {
            ds = d.getSerialNumber();
        } catch (Throwable ignore) {
        }
        boolean hasMine = t.serial != null && !t.serial.isEmpty();
        boolean hasDev = ds != null && !ds.isEmpty();
        if (hasMine && hasDev) return ds.equals(t.serial);
        if (d.getVendorId() != t.vid || d.getProductId() != t.pid) return false;
        return true;
    }

    // ------------------------------------------------------------------ 权限

    /**
     * 请求一次 USB 权限（弹系统窗）。结果通过 {@link AdbUsb#ACTION_USB_PERMISSION} 广播回来，
     * 由宿主注册的接收者转发给 {@link DeviceRegistry} 刷新列表。
     *
     * @return true = 请求已发出（不代表已授权）
     */
    public static boolean requestPermission(Context ctx, String deviceName) {
        UsbManager mgr = manager(ctx);
        if (mgr == null) {
            Log.w(TAG, "usbperm: ok=0 reason=系统没有 UsbManager");
            return false;
        }
        UsbDevice d = find(ctx, deviceName);
        if (d == null) {
            Log.w(TAG, "usbperm: ok=0 device=" + deviceName + " reason=设备已不在列表");
            return false;
        }
        if (mgr.hasPermission(d)) {
            Log.i(TAG, "usbperm: skip=1 device=" + deviceName + " reason=已有权限");
            return true;
        }
        try {
            PendingIntent pi = AdbUsb.permissionIntent(ctx);
            mgr.requestPermission(d, pi);
            Log.i(TAG, "usbperm: request device=" + deviceName
                    + " vid_pid=" + RemoteTarget.usbId(d.getVendorId(), d.getProductId())
                    + "（等系统弹窗，授权广播回来才刷新）");
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "usbperm: ok=0 device=" + deviceName + " err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            return false;
        }
    }

    /** 该设备当前是否有 USB 权限（权限状态只有系统说了算，广播只是通知）。 */
    public static boolean hasPermission(Context ctx, String deviceName) {
        UsbManager mgr = manager(ctx);
        UsbDevice d = find(ctx, deviceName);
        try {
            return mgr != null && d != null && mgr.hasPermission(d);
        } catch (Throwable e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 状态文案

    /**
     * 粘性广播 {@link UsbManager#ACTION_USB_STATE} 的可读快照。
     *
     * <p>为什么读它：{@code getDeviceList()} 为空时，"没插任何东西"与"本机自己正作为 USB 设备
     * 被电脑/充电器接管（host 模式起不来）"是两种完全不同的原因，只有这条广播能区分。
     * {@code connected=1} 表示 USB 口被占用（作为设备端），{@code connected=0} 才是"真的没插"。
     */
    public static String usbState(Context ctx) {
        Intent st;
        try {
            // 常量 UsbManager.ACTION_USB_STATE 不在公开 API 里，字面量与系统实现一致
            st = ctx.registerReceiver(null, new IntentFilter("android.hardware.usb.action.USB_STATE"));
        } catch (Throwable e) {
            return "-";
        }
        if (st == null) return "-";
        StringBuilder sb = new StringBuilder();
        // extra 的键是字面量（UsbManager 里的同名常量在部分 ROM 的 stub jar 上不可见）
        appendBool(sb, "connected", st, "connected");
        appendBool(sb, "configured", st, "configured");
        for (String fn : new String[]{"adb", "mtp", "ptp", "midi", "rndis", "accessory"}) {
            appendBool(sb, fn, st, fn);
        }
        return sb.length() == 0 ? "-" : sb.toString().trim();
    }

    private static void appendBool(StringBuilder sb, String name, Intent i, String key) {
        if (!i.hasExtra(key)) return;
        if (sb.length() > 0) sb.append(' ');
        sb.append(name).append('=').append(i.getBooleanExtra(key, false) ? 1 : 0);
    }

    /**
     * 「一台 USB 设备都没有」的原因 —— 必须按实际状态区分，不能写死。
     *
     * <p>行的标题已经写了「未检测到 USB 设备」，所以本方法只返回**为什么**（会原样当成副标题）。
     */
    public static String emptyReason(Context ctx, int deviceCount) {
        if (manager(ctx) == null) {
            return "本机没有 UsbManager：系统裁剪了 USB host 支持，无法接管 OTG 设备";
        }
        if (!hostSupported(ctx)) {
            return "本机不支持 USB host 模式（缺 android.hardware.usb.host），插了也只能充电";
        }
        return emptyReason(deviceCount, usbState(ctx));
    }

    /**
     * 状态串 → 空态原因（拆出来是为了能用假状态验证三种文案：模拟器永远只有 {@code connected=0}，
     * 而真机上"本机自己正被电脑当 USB 设备"那一种恰恰是最常见的困惑）。
     */
    static String emptyReason(int deviceCount, String st) {
        if (st != null && st.contains("connected=1")) {
            // 口被设备端占着：这形态就是真机诊断里的 host_connected=false sink_power=true
            return "host_connected=0 devices=" + deviceCount
                    + " · 本机现在是 USB device 模式（USB 口被主机/充电器接管：" + st
                    + "）；要么拔掉 USB 线改用 OTG 转接头，要么把本机改成 host";
        }
        if (st == null || "-".equals(st)) {
            return "host_connected=0 devices=" + deviceCount
                    + " · 读不到 USB 状态（sticky ACTION_USB_STATE 缺失，该 ROM 可能不开）";
        }
        return "host_connected=0 devices=" + deviceCount + " · 没有插 OTG 设备（" + st + "）";
    }

    /** 有设备但一个 adb 接口都没有时的诊断行。 */
    public static String noAdbReason(int deviceCount) {
        return "检测到 " + deviceCount + " 个 USB 设备，但没有一个是 adb 设备"
                + "（接口需为 class=0xff/0x42/0x01）";
    }

    /**
     * 自检：把**三种 USB 行文案**在无硬件时打印出来。
     *
     * <p>为什么需要它：模拟器没有 OTG（造不出真 USB 设备），而真机上又很难随时造出一个
     * “插上了但不是 adb”的东西（U 盘/键鼠）。而“有设备但不是 adb”这条分支恰好是用户
     * “我插的到底是什么”的唯一回答，所以用假数据把三个分支的**最终文案**跑一遍并对账。
     *
     * <p>只读：不碰 UsbManager、不发广播、不写持久化。
     */
    public static List<String> selfCheckRows() {
        List<String> out = new ArrayList<>();
        // ① 插上了但不是 adb（U 盘）：用户要靠这一行看出"我插的是什么"
        out.add(text("非adb_U盘", new Row("/dev/bus/usb/001/002", 0x0781, 0x5567, "",
                "SanDisk", "Ultra", "001-002", false, false, "0:0x08/0x06/0x50"), null, false));
        // ② adb 设备但未授权：动作必须是"授权"
        Row noPerm = new Row("/dev/bus/usb/005/004", 0x18d1, 0x4e11, "", "Xiaomi",
                "Xiaomi_15_Pro", "005-004", true, false, "0:0xff/0x42/0x01");
        out.add(text("adb_未授权", noPerm, null, false));
        // ③ 等待授权（真机实测 request → granted 约 3.7s，中间态必须可见）
        out.add(text("adb_等待授权", noPerm, null, true));
        // ④ adb 已授权但还没连：动作"连接"
        Row granted = new Row("/dev/bus/usb/005/004", 0x18d1, 0x4e11, "", "Xiaomi",
                "Xiaomi_15_Pro", "005-004", true, true, "0:0xff/0x42/0x01");
        out.add(text("adb_已授权未连接", granted, null, false));
        // ⑤ 已授权且已连接（目标存在）：动作"断开"
        RemoteTarget t = new RemoteTarget(0x18d1, 0x4e11, "", granted.title());
        t.state = RemoteTarget.CONNECTED;
        out.add(text("adb_已连接", granted, t, false));
        out.add("case=无设备_没插 title=\"未检测到 USB 设备\" sub=\""
                + emptyReason(0, "connected=0 configured=0 adb=1") + "\"");
        out.add("case=无设备_本机是设备端 title=\"未检测到 USB 设备\" sub=\""
                + emptyReason(0, "connected=1 configured=1 adb=0 mtp=1") + "\"");
        out.add("case=无设备_无状态 title=\"未检测到 USB 设备\" sub=\""
                + emptyReason(0, "-") + "\"");
        out.add("case=有设备但均非adb title=\"没有可用的 adb 设备\" sub=\""
                + noAdbReason(2) + "\"");
        // ⑥ 持久化往返：USB 目标是"一行一台"，编码/解码错一个字段就等于设备重复/丢失
        RemoteTarget persisted = new RemoteTarget(0x18d1, 0x4e11, "", "USB Xiaomi");
        RemoteTarget back = RemoteTarget.decode(persisted.encode());
        boolean same = back != null && back.key().equals(persisted.key())
                && back.vid == persisted.vid && back.pid == persisted.pid
                && back.label.equals(persisted.label);
        out.add("case=持久化往返 key=" + persisted.key()
                + " encode=\"" + persisted.encode().replace('\u0001', '|') + "\""
                + " decode_key=" + (back == null ? "null" : back.key())
                + " ok=" + (same ? 1 : 0));
        return out;
    }

    private static String text(String name, Row r, RemoteTarget t, boolean pending) {
        DeviceMenuRow row = DeviceMenuRow.usb(r, t, pending);
        return "case=" + name + " adb=" + (r.adb ? 1 : 0) + " granted=" + (r.granted ? 1 : 0)
                + " title=\"" + row.title + "\" sub=\"" + row.sub + "\""
                + " action=\"" + row.action + "\" state=" + RemoteTarget.stateName(row.state);
    }

    // ------------------------------------------------------------------ 单设备描述（dump / 日志共用一套口径）

    /** 一行一台的完整描述（{@code --ez dump_usb} 用）。 */
    public static String describeFull(Context ctx, Row r) {
        UsbDevice d = find(ctx, r.deviceName);
        StringBuilder sb = new StringBuilder();
        sb.append("usb: device=").append(r.deviceName)
                .append(" vid_pid=").append(RemoteTarget.usbId(r.vid, r.pid))
                .append(" bus_dev=").append(r.busDev.isEmpty() ? "-" : r.busDev)
                .append(" ifaces=[").append(r.interfaces).append(']')
                .append(" adb_ifaces=").append(adbInterfaceCount(d))
                .append(" manufacturer=").append(orDash(r.manufacturer))
                .append(" product=").append(orDash(r.product))
                .append(" serial=").append(r.serial.isEmpty() ? "?" : r.serial)
                .append(" permission=").append(r.granted ? "granted" : "denied")
                .append(" adb=").append(r.adb ? 1 : 0);
        if (!r.adb) sb.append(" reason=\"").append(r.notAdbReason()).append('"');
        return sb.toString();
    }

    private static int adbInterfaceCount(UsbDevice d) {
        if (d == null) return 0;
        int n = 0;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface intf = d.getInterface(i);
            if (intf.getInterfaceClass() == ADB_CLASS
                    && intf.getInterfaceSubclass() == ADB_SUBCLASS
                    && intf.getInterfaceProtocol() == ADB_PROTOCOL) n++;
        }
        return n;
    }

    /** {@code 0:0x08/0x06/0x50 1:0xff/0x42/0x01}：没有这一串，非 adb 设备的"原因"就只能靠猜。 */
    public static String interfaceSummary(UsbDevice d) {
        StringBuilder sb = new StringBuilder();
        if (d == null) return sb.toString();
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface intf = d.getInterface(i);
            if (sb.length() > 0) sb.append(' ');
            sb.append(i).append(':').append(String.format(Locale.US, "0x%02x/0x%02x/0x%02x",
                    intf.getInterfaceClass(), intf.getInterfaceSubclass(),
                    intf.getInterfaceProtocol()));
        }
        return sb.toString();
    }

    /** 常见 USB class → 人话（只用来让"这不是 adb 设备"变得可读）。 */
    private static String hint(String interfaces) {
        if (interfaces.contains("/0x06/0x50") || interfaces.contains("0x08/")) return "大容量存储";
        if (interfaces.contains("0x03/")) return "HID 键鼠";
        if (interfaces.contains("0x0e/")) return "摄像头/视频";
        if (interfaces.contains("0x02/") || interfaces.contains("0x0a/")) return "CDC 串口/网卡";
        if (interfaces.contains("0x09/")) return "USB hub";
        if (interfaces.contains("0xe0/")) return "无线";
        if (interfaces.contains("0xff/")) return "厂商自定义接口";
        return "其它类";
    }

    /** {@code /dev/bus/usb/005/004} → {@code 005-004}（拿不到就空串）。 */
    static String busDev(String deviceName) {
        if (deviceName == null) return "";
        String[] parts = deviceName.split("/");
        if (parts.length < 2) return "";
        return parts[parts.length - 2] + "-" + parts[parts.length - 1];
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String orDash(String s) {
        return s == null || s.isEmpty() ? "-" : s.replace(' ', '_');
    }
}
