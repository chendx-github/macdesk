package com.macwin.app.probe;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import com.macwin.app.adb.AdbConnection;
import com.macwin.app.adb.AdbPacket;
import com.macwin.app.adb.AdbStream;
import com.macwin.app.adb.AdbTransport;
import com.macwin.app.adb.AdbUsb;
import com.macwin.app.adb.BulkAdbTransport;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * 探针：USB-OTG 的 adb transport（{@link AdbUsb} + {@link BulkAdbTransport}）自测。
 *
 * <p><b>本机没有 OTG 硬件</b>（只有模拟器走 TCP），所以本 Activity 有三个独立的结论，
 * 日志里必须分清，不要把后者当成"USB 通了"：
 * <ol>
 *   <li>{@code usbadb: devices=N adb_candidates=M} —— 真枚举（真 USB 列表，无设备时就是 0）；</li>
 *   <li>{@code usbadb: permission/ cnxn/ shell ...} —— 真 OTG 路径，**只有插了设备才会出现**；</li>
 *   <li>{@code usbadb: selfcheck protocol ...} —— 协议层自检：用分片短读的假 transport 走一遍
 *       真的 {@link AdbConnection} 握手与流复用。这条**不碰 USB**，无硬件也能跑，用来证明
 *       "传输层抽象 + 短读补齐"是对的。</li>
 * </ol>
 *
 * <pre>
 *   adb shell am start -n com.macwin.app/.probe.UsbAdbProbeActivity
 *   adb logcat -s MacDesk | grep 'usbadb:'
 * </pre>
 *
 * <p>USB 权限弹窗、bulk 时序只能在真机上验证，本类的日志设计成"没插设备时也给出干净结论、进程不崩"。
 */
public class UsbAdbProbeActivity extends Activity {

    private static final String TAG = "MacDesk";

    private static final int HANDSHAKE_TIMEOUT_MS = 5000;
    private static final int SHELL_TIMEOUT_MS = 8000;
    /** 弹窗是给人点的，等久一点；超时只影响本探针，不影响进程。 */
    private static final int PERMISSION_TIMEOUT_MS = 60000;

    private static final int SELFCHECK_TIMEOUT_MS = 5000;
    /** 自检里每次 read 最多交回这么多字节：模拟 USB bulk 的短包（包会被切得比包头还碎）。 */
    private static final int SELFCHECK_MAX_CHUNK = 5;
    private static final int PIPE_BYTES = 64 * 1024;
    /** 假 adbd 返回的"型号"：自检断言用，必须与真实设备无关。 */
    private static final String FAKE_MODEL = "macdesk-selfcheck-model";

    private static final String KEY_FILE = "adbkey";

    private TextView out;
    private final StringBuilder screen = new StringBuilder();

    private final Object permissionLock = new Object();
    private Boolean permissionGranted;
    private BroadcastReceiver permissionReceiver;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        out = new TextView(this);
        out.setBackgroundColor(Color.parseColor("#101820"));
        out.setTextColor(Color.WHITE);
        out.setTextSize(12f);
        out.setGravity(Gravity.START);
        out.setPadding(24, 24, 24, 24);
        out.setText("UsbAdbProbe\n");
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#101820"));
        scroll.addView(out, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                selfTest();
            }
        }, "usbadb-probe");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void onDestroy() {
        unregisterPermissionReceiver();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ 自测

    private void selfTest() {
        long t0 = SystemClock.elapsedRealtime();
        line("selftest start pid=" + android.os.Process.myPid()
                + " sdk=" + Build.VERSION.SDK_INT);

        List<AdbUsb.Candidate> candidates = AdbUsb.findCandidates(this);
        if (candidates.isEmpty()) {
            // 两种"没有"要分开说：插了东西但没有 adb 接口，vs 什么也没插
            int deviceCount = deviceCount();
            if (deviceCount == 0) {
                line("devices=0 reason=无 USB 设备");
            } else {
                line("devices=" + deviceCount + " adb_candidates=0 reason=未检测到 USB adb 设备");
            }
        } else {
            stepUsb(candidates);
        }

        // 与硬件无关的协议层自检：无 OTG 设备时这就是本次唯一的正面证据
        stepProtocolSelfCheck();

        line("selftest done alive=1 pid=" + android.os.Process.myPid()
                + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
    }

    private int deviceCount() {
        UsbManager mgr = AdbUsb.manager(this);
        if (mgr == null) return 0;
        try {
            return mgr.getDeviceList().size();
        } catch (Throwable e) {
            return 0; // 极少数 ROM 的 getDeviceList 会抛 SecurityException
        }
    }

    /** 真 OTG 路径：有权限就直接连，没权限先弹窗（等广播），然后握手跑一条 shell。 */
    private void stepUsb(List<AdbUsb.Candidate> candidates) {
        AdbUsb.Candidate target = null;
        for (AdbUsb.Candidate c : candidates) {
            boolean granted = c.isGranted(this);
            line("candidate " + c.label + " granted=" + (granted ? 1 : 0));
            if (granted && target == null) target = c;
        }
        if (target == null) {
            target = candidates.get(0);
            line("permission request device=" + target.label
                    + " timeout_ms=" + PERMISSION_TIMEOUT_MS);
            if (!awaitPermission(target)) {
                line("permission ok=0 device=" + target.label + " reason=未授权或超时");
                return;
            }
            line("permission ok=1 device=" + target.label);
        }

        BulkAdbTransport transport = null;
        AdbConnection conn = null;
        try {
            transport = AdbUsb.open(this, target, HANDSHAKE_TIMEOUT_MS);
            AdbConnection.AdbKey key = AdbConnection.AdbKey.load(new File(getFilesDir(), KEY_FILE));
            conn = AdbConnection.open(transport, transport.describe(), 0, HANDSHAKE_TIMEOUT_MS, key);
            line("cnxn ok=1 transport=" + transport.describe()
                    + " version=0x" + Integer.toHexString(conn.version())
                    + " maxdata=" + conn.maxData()
                    + " peer_maxdata=" + conn.peerMaxData()
                    + " banner=" + oneLine(conn.banner()));

            AdbStream s = conn.open("shell:getprop ro.product.model", SHELL_TIMEOUT_MS);
            String model;
            try {
                model = s.readAllText(SHELL_TIMEOUT_MS, 16 * 1024);
            } finally {
                s.close();
            }
            line("shell ok=1 cmd=getprop ro.product.model out=" + oneLine(model));
        } catch (Throwable e) {
            line("usb ok=0 err=" + describe(e));
        } finally {
            if (conn != null) {
                conn.close();   // 关连接会连带关 transport（含 releaseInterface）
            } else if (transport != null) {
                transport.close();
            }
        }
    }

    /**
     * 请求一次性 USB 权限并阻塞等广播（必须在非主线程调用）。
     *
     * @return 以 {@code UsbManager.hasPermission} 为准的结果（广播可由任意进程伪造，
     *         而权限状态只有系统说了算）
     */
    private boolean awaitPermission(AdbUsb.Candidate candidate) {
        final Context ctx = getApplicationContext();
        UsbManager mgr = AdbUsb.manager(ctx);
        if (mgr == null) {
            line("permission ok=0 reason=系统没有 UsbManager");
            return false;
        }
        synchronized (permissionLock) {
            permissionGranted = null;
        }
        permissionReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                Log.i(TAG, "usbadb: permission broadcast granted=" + (granted ? 1 : 0)
                        + " device=" + (dev == null ? "-" : dev.getDeviceName()));
                synchronized (permissionLock) {
                    permissionGranted = granted;
                    permissionLock.notifyAll();
                }
            }
        };
        IntentFilter filter = new IntentFilter(AdbUsb.ACTION_USB_PERMISSION);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // 33+ 必须显式声明导出性；用 EXPORTED 是因为这条广播由系统代发（不经我们的进程）
                ctx.registerReceiver(permissionReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(permissionReceiver, filter);
            }
        } catch (Throwable e) {
            line("permission ok=0 reason=注册广播失败 err=" + describe(e));
            return false;
        }
        try {
            mgr.requestPermission(candidate.device, AdbUsb.permissionIntent(ctx));
            long deadline = SystemClock.elapsedRealtime() + PERMISSION_TIMEOUT_MS;
            synchronized (permissionLock) {
                while (permissionGranted == null) {
                    long left = deadline - SystemClock.elapsedRealtime();
                    if (left <= 0) break;
                    try {
                        permissionLock.wait(Math.min(left, 1000));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            unregisterPermissionReceiver();
        }
        return candidate.isGranted(this);
    }

    private void unregisterPermissionReceiver() {
        BroadcastReceiver r;
        synchronized (permissionLock) {
            r = permissionReceiver;
            permissionReceiver = null;
        }
        if (r == null) return;
        try {
            getApplicationContext().unregisterReceiver(r);
        } catch (Throwable ignore) {
            // 没注册成功或已注销：无害
        }
    }

    /**
     * 协议层自检（<b>不是 USB 实测</b>）：把 transport 换成"每次 read 最多 5 字节"的分片管道，
     * 另一端跑一个极小的假 adbd，再用**真的** {@link AdbConnection} 走
     * CNXN → OPEN → OKAY → WRTE → CLSE。
     *
     * <p>为什么值得做：{@link BulkAdbTransport} 与 TCP 最大的差别就是"一次 read 拿不到一整个包"。
     * 这里把 24B 包头切碎到 5 字节一次，能证明 {@code readFully}/{@code readPacket} 的补齐逻辑与
     * 短读无关；假 adbd 把 WRTE 与 CLSE 连发（R0 §1.4 实测的真 adbd 行为），顺带验证粘包。
     */
    private void stepProtocolSelfCheck() {
        long t0 = SystemClock.elapsedRealtime();

        // 1) 流错位防护：magic 被改坏必须抛 IOException（这是唯一可信的完整性判据，R0 §1.1）
        boolean magicOk;
        String magicErr;
        try {
            byte[] bad = AdbPacket.encode(AdbPacket.A_CNXN, 0, 0, null);
            bad[20] ^= 0xff; // offset 20 = magic
            AdbPacket.decodeHeader(bad);
            magicOk = false;
            magicErr = "没有抛异常";
        } catch (IOException expected) {
            magicOk = true;
            magicErr = "-";
        }

        // 2) 分片 transport + 假 adbd：真 AdbConnection 走完整握手与一条 shell 流
        AdbConnection conn = null;
        try {
            FragmentingLink link = new FragmentingLink(SELFCHECK_MAX_CHUNK);
            new FakeAdbd(link.peerIn, link.peerOut, FAKE_MODEL).start();
            conn = AdbConnection.open(link.host, link.host.describe(), 0, SELFCHECK_TIMEOUT_MS, null);
            AdbStream s = conn.open("shell:getprop ro.product.model", SELFCHECK_TIMEOUT_MS);
            String model;
            try {
                model = s.readAllText(SELFCHECK_TIMEOUT_MS, 4096).trim();
            } finally {
                s.close();
            }
            boolean ok = magicOk
                    && FAKE_MODEL.equals(model)
                    && conn.version() == AdbPacket.A_VERSION;
            line("selfcheck protocol ok=" + (ok ? 1 : 0)
                    + " transport=" + link.host.describe()
                    + " frag_reads=" + link.host.reads()
                    + " magic=" + (magicOk ? 1 : 0) + (magicOk ? "" : "(err=" + magicErr + ")")
                    + " cnxn_version=0x" + Integer.toHexString(conn.version())
                    + " banner=" + oneLine(conn.banner())
                    + " model=" + model
                    + " expect_model=" + FAKE_MODEL
                    + " note=协议层自检非USB实测"
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } catch (Throwable e) {
            line("selfcheck protocol ok=0 err=" + describe(e)
                    + " magic=" + (magicOk ? 1 : 0)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } finally {
            if (conn != null) conn.close();
        }
    }

    // ------------------------------------------------------------------ 自检用的假端

    /**
     * 双向管道：host 侧是每次最多 {@code maxChunk} 字节的 {@link AdbTransport}，
     * peer 侧是两个裸流（喂给 {@link FakeAdbd}）。
     */
    private static final class FragmentingLink {

        final FragmentingTransport host;
        final InputStream peerIn;
        final OutputStream peerOut;

        FragmentingLink(int maxChunk) throws IOException {
            PipedInputStream hostIn = new PipedInputStream(PIPE_BYTES);
            PipedOutputStream peerOut = new PipedOutputStream(hostIn);
            PipedInputStream peerIn = new PipedInputStream(PIPE_BYTES);
            PipedOutputStream hostOut = new PipedOutputStream(peerIn);
            this.peerIn = peerIn;
            this.peerOut = peerOut;
            this.host = new FragmentingTransport(hostIn, hostOut, maxChunk);
        }
    }

    /** 短读 transport：每次 read 最多交回 {@code maxChunk} 字节，模拟 USB bulk 的短包。 */
    private static final class FragmentingTransport implements AdbTransport {

        private final InputStream fromPeer;
        private final OutputStream toPeer;
        private final int maxChunk;
        /** 成功 read 的次数：用来证明握手/流是真的被切碎读的，而不只是一句声明。 */
        private int reads;

        FragmentingTransport(InputStream fromPeer, OutputStream toPeer, int maxChunk) {
            this.fromPeer = fromPeer;
            this.toPeer = toPeer;
            this.maxChunk = maxChunk;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = fromPeer.read(buf, off, Math.min(len, maxChunk));
            if (n > 0) reads++;
            return n;
        }

        int reads() {
            return reads;
        }

        @Override
        public void write(byte[] data) throws IOException {
            toPeer.write(data);
            toPeer.flush();
        }

        @Override
        public void close() {
            closeQuietly(fromPeer);
            closeQuietly(toPeer);
        }

        @Override
        public String describe() {
            return "frag:max_chunk=" + maxChunk;
        }

        private static void closeQuietly(java.io.Closeable c) {
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 极小的假 adbd：只实现自检要用到的四件事 —— 回 CNXN、给 OPEN 回 OKAY、
     * 发一包 WRTE、发 CLSE。其它包（CLSE/OKAY 回执）一律忽略。
     */
    private static final class FakeAdbd extends Thread {

        private final InputStream in;
        private final OutputStream out;
        private final String model;

        FakeAdbd(InputStream in, OutputStream out, String model) {
            super("fake-adbd");
            setDaemon(true);
            this.in = in;
            this.out = out;
            this.model = model;
        }

        @Override
        public void run() {
            try {
                while (true) {
                    AdbPacket p = readPacket();
                    if (p == null) return;
                    if (p.command == AdbPacket.A_CNXN) {
                        byte[] banner = "device::selfcheck\0".getBytes(StandardCharsets.UTF_8);
                        write(AdbPacket.encode(AdbPacket.A_CNXN, AdbPacket.A_VERSION,
                                AdbConnection.MAX_DATA, banner));
                    } else if (p.command == AdbPacket.A_OPEN) {
                        int peerId = p.arg0;
                        int myId = 100 + peerId;
                        write(AdbPacket.encode(AdbPacket.A_OKAY, myId, peerId));
                        byte[] body = (model + "\n").getBytes(StandardCharsets.UTF_8);
                        write(AdbPacket.encode(AdbPacket.A_WRTE, myId, peerId, body));
                        // 真 adbd 会把 WRTE 与 CLSE 粘在同一段里发（R0 §1.4），这里照样连发
                        write(AdbPacket.encode(AdbPacket.A_CLSE, myId, peerId));
                    }
                }
            } catch (Throwable e) {
                // 自检结束时 host 侧关管道，这里必然以 EOF/IOException 结束，属正常收尾
                Log.i(TAG, "usbadb: fake_adbd exit err=" + e.getClass().getSimpleName());
            }
        }

        /** 用真的 {@link AdbPacket} 解码（含 magic 校验），载荷只跳过不解。 */
        private AdbPacket readPacket() throws IOException {
            byte[] header = new byte[AdbPacket.HEADER_SIZE];
            if (!readFully(header, 0, header.length)) return null;
            AdbPacket p = AdbPacket.decodeHeader(header);
            if (p.dataLength > 0 && !skip(p.dataLength)) return null;
            return p;
        }

        private boolean skip(int n) throws IOException {
            byte[] scratch = new byte[Math.min(n, 4096)];
            int left = n;
            while (left > 0) {
                int r = in.read(scratch, 0, Math.min(left, scratch.length));
                if (r < 0) return false;
                left -= r;
            }
            return true;
        }

        private boolean readFully(byte[] buf, int off, int len) throws IOException {
            int done = 0;
            while (done < len) {
                int n = in.read(buf, off + done, len - done);
                if (n < 0) return false;
                done += n;
            }
            return true;
        }

        private void write(byte[] packet) throws IOException {
            out.write(packet);
            out.flush();
        }
    }

    // ------------------------------------------------------------------ 输出

    /** 一行结论同时进 logcat 与屏幕。日志前缀统一 {@code usbadb: }（grep 用）。 */
    private void line(final String kv) {
        Log.i(TAG, "usbadb: " + kv);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                screen.append(kv).append('\n');
                if (out != null) out.setText(screen.toString());
            }
        });
    }

    private static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n").trim();
        if (t.length() > 300) t = t.substring(0, 300) + "...";
        return t.isEmpty() ? "(空)" : t;
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return String.format(Locale.US, "%s:%s", e.getClass().getSimpleName(),
                msg == null ? "-" : msg);
    }
}
