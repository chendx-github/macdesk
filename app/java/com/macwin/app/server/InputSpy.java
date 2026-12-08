package com.macwin.app.server;

import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * **输入监视器**（spy window）：用 shell 身份调
 * {@code InputManagerGlobal.monitorGestureInput()}，拿到一个能看到主屏上
 * **全部**输入事件的监视窗口。
 *
 * 为什么需要它 —— 自家处理点击：
 *   HyperOS 的手势导航强制区压在屏幕最底 ~44px。手指落在那里时，系统把它当成
 *   手势起点，**要么迟迟不发给我们的窗口，要么直接吞掉**（表现为"必须长按"）。
 *   窗口自己永远等不到的事件，没法在 onTouchEvent 里补救。
 *   但监视器是分发早期的旁路拷贝，**系统抢不走**：我们从它第一手就能看到
 *   DOWN/UP，于是可以在"窗口没收到"时自己判定这次点击并执行。
 *
 * shell(uid 2000) 同时具备：MONITOR_INPUT 权限 + 不受隐藏 API 限制，
 * 所以这里跑在 Shizuku 的 app_process 里，再把事件转给 App。
 */
final class InputSpy {

    private static final String TAG = "MacDeskSrv";

    /** 事件出口（转发给某个客户端会话） */
    interface Sink {
        void onSpyEvent(int action, int x, int y, int toolType, int deviceId);
    }

    private static volatile boolean started;
    private static final java.util.List<Sink> sinks = new java.util.ArrayList<>();
    private static final Object LOCK = new Object();

    // 只转发有意义的动作；MOVE 限流，免得刷屏
    private static long lastMoveSent;

    static void addSink(Sink s) {
        synchronized (LOCK) {
            sinks.add(s);
        }
        if (started) return;
        started = true;
        try {
            start0();
        } catch (Throwable t) {
            Log.e(TAG, "输入监视器启动失败", t);
        }
    }

    static void removeSink(Sink s) {
        synchronized (LOCK) {
            sinks.remove(s);
        }
    }

    private static void start0() throws Exception {
        Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
        Method getInstance = imgCls.getDeclaredMethod("getInstance");
        getInstance.setAccessible(true);
        Object img = getInstance.invoke(null);

        Method monitor = imgCls.getMethod("monitorGestureInput", String.class, int.class);
        // displayId 0 = 主屏
        Object mon = monitor.invoke(img, "macdesk-spy", 0);
        if (mon == null) {
            Log.e(TAG, "monitorGestureInput 返回 null");
            return;
        }
        Method getChannel = mon.getClass().getMethod("getInputChannel");
        Object channel = getChannel.invoke(mon);
        Log.i(TAG, "监视窗口 handle=" + invoke0(mon, "getInputWindowHandle"));

        HandlerThread ht = new HandlerThread("input-spy");
        ht.start();
        Looper looper = ht.getLooper();

        // 桩类 android.view.InputEventReceiver 运行时由 boot classpath 实现接管
        new InputEventReceiver((android.view.InputChannel) channel, looper) {
            @Override
            public void onInputEvent(InputEvent e) {
                try {
                    if (e instanceof MotionEvent) {
                        MotionEvent m = (MotionEvent) e;
                        int act = m.getActionMasked();
                        boolean want = act == MotionEvent.ACTION_DOWN
                                || act == MotionEvent.ACTION_UP
                                || act == MotionEvent.ACTION_CANCEL
                                || act == MotionEvent.ACTION_BUTTON_PRESS
                                || act == MotionEvent.ACTION_BUTTON_RELEASE
                                || act == MotionEvent.ACTION_HOVER_ENTER
                                || act == MotionEvent.ACTION_HOVER_EXIT;
                        if (!want && act == MotionEvent.ACTION_MOVE) {
                            long now = System.currentTimeMillis();
                            if (now - lastMoveSent < 60L) want = false;
                            else lastMoveSent = now;
                            want = true;
                        }
                        if (want) {
                            int ax = (int) m.getRawX(), ay = (int) m.getRawY();
                            int tool = m.getPointerCount() > 0 ? m.getToolType(0) : -1;
                            int dev = m.getDeviceId();
                            synchronized (LOCK) {
                                for (Sink sk : sinks) sk.onSpyEvent(act, ax, ay, tool, dev);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "监视事件处理失败", t);
                } finally {
                    finishInputEvent(e, false);   // 旁路观察，不消费
                    recycle(e);
                }
            }
        };
        Log.i(TAG, "输入监视器已启动（可看到被厂商手势区吞掉的点击）");
    }

    /** InputEvent.recycle() 是 @hide，反射拿一次。 */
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

    private static String invoke0(Object o, String name) {
        try {
            Method m = o.getClass().getMethod(name);
            Object v = m.invoke(o);
            return String.valueOf(v);
        } catch (Throwable t) {
            return "?" + t;
        }
    }
}
