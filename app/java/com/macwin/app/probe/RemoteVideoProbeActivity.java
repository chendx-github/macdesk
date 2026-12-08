package com.macwin.app.probe;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.macwin.app.remote.H264VideoSink;
import com.macwin.app.remote.RemoteSession;

import java.util.Locale;

/**
 * 探针：整条远端视频链 —— 宿主 adb 连另一台设备 → 起设备侧 server → 建可信虚拟屏 → H.264 编码 →
 * 宿主 MediaCodec 解码 → 直接渲染到本 Activity 的 {@link TextureView}。
 *
 * <p>为什么是 TextureView 而不是 SurfaceView：{@link RemoteSession#setSurface} 要的是一块
 * {@link Surface}，而 TextureView 的 SurfaceTexture 正好可以被解码器当输出面用（零拷贝直渲）；
 * 这也正是 MacDesk 桌面的 {@code WindowLayer} 用的同一块东西 —— 探针验证的就是那条路。
 *
 * <p>为什么要有"画面哈希"这一行日志：光看 {@code fps} 证明不了"这不是一张静态图"。
 * 每秒把 TextureView 读回 64x64 算一个哈希，靶机界面一变（{@code input tap}）哈希就必须变；
 * 这是不用截图目测也能对账"真画面"的判据。
 *
 * <pre>
 *   adb -s emulator-5554 shell am start -n com.macwin.app/.probe.RemoteVideoProbeActivity \
 *       --es adb_host 127.0.0.1 --ei adb_port 5557 --es open_pkg com.android.settings
 * </pre>
 *
 * 日志前缀统一 {@code rvideo: }，全部 {@code key=value}：
 * {@code connect ok=1} → {@code ctl ok=1} → {@code video ok=1} → {@code cfg w=.. h=.. csd_bytes=..}
 * → {@code first_frame cost_ms=..} → {@code fps=.. new_fps=.. hash=.. changed=..}
 */
public class RemoteVideoProbeActivity extends Activity {

    private static final String TAG = "MacDesk";

    private static final String DEFAULT_HOST = "127.0.0.1";
    /** 靶机（emulator-5556）的 adbd 在宿主 5554 上的反向隧道端口。 */
    private static final int DEFAULT_PORT = 5557;
    private static final String DEFAULT_PKG = "com.android.settings";

    /** 一块 1080x1920@320 的虚拟屏（与 R3 探针、任务书的验收尺寸一致）。 */
    private static final int WIN_ID = 1;
    private static final int WIN_W = 1080;
    private static final int WIN_H = 1920;
    private static final int WIN_DPI = 320;

    /** 画面哈希的取样尺寸：只要能量出"变了没有"，越小越省（每秒一次读回）。 */
    private static final int HASH_W = 64;
    private static final int HASH_H = 64;

    private TextureView texture;
    private TextView overlay;
    private Surface consumer;

    private volatile RemoteSession session;
    private Thread worker;
    private volatile boolean finishing;

    private long probeStartMs;
    private long videoReadyMs;
    private boolean firstFrameLogged;
    private volatile int contentHash;
    private volatile long contentSamples;
    /** 画面"变了"的次数（相邻两次采样哈希不同）：证明不是静态图，见类注释。 */
    private volatile long contentChanges;
    private long lastFrames;
    private long lastSampleAt;
    private long lastLoggedChanges;
    /** 重绑次数上限：链路一直断就不能无限重试（会把靶机反复拉起/杀掉）。 */
    private static final int MAX_RELINK = 3;
    private int relinkAttempts;
    private final StringBuilder status = new StringBuilder();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        probeStartMs = SystemClock.elapsedRealtime();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay = new TextView(this);
        overlay.setTextColor(Color.WHITE);
        overlay.setTextSize(11f);
        overlay.setBackgroundColor(Color.parseColor("#99000000"));
        overlay.setPadding(16, 16, 16, 16);
        overlay.setText("RemoteVideoProbe\n");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        root.addView(overlay, lp);

        setContentView(root);

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        String pkg = DEFAULT_PKG;
        if (getIntent() != null) {
            String h = getIntent().getStringExtra("adb_host");
            if (h != null && !h.isEmpty()) host = h;
            int p = getIntent().getIntExtra("adb_port", -1);
            if (p > 0 && p <= 65535) port = p;
            String op = getIntent().getStringExtra("open_pkg");
            if (op != null && !op.isEmpty()) pkg = op;
        }
        final String fHost = host;
        final int fPort = port;
        final String fPkg = pkg;

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                // 告诉生产者（解码器）默认缓冲尺寸：与请求的 VD 尺寸一致，
                // 真正的尺寸以流里为准（编码器会按 16 对齐），差异由 SurfaceTexture 的变换矩阵归一化
                st.setDefaultBufferSize(WIN_W, WIN_H);
                consumer = new Surface(st);
                Log.i(TAG, "rvideo: texture available=" + w + "x" + h
                        + " buf=" + WIN_W + "x" + WIN_H);
                startPipeline(fHost, fPort, fPkg);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Log.i(TAG, "rvideo: texture destroyed");
                finishing = true;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                // 每秒读回一次画面算哈希（见类注释：证明不是静态图）
                long now = SystemClock.elapsedRealtime();
                if (now - lastHashAt < 1000) return;
                lastHashAt = now;
                Bitmap bm = getBitmapQuiet();
                if (bm == null) return;
                int h = 0;
                for (int y = 0; y < bm.getHeight(); y += 4) {
                    for (int x = 0; x < bm.getWidth(); x += 4) {
                        h = h * 31 + bm.getPixel(x, y);
                    }
                }
                bm.recycle();
                int prev = contentHash;
                contentHash = h;
                contentSamples++;
                if (prev != 0 && prev != h) contentChanges++;
            }
        });
    }

    private long lastHashAt;

    private Bitmap getBitmapQuiet() {
        try {
            return texture.getBitmap(HASH_W, HASH_H);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    protected void onDestroy() {
        finishing = true;
        final RemoteSession s = session;
        if (s != null) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    // 先焚屏再停进程：屏一 release，里面的 task 会被系统迁到主屏
                    try {
                        s.destroy(WIN_ID);
                    } catch (Throwable e) {
                        Log.w(TAG, "rvideo: destroy 失败 err=" + e.getMessage());
                    }
                    s.release();
                }
            }, "rvideo-teardown");
            t.setDaemon(true);
            t.start();
        }
        if (consumer != null) {
            consumer.release();
            consumer = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ 管线

    private void startPipeline(final String host, final int port, final String pkg) {
        if (worker != null) return;
        line("probe start adb_host=" + host + " adb_port=" + port
                + " win=" + WIN_ID + " " + WIN_W + "x" + WIN_H + "@" + WIN_DPI
                + " pkg=" + pkg + " pid=" + android.os.Process.myPid());
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                runPipeline(host, port, pkg);
            }
        }, "rvideo-probe");
        worker.setDaemon(true);
        worker.start();
    }

    private void runPipeline(String host, int port, String pkg) {
        RemoteSession s = connectAndOpen(host, port, pkg);
        if (s == null) return;

        // 每秒采样一次：fps + 画面哈希 + 尺寸 + 窗口数
        while (!finishing) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (finishing) break;
            if (!s.isConnected()) {
                // adb 连接被对端关掉（实测：持续高码率下 host↔adbd 连接会偶发被动关闭，
                // 症状是 reader 退出 reason=eof）。这里重绑整条链：新 adb 连接 + 新 token + 重新 OPEN。
                s = relink(s, host, port, pkg);
                if (s == null) return;
                continue;
            }
            H264VideoSink sink = s.sink(WIN_ID);
            if (sink == null) continue;
            long now = SystemClock.elapsedRealtime();
            if (!firstFrameLogged && sink.firstFrameAtMs() > 0) {
                firstFrameLogged = true;
                // cost_ms 只算"视频面就绪 → 首帧"（这才是视频链路的延迟）；
                // e2e_ms 含推 dex + 起 server + am start 冷启动，单独给出来避免混为一谈
                line("first_frame cost_ms=" + (sink.firstFrameAtMs() - videoReadyMs)
                        + " e2e_ms=" + (sink.firstFrameAtMs() - probeStartMs)
                        + " decoded=" + sink.decodedFrames()
                        + " crop=" + sink.cropWidth() + "x" + sink.cropHeight());
            }
            long frames = sink.decodedFrames();
            long dt = now - (lastSampleAt == 0 ? now - 1000 : lastSampleAt);
            long df = frames - lastFrames;
            lastFrames = frames;
            lastSampleAt = now;
            int fps = (int) (df * 1000 / Math.max(1, dt));
            long changes = contentChanges;
            long dchg = changes - lastLoggedChanges;
            lastLoggedChanges = changes;
            int wins;
            try {
                wins = s.windows().size();
            } catch (Throwable t) {
                wins = -1;
            }
            line("fps=" + fps + " new_fps=" + fps + " decoded=" + frames
                    + " dropped=" + sink.droppedFrames()
                    + " bytes=" + sink.bytesIn()
                    + " size=" + sink.cropWidth() + "x" + sink.cropHeight()
                    + " wins=" + wins
                    + " hash=" + Integer.toHexString(contentHash)
                    + " samples=" + contentSamples
                    + " chg=" + dchg + " chg_total=" + changes);
        }
        Log.i(TAG, "rvideo: 采样结束");
    }

    /** 建连 + OPEN + 交 Surface，返回可用的会话；失败返回 null（原因已打进日志）。 */
    private RemoteSession connectAndOpen(String host, int port, String pkg) {
        if (finishing) return null;   // Activity 已经关了就别再拉起远端 server（否则会留下孤儿进程）
        RemoteSession s = new RemoteSession(getApplicationContext(), host, port);
        session = s;
        try {
            s.bind();
            videoReadyMs = SystemClock.elapsedRealtime();
            s.createDisplay(WIN_ID, WIN_W, WIN_H, WIN_DPI, pkg, "-", 0);
            line("display ok=1 win=" + WIN_ID + " display=" + s.displayIdOf(WIN_ID)
                    + " cost_ms=" + (SystemClock.elapsedRealtime() - probeStartMs));
            s.setSurface(WIN_ID, consumer);
            return s;
        } catch (Throwable e) {
            line("pipeline ok=0 err=" + describe(e));
            return null;
        }
    }

    /** 链路断了：把旧会话收掉，整条链重建（最多重试 {@link #MAX_RELINK} 次）。 */
    private RemoteSession relink(RemoteSession old, String host, int port, String pkg) {
        if (finishing) return null;
        relinkAttempts++;
        line("relink reason=link_down attempt=" + relinkAttempts);
        try {
            old.release();
        } catch (Throwable e) {
            Log.w(TAG, "rvideo: 旧会话收尾失败 err=" + e.getMessage());
        }
        if (relinkAttempts > MAX_RELINK) {
            line("relink giveup=1 attempts=" + relinkAttempts);
            return null;
        }
        RemoteSession s = connectAndOpen(host, port, pkg);
        if (s != null) {
            // 计数器基线归零：新解码器从 0 开始，否则 fps 会出现一个离谱的尖峰
            lastFrames = 0;
            lastSampleAt = 0;
            firstFrameLogged = false;
            line("relink ok=1 attempt=" + relinkAttempts);
        }
        return s;
    }

    // ------------------------------------------------------------------ 输出

    /** 一行结论：logcat（Tag=MacDesk，前缀 {@code rvideo: }）+ 屏幕浮层。 */
    private void line(final String kv) {
        Log.i(TAG, "rvideo: " + kv);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                status.insert(0, kv + '\n');
                if (status.length() > 900) status.setLength(900);
                overlay.setText("RemoteVideoProbe\n" + status);
            }
        });
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return String.format(Locale.US, "%s:%s", e.getClass().getSimpleName(),
                msg == null ? "-" : msg.replace('\n', ' '));
    }
}
