package com.macwin.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.macwin.app.server.GuestUserService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import rikka.shizuku.Shizuku;

/**
 * App 侧的控制面客户端：{@link Shizuku#bindUserService} 绑定 shell uid 的
 * {@link GuestUserService}，把 Surface / 建屏 / 启动 / 注入命令发过去。
 *
 * <p><b>generation</b>：每次 bind 成功或断开都 +1。屏记录里存着当前 Surface 引用；
 * 断连重连后按记录**重建**屏（用仍然有效的 Surface），已失效（TextureView 销毁过）的
 * Surface 直接丢掉，不会把旧 Surface 发回新服务进程。
 *
 * <p>日志 tag {@value #TAG}：setSurface/createDisplay 的调用与返回时刻都带
 * {@code t=<elapsedRealtime>ms dt=<耗时>ms}，和服务端 {@code svc:} 行对齐。
 */
final class GuestServiceClient {

    private static final String TAG = "MacDeskSvc";

    interface Listener {
        void onServiceState(boolean connected, int generation);

        void onError(int id, String message);

        /** 重连重放时发现记录里的 Surface 已失效（TextureView 已销毁），调用方需要重新 setSurface。 */
        void onSurfaceDropped(int id);
    }

    /**
     * 单块屏的监听者（一个窗口一块屏）。{@link Listener} 是全进程一个，这里是按屏 id 分发，
     * 多个窗口各自关心自己的屏，互不干扰。
     */
    interface ScreenListener {
        /** 控制面连上/断开。连上时服务端已按记录重建了这块屏。 */
        void onServiceState(boolean connected, int generation);

        /** 重连重放发现这块屏的 Surface 已失效，需要重新上传。 */
        void onSurfaceDropped(int id);
    }

    private static final class ScreenState {
        final int id;
        /** 当前 VD 几何：resize 会改它，重连重放读的也是它（所以不能 final）。 */
        volatile int w, h, dpi;
        final String pkg, activity;
        Surface surface;
        int displayId = -1;      // 服务端最近一次建屏返回的 displayId
        /** 挂起中（关窗但进程/虚拟屏保留）：控制面重启后**不能**重放，否则会建出一块没有 Surface 的黑屏。 */
        boolean suspended;
        /** 服务端现在真的有这块屏（建屏成功过；控制面断开后置 false）。 */
        boolean serverAlive;

        ScreenState(int id, int w, int h, int dpi, String pkg, String activity) {
            this.id = id;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.pkg = pkg;
            this.activity = activity;
        }
    }

    private static GuestServiceClient instance;

    static synchronized GuestServiceClient get(Context context) {
        if (instance == null) instance = new GuestServiceClient(context.getApplicationContext());
        return instance;
    }

    private final Context appCtx;
    private final Shizuku.UserServiceArgs args;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final Map<Integer, ScreenState> screens = new HashMap<>();
    private final Map<Integer, ScreenListener> screenListeners = new HashMap<>();

    private IGuestService service;
    private IGuestCallback callback;
    private int generation;
    private boolean binding;
    private long bindStartedAt;
    private boolean rebindPending;
    private boolean released;
    private volatile Listener listener;
    /**
     * shell 侧全局热键的落点（{@link Callback#onGlobalHotkey}）。
     *
     * <p>为什么不用 {@link Listener}：它是**单槽**，已被 DesktopView 占用（断连时回收挂起窗口），
     * 宿主热键与该职责无关，另开一个字段避免两边互相覆盖。
     */
    private volatile Runnable hotkeySink;

    /** 注册全局热键回调（与窗口焦点无关，来自服务端的 evdev 旁听）。MainActivity 在 onCreate 里设。 */
    void setHotkeySink(Runnable sink) {
        hotkeySink = sink;
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            IGuestService s = IGuestService.Stub.asInterface(binder);
            final int gen;
            synchronized (lock) {
                service = s;
                binding = false;
                gen = ++generation;
                callback = new Callback(gen);
            }
            Log.i(TAG, "app: UserService 已连接 generation=" + gen + " binder=" + binder);
            try {
                s.registerCallback(callback);
            } catch (Throwable t) {
                Log.w(TAG, "app: registerCallback 失败", t);
            }
            notifyState(true, gen);
            replay(gen);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            final int gen;
            synchronized (lock) {
                service = null;
                callback = null;
                binding = false;
                gen = ++generation;
                for (ScreenState st : screens.values()) {
                    st.serverAlive = false;
                    st.displayId = -1;
                }
            }
            Log.w(TAG, "app: UserService 断开 generation=" + gen + "（进程被 kill / 解绑）");
            notifyState(false, gen);
            scheduleRebind();
        }
    };

    private GuestServiceClient(Context ctx) {
        appCtx = ctx;
        ComponentName component = new ComponentName(ctx, GuestUserService.class);
        args = new Shizuku.UserServiceArgs(component)
                .daemon(false)                 // 客户端全断开后由 Shizuku 回收进程
                .version(1)
                .processNameSuffix("guest")
                .tag("MacDeskGuest");
        Log.i(TAG, "app: 准备绑定 " + component.flattenToShortString() + " uid=" + ctx.getApplicationInfo().uid);
    }

    void setListener(Listener l) {
        listener = l;
    }

    /** 关注单块屏的状态（{@link SurfaceMirror} 用）。屏销毁时必须 {@link #unwatch}。 */
    void watch(int id, ScreenListener l) {
        synchronized (lock) {
            screenListeners.put(id, l);
        }
    }

    void unwatch(int id) {
        synchronized (lock) {
            screenListeners.remove(id);
        }
    }

    int generation() {
        synchronized (lock) {
            return generation;
        }
    }

    boolean isConnected() {
        synchronized (lock) {
            return service != null;
        }
    }

    // ------------------------------------------------------------ 连接

    /** 异步绑定；连上后回调 {@link Listener#onServiceState}。可在主线程调用。 */
    void bind() {
        if (!ShizukuBridge.isReady()) {
            Log.w(TAG, "app: Shizuku 未就绪，暂不能 bind（binder=" + ShizukuBridge.hasBinder()
                    + " perm=" + ShizukuBridge.hasPermission() + "）");
            return;
        }
        synchronized (lock) {
            if (released || service != null) return;
            if (binding) {
                // 上次 bind 没回调（Shizuku 侧卡住/被冻结）就别永远卡在 binding=true
                if (SystemClock.elapsedRealtime() - bindStartedAt < 3000L) return;
                Log.w(TAG, "app: 上次 bind 3s 未回调，重试");
            }
            binding = true;
            bindStartedAt = SystemClock.elapsedRealtime();
        }
        Log.i(TAG, "app: bindUserService t=" + SystemClock.elapsedRealtime());
        try {
            Shizuku.bindUserService(args, connection);
        } catch (Throwable t) {
            synchronized (lock) {
                binding = false;
            }
            Log.w(TAG, "app: bindUserService 失败", t);
        }
    }

    /** 断开后按 0.5s→2s 退避重连，最多 20 次（UserService 被 kill 后自愈）。 */
    private void scheduleRebind() {
        synchronized (lock) {
            if (released || rebindPending) return;
            rebindPending = true;
        }
        Thread t = new Thread(() -> {
            try {
                for (int i = 1; i <= 20; i++) {
                    if (!sleepQuietly(500L * Math.min(i, 4))) return;
                    synchronized (lock) {
                        if (released || service != null) return;
                        if (binding && SystemClock.elapsedRealtime() - bindStartedAt > 3000L) {
                            Log.w(TAG, "app: bind 3s 未回调，重置后重试");
                            binding = false;
                        }
                    }
                    bind();
                }
                Log.w(TAG, "app: 重连 20 次仍未成功");
            } finally {
                synchronized (lock) {
                    rebindPending = false;
                }
            }
        }, "guest-svc-rebind");
        t.setDaemon(true);
        t.start();
    }

    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 断连重连后按记录重建屏。Surface 已失效的屏不再重放（避免旧 Surface 复活），
     * 通过 {@link Listener#onSurfaceDropped} 让调用方重新上传。
     */
    private void replay(int gen) {
        List<ScreenState> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(screens.values());
        }
        if (snapshot.isEmpty()) return;
        Log.i(TAG, "app: 重连重放 " + snapshot.size() + " 块屏 generation=" + gen);
        for (ScreenState st : snapshot) {
            if (st.suspended) {
                // 挂起屏不重放：重放会在没有 Surface 时建出一块黑屏（用户看到的是「挂起的 App 复活成黑窗」）。
                // 它的 displayId 已经置 -1，下次打开窗口时 SurfaceMirror 会重建。
                Log.i(TAG, "app: 挂起屏 id=" + st.id + " 不随控制面重启重放（下次打开窗口时重建）");
                continue;
            }
            Surface s = st.surface;
            if (s != null && !s.isValid()) {
                Log.w(TAG, "app: 屏 " + st.id + " 的 Surface 已失效，丢弃不重放");
                synchronized (lock) {
                    if (screens.get(st.id) == st) st.surface = null;
                }
                notifySurfaceDropped(st.id);
                s = null;
            }
            try {
                int did = service.createDisplay(st.id, st.w, st.h, st.dpi, st.pkg, st.activity, s);
                st.displayId = did;
                st.serverAlive = did >= 0;
                Log.i(TAG, "app: 重放 createDisplay id=" + st.id + " display=" + did
                        + " surface=" + (s != null));
            } catch (Throwable t) {
                Log.w(TAG, "app: 重放失败 id=" + st.id, t);
            }
        }
    }

    // ------------------------------------------------------------ 控制命令

    int createDisplay(int id, int w, int h, int dpi, String pkg, String activity, Surface surface) {
        ScreenState st = new ScreenState(id, w, h, dpi, pkg, activity);
        st.surface = surface;
        synchronized (lock) {
            screens.put(id, st);
        }
        IGuestService s = service();
        if (s == null) {
            Log.w(TAG, "app: createDisplay 时服务未连接 id=" + id);
            return -1;
        }
        long t0 = SystemClock.elapsedRealtime();
        try {
            int did = s.createDisplay(id, w, h, dpi, pkg, activity, surface);
            st.displayId = did;
            st.serverAlive = did >= 0;
            st.suspended = false;
            Log.i(TAG, "app: createDisplay id=" + id + " display=" + did + " surface=" + (surface != null)
                    + " t=" + t0 + "ms return=" + SystemClock.elapsedRealtime()
                    + "ms dt=" + (SystemClock.elapsedRealtime() - t0) + "ms");
            return did;
        } catch (Throwable t) {
            Log.w(TAG, "app: createDisplay 失败 id=" + id, t);
            return -1;
        }
    }

    /**
     * 改屏几何（VirtualDisplay.resize）。**先写记录再发命令**：没连上控制面时只记下来，
     * 重连 {@link #replay} 会用最新 w/h/dpi 建屏；连上了就走服务端的原地 resize（不重建屏）。
     */
    boolean resize(int id, int w, int h, int dpi) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            if (st != null) {
                st.w = w;
                st.h = h;
                st.dpi = dpi;
            }
        }
        IGuestService s = service();
        if (s == null) {
            Log.i(TAG, "app: resize 只记录（控制面未连接）id=" + id + " ->" + w + "x" + h + "@" + dpi);
            return false;
        }
        try {
            boolean ok = s.resize(id, w, h, dpi);
            Log.i(TAG, "app: resize id=" + id + " ->" + w + "x" + h + "@" + dpi + " ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "app: resize 失败 id=" + id, t);
            return false;
        }
    }

    /** 服务端这块屏当前挂在哪个 displayId（-1=还没建/已销毁）。重连重放后用它对齐，避免重复建屏。 */
    int displayIdOf(int id) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            return st == null ? -1 : st.displayId;
        }
    }

    /** 服务端是否真的还有这块屏（控制面断开过就没了，必须重建）。 */
    boolean serverHas(int id) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            return st != null && st.serverAlive && st.displayId >= 0;
        }
    }

    boolean isSuspended(int id) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            return st != null && st.suspended;
        }
    }

    /**
     * 关窗挂起：**不改服务端的虚拟屏、也不解绑输出**（销毁 = 把 task 迁到主屏 = App 跳到手机上；
     * 解绑再装 = SurfaceFlinger 常常不再出新 buffer = 黑窗）。
     * 只在屏记录上标 suspended，让控制面重启时**不重放**这块屏。
     */
    void suspend(int id) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            if (st != null) st.suspended = true;
        }
        Log.i(TAG, "app: suspend id=" + id + "（虚拟屏/输出/Task 全保留）");
    }

    void resume(int id) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            if (st != null) st.suspended = false;
        }
        Log.i(TAG, "app: resume id=" + id);
    }

    void setSurface(int id, Surface surface) {
        long t0 = SystemClock.elapsedRealtime();
        synchronized (lock) {
            ScreenState st = screens.get(id);
            if (st != null) {
                st.surface = surface;
                st.suspended = false;
            }
        }
        IGuestService s = service();
        if (s == null) {
            Log.w(TAG, "app: setSurface 时服务未连接 id=" + id);
            return;
        }
        try {
            s.setSurface(id, surface);
            Log.i(TAG, "app: setSurface id=" + id + " surface=" + (surface != null)
                    + " t=" + t0 + "ms dt=" + (SystemClock.elapsedRealtime() - t0) + "ms");
        } catch (Throwable t) {
            Log.w(TAG, "app: setSurface 失败 id=" + id, t);
        }
    }

    void clearSurface(int id) {
        synchronized (lock) {
            ScreenState st = screens.get(id);
            if (st != null) st.surface = null;
        }
        IGuestService s = service();
        if (s == null) return;
        try {
            s.clearSurface(id);
        } catch (Throwable t) {
            Log.w(TAG, "app: clearSurface 失败 id=" + id, t);
        }
    }

    void destroy(int id) {
        synchronized (lock) {
            screens.remove(id);
        }
        IGuestService s = service();
        if (s == null) return;
        try {
            s.destroy(id);
        } catch (Throwable t) {
            Log.w(TAG, "app: destroy 失败 id=" + id, t);
        }
    }

    void launch(int id, String pkg, String activity, int userId) {
        IGuestService s = service();
        if (s == null) return;
        try {
            s.launch(id, pkg, activity, userId);
        } catch (Throwable t) {
            Log.w(TAG, "app: launch 失败 id=" + id, t);
        }
    }

    boolean injectTouch(int id, int action, float x, float y, long downTime) {
        IGuestService s = service();
        if (s == null) return false;
        try {
            return s.injectTouch(id, action, x, y, downTime);
        } catch (Throwable t) {
            Log.w(TAG, "app: injectTouch 失败", t);
            return false;
        }
    }

    /**
     * 真鼠标注入。action: 0=hover 1=down 2=up 3=move 4=scroll。
     * 与 {@link #injectTouch} 是两条独立通道，由 per-app「输入方式」开关选择。
     */
    boolean injectTouchMulti(int id, int action, int actionIndex,
                             int[] pointerIds, float[] xs, float[] ys, long downTime) {
        IGuestService s = service;
        if (s == null) return false;
        try {
            return s.injectTouchMulti(id, action, actionIndex, pointerIds, xs, ys, downTime);
        } catch (Throwable t) {
            Log.w(TAG, "app: injectTouchMulti 失败", t);
            return false;
        }
    }

    boolean injectMouse(int id, int action, float x, float y,
                        int buttonState, int meta, float vscroll, float hscroll) {
        IGuestService s = service();
        if (s == null) return false;
        try {
            return s.injectMouse(id, action, x, y, buttonState, meta, vscroll, hscroll);
        } catch (Throwable t) {
            Log.w(TAG, "app: injectMouse 失败", t);
            return false;
        }
    }

    boolean injectKey(int id, int action, int keyCode, int meta) {
        IGuestService s = service();
        if (s == null) return false;
        try {
            return s.injectKey(id, action, keyCode, meta);
        } catch (Throwable t) {
            Log.w(TAG, "app: injectKey 失败", t);
            return false;
        }
    }

    /** 鼠标语义（进程级）：scrcpy / mouse / touch。见 InputInjector.mouse()。 */
    boolean setMouseScheme(int id, String scheme) {
        IGuestService s = service();
        if (s == null) return false;
        try {
            s.setMouseScheme(id, scheme);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "app: setMouseScheme 失败", t);
            return false;
        }
    }

    /** 键盘通道：0=注入 1=uhid 真键盘。per-app。 */
    boolean setKeyMode(int id, int mode) {
        IGuestService s = service();
        if (s == null) return false;
        try {
            return s.setKeyMode(id, mode);
        } catch (Throwable t) {
            Log.w(TAG, "app: setKeyMode 失败", t);
            return false;
        }
    }

    /**
     * uhid 真鼠标：相对位移 + HID 按钮位图（left=1 right=2 middle=4 x1=8 x2=16）。
     * 返回 false 表示服务端没有可用的 uhid 鼠标，调用方退回 {@link #injectMouse}。
     */
    boolean injectMouseUhid(int id, int buttons, float dx, float dy,
                            float vscroll, float hscroll) {
        IGuestService s = service();
        if (s == null) return false;
        try {
            return s.injectMouseUhid(id, buttons, dx, dy, vscroll, hscroll);
        } catch (Throwable t) {
            Log.w(TAG, "app: injectMouseUhid 失败", t);
            return false;
        }
    }

    /** uhid 诊断（一行 key=value）；服务未连接时返回 "-"。 */
    String uhidDiag(int id) {
        IGuestService s = service();
        if (s == null) return "-";
        try {
            return s.uhidDiag(id);
        } catch (Throwable t) {
            Log.w(TAG, "app: uhidDiag 失败", t);
            return "-";
        }
    }

    /** 展开通知栏（鼠标第 5 键绑定）。 */
    void notif(int id) {
        IGuestService s = service();
        if (s == null) return;
        try {
            s.notif(id);
        } catch (Throwable t) {
            Log.w(TAG, "app: notif 失败", t);
        }
    }

    /** 释放所有屏并解绑（进程退出/探针结束时调用）。 */
    void release() {
        List<Integer> ids;
        synchronized (lock) {
            released = true;
            ids = new ArrayList<>(screens.keySet());
            screens.clear();
        }
        IGuestService s = service();
        if (s != null) {
            for (int id : ids) {
                try {
                    s.destroy(id);
                } catch (Throwable ignore) {
                }
            }
            try {
                s.unregisterCallback(callback);
            } catch (Throwable ignore) {
            }
        }
        try {
            Shizuku.unbindUserService(args, connection, true);
        } catch (Throwable t) {
            Log.w(TAG, "app: unbindUserService 失败", t);
        }
        synchronized (lock) {
            service = null;
            callback = null;
            generation++;
        }
        Log.i(TAG, "app: 控制面已释放");
    }

    private IGuestService service() {
        synchronized (lock) {
            return service;
        }
    }

    // ------------------------------------------------------------ 回调

    private final class Callback extends IGuestCallback.Stub {
        private final int gen;

        Callback(int gen) {
            this.gen = gen;
        }

        @Override
        public void onDisplayCreated(int id, int displayId) {
            Log.i(TAG, "app: onDisplayCreated id=" + id + " display=" + displayId + " generation=" + gen);
        }

        @Override
        public void onError(int id, String message) {
            Log.w(TAG, "app: onError id=" + id + " " + message);
            Listener l = listener;
            if (l != null) main.post(() -> l.onError(id, message));
        }

        @Override
        public void onGlobalHotkey(String name) {
            // Binder 线程不能直接摸 UI：转到主线程再开选区
            Log.i(TAG, "app: onGlobalHotkey name=" + name + " generation=" + gen);
            Runnable r = hotkeySink;
            if (r != null) main.post(r);
        }
    }

    private void notifyState(boolean connected, int gen) {
        Listener l = listener;
        if (l != null) main.post(() -> l.onServiceState(connected, gen));
        List<ScreenListener> ls;
        synchronized (lock) {
            ls = new ArrayList<>(screenListeners.values());
        }
        for (ScreenListener s : ls) main.post(() -> s.onServiceState(connected, gen));
    }

    private void notifySurfaceDropped(int id) {
        Listener l = listener;
        if (l != null) main.post(() -> l.onSurfaceDropped(id));
        final ScreenListener s;
        synchronized (lock) {
            s = screenListeners.get(id);
        }
        if (s != null) main.post(() -> s.onSurfaceDropped(id));
    }
}