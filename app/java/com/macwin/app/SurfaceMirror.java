package com.macwin.app;

import android.graphics.Canvas;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

/**
 * V5 默认传输（{@code frame_transport=surface_texture}）：虚拟屏的**输出就是 TextureView 的
 * SurfaceTexture**，画面经 SurfaceFlinger → HWUI 直接合成，App 进程不碰像素。
 *
 * <pre>
 *   shell uid: VirtualDisplay(TRUSTED) ──GPU 合成──▶ Surface(BufferQueue) ──HWUI──▶ TextureView
 *                        ▲ 控制面走 AIDL（建屏/换 Surface/启动/注入），没有 JPEG、没有 TCP 帧
 * </pre>
 *
 * 与回滚分支 {@link GuestMirror}（TCP + JPEG）的区别只在"帧怎么到屏幕上"；
 * 建屏/启动/救逃逸都在 {@code shell} 侧（{@link com.macwin.app.server.GuestUserService}）。
 *
 * <p>输入：AIDL 只有 {@code injectTouch}/{@code injectKey}，所以
 * <ul>
 *   <li>真实拖动（DOWN/MOVE/UP）→ {@code injectTouch}（快路径）</li>
 *   <li>合成的 tap/swipe/滚轮 → shell 的 {@code input -d <id> ...}（实测 100% 可靠的原子事件）</li>
 * </ul>
 * 滚轮目前只能这样近似 —— {@code IGuestService} 还没有 injectMouse，见 v5-report 未解风险。
 */
final class SurfaceMirror implements Mirror, GuestInput, GuestServiceClient.ScreenListener {

    private static final String TAG = "MacDesk";
    /** 合成点击的按下时长：太短会被部分 App 当噪声丢掉（ticket01 实测）。 */
    private static final long TAP_HOLD_MS = 20L;

    private final GuestServiceClient client;
    private final int screenId;
    /** 当前 VD 像素（窗口跟随）：resize 会改，所以不能 final。 */
    private int w, h;
    private final String pkg;
    private final String activity;
    private final String label;
    private final Runnable invalidate;
    private final Handler main = new Handler(Looper.getMainLooper());

    private int dpi;
    private Surface surface;
    private volatile int displayId = -1;
    private volatile long lastFrameAt;
    private volatile String status = "正在准备纹理虚拟屏…";
    private volatile String error = "";
    private boolean started;
    private int retries;

    /** 该 App 所在的 Android 用户（应用分身 != 0），启动/停止/救援都要带上。 */
    private final int userId;

    SurfaceMirror(GuestServiceClient client, int screenId, String pkg, String activity,
                  String label, int w, int h, int dpi, Runnable invalidate) {
        this(client, screenId, pkg, activity, label, w, h, dpi, invalidate, 0);
    }

    SurfaceMirror(GuestServiceClient client, int screenId, String pkg, String activity,
                  String label, int w, int h, int dpi, Runnable invalidate, int userId) {
        this.userId = userId;
        this.client = client;
        this.screenId = screenId;
        this.pkg = pkg;
        this.activity = activity;
        this.label = label;
        this.w = w;
        this.h = h;
        this.dpi = dpi;
        this.invalidate = invalidate;
    }

    int screenId() {
        return screenId;
    }

    /** 当前虚拟屏 displayId（建屏前 -1）。 */
    int displayId() {
        return displayId;
    }

    String error() {
        return error;
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    public void start(int w, int h, int dpi, boolean publicDisplay) {
        if (started) return;
        started = true;
        this.dpi = dpi;
        ensureDisplay("start");
    }

    /** 传/换输出 Surface。Surface 由 {@link VirtualAppDisplay} 持有，这里只借用。 */
    void setSurface(Surface s) {
        surface = s;
        if (!started) return;
        // 挂起的屏在控制面重启后服务端已经没了：不能只 setSurface（会变成永远黑屏），必须重建
        if (displayId >= 0 && client.serverHas(screenId)) {
            client.setSurface(screenId, s);
            status = "VD#" + displayId + " · " + w + "×" + h + " · " + dpi + "dpi · 纹理";
            Log.i(TAG, "纹理屏恢复输出 display=" + displayId + " (" + label + ")");
            kickIfNoFrame();
        } else {
            boolean lost = displayId >= 0;   // 之前有屏，现在服务端没了（控制面重启过）
            if (lost) Log.w(TAG, "挂起屏的虚拟屏已不在，重建 (" + label + ")");
            displayId = -1;
            ensureDisplay(lost ? "resume" : "setSurface");
        }
    }

    void clearSurface() {
        surface = null;
        client.clearSurface(screenId);
        lastFrameAt = 0L;
    }

    /**
     * 新接上的 Surface 有时拿不到第一帧（App 画面静止时 SurfaceFlinger 不出新 buffer）。
     * 500ms 内没帧就重设一次 Surface 逼一次合成。已经有帧的屏不会触发。
     */
    private void kickIfNoFrame() {
        main.postDelayed(() -> {
            if (started && lastFrameAt == 0L && surface != null && surface.isValid()) {
                Log.i(TAG, "接上新 Surface 后 500ms 无帧，重设一次 Surface (" + label + ")");
                client.setSurface(screenId, surface);
            }
        }, 500L);
    }

    /**
     * 关窗挂起：输出**不解绑**（解绑再装会让 SurfaceFlinger 停止给这块屏出新 buffer → 黑窗），
     * 只把状态记成挂起，让控制面重启时不要重放这块屏。
     */
    void suspend() {
        status = "已挂起（进程/虚拟屏/输出保留）";
        client.suspend(screenId);
        Log.i(TAG, "纹理屏挂起 id=" + screenId + " display=" + displayId + " (" + label + ")");
    }

    void resume() {
        client.resume(screenId);
    }

    /** 建屏（幂等）。服务/纹理任一没就绪就等下一次触发。 */
    private void ensureDisplay(String why) {
        Surface s = surface;
        if (s == null || !s.isValid()) {
            Log.i(TAG, "纹理屏等待槽位: " + label + "（" + why + "）");
            return;
        }
        if (!client.isConnected()) {
            client.bind();
            status = "等待 Shizuku 控制面…";
            // Shizuku 是异步就绪的：应用刚起来时 bind() 可能直接被拒，必须自己重试
            if (retries++ < 25) main.postDelayed(() -> ensureDisplay("retry " + retries), 400L);
            return;
        }
        retries = 0;
        // ★ 幂等闸门：建屏有多个触发点（attachGuestSurface / onServiceState 重连对齐 / 连接前
        // 排的 retry 定时器），它们会先后到达。没有这道闸门时同一块屏会被 createDisplay 两次，
        // 多出的一块 VirtualDisplay 没人消费 → 黑屏 + 泄漏（实测日志：display=264 与 265 同时存在）。
        if (displayId >= 0 && client.serverHas(screenId)) {
            Log.i(TAG, "纹理屏已存在，跳过重复建屏 id=" + screenId + " display=" + displayId
                    + " (" + label + ", " + why + ")");
            return;
        }
        int did = client.createDisplay(screenId, w, h, dpi, pkg, activity, s);
        if (did >= 0) {
            displayId = did;
            // 建屏成功后把键盘通道补推一次：setKeyMode 在 mirror 刚创建时发过，但那时屏还没建，
            // 服务端 get(id) 拿不到 → 丢了。不补推的话「注入（默认）」会被 uhid 键盘抢走。
            client.setKeyMode(screenId, keyMode);
            // 建屏成功后显式拉起（带 userId：应用分身在自己的 Android 用户里，必须 --user）
            client.launch(screenId, pkg, activity, userId);
            status = "VD#" + did + " · " + w + "×" + h + " · " + dpi + "dpi · 纹理";
            Log.i(TAG, "纹理屏已建: id=" + screenId + " display=" + did
                    + " " + w + "x" + h + "@" + dpi + " (" + label + ", " + why + ")");
        } else {
            error = "建屏失败（控制面未连接？）";
            Log.w(TAG, "纹理屏建屏失败 id=" + screenId + " (" + label + ", " + why + ")");
        }
    }

    /** 纹理侧每收到一帧（由 window layer 的 onSurfaceTextureUpdated 调用）。 */
    void onTextureFrame() {
        if (lastFrameAt == 0L) {
            Log.i(TAG, "首个纹理帧到达 (" + label + ", display=" + displayId + ")");
            if (invalidate != null) invalidate.run();
        }
        lastFrameAt = android.os.SystemClock.elapsedRealtime();
    }

    @Override
    public boolean hasFrame() {
        return lastFrameAt != 0L;
    }

    @Override
    public void drawInto(Canvas c, RectF slot) {
        // 纹理模式：内容由 TextureView 自己上屏，canvas 上一个像素都不画
    }

    @Override
    public String describe() {
        return status;
    }

    @Override
    public void setSize(int w, int h) {
        resize(w, h, dpi);
    }

    @Override
    public void setDpi(int dpi) {
        resize(w, h, dpi);
    }

    /**
     * 几何变更的唯一出口：**一次 AIDL resize 同时换宽高与密度**（VirtualDisplay.resize 是原子的），
     * 不再像过去那样 ensureDisplay 重建屏。
     *
     * <p>挂起中（{@code client.isSuspended}）只记字段不发命令 —— 挂起屏在控制面重启时不会被重放，
     * 现在发过去会和记录对不上；恢复时（{@link #resume}/{@link #setSurface}）再用最新几何。
     */
    void resize(int w, int h, int dpi) {
        boolean changed = w != this.w || h != this.h || dpi != this.dpi;
        this.w = w;
        this.h = h;
        this.dpi = dpi;
        status = "VD#" + displayId + " · " + w + "×" + h + " · " + dpi + "dpi · 纹理";
        if (!changed) return;
        if (displayId < 0) {
            Log.i(TAG, "纹理屏尚未建屏，只记几何 id=" + screenId + " " + w + "x" + h + "@" + dpi
                    + " (" + label + ")");
            return;
        }
        if (client.isSuspended(screenId)) {
            Log.i(TAG, "纹理屏挂起中，只记几何 id=" + screenId + " " + w + "x" + h + "@" + dpi
                    + "（恢复后生效） (" + label + ")");
            return;
        }
        boolean ok = client.resize(screenId, w, h, dpi);
        Log.i(TAG, "纹理屏 resize id=" + screenId + " " + w + "x" + h + "@" + dpi
                + " display=" + displayId + " ok=" + ok + " (" + label + ")");
    }

    @Override
    public void release() {
        client.unwatch(screenId);
        client.destroy(screenId);
        started = false;
        displayId = -1;
        lastFrameAt = 0L;
    }

    // ------------------------------------------------ GuestServiceClient.ScreenListener

    @Override
    public void onServiceState(boolean connected, int generation) {
        if (!connected) {
            displayId = -1;
            status = "控制面断开，正在重连…";
            return;
        }
        if (client.isSuspended(screenId)) {
            // 挂起屏不跟着重连重放（重放会在没有 Surface 时建出一块黑屏）
            status = "已挂起（控制面重启，恢复窗口时重建）";
            Log.i(TAG, "挂起屏 " + screenId + " 控制面重启 generation=" + generation + "，保持挂起");
            return;
        }
        // 服务端已按记录重放过这块屏（surface 由 client 缓存），displayId 直接对齐，别重复建屏
        int did = client.displayIdOf(screenId);
        if (did >= 0) {
            displayId = did;
            status = "VD#" + did + " · " + w + "×" + h + " · " + dpi + "dpi · 纹理";
            Log.i(TAG, "纹理屏重连对齐 display=" + did + " (" + label + ", gen=" + generation + ")");
        } else if (displayId < 0) {
            ensureDisplay("reconnect gen=" + generation);
        }
    }

    @Override
    public void onSurfaceDropped(int id) {
        Log.w(TAG, "纹理屏 " + id + " 的 Surface 已失效，重新上传");
        Surface s = surface;
        if (s != null && s.isValid()) client.setSurface(id, s);
    }

    // ------------------------------------------------------------ 输入

    /**
     * 点击（DOWN→UP 且没有拖动）是否改走 shell 的 {@code input -d <id> tap}。
     *
     * <p>实测（realme RMX3841 / HyperOS，2026-11-23，见
     * {@code .pi/specs/macdesk-input-loss/evidence/wechat-click-ab.sh}）：
     * 同一个坐标、同一个窗口，binder 注入的 DOWN/UP（{@code injectInputEvent}）在微信上
     * **严格交替生效**（点一次中、下一次不中）；把同样的 DOWN/UP 改走 {@code cmd input} 路线就 100% 生效。
     * 两者事件属性（压力/deviceId/pressure/时长/同步模式/回收）逐一对齐后依旧如此，
     * 且鼠标注入（{@code injectMouse}）完全正常 —— 所以认定是 HyperOS 对
     * “客户端 binder 注入的触摸”的差异化处理，而不是我们的事件内容。
     *
     * <p>{@code debug.macdesk.tap_route=inject} 可切回纯注入（A/B 用）。
     */
    static boolean shellTapEnabled() {
        long now = android.os.SystemClock.uptimeMillis();
        if (tapRouteCache != null && now - tapRouteAt < 1000L) return tapRouteCache;
        // 默认：API 34+ 注入已可靠（虚拟屏开了 OWN_FOCUS，输入焦点不再每次被搬走）→ 走注入，
        // 屏幕跟随手指、无进程开销；API < 34 没有 OWN_FOCUS，注入的点击会隔一次失效 → 走 shell tap。
        boolean v = android.os.Build.VERSION.SDK_INT < 34;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            get.setAccessible(true);
            Object r = get.invoke(null, "debug.macdesk.tap_route",
                    android.os.Build.VERSION.SDK_INT < 34 ? "shell" : "inject");
            v = !"inject".equals(String.valueOf(r));
        } catch (Throwable ignore) {
        }
        tapRouteAt = now;
        tapRouteCache = v;
        return v;
    }

    private static Boolean tapRouteCache;
    private static long tapRouteAt;

    /** 点击候选：DOWN 先不注入，UP 时若没拖过就整段交给 shell tap（零时长、原子、100% 生效）。 */
    private boolean tapCandidate;
    private float tapX, tapY;

    @Override
    public void touch(int action, float x, float y, long downTime) {
        if (!shellTapEnabled() || mousePassthrough) {
            client.injectTouch(screenId, action, x, y, downTime);
            return;
        }
        if (action == 0) {
            // 按下先攒着：点击走 shell，拖动在第一个 MOVE 时补发 DOWN
            tapCandidate = true;
            tapX = x;
            tapY = y;
            return;
        }
        if (action == 1) {
            if (tapCandidate) {
                tapCandidate = false;
                client.injectTouch(screenId, 0, tapX, tapY, downTime);   // 补 DOWN，接上拖动
            }
            client.injectTouch(screenId, 1, x, y, downTime);
            return;
        }
        // UP
        if (tapCandidate) {
            tapCandidate = false;
            float slop = 8f;
            if (Math.abs(x - tapX) <= slop && Math.abs(y - tapY) <= slop) {
                shellInput("tap " + Math.round(tapX) + " " + Math.round(tapY));
                Log.i(TAG, "点击走 shell tap " + Math.round(tapX) + "," + Math.round(tapY)
                        + " id=" + screenId + " display=" + displayId);
                return;
            }
            client.injectTouch(screenId, 0, tapX, tapY, downTime);        // 超过阈值 = 拖动
        }
        client.injectTouch(screenId, 2, x, y, downTime);
    }

    @Override
    public void touchMulti(int action, int actionIndex, int[] pointerIds,
                           float[] xs, float[] ys, long downTime) {
        // 多指必须走注入（shell 的 `input` 没有多指能力），所以这里不看 shellTapEnabled()
        tapCandidate = false;
        client.injectTouchMulti(screenId, action, actionIndex, pointerIds, xs, ys, downTime);
    }

    @Override
    public void tap(float x, float y) {
        final long t = android.os.SystemClock.uptimeMillis();
        client.injectTouch(screenId, 0, x, y, t);
        main.postDelayed(() -> client.injectTouch(screenId, 2, x, y, t), TAP_HOLD_MS);
    }

    @Override
    public void swipe(float x1, float y1, float x2, float y2, int durMs) {
        shellInput("swipe " + Math.round(x1) + " " + Math.round(y1) + " "
                + Math.round(x2) + " " + Math.round(y2) + " " + Math.max(60, durMs));
    }

    /** 「真鼠标直通」（per-app 开关，见设置面板「输入方式」）。 */
    private volatile boolean mousePassthrough;

    @Override
    public void setMousePassthrough(boolean on) {
        if (mousePassthrough == on) return;
        mousePassthrough = on;
        Log.i(TAG, "鼠标直通=" + on + " id=" + screenId + " (" + label + ")");
    }

    @Override
    public void mouse(int action, float x, float y, int buttonState, int meta,
                      float vscroll, float hscroll) {
        // ★ 鼠标直通：hover / move / up / 滚轮 全都按**真鼠标**注入（AIDL injectMouse）。
        //   触摸模式（默认）下只能降级：hover 丢弃、按下当触摸、滚轮用合成滑动近似。
        if (mousePassthrough) {
            boolean ok = client.injectMouse(screenId, action, x, y, buttonState, meta, vscroll, hscroll);
            if (action != 0 && action != 3) {
                Log.i(TAG, "mouse 直通 act=" + action + " btn=0x" + Integer.toHexString(buttonState)
                        + " ok=" + ok + " id=" + screenId);
            }
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        switch (action) {
            case 1:   // down
                client.injectTouch(screenId, 0, x, y, now);
                break;
            case 2:   // up
                client.injectTouch(screenId, 2, x, y, now);
                break;
            case 4: {
                // ★ 滚轮必须发**真正的 ACTION_SCROLL**（AIDL injectMouse 早就支持 action=4）。
                //   以前这里用 `input -d <id> swipe` 近似：既慢（每滚一格起一个 shell 进程 + 120ms 滑动），
                //   语义也不对 —— SCROLL 的 AXIS_VSCROLL 正值是"内容上滚"，而 swipe 是靠手指方向表达，
                //   两者约定相反，于是"滚轮方向"这个设置看起来时灵时不灵。
                //   现在统一走 SCROLL，"滚轮方向"就是单纯把 vs/hs 取反，行为可预期。
                boolean ok = client.injectMouse(screenId, 4, x, y, 0, meta, vscroll, hscroll);
                Log.i(TAG, "滚轮注入 id=" + screenId + " vs=" + vscroll + " hs=" + hscroll
                        + " ok=" + ok);
                break;
            }
            default:  // hover/move：VD 里没有指针，忽略
                break;
        }
    }

    // ------------------------------------------------ 真鼠标(uhid) / 键盘通道 / 通知栏

    /** uhid 不可用时退回 injectMouse 的绝对锚点与按钮位（宿主只给相对增量）。 */
    private float uhidFallbackX = -1f, uhidFallbackY = -1f;
    private int uhidFallbackButtons;
    private boolean uhidFallbackLogged;
    /** 键盘通道（0=注入 1=uhid）：建屏晚于 setKeyMode 时要补推，所以得记住。 */
    private volatile int keyMode;

    @Override
    public void mouseUhid(int buttons, float dx, float dy, float vscroll, float hscroll) {
        if (client.injectMouseUhid(screenId, buttons, dx, dy, vscroll, hscroll)) return;
        // ★ 这块屏没有 uhid 鼠标（debug.macdesk.uhid=0 / 建设备失败）→ **必须退回** injectMouse，
        //   否则「真鼠标」这一档完全没有鼠标。宿主只给相对增量，所以这里自己维护绝对锚点
        //   （首次落在屏中心）；这是兜底路径，光标与宿主指针可能有偏差，但至少可用。
        if (!uhidFallbackLogged) {
            uhidFallbackLogged = true;
            Log.w(TAG, "uhid 鼠标不可用 fallback=injectMouse id=" + screenId + " (" + label + ")");
        }
        if (uhidFallbackX < 0f) {
            uhidFallbackX = w / 2f;
            uhidFallbackY = h / 2f;
        }
        uhidFallbackX = Math.max(0f, Math.min(w - 1f, uhidFallbackX + dx));
        uhidFallbackY = Math.max(0f, Math.min(h - 1f, uhidFallbackY + dy));
        if (vscroll != 0f || hscroll != 0f) {
            client.injectMouse(screenId, 4, uhidFallbackX, uhidFallbackY, buttons, 0,
                    vscroll, hscroll);
        } else if (buttons != uhidFallbackButtons) {
            // 按钮位变了：新按下的键 → down（带新位图），否则是抬起
            int changed = buttons ^ uhidFallbackButtons;
            uhidFallbackButtons = buttons;
            client.injectMouse(screenId, (buttons & changed) != 0 ? 1 : 2,
                    uhidFallbackX, uhidFallbackY, buttons, 0, 0f, 0f);
        } else {
            client.injectMouse(screenId, 3, uhidFallbackX, uhidFallbackY, buttons, 0, 0f, 0f);
        }
    }

    @Override
    public void setMouseScheme(String scheme) {
        client.setMouseScheme(screenId, scheme);
        Log.i(TAG, "鼠标语义 id=" + screenId + " scheme=" + scheme + " (" + label + ")");
    }

    @Override
    public void setKeyMode(int mode) {
        keyMode = mode;
        client.setKeyMode(screenId, mode);
        Log.i(TAG, "键盘通道 id=" + screenId + " mode=" + mode
                + " uhid=" + (mode == 1 ? 1 : 0) + " (" + label + ")");
    }

    @Override
    public void notif() {
        client.notif(screenId);
        Log.i(TAG, "通知栏 id=" + screenId + " (" + label + ")");
    }

    @Override
    public void key(int code) {
        long now = android.os.SystemClock.uptimeMillis();
        client.injectKey(screenId, 0, code, 0);
        main.postDelayed(() -> client.injectKey(screenId, 1, code, 0), TAP_HOLD_MS);
        Log.i(TAG, "纹理屏按键 code=" + code + " at=" + now);
    }

    @Override
    public void keyInject(int action, int keyCode, int meta) {
        client.injectKey(screenId, action, keyCode, meta);
    }

    @Override
    public void sendAsync(boolean async) {
        // AIDL 注入是同步调用（服务端 InputInjector 直接返回），没有异步/同步两种模式
    }

    @Override
    public void relaunch() {
        if (displayId < 0) return;
        client.launch(screenId, pkg, activity, userId);
    }

    @Override
    public void stopApp() {
        ShizukuBridge.exec(() -> {
            String cmd = "am force-stop --user " + userId + " " + pkg;
            if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
        });
        Log.i(TAG, "停止 guest " + pkg);
    }

    /** shell 身份在 VD 上执行 {@code input}（合成 tap/swipe 的可靠路径）。 */
    private void shellInput(String args) {
        final int id = displayId;
        if (id < 0) {
            Log.w(TAG, "纹理屏未就绪，input 丢弃: " + args);
            return;
        }
        final String cmd = "input -d " + id + " " + args;
        ShizukuBridge.exec(() -> {
            if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
        });
    }
}