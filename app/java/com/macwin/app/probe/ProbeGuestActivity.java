package com.macwin.app.probe;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

/**
 * 被启动到虚拟屏上的 guest 内容（ticket 01 / V0b）。
 *
 * <p>它只做两件事：
 * <ol>
 *   <li>把自己绑到 {@link ProbeGuestView}（自绘动画，帧率可调）；</li>
 *   <li>每 2 秒打一行 {@code PROBE guest ...}，把**自己看到的 display id / 刷新率 /
 *       实际 onDraw 节奏**报出来 —— 这是"Activity 到底落在哪块屏"的唯一可信证据，
 *       宿主侧只能从 SurfaceTexture 有没有帧反推。</li>
 * </ol>
 *
 * <p>用 {@code adb shell am start -n com.macwin.app/.probe.ProbeGuestActivity --ei displayId=N}
 * 也能单独把它扔到某块屏上做对照。
 */
public class ProbeGuestActivity extends Activity {

    private static final String TAG = "MacDeskProbe";

    private ProbeGuestView view;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable report = new Runnable() {
        @Override
        public void run() {
            if (view == null) return;
            Display d = getDisplay();
            Log.i(TAG, "PROBE guest label=" + label
                    + " display=" + (d == null ? -1 : d.getDisplayId())
                    + " display_refresh=" + (d == null ? 0 : d.getRefreshRate())
                    + " mode=" + (d == null ? "-" : modeOf(d))
                    + " " + view.stats().summary()
                    + " frames=" + view.frameCount());
            handler.postDelayed(this, 2000L);
        }
    };

    private String label = "guest";
    private int targetFps;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Bundle b = getIntent() == null ? null : getIntent().getExtras();
        label = b == null ? label : b.getString("label", label);
        targetFps = b == null ? 0 : b.getInt("fps", 0);

        view = new ProbeGuestView(this);
        view.configure(label, targetFps);
        setContentView(view);

        Display d = getDisplay();
        Log.i(TAG, "PROBE guest created label=" + label + " fps=" + targetFps
                + " display=" + (d == null ? -1 : d.getDisplayId())
                + " size=" + getResources().getDisplayMetrics().widthPixels
                + "x" + getResources().getDisplayMetrics().heightPixels
                + " density=" + getResources().getDisplayMetrics().densityDpi);
        handler.postDelayed(report, 2000L);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (view != null) view.start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (view != null) view.stop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(report);
        if (view != null) view.stop();
        super.onDestroy();
    }

    private static String modeOf(Display d) {
        try {
            Display.Mode m = d.getMode();
            return m == null ? "-" : m.getPhysicalWidth() + "x" + m.getPhysicalHeight()
                    + "@" + FrameStats.fmt(m.getRefreshRate());
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }
}
