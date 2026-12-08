package com.macwin.app;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * ticket 02 / V3 验证入口：Surface 经 AIDL 交给 shell uid 的 {@link GuestServiceClient}
 * → UserService（{@code GuestUserService}）建 TRUSTED 虚拟屏并把 Surface 挂上去。
 *
 * <p>与 ticket 01 的 {@code TextureProbeActivity} 分开，不动 V0/V1 实验台一个字节。
 *
 * <pre>
 *   am start -n com.macwin.app/.AidlProbeActivity \
 *     --ei w 640 --ei h 360 --ei dpi 160 \
 *     --es pkg com.android.settings --es act .Settings \
 *     --ei stress 100          # 100 次 clearSurface/setSurface 压测（默认 0=不做）
 *     --ez uhid_diag true      # 建屏 6s 后打 uhidDiag + 各发一条 uhid 键盘/鼠标/notif
 *     --ei sid 9               # 屏 id（默认 1；桌面窗口已占用 1 时换个值）
 * </pre>
 *
 * <p>logcat（tag {@value #TAG}）每 2s 一行 {@code PROBE_AIDL ...}：generation / 连接状态 /
 * TextureView 更新帧数 / 最近一帧年龄。验证 kill UserService 后能否自愈就看 generation 变化
 * 之后 frames 是否继续增长。
 */
public class AidlProbeActivity extends Activity {

    private static final String TAG = "MacDeskProbe";
    /** 屏 id（不是 final：--ei sid 可覆盖，避免碰掉桌面已经在用的 id=1）。 */
    private static int SCREEN_ID = 1;

    private int vdW = 640, vdH = 360, vdDpi = 160;
    // 默认用系统 Settings 当 guest：不能用 com.macwin.app 自己 —— 逃逸救援按包名找
    // "跑到主屏的 task"，同包会把宿主 AidlProbeActivity 自己搬进虚拟屏。
    private String guestPkg = "com.android.settings";
    private String guestAct = ".Settings";
    private int stressCount;
    /** 压测开始前的等待（秒），留给外部取 meminfo 基线。 */
    private int stressDelaySec;
    /** 调试入口：--ez uhid_diag true 时，建屏 6s 后打一次 uhidDiag 并各发一条 uhid 输入。 */
    private boolean uhidDiag;

    private TextureView textureView;
    private TextView hud;
    private Surface surface;
    private boolean recorded;
    private int frames;
    private long lastFrameAt;
    private int lastGeneration = -1;
    private boolean stressStarted;

    private GuestServiceClient client;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final Runnable report = new Runnable() {
        @Override
        public void run() {
            long age = lastFrameAt == 0 ? -1 : SystemClock.elapsedRealtime() - lastFrameAt;
            Log.i(TAG, "PROBE_AIDL generation=" + client.generation()
                    + " connected=" + client.isConnected()
                    + " frames=" + frames + " last_frame_age=" + age + "ms"
                    + " surface=" + (surface != null && surface.isValid())
                    + " stress=" + stressCount + "/" + stressDelaySec);
            updateHud();
            main.postDelayed(this, 2000L);
        }
    };

    private final GuestServiceClient.Listener serviceListener = new GuestServiceClient.Listener() {
        @Override
        public void onServiceState(boolean connected, int generation) {
            Log.i(TAG, "PROBE_AIDL service_state connected=" + connected
                    + " generation=" + generation);
            if (connected) lastGeneration = generation;
            updateHud();
        }

        @Override
        public void onError(int id, String message) {
            Log.w(TAG, "PROBE_AIDL error id=" + id + " " + message);
        }

        @Override
        public void onSurfaceDropped(int id) {
            Log.w(TAG, "PROBE_AIDL surface_dropped id=" + id + "，重新上传当前 TextureView Surface");
            Surface s = surface;
            if (s != null && s.isValid()) client.setSurface(id, s);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        readExtras();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);

        textureView = new TextureView(this);
        root.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        hud = new TextView(this);
        hud.setTextColor(0xFF7CFFB2);
        hud.setTextSize(13f);
        hud.setGravity(Gravity.START | Gravity.TOP);
        hud.setBackgroundColor(0xCC000000);
        hud.setPadding(16, 12, 16, 12);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.gravity = Gravity.BOTTOM | Gravity.START;
        root.addView(hud, hp);

        ShizukuBridge.init(this, () -> Log.i(TAG, "PROBE_AIDL shizuku_state ready="
                + ShizukuBridge.isReady()));
        client = GuestServiceClient.get(this);
        client.setListener(serviceListener);

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
                st.setDefaultBufferSize(vdW, vdH);
                surface = new Surface(st);
                recorded = true;
                Log.i(TAG, "PROBE_AIDL surface_available " + width + "x" + height
                        + " → createDisplay(" + vdW + "x" + vdH + "@" + vdDpi + ")");
                client.createDisplay(SCREEN_ID, vdW, vdH, vdDpi, guestPkg, guestAct, surface);
                maybeStartStress();
                if (uhidDiag) main.postDelayed(AidlProbeActivity.this::runUhidProbe, 6000L);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
                Log.i(TAG, "PROBE_AIDL surface_resized " + width + "x" + height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Log.i(TAG, "PROBE_AIDL surface_destroyed");
                if (recorded) client.clearSurface(SCREEN_ID);
                if (surface != null) surface.release();
                surface = null;
                recorded = false;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                frames++;
                lastFrameAt = SystemClock.elapsedRealtime();
            }
        });

        main.postDelayed(report, 2000L);
        waitForShizukuThenBind();
        Log.i(TAG, "PROBE_AIDL start vd=" + vdW + "x" + vdH + "@" + vdDpi
                + " guest=" + guestPkg + "/" + guestAct + " stress=" + stressCount);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 必须在 setContentView 之后：onCreate 里 DecorView 还没建好，getInsetsController() 会 NPE
        goFullscreen();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(report);
        if (client != null) client.release();
        if (surface != null) {
            surface.release();
            surface = null;
        }
        super.onDestroy();
    }

    private void readExtras() {
        Bundle b = getIntent() == null ? null : getIntent().getExtras();
        if (b == null) return;
        vdW = b.getInt("w", vdW);
        vdH = b.getInt("h", vdH);
        vdDpi = b.getInt("dpi", vdDpi);
        String p = b.getString("pkg");
        if (p != null && !p.isEmpty()) guestPkg = p;
        String a = b.getString("act");
        if (a != null && !a.isEmpty()) guestAct = a;
        stressCount = b.getInt("stress", 0);
        stressDelaySec = b.getInt("stressdelay", 3);
        uhidDiag = b.getBoolean("uhid_diag", false);
        SCREEN_ID = b.getInt("sid", SCREEN_ID);
    }

    /**
     * uhid 调试探针（仅 --ez uhid_diag true 时跑）：把 uhidDiag 和四条 uhid 通道各走一次，
     * 结果全打到 logcat（tag 见 PROBE_UHID）。只是为了能在无 GUI 的情况下验设备侧，不改行为。
     */
    private void runUhidProbe() {
        Log.i(TAG, "PROBE_UHID diag=" + client.uhidDiag(SCREEN_ID));
        client.setKeyMode(SCREEN_ID, 1);   // 1 = uhid 真键盘
        boolean down = client.injectKey(SCREEN_ID, 0, android.view.KeyEvent.KEYCODE_A, 0);
        boolean up = client.injectKey(SCREEN_ID, 1, android.view.KeyEvent.KEYCODE_A, 0);
        Log.i(TAG, "PROBE_UHID key_A down=" + down + " up=" + up);
        boolean move = client.injectMouseUhid(SCREEN_ID, 0, 10f, 4f, 0f, 0f);
        boolean scroll = client.injectMouseUhid(SCREEN_ID, 0, 0f, 0f, -1f, 0f);
        Log.i(TAG, "PROBE_UHID mouse move=" + move + " scroll=" + scroll);
        client.notif(SCREEN_ID);
        main.postDelayed(() -> Log.i(TAG, "PROBE_UHID diag2=" + client.uhidDiag(SCREEN_ID)),
                1500L);
    }

    private void waitForShizukuThenBind() {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 75; i++) {                 // 最多等 15s
                if (ShizukuBridge.isReady()) {
                    Log.i(TAG, "PROBE_AIDL Shizuku 就绪 (" + (i * 200) + "ms)，开始 bind");
                    client.bind();
                    return;
                }
                if (i == 5 && ShizukuBridge.hasBinder() && !ShizukuBridge.hasPermission()) {
                    Log.w(TAG, "PROBE_AIDL Shizuku 未授权，弹授权框");
                    ShizukuBridge.requestPermission();
                }
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException e) {
                    return;
                }
            }
            Log.w(TAG, "PROBE_AIDL Shizuku 15s 内未就绪（binder=" + ShizukuBridge.hasBinder()
                    + " perm=" + ShizukuBridge.hasPermission() + "）");
        }, "aidl-probe-bind");
        t.setDaemon(true);
        t.start();
    }

    /** 100 次 clearSurface/setSurface：中途会短暂黑一下，结束后必须继续出帧。 */
    private void maybeStartStress() {
        if (stressCount <= 0 || stressStarted) return;
        stressStarted = true;
        Thread t = new Thread(() -> {
            while (frames < 5) {                            // 先等画面真出来
                if (!sleep(100L)) return;
            }
            sleep(1000L + stressDelaySec * 1000L);
            int before = frames;
            long t0 = SystemClock.elapsedRealtime();
            long[] dt = new long[stressCount];
            int clears = 0, sets = 0;
            for (int i = 0; i < stressCount; i++) {
                Surface s = surface;
                if (s == null) {
                    Log.w(TAG, "PROBE_AIDL stress 中止：Surface 已释放");
                    return;
                }
                long c0 = SystemClock.elapsedRealtime();
                client.clearSurface(SCREEN_ID);
                clears++;
                sleep(40L);
                client.setSurface(SCREEN_ID, s);
                sets++;
                sleep(40L);
                dt[i] = SystemClock.elapsedRealtime() - c0;
                if ((i + 1) % 10 == 0) {
                    Log.i(TAG, "PROBE_AIDL stress progress=" + (i + 1)
                            + " frames=" + frames + " last_dt=" + dt[i] + "ms");
                }
            }
            // 压测结束必须还有新帧到达才算"没黑屏"。Settings 静止时不产帧，
            // 因此结束前用 AIDL 注入一次滑动（顺带验证 injectTouch 通路），再数帧。
            int atEnd = frames;
            swipeForLiveness();
            sleep(1500L);
            int after = frames;
            Log.i(TAG, "PROBE_AIDL stress done clears=" + clears + " sets=" + sets
                    + " elapsed=" + (SystemClock.elapsedRealtime() - t0) + "ms"
                    + " frames_before=" + before + " frames_at_end=" + atEnd
                    + " frames_after_swipe=" + after
                    + " frames_delta=" + (after - before)
                    + " live_frames=" + (after - atEnd)
                    + " avg_pair=" + avg(dt) + "ms");
        }, "aidl-probe-stress");
        t.setDaemon(true);
        t.start();
    }

    /** 在虚拟屏里从下往上滑一下：产生动画帧，同时验证 injectTouch 控制面。 */
    private void swipeForLiveness() {
        long down = SystemClock.elapsedRealtime();
        boolean okDown = client.injectTouch(SCREEN_ID, 0, vdW / 2f, vdH * 0.85f, down);
        for (int i = 1; i <= 8; i++) {
            client.injectTouch(SCREEN_ID, 1, vdW / 2f,
                    vdH * (0.85f - 0.07f * i), down);
            sleep(25L);
        }
        boolean okUp = client.injectTouch(SCREEN_ID, 2, vdW / 2f, vdH * 0.29f, down);
        Log.i(TAG, "PROBE_AIDL inject_swipe down=" + okDown + " up=" + okUp);
    }

    private static long avg(long[] a) {
        long sum = 0;
        for (long v : a) sum += v;
        return a.length == 0 ? 0 : sum / a.length;
    }

    private static boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void updateHud() {
        if (hud == null) return;
        long age = lastFrameAt == 0 ? -1 : SystemClock.elapsedRealtime() - lastFrameAt;
        String text = String.format(Locale.ROOT,
                "AIDL control plane\nvd=%dx%d@%d guest=%s\nconnected=%s generation=%d/%d\n"
                        + "texture frames=%d last=%dms\nsurface=%s",
                vdW, vdH, vdDpi, guestPkg,
                client.isConnected(), client.generation(), lastGeneration,
                frames, age, surface != null && surface.isValid());
        hud.setText(text);
    }

    private void goFullscreen() {
        try {
            Window w = getWindow();
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Throwable t) {
            Log.w(TAG, "PROBE_AIDL fullscreen_fail " + t);
        }
    }
}