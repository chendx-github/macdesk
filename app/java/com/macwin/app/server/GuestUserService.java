package com.macwin.app.server;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import com.macwin.app.IGuestCallback;
import com.macwin.app.IGuestService;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 跑在 **shell uid** 的 Shizuku UserService（V3 控制面）。
 *
 * 为什么要有它：TRUSTED 虚拟屏需要 ADD_TRUSTED_DISPLAY、把别人的 Activity 启动到副屏需要
 * INTERNAL_SYSTEM_WINDOW，普通 App 拿不到；shell(uid 2000) 有。App 通过
 * {@code Shizuku.bindUserService} 拿到这里的 binder，把 Surface 直接交过来，
 * 虚拟屏输出就不再经过 ImageReader/JPEG/TCP。
 *
 * 与旧 {@link GuestServer}（TCP，回滚分支）的区别：这里**不抓帧**，只做
 * 建屏 / 换 Surface / 启动 / 注入 / 逃逸救援。
 *
 * 日志 tag {@value #TAG}，setSurface 与 createDisplay 的调用/返回时刻都带
 * {@code t=<elapsedRealtime>ms dt=<耗时>ms}，供后续延迟分析。
 */
public final class GuestUserService extends IGuestService.Stub {

    private static final String TAG = "MacDeskSvc";

    /** VIRTUAL_DISPLAY_FLAG_TRUSTED：SDK stub 里被隐藏，值 = 1<<10。 */
    private static final int FLAG_TRUSTED = 1 << 10;

    /**
     * VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1<<11（SDK stub 里隐藏）。
     *
     * <p>不加它的话，这块屏和主屏属于**同一个 organized display group**，同组内 root task 允许被
     * 系统按策略在屏之间"组织/迁移" —— 这就是「App 跑着跑着自己跑到手机主屏上」的一条通道
     * （框架日志：`Don't organize or trigger events for unavailable or untrusted display.`）。
     * 加上之后本屏自成一组，task 不会被组内迁移带走。
     *
     * <p>回滚开关 {@code debug.macdesk.vd_no_own_group=1}（A/B 用）。
     */
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    /**
     * VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT（SDK stub 隐藏，值 = 1<<5）：
     * 让这块屏允许被 App 的 {@code setRequestedOrientation(LANDSCAPE)} 旋转。
     * 不加这个 flag 时实测：请求横屏后 Display.getRotation() 恒为 0、Configuration 恒为 portrait
     * （探针 {@code OrientatationProbeActivity} 的 PROBE_ROT 日志），也就是"托管 App 无法自动横屏"。
     */
    private static final int FLAG_ROTATES_WITH_CONTENT = 128;   // 实测：Android 16 上 = 1<<7
    /**
     * VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1<<14（API 34+）。
     *
     * <p>**这是"注入的触摸隔一次失效"的真凶解药**（2026-11-23 实测，见
     * {@code .wiki/problems/injected-touch-click-loss.md}）。不加它时，往 VD 注入一次触摸会让
     * WindowManager 把输入焦点搬走（`wms.Input focus has changed to ... display=0 / to null display=<VD>`），
     * 于是 App 窗口在 DOWN 之后失去窗口焦点、这次点击被丢掉 —— 表现就是"点一次生效、下一次不生效"。
     * 加上它以后同样的纯注入代码从 4/8 变成 8/8。
     *
     * <p>（历史记录：早先只把它当"抢跨屏键盘焦点"的手段试过，那个问题它确实不解决，于是被撤了 ——
     * 结论对了一半：它解决的是**触摸/点击**，不是键盘焦点。）
     *
     * <p>scrcpy v3 的 {@code NewDisplayCapture.startNew()} 在 API 34+ 也是恒开这个 flag。
     */
    private static final int FLAG_OWN_FOCUS = 16384;

    /**
     * VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1<<6。
     *
     * <p>**uhid 设备能不能用全靠这一位**：DisplayManagerService.getViewportType 只给
     * {@code touch == TOUCH_VIRTUAL} 的显示器生成 DisplayViewport；没有 viewport 时，
     * AOSP {@code InputDevice.cpp::updateEnableState()} 会走 "associated display but no
     * viewport" 分支把设备标成 {@code Enabled:false}，InputReader 连 fd 都不读 ——
     * 表现就是「uhid 设备建起来了、getevent 看得到、App 收不到」。见 Uhid 类头注释。
     *
     * <p>回滚开关 {@code debug.macdesk.vd_no_supports_touch=1}：不加这一位，用于 A/B 复查
     * {@code injected-touch-click-loss}。
     */
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;

    /**
     * 额外 VD flags（A/B 实验用，读 {@code debug.macdesk.vd_extra_flags}，默认 0 = 旧行为）。
     *
     * <p>对照 scrcpy v3 `NewDisplayCapture.startNew()`：我们一直没给这块屏开
     * {@code SUPPORTS_TOUCH(64)} —— `dumpsys display` 里 MacDeskGuest 的 {@code touch} 字段一直是
     * **NONE**，而 scrcpy 建的屏是 FINGER。触摸注入在这个 ROM 上时而失效（见
     * `.wiki/problems/injected-touch-click-loss.md`）是否跟这个有关，用这个开关直接验。
     */
    private static int extraVdFlags() {
        return propInt("debug.macdesk.vd_extra_flags", 0);
    }

    /** 读系统属性 int（调试开关统一走这里）。 */
    private static int propInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            return (Integer) get.invoke(null, key, def);
        } catch (Throwable t) {
            return def;
        }
    }
    /** ticket 01 实测 120Hz 请求在 API 34 生效；实际取物理刷新率的约数。 */
    /** VD 刷新率。可由 App 广播 --ez vd_hz 60|120 切换（用于 A/B，见 .wiki 延迟记录）。 */
    private static volatile float REQUESTED_REFRESH_HZ = 120f;

    static void setRequestedRefreshHz(float hz) {
        if (hz >= 30f && hz <= 240f) REQUESTED_REFRESH_HZ = hz;
    }

    /** 从系统属性读 VD 刷新率（调试用：adb shell setprop debug.macdesk.vd_hz 60）。 */
    private static float vdRefreshHz() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = (String) get.invoke(null, "debug.macdesk.vd_hz", "");
            if (!v.isEmpty()) {
                float f = Float.parseFloat(v.trim());
                if (f >= 30f && f <= 240f) return f;
            }
        } catch (Throwable ignore) {
        }
        return REQUESTED_REFRESH_HZ;
    }
    /** Shizuku 销毁 UserService 时发的事务码（ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy）。 */
    private static final int SHIZUKU_TRANSACTION_DESTROY = 16777115;
    /**
     * 逃逸救援节奏：前 {@link #RESCUE_FAST_ROUNDS} 轮 2s 一查（覆盖启动期 App 的连环内部跳转），
     * 之后退到 {@link #RESCUE_SLOW_SEC} 秒一查、**永不停**（屏还在就一直看）。
     *
     * <p>老代码是"最多 40 轮（≈80s）就彻底停"，于是用户用了几分钟再点某个页面跳出去时，
     * 巡检早就结束了 —— 表现就是"时不时就跳出去一次，没人管"。
     * 慢速阶段一次 dumpsys 的开销可以忽略（10s 一次）。
     */
    private static final int RESCUE_FAST_ROUNDS = 40;
    private static final long RESCUE_FAST_SEC = 2L;
    private static final long RESCUE_SLOW_SEC = 10L;

    /**
     * 把本进程的 {@code ActivityThread.mBoundApplication.appInfo.packageName} 改成
     * {@code com.android.shell}（scrcpy `Workarounds.fillAppInfo()` 的温和版）。
     *
     * <p>为什么：我们的 UserService 是 uid 2000 但包名是 com.macwin.app，
     * "uid ↔ 包名"对不上，某些服务（以及 HyperOS 的输入归因）会区别对待。
     * 只改 packageName、保留 appInfo 其余字段（uid/sourceDir/dataDir…），
     * 避免像 scrcpy 那样整块替换 AppBindData 带来的副作用（它是裸 app_process，没被 AMS 绑过）。
     *
     * <p>开关 {@code debug.macdesk.shell_pkg=0} 可关闭，用于 A/B。
     */
    private static void applyShellPackageName() {
        boolean on = true;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            on = ((Integer) get.invoke(null, "debug.macdesk.shell_pkg", 1)) == 1;
        } catch (Throwable ignore) {
        }
        if (!on) {
            Log.i(TAG, "svc: 包名伪装已关闭（debug.macdesk.shell_pkg=0）");
            return;
        }
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method current = atClass.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object at = current.invoke(null);
            if (at == null) {
                Log.w(TAG, "svc: 包名伪装失败：ActivityThread 为空");
                return;
            }
            java.lang.reflect.Field bindField = atClass.getDeclaredField("mBoundApplication");
            bindField.setAccessible(true);
            Object bindData = bindField.get(at);
            if (bindData == null) {
                // Shizuku UserService 进程是裸 app_process：没有 AMS 绑定的 AppBindData。
                // 这时照 scrcpy 的做法造一个合成 AppBindData 挂上去（它就是这么干的）。
                Class<?> bindClass = Class.forName("android.app.ActivityThread$AppBindData");
                java.lang.reflect.Constructor<?> ctor = bindClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object synthetic = ctor.newInstance();
                android.content.pm.ApplicationInfo ai = new android.content.pm.ApplicationInfo();
                ai.packageName = "com.android.shell";
                ai.uid = Process.myUid();
                java.lang.reflect.Field appInfoField0 = bindClass.getDeclaredField("appInfo");
                appInfoField0.setAccessible(true);
                appInfoField0.set(synthetic, ai);
                bindField.set(at, synthetic);
                bindData = synthetic;
                Log.i(TAG, "svc: 包名伪装（合成 AppBindData）uid=" + Process.myUid()
                        + " pkg=com.android.shell");
            }
            java.lang.reflect.Field appInfoField = bindData.getClass().getDeclaredField("appInfo");
            appInfoField.setAccessible(true);
            Object appInfo = appInfoField.get(bindData);
            if (appInfo == null) {
                Log.w(TAG, "svc: 包名伪装失败：appInfo 为空");
                return;
            }
            java.lang.reflect.Field pkgField = android.content.pm.ApplicationInfo.class
                    .getField("packageName");
            Object before = pkgField.get(appInfo);
            pkgField.set(appInfo, "com.android.shell");
            Log.i(TAG, "svc: 包名伪装 " + before + " -> com.android.shell（uid="
                    + Process.myUid() + "）");
        } catch (Throwable t) {
            Log.w(TAG, "svc: 包名伪装失败", t);
        }
    }

    /** shell(uid 2000) 的 Context。Uhid 以静态方法引用（要拿 InputManager 绑屏），所以是 static。 */
    static volatile Context shellCtx;
    private final DisplayManager dm;
    private final Map<Integer, GuestScreen> screens = new HashMap<>();
    /**
     * resize 串行锁：多窗口同时拖动时，Binder 线程池会并发进来；DisplayManager 对多块屏
     * 同时改尺寸会互相插队重排，串行一下更稳（resize 本身很快，不会堵住输入注入）。
     */
    private final Object resizeLock = new Object();
    private final RemoteCallbackList<IGuestCallback> callbacks = new RemoteCallbackList<>();
    /** 所有 shell 命令串行执行：多个 input/am 进程并发会互相打断触摸序列。 */
    private final ExecutorService shellExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "macdesk-svc-sh");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService rescueExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "macdesk-svc-rescue");
        t.setDaemon(true);
        return t;
    });

    public GuestUserService() {
        // 第一件事：把本进程的 appInfo.packageName 伪装成 com.android.shell。
        // scrcpy 的 Workarounds.fillAppInfo() 干的就是这个（它甚至整块替换 AppBindData）；
        // 我们是被 AMS 绑过的真进程，所以只改 packageName、保留 uid/sourceDir，风险小得多。
        // 目的：让 createVirtualDisplay / injectInputEvent 这些"包名↔uid"校验和服务端归因
        // 都看到 shell 自己的包名（uid 本来就是 2000）。开关 debug.macdesk.shell_pkg（默认 1）。
        applyShellPackageName();
        Context sys = systemContext();
        if (sys == null) throw new IllegalStateException("拿不到 system context");
        // createVirtualDisplay 校验「调用方包名 ↔ uid」：system context 包名是 android，
        // 而我们 uid 是 shell(2000)，必须换成 com.android.shell 的 context。
        Context ctx = sys;
        try {
            ctx = sys.createPackageContext("com.android.shell",
                    Context.CONTEXT_IGNORE_SECURITY | Context.CONTEXT_INCLUDE_CODE);
        } catch (Throwable t) {
            Log.w(TAG, "svc: shell context 拿不到，继续用 system context", t);
        }
        shellCtx = ctx;
        dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Log.i(TAG, "svc: GuestUserService 启动 uid=" + Process.myUid()
                + " pid=" + Process.myPid() + " ctx=" + ctx.getPackageName());
        dumpVirtualDisplayFlags();
    }

    /**
     * 把 {@code VIRTUAL_DISPLAY_FLAG_*} 的**真实值**反射出来（很多是 @hide，SDK 里查不到）。
     * 踩过的坑：靠记忆写 1<<5 当 ROTATES_WITH_CONTENT，结果撞上另一个 flag，建屏直接报
     * {@code Public display must not be marked as SHOW_WHEN_LOCKED_INSECURE}。
     * shell 身份（app_process）不受隐藏 API 限制，所以这里能拿到。
     */
    private static void dumpVirtualDisplayFlags() {
        try {
            Class<?> c = Class.forName("android.hardware.display.DisplayManager");
            java.lang.reflect.Field[] fs = c.getDeclaredFields();
            StringBuilder sb = new StringBuilder();
            for (java.lang.reflect.Field f : fs) {
                String n = f.getName();
                if (!n.startsWith("VIRTUAL_DISPLAY_FLAG_")) continue;
                try {
                    f.setAccessible(true);
                    sb.append(n.replace("VIRTUAL_DISPLAY_FLAG_", "")).append('=')
                            .append(f.getInt(null)).append(' ');
                } catch (Throwable ignore) {
                }
            }
            Log.i(TAG, "svc: VD_FLAGS " + sb);
        } catch (Throwable t) {
            Log.w(TAG, "svc: 反射 VD flags 失败", t);
        }
    }

    // ------------------------------------------------------------ 控制面

    @Override
    public int createDisplay(int id, int w, int h, int dpi, String pkg, String activity,
                             Surface surface) {
        long t0 = SystemClock.elapsedRealtime();
        try {
            GuestScreen dead = remove(id);
            if (dead != null) dead.release();

            GuestScreen sc = new GuestScreen(id, w, h, dpi, pkg, activity);
            synchronized (screens) {
                screens.put(id, sc);
            }
            sc.create(surface);
            long dt = SystemClock.elapsedRealtime() - t0;
            Log.i(TAG, "svc: createDisplay id=" + id + " display=" + sc.displayId
                    + " " + w + "x" + h + "@" + dpi + " surface=" + valid(surface)
                    + " t=" + t0 + "ms return=" + SystemClock.elapsedRealtime() + "ms dt=" + dt + "ms");
            notifyCreated(id, sc.displayId);
            // ★ 这里**不再**自动拉起：建屏时还不知道 user，自动 launch 会把「应用分身」拉起成
            //   主用户那一份（实测：点微信分身 → 主屏弹出微信登录页）。启动一律由 App 侧
            //   launch(id, pkg, activity, userId) 显式下发，userId 才带得对。
            return sc.displayId;
        } catch (Throwable t) {
            Log.e(TAG, "svc: createDisplay 失败 id=" + id, t);
            notifyError(id, "createDisplay: " + t);
            return -1;
        }
    }

    @Override
    public void setSurface(int id, Surface surface) {
        long t0 = SystemClock.elapsedRealtime();
        GuestScreen sc = get(id);
        if (sc == null) {
            Log.w(TAG, "svc: setSurface 找不到屏 id=" + id);
            return;
        }
        try {
            sc.setSurface(surface);
            Log.i(TAG, "svc: setSurface id=" + id + " display=" + sc.displayId
                    + " valid=" + valid(surface) + " seq=" + sc.surfaceSeq
                    + " t=" + t0 + "ms dt=" + (SystemClock.elapsedRealtime() - t0) + "ms");
        } catch (Throwable t) {
            Log.e(TAG, "svc: setSurface 失败 id=" + id, t);
        }
    }

    @Override
    public void clearSurface(int id) {
        long t0 = SystemClock.elapsedRealtime();
        GuestScreen sc = get(id);
        if (sc == null) return;
        try {
            sc.clearSurface();
            Log.i(TAG, "svc: clearSurface id=" + id + " display=" + sc.displayId
                    + " ⇒ 挂起（VD/Task 保留，救援巡检已停）"
                    + " t=" + t0 + "ms dt=" + (SystemClock.elapsedRealtime() - t0) + "ms");
        } catch (Throwable t) {
            Log.e(TAG, "svc: clearSurface 失败 id=" + id, t);
        }
    }

    @Override
    public void destroy(int id) {
        GuestScreen sc = remove(id);
        if (sc != null) {
            sc.release();
            Log.i(TAG, "svc: destroy id=" + id);
        }
    }

    /**
     * 原地改尺寸/密度。这里是**唯一**允许的几何变更入口：只走 {@code vd.resize}，
     * 绝不 release+create —— PUBLIC 屏 release 会把里面的 task 迁到主屏（realme 实测必现），
     * 用户看到的就是“拖一下窗口，App 全屏跳到手机上”。
     */
    @Override
    public boolean resize(int id, int w, int h, int dpi) {
        GuestScreen sc = get(id);
        if (sc == null) {
            Log.w(TAG, "svc: resize 找不到屏 id=" + id);
            return false;
        }
        synchronized (resizeLock) {
            return sc.resize(w, h, dpi);
        }
    }

    @Override
    public void launch(final int id, final String pkg, final String activity, final int userId) {
        final GuestScreen sc = get(id);
        if (sc == null) {
            Log.w(TAG, "svc: launch 找不到屏 id=" + id);
            return;
        }
        sc.pkg = pkg;
        sc.activity = activity;
        sc.userId = userId;
        final int displayId = sc.liveDisplayId();
        // --user 让应用分身（独立用户里的同名包）也能启动到这块屏
        runShell("am start -W --display " + displayId + " --user " + userId
                + " -f 0x18000000 -n " + pkg + "/" + activity, out -> {
            boolean ok = out.contains("Status: ok");
            sc.launched = ok;
            Log.i(TAG, "svc: launch id=" + id + " display=" + displayId + " user=" + userId + " "
                    + pkg + "/" + activity + " ok=" + ok + " out=" + trim(out));
            if (!ok) notifyError(id, "launch 失败: " + trim(out));
        });
        sc.scheduleRescue();
    }

    @Override
    public boolean injectTouch(int id, int action, float x, float y, long downTime) {
        GuestScreen sc = get(id);
        if (sc == null) return false;
        return InputInjector.touch(sc.liveDisplayId(), action, x, y, downTime);
    }

    @Override
    public boolean injectTouchMulti(int id, int action, int actionIndex,
                                    int[] pointerIds, float[] xs, float[] ys, long downTime) {
        GuestScreen sc = get(id);
        if (sc == null) return false;
        return InputInjector.touchMulti(sc.liveDisplayId(), action, actionIndex,
                pointerIds, xs, ys, downTime);
    }

    @Override
    public boolean injectMouse(int id, int action, float x, float y,
                               int buttonState, int meta, float vscroll, float hscroll) {
        GuestScreen sc = get(id);
        if (sc == null) return false;
        return InputInjector.mouse(sc.liveDisplayId(), sc.pkg, action, x, y,
                buttonState, meta, vscroll, hscroll);
    }

    @Override
    public boolean injectKey(int id, int action, int keyCode, int meta) {
        GuestScreen sc = get(id);
        if (sc == null) return false;
        int displayId = sc.liveDisplayId();
        // 先试 uhid 真键盘：系统会把按键当成「外接键盘」，输入法不再弹全屏软键盘，
        // Shift/组合键行为与真实键盘一致。没建成就退回注入（不许丢键）。
        // repeat 一律传 0：aidl 签名不带 repeat，uhid 路径也不需要（重复由 Android 侧生成）。
        boolean uhid = Uhid.key(displayId, keyCode, action, 0);
        // 验收用：按键最终走 uhid 还是注入、进的是哪块屏（多 App 同时输入时对账靠这行）
        Log.i(TAG, "svc: key id=" + id + " display=" + displayId + " code=" + keyCode
                + " act=" + action + " uhid=" + (uhid ? 1 : 0));
        if (uhid) return true;
        return InputInjector.key(displayId, keyCode, meta, action);
    }

    /** 键盘通道：mode 0=注入（SOURCE_KEYBOARD）1=uhid 真键盘。未调用过 = uhid 可用就用。 */
    @Override
    public void setMouseScheme(int id, String scheme) {
        GuestScreen sc = get(id);
        if (sc == null || sc.displayId <= 0) {
            Log.w(TAG, "svc: setMouseScheme 没有这块屏 id=" + id);
            return;
        }
        InputInjector.setScheme(sc.displayId, scheme);
        Log.i(TAG, "svc: 鼠标语义 id=" + id + " display=" + sc.displayId + " -> " + scheme);
    }

    @Override
    public boolean setKeyMode(int id, int mode) {
        GuestScreen sc = get(id);
        if (sc == null) return false;
        int displayId = sc.liveDisplayId();
        // Uhid.setInjectOnly(on=true) 表示「就算建了 uhid 也不许用」，所以 mode=0(注入) 时置位。
        Uhid.setInjectOnly(displayId, mode == 0);
        // 切换键盘通道 = 又走了一遍 uhid 相关路径：顺手再登记一次绑屏（幂等），
        // 解决"刚进 App 时 uhid 鼠标没绑上"的时序问题。
        Uhid.reassociate(displayId);
        Log.i(TAG, "svc: setKeyMode id=" + id + " display=" + displayId + " mode=" + mode
                + " uhid=" + (Uhid.keyboardAvailable(displayId) ? 1 : 0));
        return true;
    }

    /**
     * uhid 真鼠标：相对位移 + HID 按钮位图（left=1 right=2 middle=4 x1=8 x2=16）。
     *
     * <p>宿主可能在「只按了键、没动」时发 dx=dy=0，所以按钮状态变化也要发一次报告，
     * 否则内核那边的按钮状态会停在旧值。
     *
     * @return false = 这块屏没有 uhid 鼠标（调用方退回 injectMouse）
     */
    @Override
    public boolean injectMouseUhid(int id, int buttons, float dx, float dy,
                                   float vscroll, float hscroll) {
        GuestScreen sc = get(id);
        if (sc == null) return false;
        int displayId = sc.liveDisplayId();
        if (!Uhid.mouseAvailable(displayId)) return false;
        boolean moved = dx != 0f || dy != 0f || (buttons & 0x1F) != sc.uhidButtons;
        boolean ok = false;
        if (moved) {
            ok = Uhid.mouseMotion(displayId, buttons, dx, dy);
            sc.uhidButtons = buttons & 0x1F;
        }
        if (vscroll != 0f || hscroll != 0f) {
            ok |= Uhid.mouseScroll(displayId, vscroll, hscroll);
        }
        if (moved || vscroll != 0f || hscroll != 0f) {
            Log.i(TAG, "svc: uhid 相对 id=" + id + " display=" + displayId
                    + " dx=" + dx + " dy=" + dy + " btn=" + (buttons & 0x1F)
                    + " vs=" + vscroll + " hs=" + hscroll + " ok=" + (ok ? 1 : 0));
        }
        return ok;
    }

    /** uhid 诊断：一行 key=value，供宿主日志/探针 grep。 */
    @Override
    public String uhidDiag(int id) {
        GuestScreen sc = get(id);
        int displayId = sc == null ? -1 : sc.liveDisplayId();
        String line = Uhid.diag(displayId);
        Log.i(TAG, "svc: uhidDiag id=" + id + " display=" + displayId + " " + line);
        return line;
    }

    /**
     * 展开通知栏（鼠标第 5 键绑定用，等价 Qt 的 NOTIF）。
     *
     * <p>走 shell 命令而不是注入按键：HyperOS 上 KEYCODE_NOTIFICATION 不一定被响应，
     * 而 statusbar 命令是确定性的。命令失败再试一次 {@code service call statusbar 1}。
     */
    @Override
    public void notif(int id) {
        GuestScreen sc = get(id);
        final int displayId = sc == null ? -1 : sc.liveDisplayId();
        runShell("cmd statusbar expand-notifications", out -> {
            boolean ok = out != null && out.trim().isEmpty();
            String detail = trim(out);
            if (!ok) {
                String out2 = exec("service call statusbar 1");
                ok = out2 != null && out2.contains("Result: Parcel");
                detail = detail + " | fallback=" + trim(out2);
            }
            Log.i(TAG, "svc: notif display=" + displayId + " ok=" + ok + " out=" + detail);
        });
        Log.i(TAG, "svc: notif 请求 id=" + id + " display=" + displayId);
    }

    @Override
    public void registerCallback(IGuestCallback callback) {
        if (callback == null) return;
        callbacks.register(callback);
        Log.i(TAG, "svc: 回调已注册 " + callback.asBinder());
        // 有宿主可收了才起全局热键旁听：guest 屏抢走键盘焦点时宿主的 dispatchKeyEvent
        // 一次都收不到（见 s1-diagnosis.md），只有内核层旁听是焦点无关的。start 幂等。
        HotkeyWatcher.start(this::fireHotkey);
    }

    @Override
    public void unregisterCallback(IGuestCallback callback) {
        if (callback == null) return;
        callbacks.unregister(callback);
        // 宿主全部解绑后停掉旁听，别白占 evdev 的 fd/线程
        if (callbacks.getRegisteredCallbackCount() == 0) HotkeyWatcher.stop();
    }

    /**
     * 把热键广播给所有已注册的宿主回调。
     * {@link RemoteCallbackList} 必须在 begin/finishBroadcast 之间取 item（不能在循环外用 getBroadcastItem）。
     */
    private void fireHotkey(String name) {
        int n = callbacks.beginBroadcast();
        try {
            for (int i = 0; i < n; i++) {
                try {
                    callbacks.getBroadcastItem(i).onGlobalHotkey(name);
                } catch (Throwable t) {
                    Log.w(TAG, "svc: 热键回调失败 i=" + i + " " + t);
                }
            }
        } finally {
            callbacks.finishBroadcast();
        }
        Log.i(TAG, "svc: 热键命中 name=" + name + " clients=" + n);
    }

    // ------------------------------------------------------------ Shizuku 生命周期

    /**
     * Shizuku 解绑/销毁时发 {@link #SHIZUKU_TRANSACTION_DESTROY}（不在我们 AIDL 里，
     * 生成代码会当未知事务返回 false），这里显式处理：清屏后退出进程。
     */
    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code == SHIZUKU_TRANSACTION_DESTROY) {
            Log.i(TAG, "svc: 收到 Shizuku destroy 事务，退出");
            new Thread(() -> {
                for (GuestScreen sc : all()) sc.release();
                System.exit(0);
            }, "macdesk-svc-exit").start();
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    // ------------------------------------------------------------ 内部

    private GuestScreen get(int id) {
        synchronized (screens) {
            return screens.get(id);
        }
    }

    /** 当前所有屏的快照（线程安全；救援轮询在后台线程读）。 */
    private java.util.List<GuestScreen> screens() {
        synchronized (screens) {
            return new java.util.ArrayList<>(screens.values());
        }
    }

    private GuestScreen remove(int id) {
        synchronized (screens) {
            return screens.remove(id);
        }
    }

    private GuestScreen[] all() {
        synchronized (screens) {
            return screens.values().toArray(new GuestScreen[0]);
        }
    }

    private void notifyCreated(int id, int displayId) {
        int n = callbacks.beginBroadcast();
        for (int i = 0; i < n; i++) {
            try {
                callbacks.getBroadcastItem(i).onDisplayCreated(id, displayId);
            } catch (Throwable ignore) {
            }
        }
        callbacks.finishBroadcast();
    }

    private void notifyError(int id, String message) {
        int n = callbacks.beginBroadcast();
        for (int i = 0; i < n; i++) {
            try {
                callbacks.getBroadcastItem(i).onError(id, message);
            } catch (Throwable ignore) {
            }
        }
        callbacks.finishBroadcast();
    }

    private static String valid(Surface s) {
        try {
            return s == null ? "null" : (s.isValid() ? "valid" : "invalid");
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String trim(String s) {
        if (s == null) return "";
        String t = s.trim().replace('\n', ' ');
        return t.length() > 240 ? t.substring(0, 240) + "…" : t;
    }

    private interface ResultHandler {
        void onResult(String out);
    }

    /** shell 命令统一在这个线程上跑（不阻塞 binder 线程）。 */
    private void runShell(final String cmd, final ResultHandler h) {
        shellExec.execute(() -> {
            String out = exec(cmd);
            if (h != null) h.onResult(out);
        });
    }

    private static synchronized String exec(String cmd) {
        try {
            java.lang.Process p = Runtime.getRuntime().exec(
                    new String[]{"/system/bin/sh", "-c", cmd + " 2>&1"});
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            int rc = p.waitFor();
            if (rc != 0) Log.w(TAG, "svc: sh rc=" + rc + " " + cmd);
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "svc: sh 失败 " + cmd, t);
            return "";
        }
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method systemMain = at.getDeclaredMethod("systemMain");
            Object thread = systemMain.invoke(null);
            Method getSystemContext = at.getDeclaredMethod("getSystemContext");
            return (Context) getSystemContext.invoke(thread);
        } catch (Throwable t) {
            Log.e(TAG, "svc: systemContext 失败", t);
            return null;
        }
    }

    // ------------------------------------------------------------ 一块屏

    private final class GuestScreen {
        final int id;
        /** 当前 VD 尺寸/密度：窗口跟着拖动变化，所以不能再是 final。 */
        volatile int w, h, dpi;
        String pkg;
        String activity;

        VirtualDisplay vd;
        int displayId = -1;
        /** 服务端持有的 Surface 引用：setSurface 之后必须留到 clearSurface/destroy。 */
        Surface surface;
        int surfaceSeq;
        boolean launched;
        ScheduledFuture<?> rescueTask;
        int rescueRounds;
        /** 本屏当前拥有的 task id（多窗口时用来精确认领，避免抢同一个 task）。 */
        int ownedTask = -1;
        /** 该窗口的 App 在哪个 Android 用户（应用分身非 0）。 */
        int userId = 0;
        /** uhid 真键盘/鼠标是否建成（建不成就是 0，走注入）。 */
        boolean uhidOk, uhidMouseOk;
        /** uhid 鼠标上一次的 HID 按钮位图：只在按钮状态变化时补发报告（宿主可能只发按钮不发位移）。 */
        int uhidButtons;

        GuestScreen(int id, int w, int h, int dpi, String pkg, String activity) {
            this.id = id;
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.pkg = pkg;
            this.activity = activity;
        }

        void create(Surface initial) throws Exception {
            int extra = extraVdFlags();
            // OWN_FOCUS：让这块屏自己持有输入焦点。不加的话每次注入触摸都会引发跨屏焦点搬迁，
            // 托管 App 的点击会"隔一次失效"（实测 4/8 → 加上后 8/8，见类里 FLAG_OWN_FOCUS 注释）。
            int base = FLAG_TRUSTED
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | FLAG_ROTATES_WITH_CONTENT;
            // 自成 display group：堵住"task 被同组迁移到主屏"这条逃逸通道（见常量注释）
            boolean ownGroup = propInt("debug.macdesk.vd_no_own_group", 0) != 1;
            if (ownGroup) base |= FLAG_OWN_DISPLAY_GROUP;
            // SUPPORTS_TOUCH：uhid 真键盘/鼠标的前置条件（没有 viewport 设备会被标 Enabled:false）。
            // 回滚：debug.macdesk.vd_no_supports_touch=1 时不加，保持改前行为。
            boolean supportsTouch = propInt("debug.macdesk.vd_no_supports_touch", 0) != 1;
            if (supportsTouch) base |= FLAG_SUPPORTS_TOUCH;
            // 开关：debug.macdesk.vd_no_own_focus=1 可关掉 OWN_FOCUS，用来做 A/B（验证它是不是真凶）。
            boolean ownFocus = android.os.Build.VERSION.SDK_INT >= 34
                    && propInt("debug.macdesk.vd_no_own_focus", 0) != 1;
            if (ownFocus) base |= FLAG_OWN_FOCUS;
            // DESTROY_CONTENT_ON_REMOVAL(256)：屏被销毁时把里面的 task 一起结束，
            // 而不是让系统把它迁移到主屏（我们最怕的"关窗后 App 跑到手机上"）。
            // 默认关（现有流程是"release 前先 force-stop"），A/B 用 debug.macdesk.vd_destroy_on_removal=1。
            if (propInt("debug.macdesk.vd_destroy_on_removal", 0) == 1) {
                base |= 256;
            }
            int flags = base | extra;
            VirtualDisplayConfig cfg = new VirtualDisplayConfig.Builder("MacDeskGuest" + id, w, h, dpi)
                    .setFlags(flags)
                    .setRequestedRefreshRate(vdRefreshHz())
                    .setSurface(initial)
                    .build();
            vd = dm.createVirtualDisplay(cfg);
            if (vd == null) throw new IllegalStateException("createVirtualDisplay 返回 null");
            surface = initial;
            surfaceSeq++;
            Display d = vd.getDisplay();
            displayId = d == null ? -1 : d.getDisplayId();
            Log.i(TAG, "svc: 建屏 id=" + id + " display=" + displayId + " " + w + "x" + h
                    + "@" + dpi + " refresh=" + (d == null ? 0 : d.getRefreshRate())
                    + " flags=0x" + Integer.toHexString(flags) + " extra=0x" + Integer.toHexString(extra)
                    + " supports_touch=" + (supportsTouch ? 1 : 0)
                    + " own_group=" + (ownGroup ? 1 : 0));
            applyImePolicy(displayId);
            createUhid();
        }

        /**
         * 给这块屏建 uhid 真键盘 + 真鼠标（两者共用一个 phys 端口、一套绑定）。
         *
         * <p>失败不抛：{@link Uhid} 里面的每种失败都打日志，调用方的注入通道照旧可用
         * （{@link #injectKey} 先试 uhid、失败退回 InputInjector）。
         */
        private void createUhid() {
            String uid = displayUniqueId();
            uhidOk = Uhid.createKeyboard(displayId, uid, "macdesk kb" + id);
            uhidMouseOk = Uhid.createMouse(displayId, uid, "macdesk mouse" + id);
            // ★ uhid 设备是"先建设备、后登记绑屏"，而 InputReader 是按**设备出现时**的端口表
            //   决定它归哪块屏的。所以第一个（有时是唯一的）设备可能没被绑上 → 表现就是
            //   "刚进 App 时 uhid 鼠标左键没反应，切换一次键盘通道（等于又建设备/又登记一次）才好"。
            //   补救：两个设备都建完后**再登记一次绑屏**，让 InputReader 重新按端口匹配现有设备。
            if (uhidOk || uhidMouseOk) {
                boolean again = Uhid.reassociate(displayId);
                Log.i(TAG, "svc: uhid 绑屏二次确认 id=" + id + " display=" + displayId
                        + " ok=" + (again ? 1 : 0));
            }
            Log.i(TAG, "svc: uhid 就绪 id=" + id + " display=" + displayId
                    + " kb=" + (uhidOk ? 1 : 0) + " mouse=" + (uhidMouseOk ? 1 : 0)
                    + " diag=" + Uhid.diag(displayId));
        }

        /** Display#getUniqueId() 是隐藏 API，反射取；拿不到返回 null（uhid 会因此不启用）。 */
        private String displayUniqueId() {
            try {
                Display d = vd == null ? null : vd.getDisplay();
                if (d == null) return null;
                return (String) d.getClass().getMethod("getUniqueId").invoke(d);
            } catch (Throwable t) {
                Log.w(TAG, "svc: getUniqueId 失败 display=" + displayId
                        + " : " + t.getClass().getSimpleName());
                return null;
            }
        }

        /**
         * 把这块屏的输入法策略设成 **LOCAL(0)**：guest 里点输入框时，输入法画在**guest 那块屏里**
         * （也就是我们窗口内部），而不是弹到主屏上盖住整个自绘桌面。
         *
         * <p>默认（UNSPECIFIED）时系统把 IME 放在默认屏 —— 这就是"guest 一点输入框，宿主桌面被
         * 输入法顶掉"的原因。scrcpy 用 {@code IWindowManager.setDisplayImePolicy(displayId, policy)}
         * 解决（API 31+；更早是 {@code setShouldShowIme(displayId, true)}）。
         *
         * <p>开关 {@code debug.macdesk.ime_local}（默认 1 = 用 LOCAL；0 = 不动，退回旧行为）。
         */
        private void applyImePolicy(int vdId) {
            if (vdId < 0) return;
            if (propInt("debug.macdesk.ime_local", 1) != 1) {
                Log.i(TAG, "svc: IME 策略不动（debug.macdesk.ime_local=0）display=" + vdId);
                return;
            }
            try {
                Class<?> smClass = Class.forName("android.os.ServiceManager");
                java.lang.reflect.Method getService =
                        smClass.getDeclaredMethod("getService", String.class);
                getService.setAccessible(true);
                Object binder = getService.invoke(null, "window");
                if (binder == null) {
                    Log.w(TAG, "svc: IME 策略失败：拿不到 window 服务");
                    return;
                }
                Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
                java.lang.reflect.Method asInterface =
                        stub.getDeclaredMethod("asInterface", android.os.IBinder.class);
                asInterface.setAccessible(true);
                Object wm = asInterface.invoke(null, binder);
                java.lang.reflect.Method setPolicy = wm.getClass()
                        .getMethod("setDisplayImePolicy", int.class, int.class);
                setPolicy.setAccessible(true);
                // DisplayImePolicy.LOCAL = 0（IME 跟随该屏）; FALLBACK = 1（落到默认屏）
                setPolicy.invoke(wm, vdId, 0);
                Log.i(TAG, "svc: IME 策略 display=" + vdId + " -> LOCAL(0)");
            } catch (Throwable t) {
                Log.w(TAG, "svc: IME 策略失败 display=" + vdId, t);
            }
        }

        /** 原地 resize（不销毁屏、不动 task、displayId 不变）。失败返回 false，调用方保持旧几何。 */
        boolean resize(int w, int h, int dpi) {
            if (w == this.w && h == this.h && dpi == this.dpi) return true;
            if (vd == null) {
                Log.w(TAG, "svc: resize 但 VD 已释放 id=" + id);
                return false;
            }
            try {
                // 只这一行：VirtualDisplay.resize 会重建内部 buffer 尺寸/密度，task 原地重排。
                // 注意**不要**在这里 setSurface(null) 或 release+create：前者实测会让 SF 不再出帧（黑窗），
                // 后者会把 task 迁到主屏。
                vd.resize(w, h, dpi);
            } catch (Throwable t) {
                Log.w(TAG, "svc: resize 失败 id=" + id + " ->" + w + "x" + h + "@" + dpi, t);
                return false;
            }
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            Log.i(TAG, "svc: resize id=" + id + "->" + w + "x" + h + "@" + dpi
                    + " display=" + liveDisplayId());
            return true;
        }

        /** 实时 displayId：系统重排后缓存值会过期，注入就丢到虚空。 */
        int liveDisplayId() {
            try {
                if (vd != null) {
                    Display d = vd.getDisplay();
                    int now = d == null ? -1 : d.getDisplayId();
                    if (now >= 0 && now != displayId) {
                        Log.i(TAG, "svc: 屏 " + id + " displayId " + displayId + " -> " + now);
                        displayId = now;
                    }
                }
            } catch (Throwable ignore) {
            }
            return displayId;
        }

        void setSurface(Surface s) {
            Surface old = surface;
            if (vd != null) vd.setSurface(s);
            surface = s;
            surfaceSeq++;
            // 同一块 Surface 重复 set 时不释放（100 次压测就是这种用法）。
            if (old != null && old != s) old.release();
            // 从挂起（clearSurface 停掉了救援）恢复：重新开始逃逸巡检
            if (s != null && rescueTask == null && launched) {
                Log.i(TAG, "svc: 屏 " + id + " 恢复输出（display=" + liveDisplayId() + "），救援巡检重启");
                scheduleRescue();
            }
        }

        void clearSurface() {
            if (vd != null) vd.setSurface(null);
            if (surface != null) {
                surface.release();
                surface = null;
            }
            surfaceSeq++;
            // 挂起后不要再去搬一个已经挂起的 task：停掉救援巡检（恢复时 setSurface 里重新 schedule）
            cancelRescue();
        }

        void release() {
            cancelRescue();
            // 键盘+鼠标共用一套（同 phys 端口）：一起关，最后一个设备关掉才解除绑屏。
            if ((uhidOk || uhidMouseOk) && displayId > 0) {
                Uhid.release(displayId);
                uhidOk = false;
                uhidMouseOk = false;
            }
            // ★ 2026-11-22：PUBLIC 虚拟屏被 release 时，Android 会把里面的 task **迁移到主屏**——
            // 表现就是"关闭窗口，App 突然全屏跑到手机上"（realme RMX3841 实测必现，
            // 小米 15 Pro 没看到只是时机不同）。修法：release 之前先把这块屏上的 task 清掉，
            // 让 display 空着再销毁，就没有可迁移的东西。
            eliminateTasks();
            try {
                if (vd != null) vd.setSurface(null);
            } catch (Throwable ignore) {
            }
            try {
                if (vd != null) vd.release();
            } catch (Throwable ignore) {
            }
            vd = null;
            // 兜底：万一还是漏到主屏，直接把它收掉（关窗口 = 关 App）
            if (displayId >= 0 && pkg != null) ensureNotOnDefaultDisplay();
            if (surface != null) {
                try {
                    surface.release();
                } catch (Throwable ignore) {
                }
                surface = null;
            }
            displayId = -1;
        }

        /** 关窗清场：release 前先停掉 App，避免 PUBLIC 屏释放时把 task 迁到主屏。 */
        void eliminateTasks() {
            // 注：realme（Android 16）上没有 `cmd activity task remove`（unknown command），
            // 所以直接 force-stop。语义也对：关窗口 = 关 App。
            // 同一包只会有一个窗口（launchApp 已去重），不会误杀别的窗口。
            if (pkg == null || pkg.isEmpty()) return;
            // ★ 自证探针（probe/InputProbeActivity）跟宿主是同一个包：force-stop 会把整个桌面一起杀掉，
            //   表现为"点一下探针窗口，MacDesk 自己退出了"。自己的包只能释放屏、不能杀进程。
            if ("com.macwin.app".equals(pkg)) {
                Log.i(TAG, "svc: 跳过 force-stop（本包自己的探针窗口）" + pkg + " user=" + userId);
                return;
            }
            // ★ 必须带 --user：应用分身和主用户是同包名的两份进程，不带 user 会杀错那一份
            String out = exec("am force-stop --user " + userId + " " + pkg);
            Log.i(TAG, "svc: 关窗前 force-stop user=" + userId + " " + pkg + " ⇒ "
                    + (out == null || out.trim().isEmpty() ? "ok" : out.trim()));
        }

        /** 释放后复查：本 App 有没有 task 漏到主屏（Display #0），有就 force-stop 收掉。 */
        void ensureNotOnDefaultDisplay() {
            // ★ 2026-11-28（探针测试实测）：本包自己的窗口（probe/InputProbeActivity）关掉后，
            //   宿主的 MainActivity 本身就在 Display #0 上，这里会把**宿主自己**判成"漏到主屏"
            //   然后 am force-stop 掉 —— 表现为"关掉探针窗口，整个桌面退出"。
            //   与 eliminateTasks() 的自包守卫保持一致：自己的包只释放屏，不杀进程。
            if ("com.macwin.app".equals(pkg)) {
                Log.i(TAG, "svc: 跳过主屏复查（本包窗口，宿主自己就在主屏）" + pkg + " user=" + userId);
                return;
            }
            String dump = exec("dumpsys activity activities");
            if (dump == null || pkg == null) return;
            if (tasksOnDisplay(dump, 0).isEmpty()) return;
            // 只关心本包的 task：escapedTaskId 已改成按 ActivityRecord 的 t<N> 取真实 task
            int escaped = escapedTaskId(dump, pkg, userId);
            if (escaped < 0) return;
            Log.w(TAG, "svc: 关窗后 " + pkg + " 的 task#" + escaped
                    + " 漏到主屏 ⇒ force-stop 收掉");
            runShell("am force-stop --user " + userId + " " + pkg, null);
        }

        /** 从 dumpsys 里取指定 display 上的 task id 列表。 */
        private java.util.List<Integer> tasksOnDisplay(String dump, int want) {
            java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
            int cur = -1;
            for (String line : dump.split("\n")) {
                String t = line.trim();
                if (t.startsWith("Display #")) {
                    int i = "Display #".length();
                    int j = i;
                    while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                    try {
                        cur = Integer.parseInt(t.substring(i, j));
                    } catch (Throwable ignore) {
                        cur = -1;
                    }
                    continue;
                }
                if (cur != want) continue;
                if (!t.startsWith("* Task{")) continue;
                int h = t.indexOf('#');
                if (h <= 0) continue;
                int j = h + 1;
                while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                try {
                    int id = Integer.parseInt(t.substring(h + 1, j));
                    if (id > 0 && !out.contains(id)) out.add(id);
                } catch (Throwable ignore) {
                }
            }
            return out;
        }

        // ---- 逃逸救援（等价于 App 侧 VirtualAppDisplay.rescueIfEscaped）

        void scheduleRescue() {
            if (rescueTask != null || pkg == null || pkg.isEmpty()) return;
            rescueRounds = 0;
            rescueTask = rescueExec.scheduleWithFixedDelay(() -> {
                if (get(id) != this || surface == null) {      // 屏没了 / 已挂起 → 停（恢复时 setSurface 再启）
                    cancelRescue();
                    return;
                }
                if (++rescueRounds <= RESCUE_FAST_ROUNDS) {
                    runShell("dumpsys activity activities", this::rescueIfEscaped);
                    return;
                }
                // 慢速阶段：ScheduledExecutor 的固定间隔改不了，只能换一条任务续约
                cancelRescue();
                scheduleRescueSlow();
            }, RESCUE_FAST_SEC, RESCUE_FAST_SEC, TimeUnit.SECONDS);
        }

        /** 慢速巡检（每 {@link #RESCUE_SLOW_SEC} 秒，直到屏消失/挂起）。 */
        private void scheduleRescueSlow() {
            if (rescueTask != null || pkg == null || pkg.isEmpty()) return;
            Log.i(TAG, "svc: 救援巡检转入慢速 " + RESCUE_SLOW_SEC + "s（id=" + id + " pkg=" + pkg + "）");
            rescueTask = rescueExec.scheduleWithFixedDelay(() -> {
                if (get(id) != this || surface == null) {
                    cancelRescue();
                    return;
                }
                runShell("dumpsys activity activities", this::rescueIfEscaped);
            }, RESCUE_SLOW_SEC, RESCUE_SLOW_SEC, TimeUnit.SECONDS);
        }

        private void cancelRescue() {
            if (rescueTask != null) {
                rescueTask.cancel(false);
                rescueTask = null;
            }
        }

        private void rescueIfEscaped(String dump) {
            int target = liveDisplayId();
            if (target < 0 || dump == null || pkg == null) return;
            // ★ 2026-11-22：按 task 归属精确认领，多窗口不再互抢（也不再死等）。
            //   1) 本屏已经有本包 task → 记住它（ownedTask），什么都不做
            //   2) 本屏没有 → 去主屏找"我的"那个 task（优先 ownedTask，否则取第一个）
            //   3) 搬回本屏，成功就更新 ownedTask
            int mine = taskOfPkgOnDisplay(dump, pkg, target, userId);
            if (mine > 0) {
                ownedTask = mine;
                return;
            }
            int escaped = -1;
            for (int t : tasksOfPkgOnDisplay(dump, pkg, 0, userId)) {
                if (ownedTask > 0 && t == ownedTask) { escaped = t; break; }
                if (escaped < 0) escaped = t;
            }
            if (escaped < 0) return;
            boolean ok = moveTaskToDisplay(escaped, target, dump);
            Log.i(TAG, "svc: 救援 " + pkg + " task#" + escaped + " 逃到主屏 → display " + target
                    + (ownedTask > 0 ? " (owned=" + ownedTask + ")" : "")
                    + " ⇒ " + (ok ? "已搬回" : "失败"));
            if (ok) { ownedTask = escaped; return; }
            // 搬回失败：先确认本屏到底有没有东西，免得误杀正在本屏正常运行的 App
            if (taskOfPkgOnDisplay(exec("dumpsys activity activities"), pkg, target, userId) > 0) {
                Log.i(TAG, "svc: 救援失败但 " + pkg + " 已在本屏，不强制停止");
                return;
            }
            if (otherScreenSamePkg(id, pkg)) {
                Log.i(TAG, "svc: 救援失败但同包还有其他窗口，不强制停止以免误杀");
                return;
            }
            runShell("am force-stop " + pkg, null);
            notifyError(id, pkg + " 只在主屏运行（内部跳转无视副屏），已强制停止");
        }

        /**
         * 把 task 搬到目标屏，**并用 dumpsys 复验**（不看 shell 命令的返回文本）。
         *
         * <p>为什么老代码永远救不回来（模拟器 API 34 实测）：
         * <pre>
         *   cmd activity display move-stack &lt;id&gt; &lt;display&gt;   // 第一个参数是 **root task id**
         *     → 传普通 task id: IllegalArgumentException: moveRootTaskToTaskDisplayArea: Unknown rootTaskId=…
         *   am stack move &lt;task&gt; &lt;display&gt;                 // 这个子命令根本不存在
         *     → Error: unknown command 'move'
         *   am stack move-task &lt;task&gt; &lt;stack&gt; [top]        // 存在，第二参数是**目标屏的 root task id**
         * </pre>
         * 而且 `am stack move-task` 传垃圾 id 也返回 rc=0、什么都不打印 ——
         * 所以"成功"只能靠再 dump 一次确认 task 真的到了目标屏。
         */
        private boolean moveTaskToDisplay(int taskId, int displayId, String dump) {
            String rootId = rootTaskIdOf(dump, taskId);
            String targetRoot = rootTaskOfDisplay(dump, displayId);
            Log.i(TAG, "svc: 救援搬屏 task=" + taskId + " → display=" + displayId
                    + " root=" + rootId + " targetRoot=" + targetRoot);
            // ① 正确形态：搬 root task（老代码误传 task id 就是死在这里）
            if (rootId != null) {
                exec("cmd activity display move-stack " + rootId + " " + displayId);
                if (taskOnDisplay(taskId, displayId)) return true;
            }
            // ② 有些 ROM 里该 task 自己就是 root task，直接搬
            exec("cmd activity display move-stack " + taskId + " " + displayId);
            if (taskOnDisplay(taskId, displayId)) return true;
            // ③ 兜底：确有此子命令的版本（A14 及更早）
            if (targetRoot != null) {
                exec("am stack move-task " + taskId + " " + targetRoot + " true");
                if (taskOnDisplay(taskId, displayId)) return true;
            }
            Log.w(TAG, "svc: 三种搬屏命令都没生效 task=" + taskId + " → display=" + displayId);
            return false;
        }

        /** 再 dump 一次，确认这个 task 已经在目标屏上（不信任 shell 命令的返回文本）。 */
        private boolean taskOnDisplay(int taskId, int displayId) {
            String fresh = exec("dumpsys activity activities");
            if (fresh == null) return false;
            return taskIdsOnDisplay(fresh, displayId).contains(taskId);
        }

        /** 某块屏上出现过的所有 task id（不限定包名，只看 `t<NNN>`）。 */
        private java.util.List<Integer> taskIdsOnDisplay(String dump, int wantDisplay) {
            java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
            int cur = -1;
            for (String line : dump.split("\n")) {
                String t = line.trim();
                if (t.startsWith("Display #")) {
                    int i = "Display #".length(), j = i;
                    while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                    try { cur = Integer.parseInt(t.substring(i, j)); } catch (Throwable ignore) { cur = -1; }
                    continue;
                }
                if (cur != wantDisplay) continue;
                int ti = t.lastIndexOf(" t");
                if (ti <= 0) continue;
                int j = ti + 2;
                while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                if (j == ti + 2) continue;
                try {
                    int taskId = Integer.parseInt(t.substring(ti + 2, j));
                    if (taskId > 0 && !out.contains(taskId)) out.add(taskId);
                } catch (Throwable ignore) { }
            }
            return out;
        }

        /**
         * 从 dump 里找 taskId 所属的 **root task id**。
         * A14 的 dump 里子 task 行带 `rootTaskId=R`；顶层 `* Task{...#R ...}` 自己就是 root。
         * 找不到就返回 null（调用方还有"把 task 自己当 root"的兜底）。
         */
        private String rootTaskIdOf(String dump, int taskId) {
            if (dump == null) return null;
            java.util.regex.Pattern task = java.util.regex.Pattern.compile("Task\\{[^}]*?#(\\d+)");
            java.util.regex.Pattern root = java.util.regex.Pattern.compile("rootTaskId=(\\d+)");
            for (String line : dump.split("\n")) {
                String t = line.trim();
                if (!t.startsWith("* Task{")) continue;
                java.util.regex.Matcher tm = task.matcher(t);
                if (!tm.find() || Integer.parseInt(tm.group(1)) != taskId) continue;
                java.util.regex.Matcher rm = root.matcher(t);
                return rm.find() ? rm.group(1) : null;
            }
            return null;
        }

        /** 目标屏的 root task id（顶层 `* Task{...#R}` 里第一个没有 rootTaskId= 的）。 */
        private String rootTaskOfDisplay(String dump, int wantDisplay) {
            if (dump == null) return null;
            java.util.regex.Pattern task = java.util.regex.Pattern.compile("Task\\{[^}]*?#(\\d+)");
            int cur = -1;
            for (String line : dump.split("\n")) {
                String t = line.trim();
                if (t.startsWith("Display #")) {
                    int i = "Display #".length(), j = i;
                    while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                    try { cur = Integer.parseInt(t.substring(i, j)); } catch (Throwable ignore) { cur = -1; }
                    continue;
                }
                if (cur != wantDisplay || !t.startsWith("* Task{")) continue;
                if (t.contains("rootTaskId=")) continue;      // 子 task，不是 root
                java.util.regex.Matcher tm = task.matcher(t);
                if (tm.find()) return tm.group(1);
            }
            return null;
        }

        /** 该 display 上本包的第一个 task id（没有则 -1）。 */
        private int taskOfPkgOnDisplay(String dump, String pkg, int wantDisplay, int userId) {
            java.util.List<Integer> ts = tasksOfPkgOnDisplay(dump, pkg, wantDisplay, userId);
            return ts.isEmpty() ? -1 : ts.get(0);
        }

        /** 该 display 上所有属于本包的 task id（按出现顺序）。 */
        private java.util.List<Integer> tasksOfPkgOnDisplay(String dump, String pkg, int wantDisplay,
                                                            int userId) {
            java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
            if (dump == null || pkg == null) return out;
            String needle = pkg + "/";
            int cur = -1;
            for (String line : dump.split("\n")) {
                String t = line.trim();
                if (t.startsWith("Display #")) {
                    int i = "Display #".length(), j = i;
                    while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                    try { cur = Integer.parseInt(t.substring(i, j)); } catch (Throwable ignore) { cur = -1; }
                    continue;
                }
                if (cur != wantDisplay) continue;
                if (!t.contains("ActivityRecord{") || !t.contains(needle)) continue;
                // 应用分身：同包名不同用户 → ActivityRecord 行里有 "u<userId>"，必须按用户认领，
                // 否则会把主用户的那一份当成"逃逸"，一救就误杀。
                if (userId != 0 && !t.contains(" u" + userId + " ")) continue;
                if (t.contains("isExiting") || t.contains("finishing=true")) continue;
                int ti = t.lastIndexOf(" t");
                if (ti < 0) continue;
                int j = ti + 2;
                while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                if (j == ti + 2) continue;
                try {
                    int taskId = Integer.parseInt(t.substring(ti + 2, j));
                    if (taskId > 0 && !out.contains(taskId)) out.add(taskId);
                } catch (Throwable ignore) {}
            }
            return out;
        }

        /** 除了本屏，还有没有别的屏也在托管同一个包。 */
        private boolean otherScreenSamePkg(int myId, String pkg) {
            for (GuestScreen other : screens()) {
                if (other.id == myId) continue;
                if (pkg.equals(other.pkg)) return true;
            }
            return false;
        }
    }

    /**
     * 在主屏（Display #0）上找到属于 pkg 的 task id；没有则 -1。
     * 不能只看 Task 行的 A=taskAffinity（浏览器就是 android.task.browser），
     * 要用 ActivityRecord 行里的 "pkg/" 判断。
     */
    private static int escapedTaskId(String dump, String pkg, int userId) {
        // ★ 2026-11-21 修复 false positive：旧版用 curTask 上下文跟踪，但 Display #0 里
        // 有嵌套空 task（如 Task#3 包含 sz=0 的 Task#4/#5），curTask 停在空 task 上，
        // 后面任何含 pkg/ 的 ActivityRecord（包括 Resumed: 行、isExiting 历史记录）
        // 都会被误判为"该空 task 逃逸" → move-stack 失败 → force-stop guest。
        // 修法：ActivityRecord 行自带 t<N>（真实 task id），直接提取，不靠 curTask。
        // 同时跳过 isExiting/finishing 的历史记录，只认活跃 activity。
        int curDisplay = -1;
        String needle = pkg + "/";
        for (String line : dump.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Display #")) {
                int i = "Display #".length();
                int j = i;
                while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
                try {
                    curDisplay = Integer.parseInt(t.substring(i, j));
                } catch (Throwable ignore) {
                    curDisplay = -1;
                }
                continue;
            }
            if (curDisplay != 0) continue;
            if (!t.contains("ActivityRecord{") || !t.contains(needle)) continue;
            // 跳过正在退出/结束的历史记录
            if (t.contains("isExiting") || t.contains("finishing=true")) continue;
            // 从 ActivityRecord 行提取真实 task id："... t572}" 或 "... t572 ..."
            int ti = t.lastIndexOf(" t");
            if (ti < 0) continue;
            int j = ti + 2;
            while (j < t.length() && Character.isDigit(t.charAt(j))) j++;
            if (j == ti + 2) continue;
            try {
                int taskId = Integer.parseInt(t.substring(ti + 2, j));
                if (taskId > 0) return taskId;
            } catch (Throwable ignore) {
            }
        }
        return -1;
    }
}