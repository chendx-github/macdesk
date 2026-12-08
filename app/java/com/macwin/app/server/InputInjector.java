package com.macwin.app.server;

import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * 直接往指定 display 注入完整的鼠标/键盘事件。
 *
 * 为什么不用 `input -d`，实测数据：
 *   input -d tap/swipe    每次调用新起一个 JVM 进程，约 24.5ms，且不支持 hover / 滚轮 / 按键状态
 *   injectInputEvent(async) 约 103µs/次（≈9700 ev/s），全量支持 hover、滚轮、多键、修饰键
 *
 * Android 17 已删除 InputManager.getInstance()，只能走 InputManagerGlobal。
 * shell(uid 2000) 自带 INJECT_EVENTS，app_process 里隐藏 API 也不受限。
 */
final class InputInjector {

    private static final String TAG = "MacDeskSrv";

    /**
     * 触摸注入模式——按动作类型分开，这是"手指也时灵时不灵"的修复：
     *
     *   DOWN / UP  → WAIT_FOR_FINISH（同步）。异步注入在输入队列满时会**静默丢事件**，
     *                DOWN 或 UP 一丢，guest 就整段手势错乱/无响应。这两个事件很少，
     *                同步等待的代价可以忽略，可靠性必须优先。
     *   MOVE       → ASYNC。高频，丢了也无所谓（下一帧会覆盖），且不能阻塞服务线程。
     */
    static volatile boolean moveAsync = true;

    /**
     * MOVE 是否异步注入，读 {@code debug.macdesk.move_async}（1s 缓存）。
     * 默认 1 = 异步（旧行为）；置 0 可测“异步 MOVE 被静默丢弃”这个假说。
     */
    private static volatile int moveAsyncProp = -1;
    private static long moveAsyncAt;

    private static boolean moveAsyncEnabled() {
        long now = SystemClock.uptimeMillis();
        if (moveAsyncProp >= 0 && now - moveAsyncAt < 1000L) return moveAsyncProp == 1;
        int v = 1;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            v = (Integer) get.invoke(null, "debug.macdesk.move_async", 1);
        } catch (Throwable ignore) {
        }
        moveAsyncAt = now;
        moveAsyncProp = v;
        return v == 1;
    }

    /** 一条手势里数 MOVE，用来确认“人手拖动到底注入了几条 MOVE”。 */
    private static int gestureMoves;

    /** 是否打 MOVE 日志（{@code debug.macdesk.log_move=1}），默认关。 */
    private static volatile int logMoveProp = -1;
    private static long logMoveAt;

    private static boolean logMove() {
        long now = SystemClock.uptimeMillis();
        if (logMoveProp >= 0 && now - logMoveAt < 1000L) return logMoveProp == 1;
        int v = 0;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            v = (Integer) get.invoke(null, "debug.macdesk.log_move", 0);
        } catch (Throwable ignore) {
        }
        logMoveAt = now;
        logMoveProp = v;
        return v == 1;
    }

    static void setTouchAsync(boolean b) {
        moveAsync = b;
        Log.i(TAG, "触摸 MOVE 注入=" + (b ? "异步" : "同步") + "（DOWN/UP 恒为同步）");
    }

    private static Method inject;
    private static Object global;

    // ---------------------------------------------------------------- 触摸事件构造开关（A/B 实验）

    /**
     * 触摸事件**构造方式**的 A/B 开关，读系统属性 {@code debug.macdesk.touch_ctor}，
     * 这样切换实验分支不用重装 APK（1s 缓存）。
     *
     * <p>来由：实机（HyperOS / 微信）上同一个坐标，shell 的 {@code input -d <id> tap} 点击 100% 生效，
     * 而 {@link #touch} 注入的 DOWN/UP **严格交替**（点一次生效、下一次不生效）。两侧坐标、
     * displayId、注入身份（uid 2000）、同步模式（WAIT_FOR_FINISH）全都一样，唯一差别是事件怎么造：
     * <ul>
     *   <li>{@code 0}（默认/旧行为）{@code MotionEvent.obtain(down, now, action, x, y, 0)}：
     *       UP 的压力也是 1.0（真手指抬起时压力应为 0）。</li>
     *   <li>{@code 1} 对齐 shell 的 {@code input}：压力 DOWN=1.0 / UP=0.0，size/precision=1.0。</li>
     *   <li>{@code 2} 点击直接走 {@code input -d <id> tap}（原子 DOWN+UP，实测 100%），
     *       拖动仍在 MOVE 到来时降级为注入。</li>
     * </ul>
     */
    private static volatile int ctorMode = -1;
    private static long ctorAt;

    static int ctorMode() {
        long now = SystemClock.uptimeMillis();
        if (ctorMode >= 0 && now - ctorAt < 1000L) return ctorMode;
        int v = 0;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            v = (Integer) get.invoke(null, "debug.macdesk.touch_ctor", 0);
        } catch (Throwable ignore) {
        }
        ctorAt = now;
        ctorMode = v;
        return v;
    }

    /** mode 2 用：DOWN 先记下来，UP 时决定是 shell tap 还是已经降级成注入。 */
    private static float pendX, pendY;
    private static long pendDown;
    private static boolean pendInjecting;

    /**
     * 注入同步模式，读 {@code debug.macdesk.inject_mode}（1s 缓存，不用重装就能 A/B）。
     *
     * <p>取值就是 framework 的 {@code INJECT_INPUT_EVENT_MODE_*}：
     * 0=ASYNC，1=WAIT_FOR_RESULT，2=WAIT_FOR_FINISH。
     *
     * <p>旧代码把 1 当成 WAIT_FOR_FINISH 写死了（注释错），而 shell 的 {@code cmd input}
     * 用的是 **2**；实机上 1 对触摸事件会出现“点一次生效、下一次不生效”，改回 2 后正常。
     */
    private static volatile int injectMode = -1;
    private static long injectModeAt;

    static int injectMode() {
        long now = SystemClock.uptimeMillis();
        if (injectMode >= 0 && now - injectModeAt < 1000L) return injectMode;
        int v = 1;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("getInt", String.class, int.class);
            get.setAccessible(true);
            v = (Integer) get.invoke(null, "debug.macdesk.inject_mode", 1);
        } catch (Throwable ignore) {
        }
        injectModeAt = now;
        injectMode = v;
        return v;
    }

    static boolean available() {
        if (inject != null) return true;
        try {
            Class<?> c = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = c.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            global = getInstance.invoke(null);
            inject = c.getDeclaredMethod("injectInputEvent", android.view.InputEvent.class, int.class);
            inject.setAccessible(true);
            Log.i(TAG, "InputManagerGlobal 就绪: " + (global != null));
            return global != null;
        } catch (Throwable t) {
            Log.e(TAG, "拿不到 InputManagerGlobal", t);
            return false;
        }
    }

    private static Method setDisplayId;

    /** InputEvent.setDisplayId 是隐藏 API，SDK stub 里没有，只能反射。 */
    private static void setDisplay(android.view.InputEvent ev, int displayId) {
        try {
            if (setDisplayId == null) {
                setDisplayId = android.view.InputEvent.class.getMethod("setDisplayId", int.class);
                setDisplayId.setAccessible(true);
            }
            setDisplayId.invoke(ev, displayId);
        } catch (Throwable t) {
            Log.w(TAG, "setDisplayId 失败", t);
        }
    }

    private static Method setActionButton;

    /** MotionEvent.setActionButton 是隐藏 API（右键/中键要靠它表达"哪一个键按下"）。 */
    private static void setActionButton(MotionEvent ev, int button) {
        try {
            if (setActionButton == null) {
                setActionButton = MotionEvent.class.getMethod("setActionButton", int.class);
                setActionButton.setAccessible(true);
            }
            setActionButton.invoke(ev, button);
        } catch (Throwable t) {
            Log.w(TAG, "setActionButton 失败", t);
        }
    }

    /** mode: 0 = ASYNC，1 = WAIT_FOR_FINISH（与 shell 的 input 命令一致，触摸更稳） */
    private static boolean send(android.view.InputEvent ev, int mode) {
        try {
            if (!available()) return false;
            Object r = inject.invoke(global, ev, mode);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            Log.w(TAG, "注入失败", t);
            return false;
        } finally {
            if (ev instanceof MotionEvent) {
                try {
                    ((MotionEvent) ev).recycle();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    // -------------------------------------------------------------- 鼠标

    /** action: 0=hover 1=down 2=up 3=move(拖拽) 4=scroll */
    static boolean mouse(int displayId, String pkg, int action, float x, float y,
                         int buttonState, int metaState, float vscroll, float hscroll) {
        int a;
        switch (action) {
            case 0:
                a = MotionEvent.ACTION_HOVER_MOVE;
                break;
            case 1:
                a = MotionEvent.ACTION_DOWN;
                break;
            case 2:
                a = MotionEvent.ACTION_UP;
                break;
            case 3:
                a = MotionEvent.ACTION_MOVE;
                break;
            case 4:
                a = MotionEvent.ACTION_SCROLL;
                break;
            default:
                return false;
        }
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        // pressure：按下/拖动 = 1，抬起 = 0（scrcpy 同款；恒 1 会让个别 App 的按压反馈不对）
        pc.pressure = (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_BUTTON_RELEASE) ? 0f : 1f;
        // scrcpy 不设置 size（PointerCoords 默认 0），这里也留 0，避免多一个未验证变量
        pc.size = 0f;
        if (vscroll != 0f) pc.setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        if (hscroll != 0f) pc.setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
        final long now = SystemClock.uptimeMillis();

        // ★★ 服务端状态自愈（这就是"注入鼠标刚开始能用、过一会儿彻底不动"的根因）：
        //   lastMouseButtons / lastMouseDown 是本进程的**全局状态**，只要丢一次 UP
        //   （窗口失焦、系统抢手势、CANCEL 被中间层吃掉、切后台…）就会永久错下去：
        //     · lastMouseButtons 非 0 → firstButton 永远 false → **再也不发 ACTION_DOWN**
        //       → App 只收到 BUTTON_PRESS/MOVE，点击和拖动全都无效；
        //     · lastMouseDown 不从 0 复位 → 每次新手势都带着很久以前的 downTime，
        //       长按/拖动阈值/惯性全部算错。
        //   以前没有任何纠正机制，只能重启 App。现在按"宿主的真实按键状态"这个权威事实纠正。
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        final boolean hoverish = (a == MotionEvent.ACTION_HOVER_MOVE
                || a == MotionEvent.ACTION_SCROLL);
        if (hoverish && buttonState == 0 && (lastMouseButtons != 0 || lastMouseDown != 0L)) {
            // 宿主说"什么都没按"，我们还留着按下状态 → 补 RELEASE+UP 收尾
            final int stale = lastMouseButtons;
            if (stale != 0) {
                MotionEvent rel = buildMouseEvent(displayId, MotionEvent.ACTION_BUTTON_RELEASE,
                        x, y, 0, metaState, pp, pc, now, now, InputDevice.SOURCE_MOUSE);
                setActionButton(rel, stale);
                send(rel, 0);
            }
            MotionEvent up = buildMouseEvent(displayId, MotionEvent.ACTION_UP,
                    x, y, 0, metaState, pp, pc, now, now, InputDevice.SOURCE_MOUSE);
            send(up, 0);
            lastMouseButtons = 0;
            lastMouseDown = 0L;
            Log.w(TAG, "鼠标自愈：宿主已无按键，服务端残留 btn=0x" + Integer.toHexString(stale)
                    + " → 补 RELEASE+UP pkg=" + pkg);
        } else if (a == MotionEvent.ACTION_MOVE && buttonState != 0 && lastMouseButtons == 0) {
            // 反过来：宿主正在拖，但我们以为没按键（丢过 DOWN/UP）→ 先补一条 DOWN 起手，
            // 否则这次拖动的 MOVE 在 App 看来是"无按键移动"，等于 hover，拖不动。
            lastMouseDown = now;
            lastMouseButtons = buttonState;
            MotionEvent down = buildMouseEvent(displayId, MotionEvent.ACTION_DOWN,
                    x, y, buttonState, metaState, pp, pc, now, now, InputDevice.SOURCE_MOUSE);
            send(down, 0);
            MotionEvent press = buildMouseEvent(displayId, MotionEvent.ACTION_BUTTON_PRESS,
                    x, y, buttonState, metaState, pp, pc, now, now, InputDevice.SOURCE_MOUSE);
            setActionButton(press, buttonState);
            send(press, 0);
            Log.w(TAG, "鼠标自愈：服务端以为没按键但宿主在拖 btn=0x"
                    + Integer.toHexString(buttonState) + " → 补 DOWN+BUTTON_PRESS pkg=" + pkg);
        }

        // metaState：scrcpy 恒发 0；真鼠标在 Ctrl/Shift 按住时是带 META_* 的（原样转发更接近真鼠标）。
        // 两种都能跑，给个开关 A/B：adb shell setprop debug.macdesk.mouse_meta 0  ← 完全照 scrcpy
        final int metaForEvent = sysPropInt("debug.macdesk.mouse_meta", 1) != 0 ? metaState : 0;

        // ★★ 修复 1：downTime 必须**整个手势恒定**（scrcpy 的 lastTouchDown 同款）。
        //   以前每个事件都 buildMouseEvent(now, now, ...) → downTime == eventTime，
        //   于是拖动中每一帧都被当成"新手势"：VelocityTracker/拖动阈值/长按全失效，
        //   表现就是"鼠标档左键按下拖不动"（触摸档一直是对的，因为那边传了 guestDownAt）。
        // scrcpy: if (pointerCount == 1 && action == ACTION_DOWN) lastTouchDown = now;
        // 即**每次手势起点都覆盖**（上次的 UP 丢了也不影响新手势），这里保持一致。
        if (a == MotionEvent.ACTION_DOWN) lastMouseDown = now;
        final long downTime = lastMouseDown != 0L ? lastMouseDown : now;

        // ★★ source 选择：**默认真鼠标**（修复 RustDesk 回归）。
        //   上一版把左键全局降级成 SOURCE_TOUCHSCREEN+FINGER（照 scrcpy 的"通用左键"分支），
        //   大部分 App 好了，但 RustDesk 这类"把单指拖动解释为平移远程画面"的 App 会
        //   出现"整个画面被拖走"。而且 macdesk 的 mouse() **只在用户选了「注入鼠标」档时才走**，
        //   这一档的语义就是"发真鼠标事件"；触摸语义本来就由 mouseMode=0 的 touch() 提供，
        //   不该在这里全局降级。
        //   所以：默认 SOURCE_MOUSE；需要触摸语义的 App 用系统属性按包名单独指定：
        //     adb shell setprop debug.macdesk.mouse_touch_pkgs 'com.foo,com.bar'
        //     adb shell setprop debug.macdesk.mouse_source 1   # 全局强制降级（A/B 用）
        //   hover / 滚轮 / 次键（右中侧）永远是真鼠标。
        // ★ 方案选择（debug.macdesk.mouse_scheme）：
        //   scrcpy（默认）= **完全照 scrcpy 的 Controller.injectTouch**：
        //       只有 hover / 带次键（右中侧）才用 SOURCE_MOUSE+MOUSE，其余（左键按下/拖动/抬起）
        //       一律降级成 SOURCE_TOUCHSCREEN + TOOL_TYPE_FINGER，并且 **buttons 强制清零**。
        //   mouse  = 全部当真鼠标发（上一版的行为）
        //   touch  = 无条件降级成触摸
        // 默认 "mouse"（全部真鼠标语义）：
        // 普通 App 用真鼠标拖动也能滚动列表，而 scrcpy 的 "sdk" 那套（左键=手指）会让
        // 远程桌面/游戏类把拖动当成"平移画面"。需要 scrcpy 语义时显式切：
        //   adb shell setprop debug.macdesk.mouse_scheme scrcpy
        final String scheme = scheme(displayId);
        final String touchPkgs = sysPropStr("debug.macdesk.mouse_touch_pkgs", "");
        final boolean perAppTouch = pkg != null && !pkg.isEmpty() && touchPkgs.contains(pkg);
        final boolean secondary = (buttonState & ~MotionEvent.BUTTON_PRIMARY) != 0;
        final boolean wantTouch = perAppTouch || "touch".equals(scheme);
        // scrcpy 的判据：hover / 次键 / 滚轮 → 真鼠标；其余 → 手指
        final boolean mouseSource;
        if (wantTouch) {
            mouseSource = a == MotionEvent.ACTION_SCROLL || secondary;
        } else if ("mouse".equals(scheme)) {
            mouseSource = true;
        } else {                       // scrcpy
            mouseSource = (a == MotionEvent.ACTION_HOVER_MOVE)
                    || (a == MotionEvent.ACTION_SCROLL)
                    || secondary;
        }
        if (mouseSource) {
            pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        } else {
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;     // 左键 = 手指，拖动才顺
        }
        final int source = mouseSource ? InputDevice.SOURCE_MOUSE
                                       : InputDevice.SOURCE_TOUCHSCREEN;
        final int buttonsForEvent = mouseSource ? buttonState : 0;

        boolean ok;
        // ---- 触摸语义（scrcpy 的左键分支）：只发 DOWN/MOVE/UP，绝不发 BUTTON_*，
        //      source=TOUCHSCREEN、toolType=FINGER、buttons=0（AOSP：触摸事件不能带 buttons）----
        if (!mouseSource && a != MotionEvent.ACTION_SCROLL) {
            MotionEvent ev = buildMouseEvent(displayId, a, x, y, buttonsForEvent, metaState,
                    pp, pc, downTime, now, source);
            // scrcpy 全部用 INJECT_MODE_ASYNC（含 DOWN/UP）；这里保持一致
            ok = send(ev, 0);
            if (a == MotionEvent.ACTION_UP) {
                lastMouseButtons = 0;
                lastMouseDown = 0L;          // 手势结束：下一次按下重新起算
            }
            if (a == MotionEvent.ACTION_DOWN) lastMouseButtons = buttonState;
            Log.i(TAG, "mouse→touch act=" + a + " at=" + Math.round(x) + "," + Math.round(y)
                    + " ok=" + ok + " display=" + displayId + " downTime=" + downTime);
            return ok;
        }

        // ---- 真鼠标语义：DOWN → BUTTON_PRESS；BUTTON_RELEASE →（最后一个键）UP ----
        if (a == MotionEvent.ACTION_DOWN) {
            // ★ 自愈 3：宿主重新按下**和上次相同的键**，而我们还以为它按着 →
            //   说明那次的 UP 丢了。不处理的话 firstButton=false，此后**再也不发 ACTION_DOWN**，
            //   App 只收到 BUTTON_PRESS/MOVE → 点击、拖动全部失效（"用一会儿就彻底不动了"）。
            //   注意别误伤"按着左键再按右键"：那种情况 buttonState 会比 lastMouseButtons 多出位。
            if (lastMouseButtons != 0 && buttonState == lastMouseButtons) {
                MotionEvent rel = buildMouseEvent(displayId, MotionEvent.ACTION_BUTTON_RELEASE,
                        x, y, 0, metaState, pp, pc, now, now, InputDevice.SOURCE_MOUSE);
                setActionButton(rel, lastMouseButtons);
                send(rel, 0);
                MotionEvent up = buildMouseEvent(displayId, MotionEvent.ACTION_UP,
                        x, y, 0, metaState, pp, pc, now, now, InputDevice.SOURCE_MOUSE);
                send(up, 0);
                Log.w(TAG, "鼠标自愈：重复 DOWN btn=0x" + Integer.toHexString(buttonState)
                        + "（上次 UP 丢了）→ 先补 RELEASE+UP 再重新起手 pkg=" + pkg);
                lastMouseButtons = 0;
                lastMouseDown = 0L;
            }
            final boolean firstButton = (lastMouseButtons == 0);
            final int prevButtons = lastMouseButtons;
            lastMouseButtons = buttonState;
            ok = true;
            // 可选：按下前先补一帧 hover，模拟"真鼠标先把光标移到这里"。
            // 真机上真实鼠标一定带这一帧；有些应用（RustDesk 这类远程桌面，Flutter 侧
            // 靠 hover 建立"指针在哪块窗口"的认知）缺了它就可能不把后续 MOVE 当拖拽。
            // A/B：adb shell setprop debug.macdesk.mouse_hover_before_down 1
            if (firstButton && sysPropInt("debug.macdesk.mouse_hover_before_down", 0) != 0) {
                MotionEvent hv = buildMouseEvent(displayId, MotionEvent.ACTION_HOVER_MOVE, x, y,
                        0, metaForEvent, pp, pc, downTime, now, InputDevice.SOURCE_MOUSE);
                ok = send(hv, 0);
            }
            if (firstButton) {
                // ★ 修复 3：只有"第一个键"才发 ACTION_DOWN（scrcpy 的 actionButton == buttons 判断）
                MotionEvent down = buildMouseEvent(displayId, a, x, y, buttonState, metaState,
                        pp, pc, downTime, now, source);
                ok = send(down, 0);
            }
            // scrcpy 的 ACTION_BUTTON_PRESS 带的是**本次变化的那个键**（客户端 event->button），
            // 不是整个按钮位图 —— 多键同按时两者不同（左+右 vs 只右），这里用异或算出来
            final int pressed = buttonState & ~prevButtons;
            MotionEvent press = buildMouseEvent(displayId, MotionEvent.ACTION_BUTTON_PRESS, x, y,
                    buttonState, metaForEvent, pp, pc, downTime, now, source);
            setActionButton(press, pressed != 0 ? pressed : buttonState);
            ok = send(press, 0) && ok;
            Log.i(TAG, "mouse DOWN" + (firstButton ? "" : "(非首键)")
                    + "+BUTTON_PRESS btn=0x" + Integer.toHexString(buttonState)
                    + " ok=" + ok + " at=" + Math.round(x) + "," + Math.round(y)
                    + " display=" + displayId + " downTime=" + downTime);
            return ok;
        }
        if (a == MotionEvent.ACTION_UP) {
            // 松开的键 = 之前按着但现在没按的位（scrcpy 用客户端给的 event->button）
            int released = lastMouseButtons & ~buttonState;
            if (released == 0) released = lastMouseButtons != 0 ? lastMouseButtons : buttonState;
            MotionEvent release = buildMouseEvent(displayId, MotionEvent.ACTION_BUTTON_RELEASE, x, y,
                    buttonsForEvent, metaForEvent, pp, pc, downTime, now, source);
            setActionButton(release, released);
            ok = send(release, 0);
            lastMouseButtons = buttonsForEvent;
            // ★ 修复 3：只有**最后一个键**松开（buttons==0）才补 ACTION_UP。
            //   以前无条件发 UP：拖拽中按了第二个键、松开其中一个就把整条拖动截断了。
            final boolean lastButton = (buttonsForEvent == 0);
            if (lastButton) {
                MotionEvent up = buildMouseEvent(displayId, MotionEvent.ACTION_UP, x, y, 0,
                        metaForEvent, pp, pc, downTime, now, source);
                ok = send(up, 0) && ok;
                lastMouseDown = 0L;          // 手势结束
            }
            Log.i(TAG, "mouse BUTTON_RELEASE" + (lastButton ? "+UP" : "(仍有键按着)")
                    + " released=0x" + Integer.toHexString(released)
                    + " ok=" + ok + " at=" + Math.round(x) + "," + Math.round(y)
                    + " display=" + displayId + " downTime=" + downTime);
            return ok;
        }
        MotionEvent ev = buildMouseEvent(displayId, a, x, y, buttonsForEvent, metaState,
                pp, pc, downTime, now, source);
        // 可选 A/B：MOVE 事件也带 actionButton。
        // 真实鼠标的 ACTION_MOVE 通常 actionButton=0，但个别自绘/Flutter 实现会读它来判断
        // "这一动是哪根键带着拖"。默认关，只作为排查开关：
        //   adb shell setprop debug.macdesk.mouse_move_action_button 1
        if (sysPropInt("debug.macdesk.mouse_move_action_button", 0) != 0 && buttonsForEvent != 0) {
            setActionButton(ev, buttonsForEvent);
        }
        boolean okMove = send(ev, 0);
        // 诊断：MOVE 是拖动能否成立的关键，以前这一支完全没有日志，只能靠猜
        if (a == MotionEvent.ACTION_MOVE) {
            long t = android.os.SystemClock.uptimeMillis();
            if (t - lastMoveLogAt >= 200L) {
                lastMoveLogAt = t;
                Log.i(TAG, "mouse MOVE btn=0x" + Integer.toHexString(buttonsForEvent)
                        + " actBtn=0x" + Integer.toHexString(
                                sysPropInt("debug.macdesk.mouse_move_action_button", 0) != 0
                                        ? buttonsForEvent : 0)
                        + " src=" + Integer.toHexString(source)
                        + " downTime=" + downTime + " dt=" + (now - downTime)
                        + " at=" + Math.round(x) + "," + Math.round(y)
                        + " ok=" + okMove + " pkg=" + pkg);
            }
        }
        return okMove;
    }

    /** 记录鼠标当前按下的键（抬起时要回填 actionButton）。 */
    private static int lastMouseButtons;

    /**
     * 本次鼠标手势的 downTime（uptimeMillis 基准）。
     * DOWN 时记一次、最后一个键抬起时清零；中间所有事件都用它。
     * 见 {@link #mouse} 里"修复 1"的说明。
     */
    private static long lastMouseDown;

    /**
     * 鼠标语义（**per-App/per-屏**，宿主面板下发）：scrcpy / mouse / touch。
     * 没下发过的屏退回系统属性 → 默认 scrcpy。
     */
    private static final java.util.HashMap<Integer, String> SCHEMES = new java.util.HashMap<>();

    /** 宿主设置某块屏的鼠标语义（AIDL）。空串 / null = 清掉覆盖，回到属性默认值。 */
    static void setScheme(int displayId, String s) {
        synchronized (SCHEMES) {
            if (s == null || s.isEmpty()) {
                SCHEMES.remove(displayId);
            } else {
                SCHEMES.put(displayId, s);
            }
        }
        Log.i(TAG, "鼠标语义 display=" + displayId + " scheme="
                + (s == null || s.isEmpty() ? "(属性默认)" : s));
    }

    private static volatile String schemeCache;
    private static long schemeAt;

    /**
     * 当前鼠标语义。默认 **scrcpy**（照 scrcpy 的 sdk 语义：左键按下/拖动 = 一根手指）。
     *
     * <p>为什么默认改成 scrcpy 而不是"全真鼠标"：本机窗口里的远程桌面类 App（RustDesk）
     * 把真鼠标语义的拖动解释不出来，而 scrcpy 这套是它对主流 App 验证过的组合。
     * 需要"全真鼠标"时：面板「鼠标语义 → 真鼠标」，或
     * {@code adb shell setprop debug.macdesk.mouse_scheme mouse}。
     *
     * <p>1 秒缓存：读系统属性要反射，鼠标移动是热路径，不能每个事件都读。
     */
    private static String scheme(int displayId) {
        synchronized (SCHEMES) {
            String per = SCHEMES.get(displayId);
            if (per != null) return per;
        }
        long now = SystemClock.uptimeMillis();
        if (schemeCache != null && now - schemeAt < 1000L) return schemeCache;
        schemeCache = sysPropStr("debug.macdesk.mouse_scheme",
                sysPropInt("debug.macdesk.mouse_source", 0) != 0 ? "touch" : "scrcpy");
        schemeAt = now;
        return schemeCache;
    }

    /** MOVE 日志节流（16ms 一帧，逐条打会刷爆 logcat）。 */
    private static long lastMoveLogAt;

    /** 读系统属性（A/B 开关用；读不到就返回默认值）。 */
    private static int sysPropInt(String key, int def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, String.valueOf(def));
            return Integer.parseInt(String.valueOf(v));
        } catch (Throwable t) {
            return def;
        }
    }

    /** 读系统属性字符串（per-App 列表用）。 */
    private static String sysPropStr(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            return String.valueOf(get.invoke(null, key, def));
        } catch (Throwable t) {
            return def;
        }
    }

    private static MotionEvent buildMouseEvent(int displayId, int a, float x, float y,
                                              int buttonState, int metaState,
                                              MotionEvent.PointerProperties pp,
                                              MotionEvent.PointerCoords pc,
                                              long downTime, long now, int source) {
        MotionEvent ev = MotionEvent.obtain(
                downTime, now, a, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                metaState, buttonState,
                1f, 1f, 0, 0,
                source, 0);
        setDisplay(ev, displayId);
        return ev;
    }

    // -------------------------------------------------------------- 触摸

    /**
     * 触摸事件（DOWN/MOVE/UP）。绝大多数 Android App 是触摸型，
     * 用 SOURCE_TOUCHSCREEN 注入它们才会正常响应、才有按下反馈、拖拽才顺。
     */
    static boolean touch(int displayId, int action, float x, float y, long downTime) {
        int a = action == 0 ? MotionEvent.ACTION_DOWN
                : action == 1 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_UP;
        long now = SystemClock.uptimeMillis();
        long down = downTime <= 0 ? now : downTime;
        int mode = ctorMode();

        if (mode == 2) {
            // 点击用 shell 的 `input tap`（原子 DOWN+UP）；一出现 MOVE 说明是拖动，降级为注入
            if (a == MotionEvent.ACTION_DOWN) {
                pendX = x; pendY = y; pendDown = down; pendInjecting = false;
                return true;
            }
            if (a == MotionEvent.ACTION_MOVE && !pendInjecting) {
                pendInjecting = true;
                injectTouchEvent(displayId, MotionEvent.ACTION_DOWN, pendX, pendY,
                        pendDown, now, mode);
            }
            if (a == MotionEvent.ACTION_UP && !pendInjecting) {
                return shellTap(displayId, x, y);
            }
        }

        return injectTouchEvent(displayId, a, x, y, down, now, mode);
    }

    private static boolean injectTouchEvent(int displayId, int a, float x, float y,
                                            long down, long now, int mode) {
        MotionEvent ev;
        if (mode >= 5) {
            // mode 5：完全照 `cmd input` —— DOWN/UP 的 downTime==eventTime==now、压力 1/0、
            // 真实 deviceId、WAIT_FOR_FINISH，且**不回收**事件对象
            long t = now;
            float pressure = (a == MotionEvent.ACTION_UP) ? 0f : 1f;
            ev = MotionEvent.obtain(t, t, a, x, y, pressure, 1f, 0, 1f, 1f, touchDeviceId(), 0);
            ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            setDisplay(ev, displayId);
            boolean isMove5 = (a == MotionEvent.ACTION_MOVE);
            boolean ok5 = sendKeep(ev, isMove5 ? 0 : 2);
            if (!isMove5) {
                Log.i(TAG, "touch " + (a == MotionEvent.ACTION_DOWN ? "DOWN" : "UP")
                        + " ctor=5 ok=" + ok5 + " dev=" + ev.getDeviceId()
                        + " at=" + Math.round(x) + "," + Math.round(y)
                        + " display=" + displayId);
            }
            return ok5;
        }
        if (mode >= 1) {
            // 对齐 `cmd input`（本机 /system/bin/input 就是这个脚本）：压力 UP=0，size/precision=1.0
            float pressure = (a == MotionEvent.ACTION_UP) ? 0f : 1f;
            int devId = (mode >= 3) ? touchDeviceId() : 0;      // mode 3/4：用真实触摸设备 id
            long evTime = (mode >= 4 && a == MotionEvent.ACTION_UP) ? down : now;  // mode 4：零时长
            ev = MotionEvent.obtain(down, evTime, a, x, y, pressure, 1f, 0, 1f, 1f, devId, 0);
        } else {
            // 旧行为：UP 的压力也是 1.0
            ev = MotionEvent.obtain(down, now, a, x, y, 0);
        }
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        setDisplay(ev, displayId);
        // DOWN/UP 必须同步（异步会被静默丢弃 → 手势失效）；MOVE 异步以免阻塞服务线程
        boolean isMove = (a == MotionEvent.ACTION_MOVE);
        final int dev = ev.getDeviceId();
        final float pr = ev.getPressure(0);
        int sendMode = isMove ? ((moveAsync && moveAsyncEnabled()) ? 0 : 1) : injectMode();
        if (a == MotionEvent.ACTION_DOWN) gestureMoves = 0;
        boolean ok = send(ev, sendMode);
        if (isMove) {
            gestureMoves++;
            if (logMove() && (gestureMoves <= 2 || gestureMoves % 8 == 0)) {
                Log.i(TAG, "touch MOVE #" + gestureMoves + " ok=" + ok + " mode=" + sendMode
                        + " at=" + Math.round(x) + "," + Math.round(y)
                        + " display=" + displayId);
            }
        }
        if (!isMove) {
            Log.i(TAG, "touch " + (a == MotionEvent.ACTION_DOWN ? "DOWN" : "UP")
                    + " ctor=" + mode + " imode=" + sendMode + " ok=" + ok
                    + " dev=" + dev + " p=" + pr
                    + " at=" + Math.round(x) + "," + Math.round(y)
                    + " display=" + displayId + " down=" + (now - down) + "ms");
        }
        return ok;
    }

    /** 同 {@link #send}，但**不回收**事件对象（实验：回收可能破坏派发器内部引用）。 */
    private static boolean sendKeep(android.view.InputEvent ev, int mode) {
        try {
            if (!available()) return false;
            Object r = inject.invoke(global, ev, mode);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            Log.w(TAG, "注入失败", t);
            return false;
        }
    }

    /** mode 3/4 用：找一个真实支持触摸屏的输入设备 id（同 {@code cmd input} 的做法）。 */
    private static int touchDeviceId() {
        try {
            for (int id : InputDevice.getDeviceIds()) {
                InputDevice d = InputDevice.getDevice(id);
                if (d != null && d.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)) return id;
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    /** 走 shell 的 `input -d <id> tap`：一个进程内完成 DOWN+UP，实测点击 100% 可靠。 */
    private static boolean shellTap(int displayId, float x, float y) {
        final String cmd = "input -d " + displayId + " tap "
                + Math.round(x) + " " + Math.round(y);
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            int rc = p.waitFor();
            Log.i(TAG, "touch shellTap rc=" + rc + " " + cmd);
            return rc == 0;
        } catch (Throwable t) {
            Log.w(TAG, "shellTap 失败: " + cmd, t);
            return false;
        }
    }

    /**
     * 多指触摸：一次事件带全部指针（双指缩放、多指手势）。
     *
     * <p>action：0=DOWN 1=MOVE 2=UP 3=POINTER_DOWN 4=POINTER_UP；
     * actionIndex 指明哪个指针变了，Android 要求写进 action 的高位
     * （{@code ACTION_POINTER_DOWN | (index << ACTION_POINTER_INDEX_SHIFT)}）。
     */
    static boolean touchMulti(int displayId, int action, int actionIndex,
                              int[] ids, float[] xs, float[] ys, long downTime) {
        if (ids == null || xs == null || ys == null || ids.length == 0) return false;
        int n = Math.min(ids.length, Math.min(xs.length, ys.length));
        if (n == 0) return false;
        long now = SystemClock.uptimeMillis();
        long down = downTime <= 0 ? now : downTime;

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = ids[i];
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[i] = pp;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = xs[i];
            pc.y = ys[i];
            pc.pressure = 1f;
            // scrcpy 不设置 size（PointerCoords 默认 0），这里也留 0，避免多一个未验证变量
        pc.size = 0f;
            coords[i] = pc;
        }

        int a;
        switch (action) {
            case 0: a = MotionEvent.ACTION_DOWN; break;
            case 1: a = MotionEvent.ACTION_MOVE; break;
            case 2: a = MotionEvent.ACTION_UP; break;
            case 3:
                a = MotionEvent.ACTION_POINTER_DOWN
                        | (Math.max(0, Math.min(n - 1, actionIndex))
                        << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            case 4:
                a = MotionEvent.ACTION_POINTER_UP
                        | (Math.max(0, Math.min(n - 1, actionIndex))
                        << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            default: return false;
        }

        MotionEvent ev = MotionEvent.obtain(down, now, a, n, props, coords,
                0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        setDisplay(ev, displayId);
        // 多指事件必须同步：异步丢一条 POINTER_UP，guest 就会一直以为还有手指按着
        boolean ok = send(ev, 1);
        Log.i(TAG, "touchMulti act=" + action + " idx=" + actionIndex + " n=" + n
                + " ids=" + java.util.Arrays.toString(ids)
                + " ok=" + ok + " display=" + displayId);
        return ok;
    }

    // -------------------------------------------------------------- 键盘

    /** action: 0=down 1=up */
    static boolean key(int displayId, int keyCode, int metaState, int action) {
        int a = action == 0 ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(now, now, a, keyCode, 0, metaState, 0,
                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        setDisplay(ev, displayId);
        boolean ok = send(ev, 0);
        if (action == 0) {
            // 修饰键（CTRL/ALT/SHIFT/META）要额外维护
            return ok;
        }
        return ok;
    }
}
