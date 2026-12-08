package com.macwin.app.adb;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * USB-OTG 侧的 adb 设备发现与接管：枚举 {@code 0xFF/0x42/0x01} 接口 → 一次性权限弹窗 →
 * claimInterface → 返回 {@link BulkAdbTransport}。
 *
 * <p><b>为什么认 class/subclass/protocol 三元组</b>：这是 adbd USB gadget 的固定标识
 * （{@link #ADB_INTERFACE_CLASS}/{@link #ADB_INTERFACE_SUBCLASS}/{@link #ADB_INTERFACE_PROTOCOL}，R0 §4），
 * 与 VID/PID 无关 —— 同一台手机换线、换 ROM 后 VID/PID 都可能变，三元组不变。
 *
 * <p><b>权限只能靠弹窗</b>：Android 没有"静默授权 USB 设备"的白名单，每台新设备第一次连接必须由
 * {@link UsbManager#requestPermission} 走一次系统弹窗（用户勾"默认打开"可固化为长期授权）。
 * 授权结果是发到 {@code PendingIntent} 的广播（{@link #ACTION_USB_PERMISSION}），所以要由调用方
 * 注册接收者 —— 本类只造 PendingIntent 并提供 {@link #open}，不替你决定"阻塞还是回调"。
 *
 * <p>本类不做 IO 线程调度：所有方法都是同步/阻塞的，调用方自己放到后台线程。
 */
public final class AdbUsb {

    private static final String TAG = "MacDesk";

    /** adbd USB gadget 的接口标识（class 0xFF = vendor specific）。 */
    public static final int ADB_INTERFACE_CLASS = 0xFF;
    public static final int ADB_INTERFACE_SUBCLASS = 0x42;
    public static final int ADB_INTERFACE_PROTOCOL = 0x01;

    /** 权限结果广播的 action：必须自建（系统只负责把它发给我们给的 PendingIntent）。 */
    public static final String ACTION_USB_PERMISSION = "com.macwin.app.action.USB_PERMISSION";

    private AdbUsb() {
    }

    /** 一个"看起来像 adb"的 USB 设备 + 命中的那个接口。 */
    public static final class Candidate {

        public final UsbDevice device;
        public final UsbInterface adbInterface;
        /** 构造时快照的人眼信息；无权限时序列号是 {@code ?}（没有权限读会抛 SecurityException）。 */
        public final String label;

        Candidate(UsbDevice device, UsbInterface adbInterface, String label) {
            this.device = device;
            this.adbInterface = adbInterface;
            this.label = label;
        }

        public boolean isGranted(Context ctx) {
            return AdbUsb.hasPermission(ctx, device);
        }

        @Override
        public String toString() {
            return "Candidate{" + label + "}";
        }
    }

    public static UsbManager manager(Context ctx) {
        return (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
    }

    /**
     * 枚举当前 USB 设备列表，挑出带 adb 接口的候选。
     *
     * <p>没有任何设备时返回空列表（不是错误）：宿主手机多半只做 host、不插东西。
     */
    public static List<Candidate> findCandidates(Context ctx) {
        UsbManager mgr = manager(ctx);
        if (mgr == null) {
            Log.w(TAG, "usbadb: usb_manager=null reason=系统没有 UsbManager");
            return Collections.emptyList();
        }
        Map<String, UsbDevice> devices = mgr.getDeviceList();
        int deviceCount = devices == null ? 0 : devices.size();
        List<Candidate> found = new ArrayList<>();
        if (devices != null) {
            for (UsbDevice d : devices.values()) {
                UsbInterface intf = findAdbInterface(d);
                Log.i(TAG, "usbadb: device " + describe(d, mgr) + " adb_intf="
                        + (intf == null ? "-" : intf.getId() + "/" + intf.getEndpointCount() + "ep"));
                if (intf != null) {
                    found.add(new Candidate(d, intf, describe(d, mgr)));
                }
            }
        }
        Log.i(TAG, "usbadb: devices=" + deviceCount + " adb_candidates=" + found.size());
        return found;
    }

    /** 在设备的所有接口里找 class 0xFF / subclass 0x42 / proto 0x01 那个。 */
    public static UsbInterface findAdbInterface(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == ADB_INTERFACE_CLASS
                    && intf.getInterfaceSubclass() == ADB_INTERFACE_SUBCLASS
                    && intf.getInterfaceProtocol() == ADB_INTERFACE_PROTOCOL) {
                return intf;
            }
        }
        return null;
    }

    public static boolean hasPermission(Context ctx, UsbDevice device) {
        UsbManager mgr = manager(ctx);
        return mgr != null && device != null && mgr.hasPermission(device);
    }

    /**
     * 造权限弹窗的 PendingIntent。
     *
     * <p>为什么必须 {@code FLAG_MUTABLE}：系统会把用户选中的 {@code UsbDevice} 填进
     * {@code Intent.EXTRA_DEVICE}，不可变的 PendingIntent 填不进去（Android 12+ 直接抛异常）。
     * 常量是 {@code static final int}，编译期内联，minSdk 26 上也能安全引用。
     */
    public static PendingIntent permissionIntent(Context ctx) {
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(ctx.getPackageName());
        return PendingIntent.getBroadcast(ctx, 0, intent,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /**
     * 接管一个候选设备：找 bulk in/out 端点 → claimInterface → 包成 {@link BulkAdbTransport}。
     *
     * @param readTimeoutMs 首包/握手阶段的 bulk 读超时；握手成功后 {@link AdbConnection} 会改成空闲超时
     */
    public static BulkAdbTransport open(Context ctx, Candidate candidate, int readTimeoutMs)
            throws IOException {
        UsbManager mgr = manager(ctx);
        if (mgr == null) throw new IOException("系统没有 UsbManager");
        UsbDevice device = candidate.device;
        if (!mgr.hasPermission(device)) {
            // 这里必须复查而不是只信广播：授权广播的 action 是本 App 自定义的，
            // 别的进程可以伪造；hasPermission 是唯一可信判据
            throw new IOException("没有该 USB 设备的授权 " + candidate.label);
        }
        UsbDeviceConnection conn = mgr.openDevice(device);
        if (conn == null) {
            // 常见原因：权限刚被撤销、或内核已有驱动占着接口（没 force 过）
            throw new IOException("openDevice 返回 null " + candidate.label);
        }
        UsbEndpoint in = null;
        UsbEndpoint out = null;
        UsbInterface intf = candidate.adbInterface;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                if (in == null) in = ep;
            } else if (out == null) {
                out = ep;
            }
        }
        if (in == null || out == null) {
            conn.close();
            throw new IOException("adb 接口缺 bulk 端点 in=" + (in != null)
                    + " out=" + (out != null) + " " + candidate.label);
        }
        // force=false：adb 接口是厂商自定义类（0xff/0x42/0x01），内核没有对应驱动，不需要抢；
        // force=true 会把内核已有驱动摘掉，在部分 ROM 上会连带触发一次 USB 复位（设备重枚举）。
        if (!conn.claimInterface(intf, false)) {
            conn.close();
            throw new IOException("claimInterface 失败 " + candidate.label);
        }
        String label = BulkAdbTransport.label(device, in, out);
        Log.i(TAG, "usbadb: open ok=1 " + label + " with=" + candidate.label
                + " read_timeout_ms=" + readTimeoutMs);
        return new BulkAdbTransport(conn, intf, in, out, label, readTimeoutMs, readTimeoutMs);
    }

    /** VID/PID/制造商/型号/序列号的人工可读串（序列号只在有权限时读，否则抛 SecurityException）。 */
    public static String describe(UsbDevice d, UsbManager mgr) {
        String serial;
        try {
            serial = (mgr != null && mgr.hasPermission(d)) ? d.getSerialNumber() : "?";
        } catch (Throwable e) {
            serial = "?"; // 有的 ROM 即使有权限也不给序列号
        }
        if (serial == null || serial.isEmpty()) serial = "?";
        return String.format(Locale.US, "vid_pid=%04x:%04x ifaces=%d manufacturer=%s product=%s serial=%s",
                d.getVendorId(), d.getProductId(), d.getInterfaceCount(),
                safe(d.getManufacturerName()), safe(d.getProductName()), serial);
    }

    private static String safe(String s) {
        return (s == null || s.isEmpty()) ? "-" : s.replace(' ', '_');
    }
}
