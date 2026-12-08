package com.macwin.app.probe;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.widget.TextView;

/**
 * 探针：托管的 App 在 VirtualDisplay 上请求横屏，平台到底认不认？
 *
 * <p>背景：guest 里的播放器点"全屏"会 {@code setRequestedOrientation(LANDSCAPE)}。
 * 在 secondary display 上这个请求是否生效取决于三件事，必须分开测，不能猜：
 * <pre>
 *   ① VD 的 flags 里有没有 VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT (1<<3)
 *   ② 请求之后 Display.getRotation() 变不变（0 → 1）
 *   ③ Activity 自己的 Configuration.orientation / 屏幕 bounds 变不变
 * </pre>
 *
 * <p>做法：启动后 {@link #STEP_MS} 切成 landscape，{@link #STEP_MS}×2 之后切回 portrait，
 * 期间每 {@link #POLL_MS} 打一行 {@code PROBE_ROT}，只用 logcat 判定，不需要截图。
 *
 * <pre>
 *   adb shell am broadcast -a com.macwin.app.DEBUG \
 *     --es open_pkg com.macwin.app \
 *     --es open_act com.macwin.app.probe.OrientationProbeActivity --es label 横屏探针
 *   adb logcat -s MacDeskProbe MacDesk
 * </pre>
 */
public class OrientationProbeActivity extends Activity {

    private static final String TAG = "MacDeskProbe";
    private static final long STEP_MS = 3000L;
    private static final long POLL_MS = 500L;

    private TextView tv;
    private int reqCount;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        tv = new TextView(this);
        tv.setBackgroundColor(Color.parseColor("#101820"));
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        setContentView(tv);
        dump("onCreate");

        // 持续横竖交替：这样 adb 抓图/抓 log 不会被"已经切过去了"错过窗口期
        tv.postDelayed(new Runnable() {
            @Override
            public void run() {
                reqCount++;
                boolean toLand = true;   // 回归测试：固定横屏，方便逐点验证坐标映射
                Log.i(TAG, "PROBE_ROT req=" + (toLand ? "landscape" : "portrait")
                        + " 提交 (#" + reqCount + ")");
                setRequestedOrientation(toLand
                        ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                dump(toLand ? "after_req_landscape" : "after_req_portrait");
                // 只请求一次横屏，保持稳定状态
            }
        }, STEP_MS);
    }

    @Override
    protected void onResume() {
        super.onResume();
        schedulePoll();
    }

    private void schedulePoll() {
        if (tv == null) return;
        tv.postDelayed(new Runnable() {
            @Override
            public void run() {
                dump("poll");
                schedulePoll();
            }
        }, POLL_MS);
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        Log.i(TAG, "PROBE_ROT configChanged orientation="
                + (c.orientation == Configuration.ORIENTATION_LANDSCAPE ? "land" : "port")
                + " " + c.screenWidthDp + "x" + c.screenHeightDp + "dp"
                + " sw=" + c.smallestScreenWidthDp + " req=" + reqCount);
        dump("configChanged");
    }

    /** 一行把平台侧三个观测量全打出来，便于 adb 直接判定。 */
    private void dump(String tag) {
        try {
            Display d = getDisplay();
            int did = d == null ? -1 : d.getDisplayId();
            int rot = d == null ? -1 : d.getRotation();
            String rotName = rot == 0 ? "0" : rot == 1 ? "1(90°)" : rot == 2 ? "2(180°)"
                    : rot == 3 ? "3(270°)" : String.valueOf(rot);
            Configuration c = getResources().getConfiguration();
            String orient = c.orientation == Configuration.ORIENTATION_LANDSCAPE
                    ? "land" : (c.orientation == Configuration.ORIENTATION_PORTRAIT ? "port" : "?");
            String bounds = "";
            try {
                android.graphics.Rect b = getWindowManager().getCurrentWindowMetrics().getBounds();
                bounds = b.width() + "x" + b.height();
            } catch (Throwable ignore) {
            }
            int dpi = c.densityDpi;
            String line = "display=" + did + " rotation=" + rotName
                    + " mode=" + (d == null ? "-" : d.getMode().getPhysicalWidth() + "x"
                    + d.getMode().getPhysicalHeight() + "@" + Math.round(d.getRefreshRate()))
                    + " cfg=" + orient + " " + c.screenWidthDp + "x" + c.screenHeightDp + "dp"
                    + " dpi=" + dpi + " win=" + bounds
                    + " req=" + reqCount + " (" + tag + ")";
            Log.i(TAG, "PROBE_ROT " + line);
            if (tv != null) tv.setText("OrientationProbe\n" + line.replace(" ", "\n"));
        } catch (Throwable t) {
            Log.w(TAG, "PROBE_ROT dump 失败", t);
        }
    }
}