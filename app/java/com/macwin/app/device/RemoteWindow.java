package com.macwin.app.device;

import com.macwin.app.remote.RemoteSession;

/**
 * 桌面上的**一个远端窗口**：{@link RemoteSession} 上的一个 winId + 它自己的 VD 几何。
 *
 * <p><b>一个设备一个 {@link RemoteSession}，窗口只占一个 winId</b> —— 这不是风格选择，是硬约束：
 * {@code RemoteSession.bind()} 会重推 dex 并 {@code start()} 设备侧进程（旧进程被替换），
 * 所以"每个窗口一个 session"= 开第二个窗口就把第一个窗口的 server 杀掉（画面永久黑、输入全丢）。
 * 改这里之前先读 {@code RemoteSession.bind()} 的注释。
 *
 * <p>为什么输入方法都在这里做一次 {@code bindWindow}：{@code Mirror}/{@code GuestInput} 是**单窗口**接缝，
 * 而 session 是一台设备多窗口；{@code RemoteSession} 故意不提供缺省窗口（绑错窗口只会"点了没反应"，
 * 日志里看不出来）。这里在每次调用前把"当前窗口"钉成自己，且只在值变化时才写（bindWindow 会打日志）。
 *
 * <p>本类不做线程调度：{@code touch*} 由 UI 线程调（RemoteSession 内部有单线程队列，UI 线程安全），
 * {@code close/suspend} 是控制面命令（socket 往返），必须在后台线程调 —— 由 {@code DeviceRegistry} 负责。
 * 唯一的例外是 RESIZE：它排在**本设备自己**的 resize 线程上（{@link DeviceLink#submitResize}），
 * 因为它是阻塞的编码器重建事务（100~500ms），既不能占绘制线程，也不能把别的设备堵住（spec §8.3）。
 */


public final class RemoteWindow implements com.macwin.app.GuestBackend {

    /**
     * 调试开关：把远端画面的旋转再叠加 180°。
     *
     * <p>为什么需要它：真机（Xiaomi Mi 5 / Android 8）实测远端画面**整体上下颠倒**，
     * 而对端 VD 的 {@code getRotation()} 报 0（host 的 {@code w.rot}=0），说明 180° 的翻转
     * 不出在 rotation 语义里。先用这个开关做 A/B：确认"是否只是一个固定 180°"，
     * 再决定是把它做成 auto（由服务端回报真实方向）还是按设备记配置。
     * 广播：{@code --ez remote_flip true}
     */
    public static volatile boolean flip180;

    /**
     * 所属设备的连接。为什么要回指：恢复（{@code DeviceLink.healIfNeeded}）以“设备”为单位重建会话，
     * 关窗要以“窗口”为单位从该设备的窗口表里摘掉自己。
     */
    final DeviceLink link;
    /**
     * <b>可变</b>：远端会话会被整条重建（见 {@link DeviceLink#healIfNeeded} 的注释 —— 任何人再
     * {@code bind()} 一次同一台设备都会把设备侧 server 换成新进程，旧 session 的 video/ctl/input 三条流
     * 全部 EOF）。重建后这里指向新 session，窗口的 winId 不变（只是要在新 server 上重开一次屏）。
     *
     * <p>为什么要 {@code volatile}：写方是 device-io 线程（{@link DeviceLink} 的 open/heal），
     * 读方还有**本设备的 resize 线程**（{@link #runResize} 用它做“应答属于哪个会话”的判定）——
     * 没有 happens-before 就可能把旧会话的 RESIZE 结果记到刚重建的窗口上。
     */
    private volatile RemoteSession session;
    public final int winId;

    /**
     * 视口填充：{@link #FILL_FIT} 等比留边（默认）/ {@link #FILL_CROP} 铺满裁切。
     *
     * <p>两者都**只改宿主侧几何**（{@code MacWindow.texGeom} 的 cover 参数 + 纹理摆放），
     * 不碰对端 VD —— 窗口只是视口（产品决定，见 {@code decision-d2.md} 与
     * {@code .wiki/subsystems/window-geometry.md}）。
     */
    public static final int FILL_FIT = 0;
    public static final int FILL_CROP = 1;

    /**
     * 服务端 VD 的像素尺寸/密度（对端那块屏的真实规格）。
     *
     * <p>两条会改它的路（{@link #setVdSpec} 统一入口）：
     * <ul>
     *   <li><b>RESIZE（LIVE）</b>：服务端真事务（新编码器 → 换输出面 → {@code vd.resize} → 重发 CSD），
     *       不重启 App；宿主侧拖角/改密度/改渲染缩放都走这条；</li>
     *   <li><b>受控 reopen（REOPEN）</b>：RESIZE 不可用（{@code debug.macdesk.remote_resize=0}
     *       或这个窗口的 RESIZE 已经失败过）时退回「停旧屏 → 新规格建屏 → 重新 am start」，
     *       对端 App 会被重启。</li>
     * </ul>
     * 面板行尾的「会重启该 App」标签就是这份能力表（{@link #caps()}）算出来的。
     */
    public volatile int vdW;
    public volatile int vdH;
    public volatile int dpi;
    /** 视口填充模式（UI 线程写、绘制线程读）。 */
    public volatile int fillMode = FILL_FIT;

    /** 鼠标动作（与 {@code GuestInput.mouse} 的约定一致：1=down 2=up 3=move）。 */
    private static final int MOUSE_DOWN = 1, MOUSE_UP = 2, MOUSE_MOVE = 3;
    /** 左键位（= MotionEvent.BUTTON_PRIMARY，与 {@code MouseBind.BTN_PRIMARY} 同值）。 */
    private static final int MOUSE_BTN_PRIMARY = 1;
    /**
     * 输入方式：0 = 触摸（默认）、1 = 注入鼠标（见 {@link #setMouseMode}）。
     *
     * <p>2（真鼠标 uhid）不开放：远端没有 uhid 通道，那一档点了也只会在本地兜底成 MOUSE，
     * 不如不给 —— 真正做不到的档位不该出现在面板上。
     */
    private volatile int mouseMode;

    /**
     * 锁定分辨率：true = 对端 VD 不跟窗口像素变（画面交给宿主缩放/裁切）。
     *
     * <p>默认 <b>false</b>（与本机 app_cfg 第 4 列的默认值一致）：关掉锁定后拖窗口才真改对端分辨率 ——
     * 这是"本机/远端逐行一致"里必须对齐的那一项（验收 A3）。为什么要去抖：每改一次尺寸，
     * 对端都要重建编码器（100~500ms 空窗），拖动中每帧都发等于把对端 App 反复重启。
     */
    private volatile boolean strictRes;

    /**
     * 这个 App 的屏幕档案（与本机 {@code VirtualAppDisplay.profile} 同一份数据）。
     *
     * <p><b>为什么远端也需要档案</b>：本机「锁定分辨率」的语义是 **VD = 档案本身**
     * （{@code VirtualAppDisplay.recomputeTarget} 的 strict 分支：不乘 k、不跟槽位、dpi 也取档案值），
     * 而远端原来只把 strict 当成“冻结当前尺寸”——于是一个开关在两个后端两种行为，
     * 面板上看着一样、实际表现不一致（用户 2026-11-28 报的就是这个）。
     * 现在两边同一个定义：锁定 = 对端 VD 回到档案 w×h@dpi。
     */
    private volatile com.macwin.app.ScreenProfile profile;

    /** 渲染缩放百分比：VD 像素 = 槽位像素 / zoom（与本机 {@code VirtualAppDisplay} 同一套公式）。 */
    private volatile int zoomPct = com.macwin.app.GuestBackend.ZOOM_DEFAULT;

    /**
     * {@link #zoomPct} 是否已由**开窗路径**（spec §8.1，{@code vd = 槽位/zoom}）定下来。
     *
     * <p>两路会置位：
     * <ul>
     *   <li>{@code debug.macdesk.remote_zoom_open=1}（默认）：开窗时就按配置 zoom 算好 VD，
     *       VD 与 zoom 从一开始就是一对，不存在"开窗后再反推/再 RESIZE"；</li>
     *   <li>回滚（=0）或第一帧反推：对端 VD 是 {@code DeviceLink} 按**设备规格**建的，与槽位无关，
     *       那就在第一帧按「现有 VD / 槽位」反推一次 —— 否则开窗 150ms 后就会立刻发一条 RESIZE：
     *       用户什么都没做，对端编码器就重建了一次（画面黑一下、App 重排一次）。</li>
     * </ul>
     */
    private boolean zoomSeeded;
    /** 最近一帧的槽位宽/高（{@link #effectiveZoom()} 与实际缩放用：宿主缩放 = 槽位/VD）。 */
    private volatile float lastSlotW = -1f, lastSlotH = -1f;

    /** 右键行为：{@link com.macwin.app.GuestBackend#RIGHT_BACK} / {@code RIGHT_PASSTHROUGH}。 */
    private volatile int rightClick = com.macwin.app.GuestBackend.RIGHT_BACK;

    /**
     * RESIZE 在这个窗口上失败过（设备侧回 ERR / 回滚失败 / 旧版 dex 没这条命令）。
     * 一旦置位，{@link #caps()} 立刻把 dpi/resize/zoom 降级成 {@code REOPEN} —— 能力表必须跟着事实走。
     */
    private volatile boolean resizeBroken;

    /**
     * 全屏状态（由 {@code DesktopView.syncRemoteFrame} 每帧告知，与本机 {@code VirtualAppDisplay.setMaximized} 同义）。
     *
     * <p>为什么远端也必须知道：本机全屏时 {@code effectiveZoom()} 会强制成 100%，
     * 于是 {@code VD = 槽位像素}（1:1 最清晰、且槽位比例 == VD 比例 ⇒ 没有黑边也没有裁切）。
     * 远端原来不看这个标志，全屏时仍按用户设的 50% 算 → VD 是槽位的 2 倍像素、再被预算削或裁切，
     * 同一个动作在两边结果完全不同。
     */
    private volatile boolean maximized;

    /**
     * 宿主像素预算（= 当前主屏实际像素，见 {@code DesktopView.budgetPx()}）。
     *
     * <p>与本机 {@code VirtualAppDisplay.setPixelBudgetPx} 同一个量、同一条规则：
     * "跟随窗口"模式下 VD 像素不超过它（同一个系数作用在两轴，比例不变），
     * 超出的像素永远显示不出来，只是白烧编码/解码/合成。锁定分辨率（strict）不受它约束。
     */
    private volatile long pixelBudget;
    /** 最近一次几何是否吃满预算（面板「触顶」标记，语义同本机 {@code VirtualAppDisplay.capped()}）。 */
    private volatile boolean capped;

    /** 视口跟随的去抖：目标尺寸连续 {@link #RESIZE_DEBOUNCE_MS} 不变才真发 RESIZE。 */
    private static final long RESIZE_DEBOUNCE_MS = 150L;
    private int pendingW, pendingH, pendingDpi;
    /** "触顶"日志只打一次（layout 每帧都跑，逐帧打会把 logcat 淹掉）。 */
    private boolean capLogged;
    private long pendingSinceMs;
    /**
     * “旋转中冻结几何”的日志是否已打过。
     *
     * <p>为什么需要：{@link #layout} 每帧都被调（绘制链），逐帧打一行会把 logcat 淹掉；
     * 但这条跳过必须**可 grep**（否则用户看到“横屏后拖窗口不改分辨率”时无处可查）。
     */
    private boolean resizeSkipLogged;

    /**
     * 把一次 RESIZE 交给**这台设备自己的** resize 队列（spec §8.3，{@link DeviceLink#submitResize}）。
     *
     * <p>为什么不再用宿主级单线程：两台设备同时改分辨率时会被排成 A→B 的串行（总耗时 ≈ sum），
     * 而在用户看来那是两件互不相关的事。真正的串行约束只在**一条连接**内部（控制面是一问一答的
     * seq 协议），所以队列的粒度就是设备。{@code TOUCH}/{@code MOUSE} 走 {@code ROLE input} 独立流，
     * 不经过这条队列，也不拿 ctl 锁 → resize 再慢也不会顶住拖拽/悬停（{@code TAP}/{@code KEY}
     * 要应答，仍与控制面同队，见 {@code DeviceLink.submitResize} 的注释）。
     */
    void submitResize(int w, int h, int d) {
        link.submitResize(this, w, h, d);
    }

    /**
     * 宿主侧的开关（{@code debug.macdesk.remote_resize}，默认 1）：0 = 远端不尝试 RESIZE，
     * 直接退回 REOPEN。这是规格 §6 要求的回滚开关，读一次即可（改它要重启宿主）。
     */
    static final boolean RESIZE_ENABLED =
            com.macwin.app.GuestBackend.debugFlag("debug.macdesk.remote_resize", true);

    /**
     * 对端 VD 的显示旋转 0..3（后台线程轮询 {@code dumpsys display} 得到）。
     *
     * <p>宿主把 {@code MacWindow.rot} 设成这个值：显示（texGeom 的 rot）与输入换算
     * （{@code slotToVd}）读的是同一份 —— 否则「看到的」和「点到的」会差 90°。
     */
    public volatile int peerRot;
    public final RemoteApp app;
    /** 设备展示名（窗口标题后缀，用来区分两台设备上的同一个 App）。 */
    public final String device;

    RemoteWindow(DeviceLink link, RemoteSession session, int winId, int vdW, int vdH, int dpi,
                 RemoteApp app, String device) {
        this.link = link;
        this.session = session;
        this.winId = winId;
        this.vdW = vdW;
        this.vdH = vdH;
        this.dpi = dpi;
        this.app = app;
        this.device = device;
    }

    public String label() {
        return app.label;
    }

    public static String fillName(int mode) {
        return mode == FILL_CROP ? "crop" : "fit";
    }

    /** 切换视口填充（只改宿主侧几何，**不动 VD**；由 UI 线程调，下一帧生效）。 */
    public void setFillMode(int mode) {
        int m = mode == FILL_CROP ? FILL_CROP : FILL_FIT;
        if (m == fillMode) return;
        fillMode = m;
        android.util.Log.i("MacDesk", "remote: viewport fill win=" + winId + " pkg=" + app.pkg
                + " mode=" + fillName(m) + " vd=" + vdW + "x" + vdH + "（VD 未变，只改宿主侧几何）");
    }

    /** 对端旋转变化（后台轮询调）：返回 true = 值真的变了。 */
    public boolean setPeerRot(int rot) {
        if (rot < 0 || rot > 3 || rot == peerRot) return false;
        android.util.Log.i("MacDesk", "remote: peer rotation win=" + winId + " pkg=" + app.pkg
                + " rot=" + rot + " old=" + peerRot + " vd=" + vdW + "x" + vdH);
        peerRot = rot;
        return true;
    }

    /** 客户端 Surface（TextureView 的 SurfaceTexture 包出来的）：关窗/纹理销毁时必须 release。 */
    private android.view.Surface surface;
    /** 挂起请求的去重标志（syncRemoteGuest 每帧都跑，不能每帧发一条 CLOSE）。 */
    private boolean suspended;

    /**
     * Surface 交接专用线程。
     *
     * <p>为什么不能就在 UI 线程做：{@code setSurface} 里除了挂消费端，还会发一条
     * {@code KEYFRAME} 控制面命令（socket 写+读），在 TextureView 回调里直调就是
     * {@code NetworkOnMainThreadException}（R6 实测：只打一行 W，画面照样黑）。
     * 单线程而不是每回一个新线程：attach/detach 必须保序（先 detach 再 attach 新 Surface）。
     */
    private static final java.util.concurrent.ExecutorService SURFACE_IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "remote-surface");
                    t.setDaemon(true);
                    return t;
                }
            });

    /** 挂起/恢复命令专用线程（理由见 {@link #suspendBackend}）。 */
    private static final java.util.concurrent.ExecutorService SUSPEND_IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "remote-suspend");
                    t.setDaemon(true);
                    return t;
                }
            });
    /** 挂起线程读的"最新意图"（UI 线程写；{@link #wantSuspend} 已去重，不会抖）。 */
    private volatile boolean wantSuspended;

    /** 把解码器出口接到这块 Surface 上（TextureView 就绪时调）。 */
    public void attachSurface(final android.view.Surface s) {
        surface = s;
        SURFACE_IO.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    bind();
                    session.setSurface(winId, s);
                } catch (Throwable t) {
                    android.util.Log.w("MacDesk", "rdevice: attachSurface ok=0 winId=" + winId
                            + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                }
            }
        });
    }

    /** 纹理销毁/换 Surface：先解绑解码器出口，再放掉自己包的 Surface（漏掉会卡住 BufferQueue）。 */
    public void detachSurface() {
        final android.view.Surface old = surface;
        surface = null;
        SURFACE_IO.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    session.clearSurface(winId);
                } catch (Throwable ignore) {
                }
            }
        });
        if (old != null) {
            try {
                old.release();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 解码帧数（验收里 "rgbfps>0" 就是这个值的增量）。 */
    public long decodedFrames() {
        com.macwin.app.remote.H264VideoSink s = session.sink(winId);
        return s == null ? 0L : s.decodedFrames();
    }

    /**
     * 挂起意图去重：返回 true = 这一次需要真的发命令（状态变了），false = 不用再发。
     */
    public boolean wantSuspend(boolean on) {
        if (suspended == on) return false;
        suspended = on;
        wantSuspended = on;
        return true;
    }

    private void bind() {
        if (session.boundWindow() != winId) session.bindWindow(winId);
    }

    // ------------------------------------------------ GuestBackend：种类 / 能力 / 视口

    @Override
    public int kind() {
        return KIND_REMOTE;
    }

    @Override
    public String kindName() {
        return "remote";
    }

    @Override
    public int vdW() {
        return vdW;
    }

    @Override
    public int vdH() {
        return vdH;
    }

    @Override
    public int dpi() {
        return dpi;
    }

    /** 对端那块 VD 的 displayId（服务端回给我们的），&lt;0 = 还没建好。 */
    @Override
    public int displayId() {
        return session.displayIdOf(winId);
    }

    /**
     * 改密度（像素不变）：LIVE 走 {@code RESIZE}（服务端只调 {@code vd.resize} 的 dpi，不重建编码器），
     * 不可用时退回受控 reopen。见 {@link #setVdSpec}。
     */
    @Override
    public void setDpi(int d) {
        // 与本机 {@code setDpi} 一致：dpi 是**档案**的一项，改它就改档案（而不是只改一个字段）
        com.macwin.app.ScreenProfile p = profile;
        if (p != null) profile = p.withDpi(clampDpi(d));
        setVdSpec(vdW, vdH, clampDpi(d));
    }

    /**
     * 一次性改「分辨率 + 密度」：<b>唯一的规格入口</b>（面板三行、拖角跟随、调试广播都到这儿）。
     *
     * @see #resizeLive() 决定走 LIVE（{@code RESIZE}）还是 REOPEN（受控 reopen）
     */
    @Override
    public void setVdSpec(int w, int h, int d) {
        int nd = clampDpi(d);
        int[] c = clampSpec(w, h);
        if (c[0] == vdW && c[1] == vdH && nd == dpi) {
            android.util.Log.i("MacDesk", "remote: spec skip=1 win=" + winId
                    + " vd=" + vdW + "x" + vdH + "@" + dpi
                    + " req=" + w + "x" + h + "@" + nd + "（规格没变）");
            return;
        }
        if (resizeLive()) {
            requestResize(c[0], c[1], nd);
            return;
        }
        android.util.Log.i("MacDesk", "remote: spec path=REOPEN win=" + winId
                + " req=" + w + "x" + h + "@" + nd
                + " reason=" + (RESIZE_ENABLED ? "resize_failed_before" : "resize_disabled")
                + "（会重启该 App）");
        setSpec(c[0], c[1], nd);
    }

    /**
     * dpi 合法域：**必须与设备侧同一口径**（{@code RemoteScreen.clampDpi} = 72..640）。
     *
     * <p>为什么不是本机那套 72..960：对端 resize 会把自己的 dpi 夹到 640，宿主若允许更高，
     * 面板/日志却记着一个设备根本没生效的密度（历史上那类"日志与现实不一致"故障就是这么来的）。
     */
    private static int clampDpi(int d) {
        return Math.max(72, Math.min(640, d));
    }

    /** 对端 VD 的合法域（长边 ≤1600、像素 ≤2.2M、宽高偶数对齐），转出 {@link DeviceLink#clampSpec}。 */
    @Override
    public int[] clampVdSpec(int w, int h) {
        return clampSpec(w, h);
    }

    /** 标称规格 = 对端 VD 的真实像素（远端没有"档案 × k"这一层，两者同一个值）。 */
    @Override
    public int[] nominalVdSpec() {
        return new int[]{vdW, vdH};
    }

    @Override
    public boolean strictRes() {
        return strictRes;
    }

    /**
     * 锁定分辨率（面板 toggle）：关掉后对端 VD 跟着窗口像素走（见 {@link #layout}）。
     * 只改意图，不立刻发命令 —— 真正的 RESIZE 由下一帧 {@link #layout} 去抖后触发。
     */
    @Override
    public void setStrictRes(boolean on) {
        if (strictRes == on) return;
        strictRes = on;
        android.util.Log.i("MacDesk", "remote: 锁定分辨率 win=" + winId + " pkg=" + app.pkg
                + " strict=" + (on ? 1 : 0) + " vd=" + vdW + "x" + vdH + "@" + dpi
                + " zoom=" + zoomPct + "%");
        // 与本机 {@code flushNow()} 同一个语义：开关一拨就**立即**把 VD 改成对应规格，
        // 不能等下一帧 —— 远端 strict 时 layout() 是早退的（不跟槽位），等不到。
        if (on) {
            com.macwin.app.ScreenProfile p = profile;
            if (p != null) {
                android.util.Log.i("MacDesk", "remote: 锁定分辨率 → 回到档案 win=" + winId
                        + " spec=" + p.w + "x" + p.h + "@" + p.dpi);
                setVdSpec(p.w, p.h, p.dpi);
            }
        } else {
            // 解锁：立刻按「槽位 / zoom」重算一次（本机也是这么做的）
            if (lastSlotW > 0f) {
                submitSlotGeometry(lastSlotW, lastSlotH);
            }
        }
    }

    /**
     * 档案由宿主在开窗/恢复配置时注入（见 {@code DesktopView.spawnRemoteWindow}）。
     *
     * <p>★ 2026-11-29 parity：**dpi 也跟着档案走**，与本机 {@code VirtualAppDisplay} 完全一致
     * （那边 dpi 恒取自档案，"永不动态推导"）。以前远端 dpi 取的是**设备原生密度**缩放后的值
     * （15 Pro → 300/420/450），于是同一个窗口在本机是 740×1316@320（370×658dp），
     * 在远端是 740×1316@420（282×501dp）—— App 看到的逻辑空间小一圈、字更小、排版都不一样，
     * 而"分辨率/缩放/窗口大小"看日志却完全相同。这就是逐项对比里最隐蔽的一处差异。
     */
    public void setProfile(com.macwin.app.ScreenProfile p) {
        if (p == null) return;
        profile = p;
        if (p.dpi > 0 && p.dpi != dpi) {
            int old = dpi;
            dpi = clampDpi(p.dpi);
            android.util.Log.i("MacDesk", "remote: dpi 跟随档案 win=" + winId
                    + " pkg=" + app.pkg + " " + old + " -> " + dpi + "（local 同口径）");
            // 立刻提交一次（dpi-only resize 不重建编码器，代价很小）；
            // 之后 layout() 也会因为 dpi 不同而继续追。
            if (!strictRes && alive() && resizeLive()) {
                requestResize(vdW, vdH, dpi);
            }
        }
    }

    /** 按「槽位 / zoom」反算像素并提交（LIVE 走 RESIZE、不可用时走受控 reopen）。 */
    private void submitSlotGeometry(float slotW, float slotH) {
        if (slotW <= 0f) return;
        float z = Math.max(0.05f, effectiveZoom() / 100f);
        int wantW = Math.round(slotW / z);
        int wantH = Math.max(1, Math.round(wantW * slotH / Math.max(1f, slotW)));
        int[] b2 = com.macwin.app.ScreenProfile.clampToBudget(wantW, wantH, pixelBudget);
        int[] m2 = com.macwin.app.ScreenProfile.clampMinSide(b2[0], b2[1], dpi);
        setVdSpec(m2[0], m2[1], dpi);
    }

    @Override
    public int zoomPct() {
        return zoomPct;
    }

    /**
     * 渲染缩放：只在锁定分辨率**关闭**时才改对端像素。
     *
     * <p>两条路：RESIZE 可用 → 下一帧 {@link #layout} 去抖后端发（100~500ms 空窗，不重启 App）；
     * RESIZE 不可用（{@code caps().zoom == REOPEN}，面板行尾已写"会重启该 App"）→ 直接按
     * 「槽位 / zoom」走一次受控 reopen。不能在不可用时静默什么都不做 —— 那就是个假控件。
     */
    @Override
    public void setZoomPct(int pct) {
        int v = Math.max(com.macwin.app.GuestBackend.ZOOM_MIN,
                Math.min(com.macwin.app.GuestBackend.ZOOM_MAX, pct));
        if (v == zoomPct) return;
        zoomPct = v;
        zoomSeeded = true;
        android.util.Log.i("MacDesk", "remote: 渲染缩放 win=" + winId + " pkg=" + app.pkg
                + " zoom=" + v + "% strict=" + (strictRes ? 1 : 0)
                + " path=" + (resizeLive() ? "LIVE" : "REOPEN")
                + (strictRes ? "（锁定分辨率开着：只影响解锁后的 VD）" : ""));
        if ((peerRot & 1) == 1) {
            // 旋转期间不改对端像素（见 layout 的同一条规则）：这时按横槽位算出来的像素是横的，
            // 而设备侧 vd.resize 改的是**物理**尺寸（逻辑宽高由 rotation 对调）→ 两边会互相推着改。
            // 解锁/转回竖屏后 layout 会拿新 zoom 补一次，所以不是“点了没反应”。
            android.util.Log.i("MacDesk", "remote: 渲染缩放 win=" + winId + " pkg=" + app.pkg
                    + " zoom=" + v + "% defer=peer_rot rot=" + peerRot
                    + "（旋转期间不改对端像素，转回后自动补）");
            return;
        }
        if (strictRes || resizeLive() || lastSlotW <= 0f) return;
        // ★ 2026-11-28：上面这行原来写的是 `resizeLive()` —— 方向反了：
        //   RESIZE **可用** 时它直接 return（本该由 layout 去抖补，但 layout 在 freeze/maximized
        //   时是早退的 ⇒ 全屏下改缩放永远不生效）；RESIZE **不可用** 时反而往下走。
        //   现在改成「除锁定/没量到槽位之外，一律立刻按 槽位/zoom 提交」，
        //   LIVE 与 REOPEN 由 {@link #setVdSpec} 自己分流。
        submitSlotGeometry(lastSlotW, lastSlotH);
    }

    /**
     * 实测比例 = 槽位宽 / VD 宽（还没量到槽位时就报设定值）。
     *
     * <p>与本机 {@code VirtualAppDisplay.actualZoomPct()} 同一口径（那边 = {@code effScale()}）。
     */
    @Override
    public int actualZoomPct() {
        float s = lastSlotW;
        if (s <= 0f || vdW <= 0) return effectiveZoom();
        return Math.max(1, Math.round(100f * s / vdW));
    }

    /**
     * **实际生效**的缩放：全屏时强制 100%（1:1，与本机 {@code VirtualAppDisplay.effectiveZoom()} 完全一致），
     * 否则就是用户设定的 {@link #zoomPct}。
     *
     * <p>为什么不能像以前那样返回"实测比例"：面板/日志拿它当**设定值**用（"渲染缩放 50%"），
     * 而实测比例会随预算触顶漂移；本机把两者分开（effectiveZoom=设定、actualZoomPct=实测），
     * 远端必须同口径，否则同一个窗口在两边面板上显示的数字含义都不一样。
     */
    @Override
    public int effectiveZoom() {
        return maximized ? MAXIMIZED_ZOOM : zoomPct;
    }

    /** 全屏强制缩放（与本机 {@code VirtualAppDisplay.MAXIMIZED_ZOOM} 同值）。 */
    private static final int MAXIMIZED_ZOOM = 100;

    /** 全屏状态（每帧由 DesktopView 告知，见 {@link #maximized}）。 */
    public void setMaximized(boolean max) {
        if (max == maximized) return;
        maximized = max;
        android.util.Log.i("MacDesk", "remote: maximized 提交 win=" + winId + " max=" + (max ? 1 : 0)
                + " vd=" + vdW + "x" + vdH + "@" + dpi
                + " zoom=" + zoomPct + "% -> 生效 " + effectiveZoom() + "%");
    }

    /** 档案（dump/parity 对账用；远端没有"档案 × k"那一层，但档案仍是 dpi/锁定分辨率的依据）。 */
    public com.macwin.app.ScreenProfile profileForDump() {
        return profile;
    }

    /** 宿主像素预算（每帧由 DesktopView 传入；0 = 不限制）。 */
    public void setPixelBudgetPx(long px) {
        pixelBudget = px;
    }

    /** VD 尺寸还有未落地的目标（拖动/去抖中）：视口此时用 cover 填满，与本机 liveCover 同义。 */
    public boolean pendingGeometry() {
        return pendingSinceMs != 0L;
    }

    /** 几何是否吃满预算（面板"触顶"标记）。 */
    @Override
    public boolean capped() {
        return capped;
    }

    /**
     * 这块屏是不是已经吃满**编码预算**（{@link #clampSpec} 的 1600 边 / 2.2M 像素）。
     *
     * <p>为什么不能恒 false（旧实现）：spec §8.1 要求开窗后 panel 与本机同一种表达
     * ——“设定 50% 但 VD 被预算夹住 → 实际 60%”必须能看出来；capped 恒 false 会让那个
     * “触顶 实际 NN%”的标签永远不出现，用户就只能看到一个到不了的 50%。
     *
     * <p>判“夹没夹”而不是“实际≠设定”：锁定分辨率开着时 VD 故意不跟槽位走（实际≠设定是预期），
     * 那时不该标触顶。只有“想要 VD = 槽位/zoom，但已被预算夹短”才是真触顶。
     */

    /** 可见宽高比：横屏（rot 1/3）时是 VD 比例的倒数，与 {@code MacWindow.texGeom} 的口径一致。 */
    @Override
    public float effAspect() {
        // ★ 2026-11-29 parity：本机 {@code effAspect()} 取的是**档案**比例（{@code profile.aspect()}），
        //   不是当前 VD 像素 —— 远端原来取 vdW/vdH，于是"槽位 → VD → 比例 → 槽位"成了自激环：
        //   同一个 1000×660 窗口，本机槽位 370×658（比例来自档案 1080×1920），
        //   远端却先按上一个 VD 比例算出 296×658，再反推出 592×1316 的 VD。
        //   两边日志里"分辨率 740x1316 vs 592x1316"就是这么分叉的。
        com.macwin.app.ScreenProfile p = profile;
        if (p != null && p.w > 0 && p.h > 0) {
            float a = p.w / (float) p.h;
            return (peerRot & 1) == 1 ? 1f / a : a;
        }
        if (vdW <= 0 || vdH <= 0) return 1f;
        return (peerRot & 1) == 1 ? vdH / (float) vdW : vdW / (float) vdH;
    }

    /**
     * 受控改屏规格（REOPEN 路径）：STOP 旧 winId → 用新规格 OPEN → 重新 {@code am start}。
     *
     * <p><b>会重启对端 App</b>。只有 {@link #resizeLive()} 为 false（宿主开关关掉 / RESIZE 失败过）
     * 时才用这条路 —— 那时面板行尾已经写着"会重启该 App"，用户点之前就知道代价。
     * 真正重建排在设备 io 线程上（与 heal/open/close 串行），本方法立即返回。
     */
    public void setSpec(int w, int h, int dpi) {
        link.queueReopenSpec(this, w, h, dpi, "spec");
    }

    /**
     * 远端 VD 的合法域：长边 ≤ 1600、像素 ≤ 2.2M（编码/解码预算），宽高按 4:2:0 偶数对齐。
     *
     * <p>为什么 UI 也要用它：面板的分辨率预设是"手机屏尺寸"，直接建屏会超预算（实测超预算那一档
     * 直接 0 帧）。面板用同一函数算"实际会生效多大"，用户看到的就是最终值，不会选了 1080×1920
     * 却不知道实际落成 900×1600。
     */
    public static int[] clampSpec(int w, int h) {
        return DeviceLink.clampSpec(w, h);
    }

    /** 输入通道在就绪：会话连上就能吃注入（不要求已有帧，静止画面也要能被点醒）。 */
    @Override
    public boolean inputReady() {
        return alive();
    }

    /**
     * 远端的能力/代价表 —— 面板**只**按它渲染（本机与远端同一套行）。
     *
     * <p>规则（spec §2）：dpi/resize/zoom 视 {@code RESIZE} 是否可用给 LIVE，不可用就给 REOPEN
     * （仍能改，但要重建会话 + 重启对端 App）；右键/滚轮/多指/文本/方向都已经是真通道
     * （T01 + 第二批 8.2 补齐）；只有 uhid 两档是**真做不到**（协议里没有这条通道）。
     */
    @Override
    public Caps caps() {
        Caps c = new Caps();
        Cost spec = resizeLive() ? Cost.LIVE : Cost.REOPEN;
        c.dpi = spec;
        c.resize = spec;
        c.zoom = spec;
        c.strictRes = true;          // 可关：关掉后 VD 跟窗口像素走
        c.rightClick = true;
        c.wheel = true;
        c.multiTouch = true;
        c.forcedRotation = true;     // 服务端 ROTATE（spec §8.2；命令串与本机逐字一致）
        c.textInput = true;          // 服务端 TEXT（KeyCharacterMap 注入；CJK 不保证）
        c.uhidKeyboard = false;
        c.uhidMouse = false;
        return c;
    }

    /**
     * 强制转屏（面板「方向」三档，spec §8.2）：{@code ROTATE <win> <-1|0|1>} 发到**对端那块 VD**。
     *
     * <p>为什么只能让对端改：方向是**对端那块屏**的平台属性（{@code cmd window user-rotation -d <id>}），
     * 宿主改自己的窗口管理器不会让对端 VD 转向 —— 那样做出的三档是个假控件。命令串由设备侧
     * {@code RemoteScreen.rotate} 发，与 {@code VirtualAppDisplay.rotate} 逐字一致。
     *
     * <p>这里不断言成功：{@link #peerRot} 由 {@code dumpsys display} 轮询（{@code DeviceLink.pollRotation}），
     * 事实源不变 —— 设备侧回了 {@code ERR} 时窗口就停在旧方向上，日志里有
     * {@code reply=ERR rotate …}，不会出现"面板说横屏、画面还是竖的"而无处可查。
     */
    @Override
    public void rotate(int mode) {
        int m = mode < 0 ? -1 : (mode >= 1 ? 1 : 0);
        bind();
        session.rotate(winId, m);
        android.util.Log.i("MacDesk", "remote: 方向 win=" + winId + " pkg=" + app.pkg
                + " mode=" + m + " display=" + displayId()
                + (m == mode ? "" : "（mode=" + mode + " → " + m + "）"));
    }

    /** 动态调整编码码率；由测试/调试入口调用，命令经 ctl 专用队列发送。 */
    public void setVideoBitrateBps(int bps) {
        RemoteSession s = session;
        if (s == null || !s.isConnected()) {
            android.util.Log.w("MacDesk", "remote: bitrate 调整跳过 win=" + winId + " reason=session_unavailable");
            return;
        }
        s.setVideoBitrate(winId, bps);
        android.util.Log.i("MacDesk", "remote: bitrate 请求 win=" + winId + " pkg=" + app.pkg
                + " bps=" + bps + (bps <= 0 ? "（自动）" : ""));
    }

    /** 动态调整远端视频面缓冲帧数；全设备共享一个队列深度。 */
    public void setVideoBufferFrames(int frames) {
        RemoteSession s = session;
        if (s == null || !s.isConnected()) {
            android.util.Log.w("MacDesk", "remote: buffer 调整跳过 win=" + winId + " reason=session_unavailable");
            return;
        }
        s.setVideoBufferFrames(frames);
        android.util.Log.i("MacDesk", "remote: buffer 请求 win=" + winId + " pkg=" + app.pkg + " frames=" + frames);
    }

    /**
     * RESIZE 这条链现在还能试吗：宿主开关（{@code debug.macdesk.remote_resize}）关掉、
     * 或者这个窗口上已经失败过一次（{@link #resizeBroken}）→ 只能退回受控 reopen。
     */
    private boolean resizeLive() {
        return RESIZE_ENABLED && !resizeBroken;
    }

    /**
     * 视口跟随（{@code syncRemoteFrame} 每帧调一次）：锁定分辨率关掉时，对端 VD 跟着槽位像素走。
     *
     * <p>公式与本机 {@code VirtualAppDisplay.recomputeTarget} 完全一样：{@code VD = 槽位 / zoom}。
     * 两条硬约束（spec §7）：
     * <ul>
     *   <li><b>去抖 ≥150ms</b>：对端每改一次尺寸都要重建编码器（100~500ms 空窗），拖动中每帧都发
     *       等于把对端 App 反复重启；</li>
     *   <li><b>动画/全屏中一律不动</b>（{@code freeze}）：开合动画、拖角未收敛、最大化时槽位每帧都在变，
     *       发出去的命令必然下一秒就过期，还把编码器拖在重建里出不来帧；</li>
     *   <li><b>对端处于横屏（{@code peerRot} 为奇数）时不动</b>：那时 VD 的物理尺寸没变、只是逻辑宽高被
     *       平台对调，按横槽位反算会来回震荡（与本机 {@code VirtualAppDisplay} 冻结几何同一条规则）。</li>
     * </ul>
     *
     * @param slot   触摸/命中用的槽位（{@code MacWindow.slot}，屏幕像素）
     * @param freeze true = 现在不许改（最大化/最小化/动画未收敛）
     */
    public void layout(android.graphics.RectF slot, boolean freeze) {
        if (slot == null || slot.isEmpty()) return;
        lastSlotW = slot.width();
        lastSlotH = slot.height();
        if (!zoomSeeded) seedZoom(slot);
        // 锁定分辨率 = VD 回到**档案**（与本机 {@code recomputeTarget} 的 strict 分支同一个定义），
        // 不是“冻结当前尺寸”：否则用户在本机看到“拨一下开关画面尺寸变回档案”，
        // 远端却纹丝不动 —— 同一个开关两种行为。
        if (strictRes) {
            pendingSinceMs = 0L;
            com.macwin.app.ScreenProfile p = profile;
            if (p != null && (!nearSize(p.w, vdW) || !nearSize(p.h, vdH) || p.dpi != dpi)) {
                android.util.Log.i("MacDesk", "remote: 锁定分辨率 → 回到档案 win=" + winId
                        + " spec=" + p.w + "x" + p.h + "@" + p.dpi + " cur=" + vdW + "x" + vdH);
                setVdSpec(p.w, p.h, p.dpi);
            }
            return;
        }
        // RESIZE 不可用时**根本不跟**（而不是退化成受控 reopen）：拖动窗口本来是一次纯宿主侧操作，
        // 让它顺手把对端 App 重启一遍是绝对不能接受的。面板里显式改规格仍会走 REOPEN（那里有代价标签）。
        if (strictRes || freeze || !alive() || !resizeLive()) {
            pendingSinceMs = 0L;
            return;
        }
        // 与本机 recomputeTarget 逐行对应：
        //   ① 用 **effectiveZoom()**（全屏 = 100%）而不是 zoomPct —— 全屏时 VD 必须等于槽位像素（1:1）；
        //   ② 高由宽按槽位比例反算（不靠两轴各自取整）；
        //   ③ 再用**宿主像素预算**夹一次（同一系数作用于两轴 ⇒ 比例不变、不多吃黑边）。
        int effZoom = effectiveZoom();
        float z = Math.max(0.05f, effZoom / 100f);
        int wantW = Math.round(slot.width() / z);
        int wantH = Math.max(1, Math.round(wantW * slot.height() / Math.max(1f, slot.width())));
        // 与**本机同一个函数**（ScreenProfile.clampToBudget / clampMinSide）：
        // 各写一份浮点运算会让同一窗口算出 1773×1170 vs 1774×1170，永远差 1px。
        int[] cappedWH = com.macwin.app.ScreenProfile.clampToBudget(wantW, wantH, pixelBudget);
        boolean hitCap = cappedWH[0] != wantW || cappedWH[1] != wantH;
        wantW = cappedWH[0];
        wantH = cappedWH[1];
        long budget = pixelBudget;
        // 最小边（平台 task 最小边 220dp）走**共享函数**：dpi=320 时是 440px，
        // 槽位只有 370px 宽时本机会把 VD 抬到 440×782（s=0.841）—— 远端以前不做这层，
        // 于是同一窗口同一 zoom 却得到 370×658，日志上"分辨率不一样"就是这一条。
        int[] ms = com.macwin.app.ScreenProfile.clampMinSide(wantW, wantH, dpi);
        wantW = ms[0];
        wantH = ms[1];
        int[] c = clampSpec(wantW, wantH);
        // capped 的语义与本机一致：**吃满预算**（不是"这一帧被削过"，否则面板会一帧亮一帧灭）
        capped = budget > 0 && (long) c[0] * c[1] >= budget * 995L / 1000L;
        if (hitCap && !capLogged) {
            capLogged = true;
            android.util.Log.i("MacDesk", "remote: 虚拟屏触顶 win=" + winId + " want=" + wantW
                    + "x" + wantH + " -> " + c[0] + "x" + c[1]
                    + " budget=" + String.format(java.util.Locale.US, "%.2fM", budget / 1e6f)
                    + " zoom=" + effZoom + "%");
        } else if (!hitCap) {
            capLogged = false;
        }
        int wantDpi = clampDpi(dpi);
        if (nearSize(c[0], vdW) && nearSize(c[1], vdH) && wantDpi == dpi) {
            pendingSinceMs = 0L;
            return;
        }
        // ★ 旋转期间**冻结几何**（与本机 {@code VirtualAppDisplay.recomputeTarget} 的 isLandscape 分支
        //   同一条规则）：横屏时对端那块屏的**物理**尺寸没变，只是平台把逻辑宽高对调了（rotation=1/3）。
        //   不冻结就会自激：横槽位 → 按槽位反算出横 VD → 设备 resize 后逻辑又变回竖 → 槽位变竖
        //   → 再 resize 回竖 VD …… 每轮重建一次编码器（100~500ms 黑窗）。
        //   本机踩过同一条回路（VirtualAppDisplay 的三段日志注释），远端在 §8.2 开放「方向」之后
        //   一键就能碰到，所以这里必须挡。转回竖屏/解锁后下一帧自然补上。
        if ((peerRot & 1) == 1) {
            pendingSinceMs = 0L;
            if (!resizeSkipLogged) {
                resizeSkipLogged = true;
                android.util.Log.i("MacDesk", "remote: resize 跳过 win=" + winId + " pkg=" + app.pkg
                        + " want=" + c[0] + "x" + c[1] + " cur=" + vdW + "x" + vdH + "@" + dpi
                        + " rot=" + peerRot + " reason=peer_rot"
                        + "（旋转期间不改对端像素，与本机同一条规则）");
            }
            return;
        }
        resizeSkipLogged = false;
        long now = android.os.SystemClock.uptimeMillis();
        if (c[0] != pendingW || c[1] != pendingH || wantDpi != pendingDpi) {
            pendingW = c[0];
            pendingH = c[1];
            pendingDpi = wantDpi;
            pendingSinceMs = now;
            return;
        }
        if (now - pendingSinceMs < RESIZE_DEBOUNCE_MS) return;
        pendingSinceMs = 0L;
        requestResize(pendingW, pendingH, wantDpi);
    }

    /**
     * 反算出来的目标与当前 VD 是否"同一档"（容差 1% 且至少 2px）。
     *
     * <p>为什么必须有容差：zoom 是整数百分比、槽位是浮点，{@code 槽位/zoom} 反算必然差 1~2 px。
     * 为此重建一次编码器（100~500ms 空窗）纯属自找麻烦 —— 实测症状就是"开窗后画面黑一下"。
     */
    private static boolean nearSize(int a, int b) {
        return Math.abs(a - b) <= Math.max(2, Math.round(b * 0.01f));
    }

    /**
     * 第一帧按「现有 VD / 槽位」反推 zoom：开窗不动对端编码器（见 {@link #zoomSeeded}）。
     *
     * <p>现在只在**回滚档**（{@code debug.macdesk.remote_zoom_open=0}）或 VD 不是按 zoom 建的老会话上走；
     * 默认路径在开窗时就把 zoom 定好了（{@link #seedZoomOnOpen}），不会落到这里。
     */
    private void seedZoom(android.graphics.RectF slot) {
        zoomSeeded = true;
        if (vdW <= 0 || slot.width() <= 0f) return;
        int z = Math.round(100f * slot.width() / vdW);
        zoomPct = Math.max(com.macwin.app.GuestBackend.ZOOM_MIN,
                Math.min(com.macwin.app.GuestBackend.ZOOM_MAX, z));
        android.util.Log.i("MacDesk", "remote: zoom 初值 win=" + winId + " pkg=" + app.pkg
                + " zoom=" + zoomPct + "% vd=" + vdW + "x" + vdH + "@" + dpi
                + " slot=" + Math.round(slot.width()) + "x" + Math.round(slot.height())
                + " src=reverse"
                + "（按现有 VD/槽位反推：开窗不动对端编码器）");
    }

    /**
     * 开窗时就把渲染缩放钉成**设定值**（spec §8.1）：VD 已由 {@code DeviceLink.openWindow}
     * 按 {@code 槽位/zoom} 算好，这里只记值 + 打验收行（A9）。
     *
     * <p>为什么要单独一个入口而不是调 {@link #setZoomPct}：那个方法带副作用（锁定分辨率关着时会立刻
     * 反算再发一条 RESIZE），而开窗这一瞬 VD 就是按这个 zoom 建的 —— 再发一条纯属多重启一次编码器。
     *
     * @param zoom  开窗时用的缩放百分比（来自 per-app 配置，没配置就是 {@code ZOOM_DEFAULT}=50）
     * @param slotW/slotH **出生窗口**的槽位估算（真实槽位要等第一帧，见 {@code DesktopView.remoteBirthSlot}）
     */
    void seedZoomOnOpen(int zoom, int slotW, int slotH) {
        zoomPct = zoom;
        zoomSeeded = true;
        int actual = (slotW > 0 && vdW > 0) ? Math.max(1, Math.round(100f * slotW / vdW)) : zoom;
        android.util.Log.i("MacDesk", "remote: zoom 初值 win=" + winId + " pkg=" + app.pkg
                + " zoom=" + zoomPct + "% vd=" + vdW + "x" + vdH + "@" + dpi
                + " slot=" + slotW + "x" + slotH + " actual=" + actual + "% src=open"
                + (actual == zoomPct ? "" : "（触顶：VD 被编码预算夹住，实际缩放 " + actual + "%）"));
    }

    /**
     * 真发一次改尺寸（LIVE = 服务端 {@code RESIZE}）。**只在本设备那条 resize 线程上跑**
     * （{@link DeviceLink#submitResize}），不在绘制线程/UI 线程上。
     *
     * <p>成功：字段跟着服务端回报的实际值走，并打 {@code ok=1 cost=LIVE}（验收 A2/A3 grep 这行）。
     * 失败：置 {@link #resizeBroken} 把能力降级成 REOPEN —— 之后同一次操作会被 {@link #setVdSpec}
     * 改走受控 reopen，而不是每次点击都撞一遍坏掉的 RESIZE。
     *
     * @param waitedMs 从提交到真正发出排了多久（验收 A11：两台设备的 {@code cost_ms} 区间重叠 = 互不阻塞）
     */
    void runResize(int w, int h, int d, long waitedMs) {
        final RemoteSession s = session;
        if (!alive() || !s.serverHas(winId)) {
            // 排队期间窗口已经关了（从 DeviceLink 的窗口表里摘掉，服务端那块屏也随 STOP 收掉）
            // 或会话断了：这条命令没有意义。不能发 —— 设备会回 ERR，把它当成“RESIZE 坏了”会把
            // 一个已经不存在的窗口永久降级成 REOPEN（能力表必须是事实，不能是排队时延的副作用）。
            android.util.Log.i("MacDesk", "remote: resize 跳过 win=" + winId + " pkg=" + app.pkg
                    + " req=" + w + "x" + h + "@" + d + " reason=window_closed"
                    + " cost_ms=" + waitedMs);
            return;
        }
        long t0 = android.os.SystemClock.uptimeMillis();
        android.util.Log.i("MacDesk", "remote: resize 开始 win=" + winId + " pkg=" + app.pkg
                + " req=" + w + "x" + h + "@" + d + " cur=" + vdW + "x" + vdH + "@" + dpi
                + " cost_ms=" + waitedMs + "（cost_ms = 排队等待；事务耗时看完成那行）");
        // 设备回的是它**实际**落下的规格（resize 里夹过 dpi、也可能只改了密度），
        // 拿请求值记账会让 describe()/app_cfg 记着一个对面不存在的规格
        int[] real = null;
        try {
            real = s.resize(winId, w, h, d);
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "remote: resize ok=0 win=" + winId
                    + " req=" + w + "x" + h + "@" + d
                    + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
        final boolean ok = real != null;
        long dt = android.os.SystemClock.uptimeMillis() - t0;
        if (session != s) {
            // 会话在排队期间被重建过（heal / 受控 reopen）：这次的应答属于旧进程，
            // 既不能拿来改字段，也不能据此判定 RESIZE 坏掉。
            android.util.Log.i("MacDesk", "remote: resize 丢弃 win=" + winId
                    + " req=" + w + "x" + h + "@" + d + " ok=" + (ok ? 1 : 0)
                    + " reason=session_rebuilt cost_ms=" + dt);
            return;
        }
        if (ok) {
            // 以设备回报的实际值为准（请求值只作日志里的 req=）
            applyVdSpec(real[0], real[1], real[2]);
            android.util.Log.i("MacDesk", "remote: resize win=" + winId + " pkg=" + app.pkg
                    + " req=" + w + "x" + h + "@" + d
                    + " real=" + real[0] + "x" + real[1] + "@" + real[2]
                    + " ok=1 cost=LIVE strict=" + (strictRes ? 1 : 0)
                    + " zoom=" + zoomPct + "% display=" + s.displayIdOf(winId)
                    + " cost_ms=" + dt);
        } else {
            // 服务端已经把屏回滚到旧尺寸（见 RemoteScreen.resize 的注释），所以这里的字段不动。
            resizeBroken = true;
            android.util.Log.w("MacDesk", "remote: resize ok=0 win=" + winId
                    + " pkg=" + app.pkg + " req=" + w + "x" + h + "@" + d
                    + " kept=" + vdW + "x" + vdH + "@" + dpi
                    + " caps=REOPEN cost_ms=" + dt
                    + "（该窗口退回受控 reopen：会重启该 App）");
        }
    }

    /**
     * 请求一次改尺寸：**只入队**，立刻返回（调用方可能是绘制线程）。
     *
     * <p>队列在设备上（{@link DeviceLink#submitResize}）：同一窗口只保留最新一条（中间值丢弃）。
     */
    public void requestResize(final int w, final int h, final int d) {
        if (!resizeLive()) {
            setVdSpec(w, h, d);
            return;
        }
        final int[] c = clampSpec(w, h);
        submitResize(c[0], c[1], clampDpi(d));
    }

    /** fit = 保持比例（留黑边）；crop = 铺满（多出的内容裁掉）。都只改宿主侧几何。 */
    @Override
    public boolean fitAspect() {
        return fillMode == FILL_FIT;
    }

    @Override
    public void setFitAspect(boolean on) {
        setFillMode(on ? FILL_FIT : FILL_CROP);
    }

    /**
     * 最小化/挂起 → 服务端 {@code CLOSE}（编码器降到 5fps 并丢帧，屏保留）。
     *
     * <p>为什么自己起一个单线程而不是借 {@code DeviceRegistry} 的后台线程：这条命令是 socket
     * 往返，绝不能落在 UI 线程（{@code NetworkOnMainThreadException}）；而"挂起"属于窗口自己的
     * 生命周期，交给窗口自己排最不容易和关窗/重建那两条链抢顺序（{@code RemoteSession.ctl}
     * 内部有锁，多条线程同时发也只会排队）。
     *
     * @return true = 这次状态真的变了（调用方据此打一行日志）
     */
    @Override
    public boolean suspendBackend(boolean on) {
        if (!wantSuspend(on)) return false;
        SUSPEND_IO.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    suspend(wantSuspended);
                } catch (Throwable t) {
                    android.util.Log.w("MacDesk", "rdevice: suspend ok=0 win=" + winId
                            + " on=" + (wantSuspended ? 1 : 0)
                            + " err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                }
            }
        });
        return true;
    }

    /** 放掉自己包的那块 Surface（解码器出口先解绑）。服务端的 STOP 由调用方另外发。 */
    @Override
    public void release() {
        detachSurface();
    }

    /**
     * 链路已经没了（{@link DeviceLink#close()} 里调）：窗口自己不能再苟活。
     *
     * <p>为什么需要这个回调：USB 掉链 / 共享连接被关之后，session 与 admin 都收了，
     * 窗口却还挂在桌面上 —— 用户看到的是一块永远定格的画面，还会占着任务栏按钮，
     * 而且再点它只会等超时。所以链路一断就由宿主把窗口关掉（与用户点✕同一条路）。
     *
     * <p>回调里**不要**直接碰 UI：它在 device-io 线程上跑，宿主实现负责切主线程。
     */
    public void setLinkLostCallback(Runnable r) {
        linkLostCb = r;
    }

    void notifyLinkLost() {
        Runnable r = linkLostCb;
        if (r == null) return;
        try {
            r.run();
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "remote: link_lost 回调失败 win=" + winId, t);
        }
    }

    private volatile Runnable linkLostCb;

    // ------------------------------------------------ GuestInput（单窗口接缝 → 绑定本窗口后转发）
    //
    // 每个方法都先 bind()：Mirror/GuestInput 是**单窗口**接口而一台设备多窗口，
    // 绑错窗口只会"点了没反应"（见类注释）。

    @Override
    public void tap(float x, float y) {
        bind();
        session.tap(x, y);
    }

    @Override
    public void swipe(float x1, float y1, float x2, float y2, int durMs) {
        bind();
        session.swipe(x1, y1, x2, y2, durMs);
    }

    @Override
    public void touch(int action, float x, float y, long downTime) {
        bind();
        session.touch(action, x, y, downTime);
    }

    @Override
    public void touchMulti(int action, int actionIndex, int[] pointerIds,
                           float[] xs, float[] ys, long downTime) {
        bind();
        session.touchMulti(action, actionIndex, pointerIds, xs, ys, downTime);
    }

    @Override
    public void mouse(int action, float x, float y, int buttonState, int meta,
                      float vscroll, float hscroll) {
        bind();
        session.mouse(action, x, y, buttonState, meta, vscroll, hscroll);
    }

    @Override
    public void key(int code) {
        bind();
        session.key(code);
    }

    @Override
    public void keyInject(int action, int keyCode, int meta) {
        bind();
        session.keyInject(action, keyCode, meta);
    }

    @Override
    public void sendAsync(boolean async) {
        bind();
        session.sendAsync(async);
    }

    /**
     * 底层通道开关（{@code GuestInput} 接缝）：true = {@link #mouse} 真发 MOUSE。
     *
     * <p>「输入方式」不要直接调它 —— 走 {@link #setMouseMode}：那里维护窗口级的 {@link #mouseMode}，
     * 并决定 {@link #touchDown}/{@link #touchMove}/{@link #touchUp} 走哪条通道。这个开关是**会话级**的，
     * 一台设备多个窗口时用它会互相踩（见 {@link #setMouseMode} 的注释）。
     */
    @Override
    public void setMousePassthrough(boolean on) {
        bind();
        session.setMousePassthrough(on);
    }

    @Override
    public void mouseUhid(int buttons, float dx, float dy, float vscroll, float hscroll) {
        bind();
        session.mouseUhid(buttons, dx, dy, vscroll, hscroll);
    }

    @Override
    public String mouseScheme() {
        return "scrcpy";     // 远端注入是另一份代码，宿主这一列对它无效（面板里也不显示可选）
    }

    @Override
    public void setMouseScheme(String scheme) {
        // 远端注入是另一份代码（server-remote/RemoteInject），这条进程级设置只对本机虚拟屏有效。
        android.util.Log.i("MacDesk", "鼠标语义（远端不适用）scheme=" + scheme);
    }

    @Override
    public void setKeyMode(int mode) {
        bind();
        session.setKeyMode(mode);
    }

    /** 键盘通道：远端没有 uhid 键盘，恒为注入（面板「键盘」那一行因此置灰并写原因）。 */
    @Override
    public int keyMode() {
        return session.keyMode();
    }

    /** 0=触摸（默认） 1=注入鼠标。远端没有 2=真鼠标(uhid)，见 {@link #caps()}. */
    @Override
    public int mouseMode() {
        return mouseMode;
    }

    /** 右键行为：{@link #RIGHT_BACK}（返回，默认）/ {@link #RIGHT_PASSTHROUGH}（穿透给 App）。 */
    @Override
    public int rightClick() {
        return rightClick;
    }

    /**
     * 切右键行为（UI 线程调，下一帧生效）。只影响**宿主策略**（鼠标第 2 键是发 BACK 还是真右键），
     * 不重建会话、不动对端 VD。
     */
    @Override
    public void setRightClick(int mode) {
        int m = mode == RIGHT_PASSTHROUGH ? RIGHT_PASSTHROUGH : RIGHT_BACK;
        if (m == rightClick) return;
        rightClick = m;
        android.util.Log.i("MacDesk", "remote: 右键行为 win=" + winId + " pkg=" + app.pkg
                + " right=" + m + (m == RIGHT_PASSTHROUGH ? "（穿透给 App）" : "（返回）"));
    }

    /**
     * 切注入通道（UI 线程调，下一帧生效）：0=触摸 1=注入鼠标。
     *
     * <p>为什么远端也要这一档：WebView/桌面/游戏类 App 收到 SOURCE_MOUSE 才有悬停高亮、按压反馈，
     * 而触摸注入下它们只能看到手指。协议侧 {@code MOUSE} 命令早就通了（R5），差的只是这个开关。
     *
     * <p>只改注入通道：不重建会话、不动对端 VD、也不打乱已绑定的 winId。
     *
     * <p><b>刻意不碰 {@code session.setMousePassthrough}</b>：那是**会话级**状态（一台设备一条会话上
     * 可能开着好几个窗口），而"输入方式"是**窗口级**的 —— 两个窗口选不同档时，谁最后设谁说了算，
     * 另一个窗口就会静默退化。所以窗口级的通道选择靠自己的 {@link #mouseMode} + 每次注入调
     * {@link RemoteSession#mouseInject}（不看共享开关），三者不会互相踩。
     */
    public void setMouseMode(int mode) {
        int m = mode == 1 ? 1 : 0;
        if (m == mouseMode) return;
        mouseMode = m;
        bind();
        android.util.Log.i("MacDesk", "remote: input mode → " + (m == 1 ? "mouse" : "touch")
                + " win=" + winId + " pkg=" + app.pkg + " mode=" + m
                + " proto=" + (m == 1 ? "MOUSE" : "TOUCH"));
    }

    @Override
    public void notif() {
        bind();
        session.notif();
    }

    @Override
    public void relaunch() {
        bind();
        session.relaunch();
    }

    @Override
    public void stopApp() {
        bind();
        session.stopApp();
    }

    /**
     * 按下：按 {@link #mouseMode} 选注入通道（触摸 → TOUCH，注入鼠标 → MOUSE down + 左键位）。
     *
     * <p>为什么分叉在这一层：{@code GuestInput} 是"输入怎么走"的接缝，本机在 {@code SurfaceMirror}
     * 里做的是同一件事（{@code setMousePassthrough}）。放在这里，
     * {@code DesktopView.beginGuestTouch/touchMove/endGuestTouch} 一行都不用分叉。
     */
    @Override
    public void touchDown(float x, float y, long downTime) {
        bind();
        if (mouseMode == 0) {
            session.touch(0, x, y, downTime);
            return;
        }
        session.mouseInject(MOUSE_DOWN, x, y, MOUSE_BTN_PRIMARY, 0, 0f, 0f);
        logMouseInject("down", x, y);
    }

    @Override
    public void touchMove(float x, float y, long downTime) {
        bind();
        // 位移是 60Hz 量级：不逐条打日志（按下/抬起各一条足够对账）
        if (mouseMode == 1) session.mouseInject(MOUSE_MOVE, x, y, MOUSE_BTN_PRIMARY, 0, 0f, 0f);
        else session.touch(1, x, y, downTime);
    }

    @Override
    public void touchUp(float x, float y, long downTime) {
        bind();
        if (mouseMode == 0) {
            session.touch(2, x, y, downTime);
            return;
        }
        session.mouseInject(MOUSE_UP, x, y, 0, 0, 0f, 0f);
        logMouseInject("up", x, y);
    }

    /**
     * 滚轮（{@code syncRemoteFrame} 那条链的 {@code GuestBackend.mouseScroll}）：走 {@code MOUSE} action 4。
     *
     * <p>方向基准：{@code vs/hs} 已经过宿主 {@code wheelSign()}，这里**绝不再取反**（与本机 AIDL 路径、
     * {@code RemoteSession.mouse} 的滚轮分支同一个约定）。
     */
    @Override
    public void mouseScroll(float vx, float vy, float vs, float hs, int meta) {
        bind();
        session.mouseInject(4, vx, vy, 0, meta, vs, hs);
        android.util.Log.i("MacDesk", "remote: wheel win=" + winId + " pkg=" + app.pkg
                + " at=" + Math.round(vx) + "," + Math.round(vy)
                + " vs=" + vs + " hs=" + hs + " dir=" + (vs > 0 ? "up" : "down"));
    }

    /**
     * 鼠标按键（右键/中键/侧键）：{@code MOUSE} action 1/2 + {@code buttonState} 位图。
     *
     * <p>为什么必须带 buttonState 而不是把它糊成一次触摸/返回键：上下文菜单只有收到
     * {@code BUTTON_SECONDARY} 的 ACTION_DOWN 才会弹（验收 A4 grep 服务端 {@code btn=SECONDARY}）。
     */
    @Override
    public void mouseButtonAt(float vx, float vy, int buttonState, int meta, boolean press) {
        bind();
        session.mouseInject(press ? MOUSE_DOWN : MOUSE_UP, vx, vy, buttonState, meta, 0f, 0f);
        android.util.Log.i("MacDesk", "remote: mouse btn win=" + winId + " pkg=" + app.pkg
                + " act=" + (press ? "down" : "up") + " btn=" + buttonState
                + " at=" + Math.round(vx) + "," + Math.round(vy));
    }

    /** 按键（鼠标第 4/5 键绑成返回/主页时用）：action 0=DOWN 1=UP。 */
    @Override
    public void keyEvent(boolean down, int keyCode, int meta) {
        bind();
        session.keyInject(down ? 0 : 1, keyCode, meta);
    }

    /** 文本注入：服务端 {@code TEXT}（KeyCharacterMap 逐字注入；CJK 允许失败，服务端回 ERR 并在日志里说明）。 */
    @Override
    public void sendText(String text) {
        if (text == null || text.isEmpty()) return;
        bind();
        session.text(winId, text);
        android.util.Log.i("MacDesk", "remote: text win=" + winId + " pkg=" + app.pkg
                + " chars=" + text.length());
    }

    /**
     * 鼠标注入的取证日志（按下/抬起各一条）：把**真正发出去的线上命令**打出来。
     * 验收里"注入命令变成 MOUSE 而不是 TOUCH"就靠这一行 + {@code last="MOUSE …"}。
     */
    private void logMouseInject(String act, float x, float y) {
        android.util.Log.i("MacDesk", "remote: mouse win=" + winId + " act=" + act
                + " at=" + Math.round(x) + "," + Math.round(y)
                + " last=\"" + session.lastInjection() + "\"");
    }

    /**
     * 已经有帧没有。
     *
     * <p>这里**不 bind**（不像 touch 系列与 describe 那样）：本方法由 UI 每 500ms 对**每个**远端窗口调一次，
     * 而一台设备的多个窗口共用一个 session —— bind 会在 win3/win4 之间来回翻，
     * 每次 bind 都写一行日志（实测 2 行/500ms 把 logcat 刷满）。解码状态本来就按 winId 存在，不需要绑定。
     */
    public boolean hasFrame() {
        com.macwin.app.remote.H264VideoSink s = session.sink(winId);
        return s != null && s.firstFrameAtMs() > 0;
    }

    /**
     * 状态行（窗口徽标 + 日志对账用）：含 decoded/dropped/first_frame，能直接看出"有没有真在解帧"。
     *
     * <p>同样不 bind，理由见 {@link #hasFrame}。
     */
    public String describe() {
        com.macwin.app.remote.H264VideoSink s = session.sink(winId);
        StringBuilder sb = new StringBuilder("远端 ").append(device).append(" win=").append(winId)
                .append(' ').append(vdW).append('×').append(vdH).append('@').append(dpi)
                .append(" fill=").append(fillName(fillMode)).append(" rot=").append(peerRot)
                .append(" mode=").append(mouseMode == 1 ? "mouse" : "touch")
                .append(" strict=").append(strictRes ? 1 : 0)
                .append(" zoom=").append(zoomPct).append("%(实际").append(effectiveZoom()).append("%)")
                .append(" caps_resize=").append(Caps.cost(caps().resize))
                .append(" pkg=").append(app.pkg);
        if (s != null) {
            sb.append(" decoded=").append(s.decodedFrames())
                    .append(" dropped=").append(s.droppedFrames())
                    .append(" first_frame=").append(s.firstFrameAtMs() > 0 ? 1 : 0);
        } else {
            sb.append(" sink=0");
        }
        return sb.toString();
    }

    /** 视频面统计（decoded/dropped/bytes）：验收里 "rgbfps>0" 就是从 decoded 的增量算出来的。 */
    public String stats() {
        return session.videoStats(winId);
    }

    /** R5 的挂起语义：真发 {@code CLOSE}（编码器降到 5fps 并丢帧，屏保留）。后台线程调用。 */
    void suspend(boolean on) throws java.io.IOException {
        if (on) session.suspend(winId);
        else session.resume(winId);
    }

    /** 关窗 = 服务端 {@code STOP}（force-stop + 释放这块 VD）。后台线程调用。 */
    void close() {
        link.forgetWindow(this);
        session.destroy(winId);
    }

    // ---------------------------------------------------------------- 受控 reopen（换 VD 规格）

    /**
     * 换这块屏的规格（只改字段；真正建屏在 {@link DeviceLink} 的会话重建里做）。
     *
     * <p>为什么不在本类自己 destroy + createDisplay：换规格必须换视频连接（服务端按连接去重 CSD，
     * 同一条连接上同一个 winId 只发一次 CONFIG），所以是"整条会话重建 + 逐窗口重开"，
     * 那件事归 {@link DeviceLink} 管（和 heal 同一条链）。
     *
     * <p>为什么叫 {@code applyVdSpec} 而不是 {@code setVdSpec}：{@link GuestBackend#setVdSpec}
     * 是"我要改成这个规格"（要发命令、可能重启 App），而这里只改字段 —— 真正建屏由
     * {@link DeviceLink} 紧接着做。两个概念混用一个名字会让人以为调一下就生效。
     *
     * <p>后台线程调；UI 侧靠比对 {@code vdW/vdH} 变化来改纹理尺寸（{@code 远端纹理改尺寸} 那行日志）。
     */
    void applyVdSpec(int w, int h, int dpi) {
        vdW = w;
        vdH = h;
        this.dpi = dpi;
    }

    // ---------------------------------------------------------------- 会话重建（heal）

    /** 当前是不是绑在 {@code s} 上（heal 时用来判断要不要重开这块屏）。 */
    boolean boundTo(RemoteSession s) {
        return session == s;
    }

    /**
     * 换到重建后的会话上：在新 server 上重开这块屏，并把已经交出去的 Surface 重新挂上去。
     *
     * <p>winId 保持原值（宿主侧窗口/TextureView 都按它索引），服务端那边旧屏已随旧进程消失，
     * 所以这里等价于「同一块窗口重新 OPEN 一次」。纹理还没就绪（surface == null）时只重开屏，
     * Surface 由 {@link #attachSurface} 稍后接上。
     */
    void rebindSession(RemoteSession s) throws java.io.IOException {
        session = s;
        s.createDisplay(winId, vdW, vdH, dpi, app.pkg, app.activity, 0);
        suspended = false;
        if (surface != null) s.setSurface(winId, surface);
        android.util.Log.i("MacDesk", "rdevice: window reopen win=" + winId + " pkg=" + app.pkg
                + " display=" + s.displayIdOf(winId)
                + " surface=" + (surface != null ? 1 : 0));
    }

    /** 已经交出去的 Surface（heal 时用来重新 setSurface；null = 纹理还没就绪）。 */
    android.view.Surface attachedSurface() {
        return surface;
    }

    /** 会话是否还活着（断开设备后为 false：窗口留着但不再有帧）。 */
    public boolean alive() {
        return session.isConnected();
    }

    @Override
    public String toString() {
        return label() + "@" + device + "#" + winId;
    }
}
