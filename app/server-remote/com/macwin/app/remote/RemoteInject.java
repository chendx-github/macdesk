package com.macwin.app.remote;

import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * 往指定 display 注入触摸/键盘（Qt 版 {@code Inject.java} 的最小裁剪，<b>去掉 uhid</b> —— 真键盘留给后续轮）。
 *
 * <p>为什么不用 {@code input -d}:每条 shell 命令要新起一个 JVM（实测 ~24.5ms/次）且不支持按键状态；
 * {@code injectInputEvent} 约 103µs/次。shell(uid 2000) 自带 INJECT_EVENTS。
 *
 * <p>Android 14+ 删了 {@code InputManager.getInstance()}，只能走 {@code InputManagerGlobal}（与 MacDesk
 * {@code server/InputInjector.java} 同一手法）。
 *
 * <p><b>覆盖清单</b>（T01.4 逐项核对，缺的才补）：
 * <ul>
 *   <li>右键：{@code mouse()} 的 {@code buttonState=BUTTON_SECONDARY} —— DOWN → BUTTON_PRESS（带 actionButton）
 *       → BUTTON_RELEASE → UP。不缺，本批次只把日志换成可 grep 的 {@code btn=SECONDARY}。</li>
 *   <li>滚轮：{@code mouse()} action 4 → {@code ACTION_SCROLL} + {@code AXIS_VSCROLL}（且先补一条 hover：
 *       ACTION_SCROLL 按“指针当前悬停的窗口”派发，没 hover 会被静默丢掉）。不缺，日志补 {@code axis=AXIS_VSCROLL}。</li>
 *   <li>多指：{@link #touchMulti}（一次事件带全部指针，action 高位带 index）。不缺，日志补 {@code ptrs=N}。</li>
 *   <li>文本：原来<b>完全没有</b>，本批次新增 {@link #text}（KeyCharacterMap 注入）。</li>
 * </ul>
 */
final class RemoteInject {

    private static final String TAG = "MacDeskRemote";

    private static Method inject;
    private static Object global;

    private static boolean available() {
        if (inject != null) return true;
        try {
            Class<?> c = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = c.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            global = getInstance.invoke(null);
            inject = c.getDeclaredMethod("injectInputEvent", android.view.InputEvent.class, int.class);
            inject.setAccessible(true);
            Log.i(TAG, "InputManagerGlobal ready=" + (global != null));
            return global != null;
        } catch (Throwable t) {
            Log.e(TAG, "拿不到 InputManagerGlobal（注入不可用）", t);
            return false;
        }
    }

    private static Method setDisplayId;

    private static void setDisplay(android.view.InputEvent ev, int displayId) {
        try {
            if (setDisplayId == null) {
                setDisplayId = android.view.InputEvent.class.getMethod("setDisplayId", int.class);
                setDisplayId.setAccessible(true);
            }
            setDisplayId.invoke(ev, displayId);
        } catch (Throwable t) {
            Log.w(TAG, "setDisplayId 失败 display=" + displayId, t);
        }
    }

    /**
     * 注入同步模式：{@code 0 = ASYNC}、{@code 1 = WAIT_FOR_RESULT}、{@code 2 = WAIT_FOR_FINISH}。
     *
     * <p>触摸固定用 <b>2</b>（与 {@code cmd input} 一致），与 MacDesk 本地
     * {@code app/java/com/macwin/app/server/InputInjector.java} 的真机结论保持一致：
     * 那里把 1 当 WAIT_FOR_FINISH 写死过，实机上 1 对触摸表现为「点一次生效、下一次不生效」，
     * 改成 2 才正常。这个坑很难在一屏无输出面时看出来（R3 的 TAP 恒定 ok=0），
     * 但 R4 一接上编码器输出面就会暴露成「远端触摸隔一次失效」，而且极易被误判成 ROM 问题。
     */
    private static final int MODE_WAIT_FOR_FINISH = 2;
    /** 异步：MOVE/hover/滚轮用（丢了下一帧就覆盖，不能让输入流线程等派发结果）。 */
    private static final int MODE_ASYNC = 0;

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

    /** 单击：DOWN 立刻跟一个同 downTime 的 UP（downTime 必须共用，否则 App 会当成两次独立手势）。 */
    static boolean tap(int displayId, float x, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        setDisplay(down, displayId);
        if (!send(down, MODE_WAIT_FOR_FINISH)) return false;
        MotionEvent up = MotionEvent.obtain(now, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, x, y, 0);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        setDisplay(up, displayId);
        return send(up, MODE_WAIT_FOR_FINISH);
    }

    /**
     * 一条手势的 downTime（按 display 缓存）。
     *
     * <p><b>宿主给的 downTime 不能直接用</b>：它是宿主设备的 {@code uptimeMillis}，两台机器的基准
     * 完全不同（实测传过来比本机 now 大 580 万毫秒，MotionEvent 的 downTime > eventTime 会让部分 App
     * 把整段手势当异常丢弃/当成“按了很久”）。R5 之前只有 {@code TAP}（服务端自己取 now）所以没暴露。
     *
     * <p>所以：DOWN 用<b>本机</b> now 并存下来，MOVE/UP 复用这个值 —— 手势“同一段”的语义保住了，
     * 时钟跨设备的问题没了。宿主的值只进日志（{@code host_down=}）。
     */
    private static final java.util.Map<Integer, Long> DOWN_TIMES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 本段手势里 MOVE 失败次数（只用来限流日志，见 touch）。 */
    private static int moveFails;

    private static long downTimeFor(int displayId, int action, long hostDown) {
        if (action == 0) {
            long now = SystemClock.uptimeMillis();
            DOWN_TIMES.put(displayId, now);
            moveFails = 0;
            return now;
        }
        Long cached = DOWN_TIMES.get(displayId);
        long down = cached == null ? SystemClock.uptimeMillis() : cached;
        if (action == 2) DOWN_TIMES.remove(displayId);
        return down;
    }

    /**
     * 触摸（DOWN/MOVE/UP）：action 与 AIDL {@code injectTouch} 同值（0=DOWN 1=MOVE 2=UP）。
     *
     * <p>同步模式按动作分开：DOWN/UP 必须 WAIT_FOR_FINISH（异步注入在输入队列满时会<b>静默丢事件</b>，
     * 丢一条 DOWN/UP 整段手势就错乱/无响应），MOVE 走 ASYNC（高频，丢掉无所谓，且不能阻塞输入流线程）。
     *
     * <p>压力：UP=0、其余 1（与 {@code cmd input} 一致）。UP 也带 1.0 压力时部分 App 会当成又按了一下。
     */
    static boolean touch(int displayId, int action, float x, float y, long downTime) {
        int a = action == 0 ? MotionEvent.ACTION_DOWN
                : action == 1 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_UP;
        long now = SystemClock.uptimeMillis();
        long down = downTimeFor(displayId, action, downTime);
        float pressure = a == MotionEvent.ACTION_UP ? 0f : 1f;
        MotionEvent ev = MotionEvent.obtain(down, now, a, x, y, pressure, 1f, 0, 1f, 1f, 0, 0);
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        setDisplay(ev, displayId);
        boolean ok = send(ev, a == MotionEvent.ACTION_MOVE ? MODE_ASYNC : MODE_WAIT_FOR_FINISH);
        if (a == MotionEvent.ACTION_MOVE) {
            // MOVE 的 ok=0 只是"这条事件没被任何窗口消费"（异步注入常见），必须是可见的：
            // 拖动变成"只有按下和抬起"这类故障全靠这一行定位。每段手势最多打一条。
            if (!ok && moveFails++ == 0) {
                Log.w(TAG, "touch display=" + displayId + " act=1 ok=0（本段手势首次 MOVE 未被消费）"
                        + " at=" + Math.round(x) + "," + Math.round(y));
            }
        } else {
            Log.i(TAG, "touch display=" + displayId + " act=" + action
                    + " at=" + Math.round(x) + "," + Math.round(y)
                    + " hold_ms=" + (now - down) + " host_down=" + downTime + " ok=" + ok);
        }
        return ok;
    }

    /**
     * 多指：一次事件带全部指针（双指缩放等）。
     *
     * <p>action 是 <b>MotionEvent 原值</b>：0=DOWN 1=MOVE 2=UP 5=POINTER_DOWN 6=POINTER_UP。
     * 宿主接口 {@code injectTouchMulti} 用的是 3=POINTER_DOWN / 4=POINTER_UP，<b>3→5、4→6 的换算
     * 只允许发生在宿主 {@code RemoteSession.touchMulti} 那一处</b>：服务端这里只认原值，不认识就回
     * false 并打日志 —— 两边各翻一次等于没翻，而且会变成“双指永远只有一根手指”的静默故障。
     */
    static boolean touchMulti(int displayId, int action, int actionIndex,
                              int[] ids, float[] xs, float[] ys, long downTime) {
        if (ids == null || xs == null || ys == null) return false;
        int n = Math.min(ids.length, Math.min(xs.length, ys.length));
        if (n == 0) return false;
        int a;
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_UP:
                a = action;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP:
                // actionIndex 必须写进 action 高位，否则派发器不知道是哪个指针变了
                a = action | (Math.max(0, Math.min(n - 1, actionIndex))
                        << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            default:
                Log.w(TAG, "touchMulti 拒绝原因=action 不是 MotionEvent 原值 action=" + action
                        + "（协议只收 0/1/2/5/6）");
                return false;
        }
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
            pc.size = 1f;
            coords[i] = pc;
        }
        long now = SystemClock.uptimeMillis();
        long down = downTimeFor(displayId, action == 2 ? 2 : (action == 0 ? 0 : 1), downTime);
        MotionEvent ev = MotionEvent.obtain(down, now, a, n, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        setDisplay(ev, displayId);
        // 多指必须同步：异步丢一条 POINTER_UP，屏上就一直以为还有手指按着（之后所有触摸都变成多指手势）
        boolean ok = send(ev, MODE_WAIT_FOR_FINISH);
        Log.i(TAG, "touchMulti display=" + displayId + " act=" + action + " frameAct=" + a
                + " idx=" + actionIndex + " ptrs=" + n
                + " ids=" + java.util.Arrays.toString(ids) + " ok=" + ok);
        return ok;
    }

    /** 记录鼠标当前按下的键：抬起事件要把它回填进 actionButton。 */
    private static int lastMouseButtons;
    /** 本次鼠标手势的 downTime（uptimeMillis 基准）；手势结束清零。见 mouse() 里"downTime 恒定"。 */
    private static long lastMouseDown;

    private static Method setActionButton;

    /** {@code MotionEvent.setActionButton} 是隐藏 API（右键/中键靠它表达“哪一个键变了”）。 */
    private static void setActionButton(MotionEvent ev, int button) {
        try {
            if (setActionButton == null) {
                setActionButton = MotionEvent.class.getMethod("setActionButton", int.class);
                setActionButton.setAccessible(true);
            }
            setActionButton.invoke(ev, button);
        } catch (Throwable t) {
            Log.w(TAG, "setActionButton 失败 button=" + button, t);
        }
    }

    private static MotionEvent mouseEvent(int displayId, int a, float x, float y,
                                         int buttonState, int meta,
                                         float vscroll, float hscroll,
                                         long downTime, long now) {
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        // pressure：按下/拖动 = 1，抬起 = 0（与本机 InputInjector 一致）
        pc.pressure = (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_BUTTON_RELEASE)
                ? 0f : 1f;
        pc.size = 1f;
        // 方向：原样写进 AXIS_VSCROLL（正值 = 滚轮往外推 = 内容上滚），与本机 InputInjector 一致。
        // “滚轮方向”设置的取反发生在宿主 DesktopView.wheelSign()，这里再取反一次就会转两圈回到原点。
        if (vscroll != 0f) pc.setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        if (hscroll != 0f) pc.setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
        // ★ downTime 整个手势恒定（和本机 InputInjector 的那条修一致）：
        //   以前传 (now, now) 让每个事件的 downTime 都等于自己的 eventTime，
        //   拖动中每一帧都被当成"新手势"，VelocityTracker / 拖动阈值 / 长按全失效。
        MotionEvent ev = MotionEvent.obtain(downTime, now, a, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                meta, buttonState, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        setDisplay(ev, displayId);
        return ev;
    }

    /**
     * 鼠标：action 0=hover 1=down 2=up 3=move 4=scroll（与 AIDL {@code injectMouse} 同值）。
     *
     * <p>真鼠标的事件序列（AOSP 注释 + Chrome issue #3635）：按下 = DOWN → BUTTON_PRESS（带 actionButton），
     * 抬起 = BUTTON_RELEASE（带 actionButton）→（最后一个键）UP。只发 DOWN/UP 时
     * 浏览器里右键菜单/中键打开链接不工作 —— 本机 {@code InputInjector.mouse} 是同一结论。
     * 右键因此不需要单独一条命令：{@code buttonState=BUTTON_SECONDARY} 走同一序列，
     * 日志里用 {@code btn=SECONDARY} 让人一眼看到“这一下是右键”。
     */
    static boolean mouse(int displayId, int action, float x, float y, int buttonState, int meta,
                         float vscroll, float hscroll) {
        int a;
        switch (action) {
            case 0: a = MotionEvent.ACTION_HOVER_MOVE; break;
            case 1: a = MotionEvent.ACTION_DOWN; break;
            case 2: a = MotionEvent.ACTION_UP; break;
            case 3: a = MotionEvent.ACTION_MOVE; break;
            case 4: a = MotionEvent.ACTION_SCROLL; break;
            default:
                Log.w(TAG, "mouse 未知 action=" + action);
                return false;
        }
        final long now = SystemClock.uptimeMillis();
        // ★ downTime 恒定：手势开始时记一次，最后一个键抬起时清零。
        if (a == MotionEvent.ACTION_DOWN && lastMouseDown == 0L) lastMouseDown = now;
        final long downTime = lastMouseDown != 0L ? lastMouseDown : now;

        boolean ok;
        if (a == MotionEvent.ACTION_DOWN) {
            final boolean firstButton = (lastMouseButtons == 0);
            lastMouseButtons = buttonState;
            ok = true;
            if (firstButton) {
                // 只有第一个键才发 ACTION_DOWN（scrcpy 的 actionButton == buttons 判断）
                ok = send(mouseEvent(displayId, a, x, y, buttonState, meta, 0f, 0f,
                        downTime, now), MODE_ASYNC);
            }
            MotionEvent press = mouseEvent(displayId, MotionEvent.ACTION_BUTTON_PRESS,
                    x, y, buttonState, meta, 0f, 0f, downTime, now);
            setActionButton(press, buttonState);
            ok = send(press, MODE_ASYNC) && ok;
        } else if (a == MotionEvent.ACTION_UP) {
            int released = lastMouseButtons != 0 ? lastMouseButtons : buttonState;
            MotionEvent release = mouseEvent(displayId, MotionEvent.ACTION_BUTTON_RELEASE,
                    x, y, buttonState, meta, 0f, 0f, downTime, now);
            setActionButton(release, released);
            boolean releaseOk = send(release, MODE_ASYNC);
            // ★ 只有**最后一个键**松开（buttonState==0）才补 ACTION_UP：
            //   以前无条件补，多键场景下松开其中一个就把整条拖动截断了。
            final boolean lastButton = (buttonState == 0);
            lastMouseButtons = buttonState;
            if (lastButton) {
                ok = send(mouseEvent(displayId, a, x, y, buttonState, meta, 0f, 0f,
                        downTime, now), MODE_ASYNC) && releaseOk;
                lastMouseDown = 0L;
            } else {
                ok = releaseOk;
            }
        } else {
            if (a == MotionEvent.ACTION_SCROLL) {
                // ★ 滚轮必须先有 hover：ACTION_SCROLL 是按"鼠标指针当前悬停的窗口"派发的，
                //   指针从没进过这块屏时（全新会话/刚建屏）派发器找不到目标窗口，事件被静默丢掉
                //   而 injectInputEvent 仍回 true —— 症状就是"滚轮日志 ok=1 但画面一动不动"（R5 实测踩到）。
                send(mouseEvent(displayId, MotionEvent.ACTION_HOVER_MOVE, x, y, 0, meta, 0f, 0f,
                        downTime, now), MODE_ASYNC);
            }
            ok = send(mouseEvent(displayId, a, x, y, buttonState, meta, vscroll, hscroll,
                    downTime, now), MODE_ASYNC);
        }
        Log.i(TAG, "mouse display=" + displayId + " act=" + action
                + " btn=" + buttonName(buttonState) + " downTime=" + downTime
                + " dt=" + (now - downTime) + " ok=" + ok
                + " at=" + Math.round(x) + "," + Math.round(y));
        return ok;
    }

    /**
     * 把 {@code buttonState} 翻成可 grep 的短名：右键的验收断言是 {@code btn=SECONDARY}。
     *
     * <p>多键同时按下（如 0x3 = 左右一起）没有短名：保留十六进制，日志宁可难看也不要歧义。
     */
    private static String buttonName(int buttonState) {
        if (buttonState == 0) return "NONE";
        switch (buttonState) {
            case MotionEvent.BUTTON_PRIMARY:
                return "PRIMARY";
            case MotionEvent.BUTTON_SECONDARY:
                return "SECONDARY";
            case MotionEvent.BUTTON_TERTIARY:
                return "TERTIARY";
            case MotionEvent.BUTTON_BACK:
                return "BACK";
            case MotionEvent.BUTTON_FORWARD:
                return "FORWARD";
            default:
                return "0x" + Integer.toHexString(buttonState);
        }
    }

    static boolean key(int displayId, int action, int keyCode, int metaState, int repeat) {
        int a = action == 0 ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(now, now, a, keyCode, repeat, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        setDisplay(ev, displayId);
        Log.i(TAG, "key display=" + displayId + " keyCode=" + keyCode
                + " action=" + action + " repeat=" + repeat + " meta=" + metaState);
        return send(ev, 0);
    }

    /** {@link #text} 的返回值：有字符在这张 KeyCharacterMap 上没有键序列（CJK/emoji），一个事件都没注入。 */
    static final int TEXT_UNMAPPABLE = -2;

    /**
     * 一段文本 → 一串键盘事件（{@code TEXT <win> <b64utf8>}）。
     *
     * <p><b>为什么走 {@link KeyCharacterMap}</b>：设备侧只有 shell 身份下的 {@code injectInputEvent}，
     * 拿不到对端 App 的 InputConnection（那是 App 进程里的东西），也没有 uhid 虚拟键盘；
     * {@code KeyCharacterMap.load(VIRTUAL_KEYBOARD).getEvents()} 是唯一不依赖 App 配合的路。
     * 它会把需要 shift 的字符展开成「SHIFT down → 字符 down/up → SHIFT up」，所以直接按序注入即可。
     *
     * <p><b>CJK 会失败并且允许失败</b>：VIRTUAL_KEYBOARD 是一张美式 101 键表，中文/emoji 在这张表上
     * 根本没有键序列，{@code getEvents} 回 {@code null}。这里如实回 {@link #TEXT_UNMAPPABLE}，
     * 让控制面回 ERR —— 不假装注入过（假成功会让用户以为“发了但屏上什么都没出”是窗口坏了）。
     * 真中文输入要靠对端 IME，属于后续批次。
     *
     * @return 成功注入的 KeyEvent 条数（0 = 有键序列但没被任何窗口消费）；
     *         {@link #TEXT_UNMAPPABLE} = 有字符无法映射；-1 = 这台机器不支持 KeyCharacterMap
     */
    static int text(int displayId, String s) {
        if (s == null || s.isEmpty()) return -1;
        KeyEvent[] evs;
        try {
            KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
            evs = kcm.getEvents(s.toCharArray());
        } catch (Throwable t) {
            Log.e(TAG, "text 拿不到 KeyCharacterMap display=" + displayId
                    + " err=" + t.getClass().getSimpleName() + " " + RemoteMain.oneLine(t.getMessage()));
            return -1;
        }
        if (evs == null) {
            Log.w(TAG, "text 不可映射 display=" + displayId + " chars=" + s.length()
                    + " reason=key_charmap_unmappable（CJK/emoji 在 VIRTUAL_KEYBOARD 上没有键序列）");
            return TEXT_UNMAPPABLE;
        }
        int ok = 0;
        for (KeyEvent e : evs) {
            // getEvents 造出来的事件 source 可能是 0（SOURCE_UNKNOWN），派发器会当“无源”事件；
            // 补成 SOURCE_KEYBOARD 才和 key() 走的同一条键盘派发路。
            if (e.getSource() == 0) e.setSource(InputDevice.SOURCE_KEYBOARD);
            setDisplay(e, displayId);
            // 与 key() 同为异步：同一条输入队列保序，不用为每个字符等一次派发结果
            if (send(e, MODE_ASYNC)) ok++;
        }
        // 只记长度不记内容：这条链路会输密码
        Log.i(TAG, "text display=" + displayId + " chars=" + s.length()
                + " events=" + evs.length + " ok=" + ok);
        return ok;
    }
}
