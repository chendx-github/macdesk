package com.macwin.app.probe;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import com.macwin.app.adb.AdbClient;
import com.macwin.app.adb.AdbStream;

import java.util.Locale;

/**
 * 探针：宿主内纯 Java adb 客户端（{@code com.macwin.app.adb}）的端到端自测。
 *
 * <p>为什么要独立 Activity：这条链路（TCP → A_CNXN 握手 → A_OPEN/A_WRTE/A_CLSE）在本机没有
 * adb 二进制可用（R0 §1.3 结论），只能由宿主自己发起；自测不能挂在 MainActivity 上，
 * 否则一改桌面就会被连带影响。
 *
 * <p>自测序列（结果同时进 logcat 与屏幕）：
 * <ol>
 *   <li>连 {@code 127.0.0.1:5555}（模拟器自带 adbd 的 TCP 端口）→ 打 banner/version/maxdata</li>
 *   <li>{@code shell:getprop ro.product.model} → 打真实型号</li>
 *   <li>{@code shell:echo hi} → 打 hi</li>
 *   <li>{@code exec:cat} 往返 256KB → 证明大 payload 会按 maxdata 分包且流控不卡死
 *       （这是“分包/流控”在本机唯一可观测的证据：单包超过 maxdata 会被 adbd 断连）</li>
 *   <li>反例：连 {@code 127.0.0.1:1}（必然拒绝）→ 打干净失败原因，进程不能崩</li>
 * </ol>
 *
 * <pre>
 *   adb shell am start -n com.macwin.app/.probe.AdbProbeActivity
 *   adb shell am start -n com.macwin.app/.probe.AdbProbeActivity --es adb_host 192.168.1.5 --ei adb_port 5555
 *   adb logcat -s MacDesk | grep 'adb:'
 * </pre>
 *
 * <p>网络一律在 daemon 线程上做：主线程只 setText，不会 ANR。
 */
public class AdbProbeActivity extends Activity {

    private static final String TAG = "MacDesk";

    private static final String DEFAULT_HOST = "127.0.0.1";
    private static final int DEFAULT_PORT = 5555;

    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int SHELL_TIMEOUT_MS = 5000;
    private static final int NEGATIVE_TIMEOUT_MS = 1500;
    /** 反例固定打这个端口：回环上没人监听 → ECONNREFUSED，失败得快且确定。 */
    private static final int NEGATIVE_PORT = 1;

    /** 分包+流控对账用：足够大于单包上限（64KB）与管道缓冲（64KB）。 */
    private static final int PAYLOAD_BYTES = 256 * 1024;
    private static final int PAYLOAD_TIMEOUT_MS = 20000;

    private TextView out;
    private final StringBuilder screen = new StringBuilder();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        out = new TextView(this);
        out.setBackgroundColor(Color.parseColor("#101820"));
        out.setTextColor(Color.WHITE);
        out.setTextSize(12f);
        out.setGravity(Gravity.START);
        out.setPadding(24, 24, 24, 24);
        out.setText("AdbProbe\n");
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#101820"));
        scroll.addView(out, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        if (getIntent() != null) {
            String h = getIntent().getStringExtra("adb_host");
            if (h != null && !h.isEmpty()) host = h;
            int p = getIntent().getIntExtra("adb_port", -1);
            if (p > 0 && p <= 65535) port = p;
        }

        final String fHost = host;
        final int fPort = port;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                selfTest(fHost, fPort);
            }
        }, "adb-probe");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ 自测

    private void selfTest(String host, int port) {
        long t0 = SystemClock.elapsedRealtime();
        line("selftest start host=" + host + " port=" + port + " pid=" + android.os.Process.myPid());

        // 1) 连接 + 握手
        AdbClient client = null;
        try {
            client = AdbClient.connect(getApplicationContext(), host, port, CONNECT_TIMEOUT_MS);
            line("cnxn ok=1 version=0x" + Integer.toHexString(client.version())
                    + " maxdata=" + client.maxData()
                    + " peer_maxdata=" + client.peerMaxData()
                    + " banner=" + oneLine(client.banner())
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } catch (Throwable e) {
            line("cnxn ok=0 host=" + host + " port=" + port + " err=" + describe(e)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        }

        // 2)/3)/4) 两条 shell 流（真实属性 + 固定输出）+ 一次大载荷往返（分包与流控）
        if (client != null) {
            try {
                stepShell(client, "getprop ro.product.model");
                stepShell(client, "echo hi");
                stepPayload(client);
            } catch (Throwable e) {
                line("shell ok=0 err=" + describe(e));
            } finally {
                client.close();
            }
        }

        // 4) 反例：必须干净失败，且进程仍然活着
        negative(port);

        line("selftest done alive=1 pid=" + android.os.Process.myPid());
    }

    private void stepShell(AdbClient client, String cmd) {
        long t0 = SystemClock.elapsedRealtime();
        try {
            String text = client.shell(cmd, SHELL_TIMEOUT_MS);
            line("shell ok=1 cmd=" + cmd + " bytes=" + text.length()
                    + " out=" + oneLine(text)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } catch (Throwable e) {
            line("shell ok=0 cmd=" + cmd + " err=" + describe(e)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        }
    }

    /**
     * 大载荷往返：{@code exec:cat} 把我们写进去的字节原样吐回来。
     *
     * <p>为什么必须边写边读：管道缓冲只有 64KB，只写不读会在 adbd 侧堆满，
     * 我们就等不到 A_OKAY，一直卡到写超时 —— 这正是流控该有的行为，不是 bug。
     */
    private void stepPayload(AdbClient client) {
        long t0 = SystemClock.elapsedRealtime();
        AdbStream stream = null;
        try {
            stream = client.openStream("exec:cat", SHELL_TIMEOUT_MS);
            final byte[] payload = new byte[PAYLOAD_BYTES];
            for (int i = 0; i < payload.length; i++) payload[i] = (byte) ('a' + (i % 26));

            final java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
            final AdbStream s = stream;
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[8192];
                    try {
                        int n;
                        while ((n = s.getInputStream().read(buf)) > 0) {
                            synchronized (got) {
                                if (got.size() >= PAYLOAD_BYTES) break;
                                got.write(buf, 0, Math.min(n, PAYLOAD_BYTES - got.size()));
                            }
                        }
                    } catch (Throwable e) {
                        Log.w(TAG, "adb: payload reader 结束 err=" + describe(e));
                    }
                }
            }, "adb-probe-payload");
            reader.setDaemon(true);
            reader.start();

            // 一次写 256KB：AdbStream 内部必须按 maxdata 切成多个 A_WRTE，每个都要等 A_OKAY
            stream.getOutputStream().write(payload);

            long deadline = SystemClock.elapsedRealtime() + PAYLOAD_TIMEOUT_MS;
            while (SystemClock.elapsedRealtime() < deadline) {
                synchronized (got) {
                    if (got.size() >= PAYLOAD_BYTES) break;
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            byte[] back;
            synchronized (got) {
                back = got.toByteArray();
            }
            boolean match = back.length == payload.length;
            for (int i = 0; match && i < payload.length; i++) {
                if (payload[i] != back[i]) match = false;
            }
            int chunk = AdbStream.WRITE_CHUNK;
            int expectWrte = (payload.length + chunk - 1) / chunk;
            line("payload ok=" + (match ? 1 : 0) + " service=exec:cat sent=" + payload.length
                    + " recv=" + back.length + " match=" + (match ? 1 : 0)
                    + " expect_wrte=" + expectWrte
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } catch (Throwable e) {
            line("payload ok=0 err=" + describe(e)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } finally {
            if (stream != null) stream.close();
        }
    }

    private void negative(int goodPort) {
        if (goodPort == NEGATIVE_PORT) {
            line("negative skipped=1 reason=与正例端口相同 port=" + NEGATIVE_PORT);
            return;
        }
        long t0 = SystemClock.elapsedRealtime();
        try (AdbClient ignored = AdbClient.connect(getApplicationContext(),
                "127.0.0.1", NEGATIVE_PORT, NEGATIVE_TIMEOUT_MS)) {
            // 真连上了反而不正常：说明回环上有个不认识的服务在监听，别把日志看成"通过"
            line("negative ok=0 port=" + NEGATIVE_PORT + " unexpected_connected=1");
        } catch (Throwable e) {
            line("negative ok=1 port=" + NEGATIVE_PORT + " err=" + describe(e)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0)
                    + " alive=1 pid=" + android.os.Process.myPid());
        }
    }

    // ------------------------------------------------------------------ 输出

    /** 一行结论同时进 logcat 与屏幕。日志前缀统一 {@code adb: }（grep 用）。 */
    private void line(final String kv) {
        Log.i(TAG, "adb: " + kv);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                screen.append(kv).append('\n');
                if (out != null) out.setText(screen.toString());
            }
        });
    }

    /** 把多行输出压成一行：logcat 一条日志一行，才能被 grep 干净命中。 */
    private static String oneLine(String s) {
        if (s == null) return "-";
        String t = s.replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n").trim();
        if (t.length() > 400) t = t.substring(0, 400) + "...";
        return t.isEmpty() ? "(空)" : t;
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return String.format(Locale.US, "%s:%s", e.getClass().getSimpleName(),
                msg == null ? "-" : msg);
    }
}
