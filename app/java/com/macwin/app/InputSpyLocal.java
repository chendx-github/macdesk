package com.macwin.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * App 进程内的**输入监视器**（spy window）。
 *
 * 用途和 shell 侧那个一样：旁路看到整屏输入，系统抢不走，
 * 于是底部手势区里被厂商吞掉的短按也能被我们"自家判定"并执行。
 *
 * 区别是权限：{@code MONITOR_INPUT} 是 signature|recents，
 * 只有 **平台签名 / priv-app 安装**时才会被授予（见 AndroidManifest）。
 * 没被授予时本类直接返回"不可用"，桌面会自动改用让位带方案。
 */
final class InputSpyLocal {

    private static final String TAG = "MacDesk";
    private static final String PERM = "android.permission.MONITOR_INPUT";

    interface Listener {
        void onSpyEvent(int action, int x, int y, int toolType, int deviceId);
    }

    private static volatile boolean live;

    static boolean isLive() {
        return live;
    }

    /** @return true = 监视器已跑起来 */
    static boolean tryStart(Context ctx, Listener l) {
        if (live) return true;
        if (ctx.checkCallingOrSelfPermission(PERM) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "无 MONITOR_INPUT（非平台签名安装），底部点击改用让位带方案");
            return false;
        }
        try {
            Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
            Method gi = imgCls.getDeclaredMethod("getInstance");
            gi.setAccessible(true);
            Object img = gi.invoke(null);
            Method mon = imgCls.getMethod("monitorGestureInput", String.class, int.class);
            Object m = mon.invoke(img, "macdesk", ctx.getDisplay() == null ? 0
                    : ctx.getDisplay().getDisplayId());
            if (m == null) return false;
            Object channel = m.getClass().getMethod("getInputChannel").invoke(m);

            HandlerThread ht = new HandlerThread("input-spy");
            ht.start();
            Looper looper = ht.getLooper();

            new InputEventReceiver((android.view.InputChannel) channel, looper) {
                private long lastMove;

                @Override
                public void onInputEvent(InputEvent e) {
                    try {
                        if (e instanceof MotionEvent) {
                            MotionEvent mv = (MotionEvent) e;
                            int act = mv.getActionMasked();
                            boolean want = act != MotionEvent.ACTION_MOVE
                                    || System.currentTimeMillis() - lastMove > 60L;
                            if (act == MotionEvent.ACTION_MOVE) lastMove = System.currentTimeMillis();
                            if (want && l != null) {
                                l.onSpyEvent(act, (int) mv.getRawX(), (int) mv.getRawY(),
                                        mv.getPointerCount() > 0 ? mv.getToolType(0) : -1,
                                        mv.getDeviceId());
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "监视事件失败", t);
                    } finally {
                        finishInputEvent(e, false);
                        recycle(e);
                    }
                }
            };
            live = true;
            Log.i(TAG, "App 侧输入监视器已启动（MONITOR_INPUT ✓）");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "App 侧监视器启动失败", t);
            return false;
        }
    }

    private static Method recycleM;

    private static void recycle(InputEvent e) {
        try {
            Method m = recycleM;
            if (m == null) {
                m = InputEvent.class.getDeclaredMethod("recycle");
                m.setAccessible(true);
                recycleM = m;
            }
            m.invoke(e);
        } catch (Throwable ignore) {
        }
    }
}
