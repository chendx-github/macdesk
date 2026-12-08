package com.macwin.app.adb;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

/**
 * 只做一件事：把"我们连一台 USB 设备的动作"拆成几段，逐段看**设备会不会重新枚举**。
 *
 * <p>为什么需要它（2026-11-29 实测）：空闲时 devnum 完全不动，但只要发起一次连接尝试，
 * devnum 就必然 +1（slice=100 与 slice=2000 都一样 → 与 URB 取消无关）。也就是说
 * "掉 USB / 要重新授权"是被我们的**连接动作**触发的，而不是流量、也不是功率。
 * 到底哪一步触发，只能把 open / claim / write / release / close 拆开测。
 *
 * <p>步骤编号（{@code am broadcast -a com.macwin.app.DEBUG --ei usb_probe <n>}）：
 * <pre>
 *   0  openDevice → close                       （只开句柄）
 *   1  open → claimInterface → close            （不 release，模拟异常路径）
 *   2  open → claim → release → close           （正常收尾）
 *   3  open → claim → 写 24B adb CNXN → close    （碰协议）
 * </pre>
 *
 * <p>判据：哪一步之后 devnum 变了，那一步就是触发点。
 */
public final class UsbProbe {

    private static final String TAG = "MacDesk";

    private UsbProbe() {
    }

    /** 返回一行人类可读的结果（失败也返回文字，不抛）。 */
    public static String run(Context ctx, int vid, int pid, int step) {
        UsbManager mgr = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (mgr == null) return "no UsbManager";
        UsbDevice dev = null;
        for (UsbDevice d : mgr.getDeviceList().values()) {
            if (d.getVendorId() == vid && d.getProductId() == pid) {
                dev = d;
                break;
            }
        }
        if (dev == null) return "device " + vid + ":" + pid + " not found";
        UsbInterface intf = null;
        UsbEndpoint in = null, out = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface it = dev.getInterface(i);
            for (int k = 0; k < it.getEndpointCount(); k++) {
                UsbEndpoint ep = it.getEndpoint(k);
                if (ep.getType() != android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == android.hardware.usb.UsbConstants.USB_DIR_IN) in = ep;
                else out = ep;
            }
            if (in != null && out != null) {
                intf = it;
                break;
            }
        }
        if (intf == null) return "no bulk interface";

        // 权限可能刚被“重新枚举”作废（Android 的授权是绑在 UsbDevice 实例上的）：
        // 这里自己弹一次，等 daemon 点“确定”（最多等 8s），否则 openDevice 只会返回 null。
        if (!mgr.hasPermission(dev)) {
            try {
                mgr.requestPermission(dev, AdbUsb.permissionIntent(ctx));
            } catch (Throwable t) {
                return "requestPermission ex=" + t;
            }
            for (int i = 0; i < 40 && !mgr.hasPermission(dev); i++) {
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException ignore) {
                }
            }
            if (!mgr.hasPermission(dev)) return "no permission (dialog not accepted)";
        }

        UsbDeviceConnection conn = mgr.openDevice(dev);
        if (conn == null) return "openDevice=null (perm?)";
        StringBuilder sb = new StringBuilder("step=").append(step);
        try {
            if (step == 0) {
                sb.append(" open_only");
            } else {
                boolean claimed = conn.claimInterface(intf, false);
                sb.append(" claim=").append(claimed ? 1 : 0);
                if (!claimed) return sb.toString();
                if (step == 3) {
                    // 一条最小 adb CNXN（不关心对端应答，只看"写了之后设备会不会掉"）
                    byte[] cnxn = buildCnxn();
                    int n = conn.bulkTransfer(out, cnxn, cnxn.length, 1000);
                    sb.append(" write=").append(n);
                }
                if (step >= 2) {
                    boolean rel = conn.releaseInterface(intf);
                    sb.append(" release=").append(rel ? 1 : 0);
                }
            }
        } catch (Throwable t) {
            sb.append(" ex=").append(t.getClass().getSimpleName());
        } finally {
            try {
                conn.close();
            } catch (Throwable ignore) {
            }
        }
        String r = sb.toString();
        Log.i(TAG, "usbprobe " + r);
        return r;
    }

    /** 24 字节 A_CNXN 头（command|arg0|arg1|data_length|data_crc|magic），payload 用 host::xx。 */
    private static byte[] buildCnxn() {
        byte[] payload = "host::usbprobe\0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(24 + payload.length)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x4e584e43);          // A_CNXN
        b.putInt(0x01000001);          // version
        b.putInt(16384);               // maxdata
        b.putInt(payload.length);
        b.putInt(crc32(payload));
        b.putInt(0x4e584e43 ^ 0xffffffff); // magic = cmd ^ 0xffffffff
        b.put(payload);
        return b.array();
    }

    private static int crc32(byte[] data) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(data);
        return (int) c.getValue();
    }
}
