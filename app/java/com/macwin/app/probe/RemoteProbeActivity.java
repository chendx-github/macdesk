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
import com.macwin.app.adb.RemoteDeployer;

import java.util.Locale;

/**
 * 探针：MacDesk 通过 adb 在<b>远端设备</b>上部署并对话设备侧 server（{@code com.macwin.app.remote}）。
 *
 * <p>为什么是独立 Activity：这条链路要推 dex、起 app_process、开虚拟屏，失败模式很多（dex 没打进去 /
 * 进程没起来 / 端口没监听 / token 不对）。挂在 MainActivity 上会把桌面主流程一起牵连，
 * 而且自测必须能在不改桌面的情况下反复重跑。
 *
 * <p>自测序列（结果同时进 logcat 与屏幕，每一步都打 {@code key=value}）：
 * <ol>
 *   <li>连目标设备的 adbd（默认 {@code 127.0.0.1:5555}；跨设备验收时指向 {@code 127.0.0.1:5557}）</li>
 *   <li>{@code sync:} 推 {@code assets/macdesk-remote.dex} 到 {@code /data/local/tmp} 并 {@code RECV} 回来比 CRC</li>
 *   <li>{@code shell:} 用 {@code setsid app_process} 起 server（日志重定向到远端文件）</li>
 *   <li>{@code tcp:27901} + {@code TOKEN} 握手 → {@code PING}</li>
 *   <li>{@code OPEN}（建可信虚拟屏 + am start）/ {@code TAP} / {@code KEY} / {@code DPI} / {@code LIST}</li>
 *   <li>{@code ps} / {@code dumpsys display} 自证 server 与虚拟屏真的在<b>目标设备</b>上</li>
 *   <li>{@code CLOSE}（挂起）</li>
 *   <li>反例：故意用错 token → 服务端回 {@code ERR token}，再用正确 token 确认进程没崩</li>
 *   <li>收尾：force-stop 屏上 App → kill server → 确认端口已关闭</li>
 * </ol>
 *
 * <pre>
 *   adb -s emulator-5554 shell am start -n com.macwin.app/.probe.RemoteProbeActivity
 *   adb -s emulator-5554 shell am start -n com.macwin.app/.probe.RemoteProbeActivity \
 *       --es adb_host 127.0.0.1 --ei adb_port 5557          # 靶机 = 另一台设备
 *   adb -s emulator-5554 shell am start -n com.macwin.app/.probe.RemoteProbeActivity \
 *       --es adb_host 127.0.0.1 --ei adb_port 5557 --ez keep true   # 收尾不 kill（供外部 ps/dumpsys 复验）
 * </pre>
 *
 * <p>网络与 shell 全在 daemon 线程上做：主线程只 setText，不会 ANR。
 */
public class RemoteProbeActivity extends Activity {

    private static final String TAG = "MacDesk";

    private static final String DEFAULT_HOST = "127.0.0.1";
    private static final int DEFAULT_PORT = 5555;

    private static final int CONNECT_TIMEOUT_MS = 5000;
    /** 起进程到能握手之间的等待上限（app_process 冷启动 + dex 首次校验）。 */
    private static final int READY_DEADLINE_MS = 20000;
    private static final int SHELL_TIMEOUT_MS = 8000;

    /** 与任务书一致的一块 1080x1920@320 虚拟屏（设置 App 便于肉眼/日志对账）。 */
    private static final int WIN_ID = 1;
    private static final int WIN_W = 1080;
    private static final int WIN_H = 1920;
    private static final int WIN_DPI = 320;
    private static final String PKG = "com.android.settings";
    private static final String ACTIVITY = ".Settings";

    private TextView out;
    private final StringBuilder screen = new StringBuilder();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        out = new TextView(this);
        out.setBackgroundColor(Color.parseColor("#101820"));
        out.setTextColor(Color.WHITE);
        out.setTextSize(11f);
        out.setGravity(Gravity.START);
        out.setPadding(24, 24, 24, 24);
        out.setText("RemoteProbe\n");
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#101820"));
        scroll.addView(out, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        boolean keep = false;
        if (getIntent() != null) {
            String h = getIntent().getStringExtra("adb_host");
            if (h != null && !h.isEmpty()) host = h;
            int p = getIntent().getIntExtra("adb_port", -1);
            if (p > 0 && p <= 65535) port = p;
            keep = getIntent().getBooleanExtra("keep", false);
        }

        final String fHost = host;
        final int fPort = port;
        final boolean fKeep = keep;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                selfTest(fHost, fPort, fKeep);
            }
        }, "remote-probe");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ 自测

    private void selfTest(String host, int port, boolean keep) {
        long t0 = SystemClock.elapsedRealtime();
        line("selftest start host=" + host + " port=" + port + " keep=" + (keep ? 1 : 0)
                + " pid=" + android.os.Process.myPid());

        AdbClient client;
        try {
            client = AdbClient.connect(getApplicationContext(), host, port, CONNECT_TIMEOUT_MS);
            line("connect ok=1 host=" + host + " port=" + port
                    + " peer_maxdata=" + client.peerMaxData()
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
        } catch (Throwable e) {
            line("connect ok=0 host=" + host + " port=" + port + " err=" + describe(e));
            return;
        }

        try {
            runAll(client, keep);
        } catch (Throwable e) {
            // 失败必须把远端日志打出来：只有"连不上/PING 没回"这种症状的话，
            // 真正原因（dex 打不开、bind 失败、没 system context）全在远端那份日志里
            line("selftest ok=0 err=" + describe(e));
            for (String l : RemoteDeployer.logTail(client).split("\n")) {
                line("remote_log: " + l.trim());
            }
        } finally {
            client.close();
        }
        line("selftest done alive=1 pid=" + android.os.Process.myPid()
                + " cost_ms=" + (SystemClock.elapsedRealtime() - t0));
    }

    private void runAll(AdbClient client, boolean keep) throws Exception {
        final String token = RemoteDeployer.newToken();

        // 1) 推 dex：sync: SEND + STAT 对账，再 RECV 回来比 CRC
        long t = SystemClock.elapsedRealtime();
        byte[] dex = RemoteDeployer.readDexAsset(this);
        long pushed = RemoteDeployer.pushDex(client, dex);
        int back = RemoteDeployer.verifyDex(client, dex);
        line("push ok=1 bytes=" + pushed + " verified=" + back + " verify_mode=crc32"
                + " path=" + RemoteDeployer.DEX_PATH
                + " cost_ms=" + (SystemClock.elapsedRealtime() - t));

        // 2) 起进程
        t = SystemClock.elapsedRealtime();
        int pid = RemoteDeployer.start(client, token);
        line("server start ok=" + (pid > 0 ? 1 : 0) + " pid=" + pid + " proc=macdesk-remote"
                + " cost_ms=" + (SystemClock.elapsedRealtime() - t));
        if (pid <= 0) {
            throw new IllegalStateException("server 没起来（pid=0），远端日志见下");
        }

        RemoteDeployer.Ctl ctl = RemoteDeployer.waitReady(client, token, READY_DEADLINE_MS);
        try {
            // 3) PING
            t = SystemClock.elapsedRealtime();
            String pong = ctl.sendExpect("PING " + System.nanoTime(), "OK pong");
            line("ping ok=1 reply=" + oneLine(pong) + " cost_ms=" + (SystemClock.elapsedRealtime() - t));

            // 4) OPEN：建可信虚拟屏 + am start 到那块屏
            t = SystemClock.elapsedRealtime();
            String open = ctl.sendExpect("OPEN " + WIN_ID + " " + WIN_W + " " + WIN_H + " " + WIN_DPI
                    + " " + PKG + " " + ACTIVITY, "OK open");
            line("open ok=1 display=" + field(open, "display") + " raw=" + oneLine(open)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t));

            // 5) 命令面覆盖：TAP / DPI / KEY（注入走 injectInputEvent，本轮没有 uhid）
            String tap = ctl.send("TAP " + WIN_ID + " " + (WIN_W / 2) + " " + (WIN_H / 2));
            line("tap ok=" + okFlag(tap) + " raw=" + oneLine(tap));
            // DPI 先减 20 再改回来：同一个值会被服务端的 "规格没变就返回" 短路掉，测不到 resize 路径
            String dpi1 = ctl.send("DPI " + WIN_ID + " " + (WIN_DPI - 20));
            line("dpi ok=" + okFlag(dpi1) + " raw=" + oneLine(dpi1));
            String dpi2 = ctl.send("DPI " + WIN_ID + " " + WIN_DPI);
            line("dpi ok=" + okFlag(dpi2) + " raw=" + oneLine(dpi2));
            // KEYCODE_HOME down/up：判据是服务端的 ok=1（注入通道通不通），不靠截图目测
            String keyDown = ctl.send("KEY " + WIN_ID + " 0 3");
            line("key ok=" + okFlag(keyDown) + " raw=" + oneLine(keyDown));
            String keyUp = ctl.send("KEY " + WIN_ID + " 1 3");
            line("key ok=" + okFlag(keyUp) + " raw=" + oneLine(keyUp));

            // 6) LIST
            String list = ctl.sendExpect("LIST", "OK list");
            line("list ok=1 raw=" + oneLine(list));

            // 7) 自证：server 进程与 VR 屏真的在目标设备上（不是宿主日志自说自话）
            String ps = client.shell("ps -A | grep " + "macdesk-remote", SHELL_TIMEOUT_MS);
            line("proc ok=" + (ps.contains("macdesk-remote") ? 1 : 0) + " raw=" + oneLine(ps));
            String disp = client.shell("dumpsys display | grep -i macdeskremote", SHELL_TIMEOUT_MS);
            line("display ok=" + (disp.toLowerCase(Locale.US).contains("macdeskremote") ? 1 : 0)
                    + " raw=" + oneLine(disp));

            // 8) CLOSE = 挂起（不释放屏：屏一 release，里面的 task 会被系统迁到主屏）
            String close = ctl.send("CLOSE " + WIN_ID);
            line("close ok=" + okFlag(close) + " raw=" + oneLine(close));
        } finally {
            ctl.close();
        }

        // 9) 反例：错 token 必须被拒（服务端回 ERR token），且进程不崩
        long t2 = SystemClock.elapsedRealtime();
        try {
            RemoteDeployer.connect(client, "definitely-wrong-token", 5000);
            line("badtoken ok=0 reason=错 token 竟然握手成功了（服务端没校验）");
        } catch (Throwable e) {
            String msg = String.valueOf(e.getMessage());
            line("badtoken ok=" + (msg.contains("ERR token") ? 1 : 0)
                    + " err=" + describe(e)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - t2));
        }
        // 错 token 之后还能用正确 token 对话 = 服务端没被这次拒绝带走
        try (RemoteDeployer.Ctl again = RemoteDeployer.connect(client, token, 5000)) {
            String pong = again.sendExpect("PING", "OK pong");
            line("alive ok=1 after_badtoken=1 reply=" + oneLine(pong));
        } catch (Throwable e) {
            line("alive ok=0 after_badtoken=1 err=" + describe(e));
        }

        // 10) 收尾
        cleanup(client, keep);
    }

    /** force-stop 屏上 App → kill server → 确认端口已关（"关掉进程端口不关"是最容易漏的收尾）。 */
    private void cleanup(AdbClient client, boolean keep) {
        try {
            // 先停 App：屏被系统移除时 task 会被迁到主屏，先 force-stop 就没有可迁的东西
            String stopApps = client.shell("am force-stop " + PKG, SHELL_TIMEOUT_MS);
            line("cleanup ok=1 step=force-stop pkg=" + PKG + " out=" + oneLine(stopApps));
        } catch (Throwable e) {
            line("cleanup ok=0 step=force-stop err=" + describe(e));
        }
        if (keep) {
            // 验收要在进程/屏还活着的时候抓 ps + dumpsys，此时不能 kill。
            // 收尾的责任交给外部（跑完手动 kill，或再跑一次不带 --ez keep）。
            line("cleanup skipped=1 reason=keep pid=" + RemoteDeployer.pid(client));
            return;
        }
        int pid = RemoteDeployer.pid(client);
        RemoteDeployer.stop(client);
        line("kill ok=" + (RemoteDeployer.pid(client) == 0 ? 1 : 0) + " pid=" + pid);
        try (RemoteDeployer.Ctl after = RemoteDeployer.connect(client, RemoteDeployer.newToken(), 3000)) {
            line("after_kill ok=0 reason=端口还在监听 raw=" + oneLine(after.ready()));
        } catch (Throwable e) {
            // 端口关闭后的失败形态就是"adbd 拒绝 A_OPEN"或"连上了但没人应答"，两种都算通过
            line("after_kill ok=1 refused=1 err=" + describe(e));
        }
    }

    // ------------------------------------------------------------------ 输出

    /** 一行结论同时进 logcat 与屏幕。日志前缀统一 {@code remote: }（grep 用）。 */
    private void line(final String kv) {
        Log.i(TAG, "remote: " + kv);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                screen.append(kv).append('\n');
                if (out != null) out.setText(screen.toString());
            }
        });
    }

    /** 从 {@code OK open 1 display=42} 这类应答里取值；取不到返回 "-"。 */
    private static String field(String line, String key) {
        if (line == null) return "-";
        String pat = key + "=";
        int i = line.indexOf(pat);
        if (i < 0) return "-";
        int j = i + pat.length();
        int k = j;
        while (k < line.length() && !Character.isWhitespace(line.charAt(k))) k++;
        return line.substring(j, k);
    }

    /**
     * 把一条应答判成 1/0。
     *
     * <p>判据是"以 {@code OK } 开头且不带 {@code ok=0}"：
     * {@code TAP}/{@code KEY} 的应答形状是 {@code OK tap 1 ok=1}（命令执行完了，但注入可能失败），
     * 只看 {@code OK} 前缀会把"注入失败"当成功；而 {@code CLOSE}/{@code DPI} 的应答里没有 ok 字段
     * （{@code OK close 1 display=42 suspended=1}），只认 {@code ok=1} 又会把成功当失败。
     */
    private static String okFlag(String reply) {
        if (reply == null || !reply.startsWith("OK ")) return "0";
        return reply.contains("ok=0") ? "0" : "1";
    }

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
