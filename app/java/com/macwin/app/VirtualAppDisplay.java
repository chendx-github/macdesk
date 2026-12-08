package com.macwin.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.graphics.SurfaceTexture;
import android.view.Surface;

/**
 * 一个 App 窗口 → **一块专属虚拟屏**（每个窗口各自一块，互不共享）。
 *
 * 渲染（scrcpy 思路）：VirtualDisplay 的画面经 ImageReader 抓成帧，由 {@link MacWindow}
 * 直接画进我们自绘的 canvas —— 没有 SurfaceView 图层，所以遮挡/圆角/缩放/开合动画天然正确。
 *
 * 输入重定向：Shizuku（shell 身份）执行
 *   am start -W --display &lt;id&gt; -n pkg/Activity   把 App 启动到这块屏
 *   input -d &lt;id&gt; tap/swipe/keyevent ...         把触摸/按键注入这块屏
 */
final class VirtualAppDisplay implements GuestBackend {

    private static final String TAG = "MacDesk";

    private final Context context;
    private Mirror mirror;
    private static int nextSession = 1;
    private final Runnable invalidate;
    private final Handler handler = new Handler(Looper.getMainLooper());

    final String pkg;
    final String activity;
    final String label;

    /**
     * 兜底默认值（回滚的 JPEG/ImageReader 路径、会话恢复缺字段时用）。
     * 窗口级几何的真值是 {@link ScreenProfile}，不是这三个常量。
     */
    static final int DEFAULT_VD_W = ScreenProfile.DEF_W;
    static final int DEFAULT_VD_H = ScreenProfile.DEF_H;
    static final int DEFAULT_VD_DPI = ScreenProfile.DEF_DPI;

    // resize 去抖/节流初值（ChatGPT 结论 6 + 第 8 轮 Q3 的第二层限流），集中在这里方便调
    private static final long RESIZE_DEBOUNCE_MS = 180L;
    /** 最小提交间隔：慢拖时不至于每 250ms 就给 guest 一次配置变更（第 8 轮 Q3）。 */
    private static final long RESIZE_MIN_INTERVAL_MS = 500L;
    /** 拖动中的提交间隔：比松开手后的 500ms 更积极（分辨率要跟手），但不至于一帧一次。 */
    private static final long RESIZE_DRAG_INTERVAL_MS = 150L;
    /** 事务态超时：纹理槽位/新帧一直不来时，别把后续 resize 永久堵死。 */
    private static final long RESIZE_STALE_MS = 800L;
    /** 首帧延迟告警阈值（Chat GPT 第 8 轮 Q1：>250ms 先标记 warning）。 */
    private static final long RESIZE_LATENCY_WARN_MS = 250L;
    private static final int RESIZE_MIN_PX = 32;
    private static final float RESIZE_MIN_REL = 0.03f;
    private static final int RESIZE_MIN_DPI = 8;
    private static final float RESIZE_MIN_DPI_REL = 0.015f;
    /** 10s 窗口内最多提交 8 次；连续 4 次后强制冷却 1.5s（第 8 轮 Q3 建议值）。 */
    private static final int RESIZE_MAX_PER_WINDOW = 8;
    private static final long RESIZE_RATE_WINDOW_MS = 10_000L;
    private static final int RESIZE_BURST_LIMIT = 4;
    private static final long RESIZE_COOLDOWN_MS = 1500L;

    private boolean started;
    private long firstLayoutAt;

    // ------------------------------------------------------------ 几何（每窗口独立）
    /** 当前 VD buffer 像素（真值）：只在 commit 时改，纹理布局/slot 换算/触摸换算都读它。 */
    private int vdW = DEFAULT_VD_W, vdH = DEFAULT_VD_H;
    /**
     * buffer → 窗口采样比（renderScale）。本期固定 1.0：VD 像素 == 槽位像素，
     * 不做额外采样（采样交给 WindowLayer 的 View scale），留字段说明几何模型。
     */
    private static final float RENDER_SCALE = 1f;
    /**
     * 单块虚拟屏的**显式三指标档案**（宽 × 高 × dpi）。三项独立可调、per-app 持久化。
     *
     * <p>几何关系见 {@link ScreenProfile}：窗口只决定 k（缩放系数），
     * 分辨率 = 档案 × k，**dpi 恒由档案决定，拖窗口永不改 dpi**。
     */
    private ScreenProfile profile = ScreenProfile.def();
    /** 当前 VD 密度（= profile.dpi；commit 时落定，纹理/触摸换算都读它）。 */
    private int dpi = ScreenProfile.DEF_DPI;
    /** 第二层限流的状态：10s 窗口内提交计数 / 连续 burst / 冷却截止。 */
    private long rateWindowStart, cooldownUntil;
    private int rateCount, burstCount;
    private long lastLayoutToAidlMs = -1;
    /** true = 内容区按档案比例居中（letterbox）；false = 铺满窗口（VD 宽高各自跟随，自由比例）。 */
    private boolean fitAspect;
    /** 窗口当前全屏（DesktopView 每帧写；只在动画收敛后为 true → 立即提交）。 */
    private boolean maximized;
    /** 窗口要求"内容铺满"（最大化 或「跟随窗口」）：只用于日志/判定；铺满由宿主放大裁切实现。 */
    private boolean fillMode;
    /**
     * 严格分辨率：虚拟屏**锁死**在档案的 w×h@dpi，不再跟着窗口像素走。
     * 用户显式指定分辨率（或 App 就必须固定逻辑尺寸）时开它 —— 这时画面由宿主缩放/letterbox，
     * 可能会有一点缩放与黑边，属于"另算"的例外（默认关闭：铺满模式 1:1 原生像素，最清晰）。
     */
    private boolean strictRes;
    /**
     * 渲染缩放百分比（25%..200%，默认 100%）。**只改"用多少像素渲染"，不改布局比例**：
     * 100% = 铺满时 1:1 原生像素；200% = 2 倍超采样（宿主再缩回去，更锐）；
     * 50% = 半分辨率（省算力/带宽，会糊一点）。dpi 同步乘这个比例，所以 dp 布局不变。
     */
    private int zoomPct = DEFAULT_ZOOM;
    /** 值域/默认值的**唯一来源**是 {@link GuestBackend}（面板对两类窗口共用同一行滑条）。 */
    static final int ZOOM_MIN = GuestBackend.ZOOM_MIN, ZOOM_MAX = GuestBackend.ZOOM_MAX;
    /** 新开 App 的默认缩放（用户定的 50%：窗口 540×960 时 = 1080×1920@320，画面高度仍是 960px）。 */
    static final int DEFAULT_ZOOM = GuestBackend.ZOOM_DEFAULT;
    /** 全屏时的强制缩放：1:1 原生像素，最清晰、也最省（不超采样）。 */
    static final int MAXIMIZED_ZOOM = 100;
    /** 最新目标几何：拖动窗口时每帧刷，tick() 按节流规则才真正提交。 */
    private int targetW = ScreenProfile.DEF_W, targetH = ScreenProfile.DEF_H,
            targetDpi = ScreenProfile.DEF_DPI;
    private long lastTargetAt, lastCommitAt, pendingSince;
    /**
     * resize 事务态：已提交新几何，等 TextureView onSizeChanged → {@link #onBufferResized}
     * → 新帧。期间不再提交新的 resize（同一窗口只排队 1 个，合并为最新）。
     */
    private boolean pendingResize, pendingApplied;
    /** 最近一次 layout 的槽位像素：日志里跟 VD 尺寸对比，看是否 1:1。 */
    final RectF lastSlotPx = new RectF();

    /**
     * 画面传输：{@code true} = 虚拟屏直接输出到窗口层里的 TextureView
     * （{@code frame_transport=surface_texture}，V5 默认）；{@code false} = 回滚到
     * JPEG/TCP（GuestMirror）或应用内 ImageReader（VdMirror）+ canvas 位图。
     */
    private final boolean surfaceMode;
    /** 窗口层交过来的纹理槽位（SurfaceTexture 的 producer 端）；null=还没有。 */
    private Surface guestSurface;
    private SurfaceMirror surfaceMirror;
    private final java.util.concurrent.atomic.AtomicLong inputAt =
            new java.util.concurrent.atomic.AtomicLong();

    /** 候选 activity：有些 App 的 launcher 会在内部跳转并逃到主屏，失败后换下一个候选 */
    private java.util.List<String> candidates;
    private int candIdx;
    private String currentActivity;

    volatile String status = "";
    private Runnable inv;
    volatile boolean launched;        // am start 返回 Status: ok
    volatile boolean gotFrame;
    volatile String lastError = "";
    private volatile boolean released;
    /** 关窗挂起中（scrcpy 那样：进程、虚拟屏、task 都留着，只是不再出画面）。 */
    private volatile boolean paused;
    /** 用户点了「停止 App」：关窗时必须真销毁 + force-stop，不能挂起。 */
    private volatile boolean stopped;

    /** 候选 activity 列表：launcher 优先，其余按名字排序（跳过明显的内部页）。 */
    private java.util.List<String> candidates() {
        if (candidates != null) return candidates;
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (activity != null) out.add(activity);
        try {
            android.content.pm.PackageInfo pi = context.getPackageManager()
                    .getPackageInfo(pkg, android.content.pm.PackageManager.GET_ACTIVITIES);
            if (pi.activities != null) {
                java.util.ArrayList<String> rest = new java.util.ArrayList<>();
                for (android.content.pm.ActivityInfo ai : pi.activities) {
                    if (ai.name == null || !ai.exported || ai.name.equals(activity)) continue;
                    rest.add(ai.name);
                }
                java.util.Collections.sort(rest);
                for (String n : rest) {
                    out.add(n);
                    if (out.size() >= 5) break;
                }
            }
        } catch (Throwable ignore) {
        }
        candidates = out;
        return candidates;
    }

    /** 该 App 所在的 Android 用户（应用分身 != 0）。 */
    private final int userId;

    VirtualAppDisplay(Context context, Runnable invalidate, String pkg, String activity,
                      String label, boolean surfaceMode) {
        this(context, invalidate, pkg, activity, label, surfaceMode, 0);
    }

    VirtualAppDisplay(Context context, Runnable invalidate, String pkg, String activity,
                      String label, boolean surfaceMode, int userId) {
        this.userId = userId;
        this.context = context;
        this.invalidate = invalidate;
        this.pkg = pkg;
        this.activity = activity;
        this.label = label;
        this.surfaceMode = surfaceMode;
        this.mirror = null;   // 真正创建在 layout() 里（要先判断 shell 侧服务是否可用）
        // 密度只看档案（默认 320dpi），**不再跟设备密度联动**：设备密度只决定桌面自身的 UI 尺寸
        this.dpi = profile.dpi;
        this.targetDpi = profile.dpi;
    }

    @Override
    public int displayId() {
        return mirror instanceof VdMirror ? ((VdMirror) mirror).displayId
                : (surfaceMirror != null ? surfaceMirror.displayId() : -1);
    }

    /**
     * 每帧由 DesktopView 调用：按槽位像素 + 档案算出目标分辨率（首次调用才真正建屏）。
     *
     * <p>分辨率 **不再是槽位像素本身**，而是档案按窗口缩放等比放大/缩小：
     * <pre>
     *   k = 槽位高 / REF_H             VD = (profile.w·k, profile.h·k) @ profile.dpi
     * </pre>
     * 所以 k=1（槽位高 960）时 VD 恰好等于档案；窗口拖大 → 分辨率等比变大（App 看到更多内容），
     * dpi 始终不变（文字在屏幕上的物理大小也不变，因为 s = REF_H/h 是恒定的）。
     */
    void layout(RectF slot) {
        lastSlotPx.set(slot);
        pollRotation();
        if (started) {
            recomputeTarget();
            return;
        }
        recomputeTarget();
        // 首次建屏：直接用计算出的目标几何建屏，避免"先建默认屏再 resize"
        vdW = targetW;
        vdH = targetH;
        dpi = targetDpi;
        if (firstLayoutAt == 0L) firstLayoutAt = android.os.SystemClock.elapsedRealtime();
        if (surfaceMode) {
            startSurface();
            return;
        }
        // shell 侧可信屏服务刚被拉起时需要一点时间：等它，别急着退回会逃逸的应用内虚拟屏
        if (!GuestServerProcess.isAvailable()) {
            GuestServerProcess.boot(context);
            if (android.os.SystemClock.elapsedRealtime() - firstLayoutAt < 3000L) {
                lastError = "";
                status = "正在准备可信虚拟屏…";
                return;
            }
        }
        started = true;
        inv = new Runnable() {
            @Override
            public void run() {
                if (!gotFrame) {
                    gotFrame = true;
                    Log.i(TAG, "首个帧到达 (" + label + ")");
                }
                if (VirtualAppDisplay.this.invalidate != null) {
                    VirtualAppDisplay.this.invalidate.run();
                }
            }
        };

        // 首选：shell 侧可信虚拟屏（子页面不会逃逸）。连接必须在后台线程做。
        if (GuestServerProcess.isAvailable()) {
            status = "正在准备可信虚拟屏…";
            final GuestMirror gm = new GuestMirror(nextSession++, pkg, activity, label, inv);
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    boolean ok = gm.connect();
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (released) return;
                            if (ok) {
                                mirror = gm;
                                gm.start(vdW, vdH, dpi, true);
                                gotFrame = true;
                                Log.i(TAG, "使用 shell 侧可信屏: " + label);
                            } else {
                                Log.w(TAG, "可信屏连接失败，退回应用内虚拟屏");
                                useFallback();
                            }
                            if (invalidate != null) invalidate.run();
                        }
                    });
                }
            }, "guest-connect-" + label);
            t.setDaemon(true);
            t.start();
            return;
        }


        useFallback();
    }

    /**
     * 纹理传输：建屏/启动/注入全走 AIDL（{@link GuestServiceClient}），画面直接落进
     * 窗口层 TextureView 的 SurfaceTexture —— 没有 ImageReader、没有 JPEG、没有 TCP 帧。
     */
    private void startSurface() {
        started = true;
        inv = new Runnable() {
            @Override
            public void run() {
                if (VirtualAppDisplay.this.invalidate != null) {
                    VirtualAppDisplay.this.invalidate.run();
                }
            }
        };
        GuestServiceClient client = GuestServiceClient.get(context);
        SurfaceMirror sm = new SurfaceMirror(client, nextSession++, pkg, activity, label,
                vdW, vdH, dpi, inv, userId);
        surfaceMirror = sm;
        mirror = sm;
        sm.setMousePassthrough(mouseMode == 1);   // spawnWindow 时 mirror 还不存在，这里补推一次
        sm.setKeyMode(keyMode);                   // 同上：键盘通道也可能是从配置读回来的
        if (mouseScheme != null) sm.setMouseScheme(mouseScheme);   // 鼠标语义同理（进程级，最后设的那个赢）
        client.watch(sm.screenId(), sm);
        client.bind();
        status = "正在准备纹理虚拟屏…";
        Log.i(TAG, "纹理传输: " + label + " (" + pkg + "/" + activity + ")");
        sm.start(vdW, vdH, dpi, true);
        // 纹理槽位可能先到（window layer 先布局）也可能后到，两边都调一次 setSurface
        if (guestSurface != null) sm.setSurface(guestSurface);
    }

    /**
     * 窗口层把 TextureView 的 SurfaceTexture 交过来（V5 的接缝）。
     *
     * <p><b>重连后画面变左上角 1:1 的修法</b>：buffer 尺寸必须与该窗口虚拟屏尺寸**恒等**。
     * 这里显式 {@code setDefaultBufferSize(vdW,vdH)}，并且 window layer 把 TextureView
     * 的布局尺寸也钉成同一对数值（缩放交给 View 变换）——TextureView 在自己的尺寸变化时会
     * 把默认 buffer 尺寸覆写成视图大小，三者相等才能让它永远不覆写出不一致的几何。
     */
    void attachGuestSurface(SurfaceTexture st) {
        st.setDefaultBufferSize(vdW, vdH);
        if (guestSurface != null) guestSurface.release();
        guestSurface = new Surface(st);
        Log.i(TAG, "纹理槽位已接管 " + label + " → " + vdW + "×" + vdH);
        if (surfaceMirror != null) surfaceMirror.setSurface(guestSurface);
    }

    /** TextureView 被销毁：先解绑虚拟屏输出，再放 producer 端 Surface。 */
    void detachGuestSurface() {
        if (surfaceMirror != null) surfaceMirror.clearSurface();
        if (guestSurface != null) {
            guestSurface.release();
            guestSurface = null;
        }
    }

    /** 当前交给虚拟屏的 Surface（{@code frame_transport=surface_texture} 才有）。 */
    Surface getGuestSurface() {
        return guestSurface;
    }

    boolean usesTexture() {
        return surfaceMode;
    }

    /** 纹理侧每收到一帧（window layer 转过来）。 */
    void onTextureFrame() {
        if (surfaceMirror != null) surfaceMirror.onTextureFrame();
        // ④ 新帧到了：这次 resize 事务收尾，下一次几何变更才能提交。
        // ★ 只有"已经把新尺寸下发给虚拟屏（pendingApplied）之后"的第一帧才算收尾。
        //   否则视频类 App 每秒几十帧，提交后 1~2ms 就来一帧把事务结掉，而真正的
        //   AIDL resize 还没发（它要等 TextureView.onSizeChanged）→ onBufferResized 被
        //   `!pendingResize` 挡掉 → 虚拟屏永远停在旧尺寸，而宿主按新尺寸算几何：
        //   实测抖音全屏后 display 仍是 1080×1920，画面只剩左边一条（用户报的"只占了左半边"）。
        if (pendingResize && pendingApplied) {
            long now = android.os.SystemClock.elapsedRealtime();
            long total = now - pendingSince;
            pendingResize = false;
            Log.i(TAG, "resize 事务完成 win=" + label + " " + vdW + "x" + vdH + "@" + dpi
                    + " layout→aidl=" + lastLayoutToAidlMs + "ms"
                    + " 提交→首帧=" + total + "ms");
            // Q1：首帧延迟是“几何切换是否卡住”的最早信号，超阀单独告警
            if (total > RESIZE_LATENCY_WARN_MS) {
                Log.w(TAG, "resize 首帧偏慢 win=" + label + " ms=" + total
                        + "（>" + RESIZE_LATENCY_WARN_MS + "ms，检查 producer 是否按新几何出帧）");
            }
        }
    }

    /** 兜底：应用内虚拟屏（非 TRUSTED，可能有子页面逃逸）。 */
    private void useFallback() {
        if (mirror != null) return;
        VdMirror vm = new VdMirror(context, new VdMirror.FrameListener() {
            @Override
            public void onFrame() {
                if (!gotFrame) {
                    gotFrame = true;
                    Log.i(TAG, "首个帧到达 (" + label + ")");
                }
                if (invalidate != null) invalidate.run();
            }
        });
        mirror = vm;
        if (mirror instanceof GuestInput) {
            ((GuestInput) mirror).setMousePassthrough(mouseMode == 1);
            ((GuestInput) mirror).setKeyMode(keyMode);   // 兜底分支只记日志（没有 uhid）
        }
        mirror.start(vdW, vdH, dpi, true);
        launch();
    }

    /**
     * 该窗口**档案**的宽高比（内容区比例 / “保持比例”模式的 letterbox 靠它）。
     * 注意：这是**未旋转**的比例；旋转后要用 {@link #effAspect()}。
     */
    float aspect() {
        return profile.aspect();
    }

    // ----------------------------------------------------------- 旋转（横屏）

    /**
     * 托管 App 自己请求的方向（{@code setRequestedOrientation(LANDSCAPE)}）。
     *
     * <p>为什么能拿到：VD 建屏时带了 {@code VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT}，
     * 平台会真的旋转这块屏（实测：请求后 {@code Display.getRotation()} 0 → 1、
     * Configuration 变成 land 960×540dp）。不带上那个 flag 的话 rotation 恒为 0 —— 那正是
     * 之前“托管 App 无法自动横屏”的根因。
     *
     * <p>方向是**平台/App 驱动**的，所以这里只读不写：我们从不调 {@code vd.resize} 去“转屏”，
     * 那会和 App 的 orientation 请求打架。
     */
    private volatile int rotation;

    // ------------------------------------------------- 像素预算（触顶封顶）

    /**
     * 宿主主屏的**实际像素**（由 DesktopView 每帧告知）= 虚拟屏的像素预算。
     *
     * <p>为什么需要：以前 VD = 槽位 / z 是无上限的 —— 50% 缩放下把窗口拉大，VD 就会跟着涨
     * （实测 1736×977 的槽位 → VD 3472×1954 ≈ 679 万像素 ≈ 27MB/帧）。而窗口永远不可能比
     * 主屏大，**超过主屏分辨率的那些像素一点也显示不出来**，只是白烧 GPU 合成与内存，
     * 极端情况下 App 还根本绘制不出来（用户原话）。
     *
     * <p>所以封顶值不写死（不再写 1080×1920），而是取**当前主屏实际分辨率**：
     * <pre>
     *   B = 主屏宽 × 主屏高                     （本机 2412×1080 ≈ 260 万像素）
     *   VD 目标 = 槽位 / z   →  若像素数 > B，两轴用同一个系数缩到 B 为止
     * </pre>
     * <p>两个必需的性质：
     * <ul>
     *   <li><b>不会多吃出黑边</b>：封顶用同一个系数作用在两轴上 → 比例不变；</li>
     *   <li><b>全屏天然 1:1</b>：全屏时槽位像素 == 主屏像素 == B，目标刚好等于 B，不被削 →
     *       s=1.0。所以"按主屏封顶"与"全屏 1:1"不冲突（用户 2026-11-22 的结论）。</li>
     * </ul>
     */
    private long pixelBudget;

    void setPixelBudget(int hostW, int hostH) {
        setPixelBudgetPx((long) Math.max(1, hostW) * Math.max(1, hostH));
    }

    /** 直接给像素数（调试用：`--ef vd_budget_mp` 可以放大/关掉预算做 A/B）。 */
    void setPixelBudgetPx(long px) {
        if (px == pixelBudget) return;
        pixelBudget = px;
        Log.i(TAG, "像素预算 win=" + label + " "
                + String.format(java.util.Locale.US, "%.2fM", px / 1_000_000f) + "px");
    }

    /** 最近一次几何是否被预算削过（供面板/日志展示）。 */
    private boolean capped;

    @Override
    public boolean capped() {
        return capped;
    }

    /**
     * 该窗口**实际**的宿主缩放 s = 槽位宽 / VD 宽（≠ 设定值时就说明触顶了）。
     *
     * <p>用户定稿：缩放百分比不跟实际脱钩 —— 每帧把实际 s 回写给 zoomPct，
     * 面板/持久化里看到的就是真实比例（见 {@link #syncZoomToActual()}）。
     */
    float effScale() {
        if (vdW <= 0 || lastSlotPx.width() <= 0f) return effectiveZoom() / 100f;
        return lastSlotPx.width() / vdW;
    }

    /**
     * 强制转屏（{@link GuestBackend#rotate}）：{@code cmd window fixed-to-user-rotation -d <id>} +
     * {@code cmd window user-rotation -d <id> lock <0|1>}，走 Shizuku（shell 身份）。
     *
     * <p>为什么命令串必须与远端逐字一致（{@code RemoteScreen.rotate}）：两边打的是同一个平台 API，
     * 串不同就会有一边“点了没反应”，而“方向三档对两类窗口语义一致”是 parity 的验收项（spec §8.2）。
     *
     * <p>{@code -1}（跟随 App）用的是 {@code fixed-to-user-rotation default} + {@code user-rotation free}：
     * 两件事都要做 —— 只解 free 不清 default，平台仍会把方向钉在用户上一次锁的值上。
     */
    @Override
    public void rotate(final int mode) {
        final int id = displayId();
        if (id < 0) {
            // 屏还没建好：这一条命令没有目标（真发出去只会是 displayId=-1 的未知屏）
            Log.w(TAG, "设方向：虚拟屏还没就绪 kind=local mode=" + mode);
            return;
        }
        Log.i(TAG, "设方向 display=" + id + " mode=" + mode);
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                if (mode < 0) {
                    ShizukuBridge.run("cmd window fixed-to-user-rotation -d " + id + " default");
                    ShizukuBridge.run("cmd window user-rotation -d " + id + " free");
                } else {
                    ShizukuBridge.run("cmd window fixed-to-user-rotation -d " + id + " enabled");
                    ShizukuBridge.run("cmd window user-rotation -d " + id + " lock " + mode);
                }
            }
        });
    }

    /**
     * 读一次平台 rotation（DisplayInfo 是系统缓存，很便宜）。
     *
     * <p>**必须能被绘制循环之外的定时器独立调用**：以前只在 {@link #layout} 里读，而 layout 只在
     * “这一帧要画这个窗口”时才跑 —— 窗口静止/被遮挡/挂起时根本不跑，于是 App 已经转了、
     * 我们这边 rot 还是 0，画面就被拉宽（实测症状）。现在 DesktopView 另有 250ms 轮询。
     */
    int pollRotation() {
        int id = displayId();
        if (id >= 0) {
            try {
                android.hardware.display.DisplayManager dm =
                        (android.hardware.display.DisplayManager)
                                context.getSystemService(Context.DISPLAY_SERVICE);
                android.view.Display d = dm == null ? null : dm.getDisplay(id);
                if (d != null) {
                    int r = d.getRotation();
                    if (r != rotation) {
                        int old = rotation;
                        rotation = r;
                        Log.i(TAG, "rotation 变化 win=" + label + " " + old + " -> " + r
                                + "（" + (old % 2 == 1 ? "landscape" : "portrait") + " → "
                                + (r % 2 == 1 ? "landscape" : "portrait") + "）");
                    }
                }
            } catch (Throwable ignore) {
            }
        }
        return rotation;
    }

    int rotation() {
        return rotation;
    }

    /** 1 / 3 = 横屏（90°/270°）。 */
    boolean isLandscape() {
        return (rotation & 1) == 1;
    }

    /** 旋转后实际用户看到的宽高比（横屏时是档案比例的倒数）。 */
    @Override
    public float effAspect() {
        float a = profile.aspect();
        return isLandscape() ? 1f / a : a;
    }

    /** 旋转后的有效像素（横屏时宽高互换）——触摸换算/日志用它，几何推导用 vdW/vdH。 */
    int effW() {
        return isLandscape() ? vdH : vdW;
    }

    int effH() {
        return isLandscape() ? vdW : vdH;
    }

    /** 档案：宽 × 高 × dpi（三项独立，per-app 持久化）。 */
    ScreenProfile profile() {
        return profile;
    }

    /**
     * 换档案（面板/adb 改分辨率或 dpi）。
     *
     * <p>只重算目标几何并立即提交，**不动虚拟屏本身**：建屏/销毁的路径一条也不走
     * （release+create 会让 PUBLIC 屏里的 task 被系统搬回主屏）。
     */
    void setProfile(ScreenProfile p) {
        if (p == null) return;
        ScreenProfile c = p.clamped();
        if (c.same(profile)) return;
        ScreenProfile old = profile;
        profile = c;
        Log.i(TAG, "profile 提交 win=" + label + " " + old + " -> " + c
                + " dp=" + c.dpW() + "x" + c.dpH());
        recomputeTarget();
        flushNow();
    }

    /** 只改密度（“密度”这一项单独调）：分辨率不变，逻辑空间变换 → 控件变大/变小。 */
    @Override
    public void setDpi(int d) {
        setProfile(profile.withDpi(d));
    }

    /**
     * 一次性改「分辨率 + 密度」（面板点一下就走这里）。
     *
     * <p>本机 = 换档案 + 立即提交几何，{@code VirtualDisplay.resize} 是原子操作，
     * 不重建屏也不重启 App。
     */
    @Override
    public void setVdSpec(int w, int h, int dpi) {
        setProfile(new ScreenProfile(w, h, dpi));
    }

    /** 本机的 VD 合法域 = 平台 VirtualDisplay 的限制（最小边 220dp、单边 ≤4096）。 */
    @Override
    public int[] clampVdSpec(int w, int h) {
        ScreenProfile c = new ScreenProfile(w, h, profile.dpi).clamped();
        return new int[]{c.w, c.h};
    }

    /**
     * 标称规格 = **档案**（不是 {@link #vdW()}/{@link #vdH()}：那是生效像素，跟着槽位/缩放变）。
     * 面板的分辨率下拉与"自定义"都以档案为基准，否则选中项永远对不上。
     */
    @Override
    public int[] nominalVdSpec() {
        return new int[]{profile.w, profile.h};
    }

    /** 档案定死的屏幕缩放（VD 像素 → 桌面像素）= REF_H / h。 */
    float displayScale() {
        return profile.displayScale();
    }

    @Override
    public void setFitAspect(boolean fit) {
        if (fit == fitAspect) return;
        fitAspect = fit;
        Log.i(TAG, "fitAspect 提交 win=" + label + " fit=" + fit);
    }

    @Override
    public boolean fitAspect() {
        return fitAspect;
    }

    /** 全屏（DesktopView 只在动画收敛后交 true）：只改变“立即提交”，**不改 dpi/档案**。 */
    void setMaximized(boolean max) {
        if (max == maximized) return;
        maximized = max;
        Log.i(TAG, "maximized 提交 win=" + label + " max=" + max
                + " prof=" + profile + " vd=" + vdW + "x" + vdH + "@" + dpi
                + " zoom=" + zoomPct + "% -> 生效 " + effectiveZoom() + "%"
                + (max ? "（全屏强制 100%）" : "（还原用户设置）"));
        flushNow();
    }

    /** 跳过去抖，立刻把目标几何提交上去（用户显式操作：改档案/改 dpi/切全屏）。 */
    private void flushNow() {
        lastTargetAt = -100_000L;
        lastCommitAt = -100_000L;
        cooldownUntil = 0L;
        tick(android.os.SystemClock.elapsedRealtime());
    }

    /**
     * 槽位像素 + 档案 → 目标 VD 尺寸。
     *
     * <p>只用一个缩放系数 k = 槽位高 / REF_H（“跟随窗口”模式下宽高各自算自己的 k，
     * 得到自由比例）。分辨率按 k 等比变，dpi 恒取自档案。
     */
    private void recomputeTarget() {
        // 旋转期间**冻结几何**：分辨率只由竖屏几何决定。
        //
        // 实测的坑（不冻结会来回震荡）：App 请求横屏 → 平台 rotation=1 → 我们把窗口摆成横的
        // → 横窗算出的 k≈1.8 → resize VD 到 1953×3472 → **平台因 bounds 变了把 rotation 打回 0**
        // → 我们又转回竖窗 → resize 回 1080×1920 → 平台又给 rotation=1 …… 三段日志死循环。
        // 处理成“旋转不改分辨率”后，横屏只是把同一张画面放大/缩小到横窗（跟手机转屏一样）。
        if (strictRes) {
            // 严格分辨率：VD 就是档案本身，不乘 k、不跟槽位。
            // 窗口怎么变只影响宿主侧的缩放（可能 letterbox），屏内布局永远稳定 —— 这是
            // "用户指定了分辨率" / "App 必须固定逻辑尺寸" 时的例外路径。
            if (laneLogNeeded(profile.w, profile.h)) {
                Log.i(TAG, "fill 几何 win=" + label + " strict -> vd=" + profile.w + "x"
                        + profile.h + "@" + profile.dpi + "（锁定档案）");
            }
            // 锁定分辨率 = 完全按档案（连缩放也不参与），dpi 永远是档案里设的那个
            requestGeometry(profile.w, profile.h, profile.dpi);
            return;
        }
        if (isLandscape()) return;
        float slotW = Math.max(1f, lastSlotPx.width());
        float slotH = Math.max(1f, lastSlotPx.height());
        // ★ 统一规则（用户定稿）：**缩放百分比就是"宿主缩放 s"本身**，没有隐藏系数。
        //   VD 像素 = 槽位像素 / zoom  →  宿主侧 s = 槽位/VD = zoom/100。
        //   100% = 1:1 原生像素（最清晰）；50% = 2 倍超采样；200% = 放大（会糊）。
        //   dpi 恒按档案设置（永不动态推导）→ 缩放越低，逻辑 dp 越多、字越小。
        //   「保持比例」只影响**槽位怎么算**（是否按档案比例 letterbox），不再影响分辨率公式。
        int effZoom = effectiveZoom();
        float z = Math.max(0.05f, effZoom / 100f);
        int wantW = Math.round(slotW / z);
        // 高由宽按槽位比例反算 → 任意百分比下比例都精准（不靠两轴各自取整）
        int wantH = Math.max(1, Math.round(wantW * slotH / Math.max(1f, slotW)));

        // ★★ 像素预算封顶（用户 2026-11-22 定稿）：VD 像素不超过**主屏实际像素**。
        //   超过主屏的像素永远显示不出来，只是白烧 SurfaceFlinger 合成与内存，
        //   极端情况 App 根本画不出来。封顶用**同一个系数**作用在两轴 → 比例不变 → 不多吃黑边。
        //   两个性质（已验证）：① 窗口 ≤ 主屏 ⇒ 封顶后 s ≤ 1，即**只会降超采样、永远不会变糊**；
        //                    ② 全屏时槽位像素 == 主屏像素 == 预算 → 目标刚好不被削 → 1:1。
        // 预算夹取走**共享函数**（与远端 RemoteWindow.layout 同一份数学，见 ScreenProfile.clampToBudget）
        int[] cappedWH = ScreenProfile.clampToBudget(wantW, wantH, pixelBudget);
        boolean hitCap = cappedWH[0] != wantW || cappedWH[1] != wantH;
        wantW = cappedWH[0];
        wantH = cappedWH[1];
        // capped 的语义是"**虚拟屏已经吃满主屏像素预算**（再大也不会加像素）"，
        // 而不是"这一帧被削过" —— 因为下面回写缩放后，下一帧请求值恰好等于预算，
        // 用"被削过"会一帧亮一帧灭（面板会闪）。用像素数逼近预算来判定，才是稳定信号。
        // 注意：全屏时它也会是 1（槽位像素 == 主屏像素），这是同一个事实的另一面。
        capped = pixelBudget > 0 && (long) wantW * wantH >= pixelBudget * 995L / 1000L;

        // 缩放%不脱钩：把**实际的**宿主缩放 s = 槽位宽 / VD 宽 回写给 zoomPct。
        // 为什么：封顶之后窗口再大也不会改 VD，若还显示“50%”就是假数据；回写后
        // 面板/持久化里的数字永远等于实际画面比例，而且自洽 —— 下一帧用新 z 反算
        // 得到的就是同一个 VD（s = slot/VD 是它的不动点），不会震荡。
        // 不在这些情况下回写（否则会把用户的设置冲掉）：全屏（强制 100%）/ 锁定分辨率 / 横屏冻结。
        // ★ 缩放值**不回写**（用户 2026-11-22 第二轮反馈：回写会把虚拟屏钉死）。
        //   数学上讲得很清楚：VD = 槽位/z，若再把 z 回写成 槽位/VD，代进去就是 VD := VD ——
        //   虚拟屏永远不变，拖窗口只剩放大（表现为"拖的是缩放不是窗口"）。
        //
        //   所以两个量必须分开：
        //     · zoomPct（z）  = **用户的不变量**，拖窗口时 VD = 槽位/z 跟着变 → 改的是分辨率；
        //     · effScale（s）= 实际渲染比例，**只用于显示**（未触顶时 s == z，触顶后才 > z）。
        //   这样"数值等于实际"依然成立（面板/dump 都显示 s）：预算内 s 就是 50%，触顶后显示 75%，
        //   窗口缩回来 s 自动回到 50% —— 没有棘轮，也不会再把分辨率钉死。
        if (!maximized && !strictRes && wantW > 0) {
            int actual = Math.round(100f * slotW / wantW);
            if (Math.abs(actual - lastZoomLog) >= 5) {
                lastZoomLog = actual;
                Log.i(TAG, "缩放/实际 win=" + label + " 设定=" + zoomPct + "% 实际=" + actual
                        + "%" + (hitCap ? "（虚拟屏触顶：" + wantW + "x" + wantH + "）" : "")
                        + " slot=" + (int) slotW + "x" + (int) slotH);
            }
        }

        if (laneLogNeeded(wantW, wantH)) {
            Log.i(TAG, "几何 win=" + label + (fillMode ? " 铺满" : " 保持比例")
                    + " slot=" + (int) slotW + "x" + (int) slotH
                    + " zoom=" + effZoom + "%" + (maximized ? "（全屏强制）" : "")
                    + " -> vd=" + wantW + "x" + wantH
                    + "@" + profile.dpi + "（dpi 固定，s=" + (effZoom / 100f) + "）"
                    + (hitCap ? " 【触顶 budget=" + String.format(java.util.Locale.US,
                    "%.2fM", pixelBudget / 1_000_000f) + "px】" : ""));
        }
        requestGeometry(wantW, wantH, profile.dpi);
    }

    /** 缩放跟随日志的节流游标（只在变化 ≥5% 时打一行）。 */
    private int lastZoomLog = -999;

    /** fill 几何日志：只在目标值变化时打一行（拖窗口时否则每帧一条）。 */
    private int lastFillLogW = -1, lastFillLogH = -1;

    private boolean laneLogNeeded(int w, int h) {
        if (w == lastFillLogW && h == lastFillLogH) return false;
        lastFillLogW = w;
        lastFillLogH = h;
        return true;
    }

    @Override
    public boolean hasFrame() {
        if (mirror instanceof GuestMirror && !((GuestMirror) mirror).error().isEmpty()) return false;
        return mirror != null && mirror.hasFrame();
    }

    /**
     * 这块虚拟屏能不能接收注入：屏还在就够（不要求「已经有帧」——挂起恢复后
     * App 画面是静止的，可能一直没有新帧，这时恰恰需要用户的第一下点击去唤醒它重绘）。
     * 会话恢复出来的旧窗口它的 VirtualDisplay 已不存在 → displayId &lt; 0 → false。
     */
    @Override
    public boolean inputReady() {
        return !released && !paused && displayId() >= 0;
    }

    String error() {
        if (mirror instanceof GuestMirror) return ((GuestMirror) mirror).error();
        if (surfaceMirror != null) return surfaceMirror.error();
        return "";
    }

    void drawInto(Canvas c, RectF slot) {
        if (mirror != null) mirror.drawInto(c, slot);
    }


    @Override
    public int vdW() {
        return vdW;
    }

    @Override
    public int vdH() {
        return vdH;
    }

    /** 记录"最新目标几何"，不立刻发命令 —— 真正提交在 {@link #tick}（拖动时每帧都会调）。 */
    void requestGeometry(int w, int h, int d) {
        int td = clampDpi(d);
        // **等比**夹取：先按最小边放大/按最大边缩小，同一个系数作用在宽高上 ——
        // 各轴独立夹会把比例改掉（历史 bug：540×960 的窗口被夹成 440×480）。
        // 最小边夹取走**共享函数**（与远端同一份数学）
        int[] ms = ScreenProfile.clampMinSide(w, h, td);
        w = ms[0];
        h = ms[1];
        float f = 1f;
        float mx = Math.max(w, h);
        long area = (long) Math.round(w * f) * Math.round(h * f);
        if (area > (long) ScreenProfile.MAX_SIDE * ScreenProfile.MAX_SIDE) {
            f *= (float) Math.sqrt(
                    (double) ScreenProfile.MAX_SIDE * ScreenProfile.MAX_SIDE / area);
        }
        // 向上取偶（与远端 clampSpec 同一条规则，见 ScreenProfile.evenAlign 的注释）
        int tw = ScreenProfile.evenAlign(Math.max(1, Math.round(w * f)));
        int th = ScreenProfile.evenAlign(Math.max(1, Math.round(h * f)));
        if (tw == targetW && th == targetH && td == targetDpi) return;
        targetW = tw;
        targetH = th;
        targetDpi = td;
        lastTargetAt = android.os.SystemClock.elapsedRealtime();
    }

    /** 只改宽高时用：密度仍取自档案（**拖窗口永不改 dpi**）。 */
    void requestGeometry(int w, int h) {
        requestGeometry(w, h, profile.dpi);
    }

    /** 拖拽进度中：跳过去抖，让 VD 分辨率在慢拖时也能跟着变（限流/幂等仍生效）。 */
    private boolean dragging;
    /** 拖动结束后要立即提交一次（不等去抖/限流）；见 {@link #setDragging}。 */
    private boolean forceCommit;

    void setFillMode(boolean fill) {
        if (fillMode == fill) return;
        fillMode = fill;
        Log.i(TAG, "fillMode 提交 win=" + label + " fill=" + fill);
    }

    /** 铺满模式：虚拟屏比例 == 窗口比例（本窗口下方向请求应被忽略，见 DesktopView#syncRotation）。 */
    boolean fillMode() {
        return fillMode;
    }

    /** 严格分辨率：虚拟屏锁定档案，不跟随窗口像素。 */
    @Override
    public void setStrictRes(boolean strict) {
        if (strictRes == strict) return;
        strictRes = strict;
        Log.i(TAG, "严格分辨率 win=" + label + " strict=" + strict);
        flushNow();
    }

    @Override
    public boolean strictRes() {
        return strictRes;
    }

    /** 渲染缩放百分比（25..200）。改完立即提交一次几何。 */
    @Override
    public void setZoomPct(int pct) {
        int v = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, pct));
        if (v == zoomPct) return;
        zoomPct = v;
        Log.i(TAG, "渲染缩放 win=" + label + " zoom=" + v + "%");
        flushNow();
    }

    /** 用户设定的缩放（面板里显示/编辑的那个）。 */
    @Override
    public int zoomPct() {
        return zoomPct;
    }

    /**
     * **实际生效**的缩放：全屏时强制 {@link #MAXIMIZED_ZOOM}(100% = 1:1)，
     * 退出全屏自动回到用户设的值（用户要求：全屏 100%，还原后回原比例）。
     * 只覆盖渲染，不改 `zoomPct`，所以不会污染 per-app 持久化的设置。
     */
    @Override
    public int effectiveZoom() {
        return maximized ? MAXIMIZED_ZOOM : zoomPct;
    }

    /** 实测比例 = 槽位宽 / VD 宽（见 {@link #effScale()}）；预算削过时会大于设定值。 */
    @Override
    public int actualZoomPct() {
        return Math.round(effScale() * 100f);
    }

    void setDragging(boolean d) {
        if (dragging == d) return;
        dragging = d;
        if (!d) {
            // 松手：几何一次到位。拖动期间一次都没提交过，所以那些限流/去抖全部不适用
            forceCommit = true;
            Log.i(TAG, "resize 松手（几何待提交）win=" + label
                    + " target=" + targetW + "x" + targetH + "@" + targetDpi
                    + " 当前=" + vdW + "x" + vdH + "@" + dpi);
        }
    }

    boolean isDragging() {
        return dragging;
    }

    /** 目标几何与已提交几何还没对齐（拖动中未提交 / resize 事务在飞）→ 画面比例会暂时对不上。 */
    boolean pendingGeometry() {
        return pendingResize || targetW != vdW || targetH != vdH || targetDpi != dpi;
    }

    /**
     * 每帧由 DesktopView 调：满足节流条件才把目标几何提交成新的 VD 尺寸。
     *
     * <p><b>为什么必须三条腿同步</b>：TextureView 的布局尺寸 / SurfaceTexture 的默认 buffer
     * 尺寸 / 虚拟屏输出尺寸必须恒等，否则 TextureView 会按自己的视图尺寸覆写 buffer，
     * 画面退化成左上角 1:1（wiki 记录过的老坑）。所以这里只"记账 + 触发重排"，
     * 真正的 AIDL resize 留到 {@link #onBufferResized}（那时 buffer 尺寸已设好）。
     */
    void tick(long now) {
        if (released) return;
        if (!started) return;          // 建屏前没有 mirror 可提交；首次建屏几何在 layout() 里直接落定
        if (pendingResize) {
            if (now - pendingSince < RESIZE_STALE_MS) return;
            Log.w(TAG, "resize 事务超时 win=" + label + "（槽位未回调/没有新帧）");
            if (!pendingApplied) applyToMirror(vdW, vdH, dpi);
            pendingResize = false;
        }
        // 挂起态只记目标值：挂起屏不随控制面重放，现在提交会和记录对不上，恢复后再走这里
        if (paused) return;
        int w = targetW, h = targetH, d = targetDpi;
        if (w == vdW && h == vdH && d == dpi) {
            forceCommit = false;
            return;
        }
        // 拖动期间也**照常提交几何**（用户要求：缩放比例固定时，改窗口大小应该改的是分辨率，
        // 而不是让画面整体缩放）。但要有节流：每 150ms 一次 + 变化够大才提交，
        // 再叠加下面的 10s/8 次 & 连续 4 次冷却，避免把 guest 拖死。
        if (dragging && !forceCommit) {
            if (now - lastCommitAt < RESIZE_DRAG_INTERVAL_MS) return;
            if (!bigEnough(w, h, d)) return;
        }
        boolean force = forceCommit;
        forceCommit = false;
        if (!maximized && !force) {
            // 拖动中跳过"目标稳定 180ms"的去抖（目标一直在变，否则永远等不到），
            // 改由上面的 150ms 拖动间隔 + bigEnough 控制频率。
            if (!dragging && now - lastTargetAt < RESIZE_DEBOUNCE_MS) return;
            if (now - lastCommitAt < RESIZE_MIN_INTERVAL_MS) return;
            if (!bigEnough(w, h, d)) return;
            // 第二层限流（ChatGPT 第 8 轮 Q3）：10s 内最多 8 次；连续 4 次后冷却 1.5s。
            // 慢拖时窗口尺寸一直在变，TextureView 继续跟随视口，VD 只在限流窗口里更新。
            if (now < cooldownUntil) return;
            if (now - rateWindowStart > RESIZE_RATE_WINDOW_MS) {
                rateWindowStart = now;
                rateCount = 0;
            }
            if (rateCount >= RESIZE_MAX_PER_WINDOW) {
                Log.i(TAG, "resize 限流 win=" + label + " 10s 内已提交 " + rateCount + " 次，暂缓");
                return;
            }
        }
        if (now - lastCommitAt > 400L) burstCount = 0;      // 间隔够久就不算连续
        if (force) {
            // 松手提交：把限流计数清零，否则紧接着的下一次操作会直接进冷却
            rateCount = 0;
            burstCount = 0;
            cooldownUntil = 0;
            rateWindowStart = now;
        } else {
            burstCount++;
            rateCount++;
        }
        if (burstCount > RESIZE_BURST_LIMIT) {
            cooldownUntil = now + RESIZE_COOLDOWN_MS;
            burstCount = 0;
            Log.i(TAG, "resize 连续提交 " + RESIZE_BURST_LIMIT + " 次，冷却 "
                    + RESIZE_COOLDOWN_MS + "ms win=" + label);
        }
        commit(w, h, d, now);
    }

    /** 变化够大才值得打断 guest 一次重排（32px / 3%；dpi 8 / 1.5%）。 */
    private boolean bigEnough(int w, int h, int d) {
        return Math.abs(w - vdW) >= RESIZE_MIN_PX
                || Math.abs(w - vdW) >= vdW * RESIZE_MIN_REL
                || Math.abs(h - vdH) >= RESIZE_MIN_PX
                || Math.abs(h - vdH) >= vdH * RESIZE_MIN_REL
                || Math.abs(d - dpi) >= RESIZE_MIN_DPI
                || Math.abs(d - dpi) >= dpi * RESIZE_MIN_DPI_REL;
    }

    /** ① 记账；下一帧 WindowLayer.sync 会按新尺寸 setLayoutParams（→②buffer →③AIDL →④新帧）。 */
    private void commit(int w, int h, int d, long now) {
        Log.i(TAG, "resize 提交 win=" + label + " " + w + "x" + h + "@dpi=" + d
                + "（原 " + vdW + "x" + vdH + "@" + dpi + "）slot="
                + Math.round(lastSlotPx.width()) + "x" + Math.round(lastSlotPx.height())
                + " scale=" + RENDER_SCALE + " display=" + displayId());
        boolean sizeChanged = (w != vdW || h != vdH);
        vdW = w;
        vdH = h;
        dpi = d;
        lastCommitAt = now;
        pendingSince = now;
        pendingApplied = false;
        if (!surfaceMode) {
            // 非纹理传输（image_reader / TCP 回滚路径）没有 TextureView 的 onSizeChanged，
            // 直接提交给 mirror，不用等事务回调
            applyToMirror(w, h, d);
            pendingResize = false;
            pendingApplied = true;
            return;
        }
        if (!sizeChanged) {
            // 只改密度（per-app 缩放）：buffer 尺寸没变 → TextureView 不会回调 onSizeChanged，
            // 等事务会白等到超时。直接提交，VirtualDisplay.resize 本身是原子的一次调用。
            applyToMirror(w, h, d);
            pendingResize = false;
            pendingApplied = true;
            Log.i(TAG, "resize 完成（仅密度） win=" + label + " " + w + "x" + h + "@" + d);
            return;
        }
        pendingResize = true;
        // 推一帧：下一帧 WindowLayer.sync → applyVdSize() 才会看到新的 vdW/vdH
        if (invalidate != null) invalidate.run();
    }

    /**
     * ②③ TextureView 已按新尺寸设好 buffer，现在提交 AIDL resize。
     * 由 WindowLayer 的 {@code TextureView.onSizeChanged} 调（那时 LayoutParams 已生效）。
     */
    void onBufferResized(int w, int h) {
        if (released) return;
        if (!pendingResize) {
            // 事务被提前结掉的历史路径（见 onTextureFrame 注释）：只要视图尺寸确实等于当前目标，
            // 就补一次下发，绝不让"宿主以为 4096×1832、虚拟屏其实还是 1080×1920"这种状态留下来。
            if (w == vdW && h == vdH) {
                Log.w(TAG, "resize 补下发 win=" + label + " " + w + "x" + h + "@" + dpi
                        + "（事务被提前结掉）");
                applyToMirror(w, h, dpi);
                pendingApplied = true;
            }
            return;
        }
        lastLayoutToAidlMs = android.os.SystemClock.elapsedRealtime() - pendingSince;
        Log.i(TAG, "resize buffer 就绪 win=" + label + " " + w + "x" + h + "@" + dpi
                + " layout→aidl=" + lastLayoutToAidlMs + "ms");
        applyToMirror(w, h, dpi);
        pendingApplied = true;
    }

    private void applyToMirror(int w, int h, int d) {
        if (mirror == null) return;
        if (mirror instanceof SurfaceMirror) {
            // SurfaceMirror 内部合成**一次** AIDL resize（宽高+密度一起换，VD 的 resize 是原子的）
            ((SurfaceMirror) mirror).resize(w, h, d);
        } else {
            mirror.setSize(w, h);
            mirror.setDpi(d);
        }
    }

    /** 密度夹取：只看物理合理性（96..960），与窗口无关。 */
    private int clampDpi(int d) {
        // 下限放到 40：渲染缩放 25% 时 dpi 会算到 80 甚至更低，旧下限 96 会把它硬夹住，
        // 于是 dp 空间被悄悄改掉 —— 表现就是"拖缩放把布局也改了"（用户报的问题）。
        return Math.max(40, Math.min(960, d));
    }

    /**
     * 夹进档案的合法域（每边 ≥ 220dp 对应的像素、≤ 4096）。
     * 以前是把 VD 像素夹到**屏幕尺寸**——那会把 1080×2400 的档案静默夹成 1080×1080，已拆。
     */
    /**
     * 尺寸夹取。**最小边必须按"本次要用的 dpi"算**，不能用档案 dpi：
     * 渲染缩放 25% 时 dpi 只有 80，最小边应是 ceil(220dp×80/160)=110px；
     * 旧写法用档案 dpi(320) 算出 440px，把 270×480 硬夹成 440×480 ——
     * 比例被改掉，dp 空间从 540×960 变成 880×480，表现就是"改缩放把布局也改了"（用户报的）。
     */
    private int clampSide(int px, int dpiForMin) {
        int minSide = (int) Math.ceil(ScreenProfile.MIN_TASK_DP * Math.max(1, dpiForMin) / 160f);
        minSide = Math.max(1, Math.min(ScreenProfile.MAX_SIDE, minSide));
        return Math.max(minSide, Math.min(ScreenProfile.MAX_SIDE, px));
    }

    private int clampW(int w) {
        return clampSide(w, dpi);
    }

    private int clampH(int h) {
        return clampSide(h, dpi);
    }

    @Override
    public int dpi() {
        return dpi;
    }

    /** 日志/面板用：分辨率 × 密度 × 逻辑 dp × 屏幕缩放。 */
    String profileDesc() {
        return profile.describe();
    }

    @Override
    public String describe() {
        if (mirror == null) return status;
        return mirror.describe();
    }

    // ---------------------------------------- GuestBackend：种类 / 能力 / 输入转发
    //
    // 这些方法让本机虚拟屏和远端窗口在上层**长得一样**：DesktopView 只认 GuestBackend，
    // 面板只按 caps() 渲染，输入分派只走 touchDown/touchMove/touchUp + keyInject。

    @Override
    public int kind() {
        return KIND_LOCAL;
    }

    @Override
    public String kindName() {
        return "local";
    }

    /**
     * 本机能力**全部 LIVE**：改规格只是改 VD 的尺寸/密度（{@code vd.resize}），
     * 既不重建屏也不重启 App，所以没有任何"会重启该 App"的代价标签。
     *
     * <p>用静态常量而不是每次 new：面板每帧都会读这张表（appRows() 在拖动滑条时每帧重算），
     * 而它对本机是**不变量**（能力不随运行状态变）。
     */
    private static final Caps CAPS = new Caps();

    @Override
    public Caps caps() {
        // 真鼠标(uhid) 这一档默认不出现：服务端默认不建 uhid 鼠标（见 Uhid.createMouse 注释），
        // 面板里留着只会"选了没反应"。带上开关一起联动，A/B 时两边一致。
        CAPS.uhidMouse = propInt("debug.macdesk.uhid_mouse", 1) != 0;
        return CAPS;
    }

    /** 读系统属性（读不到按默认值走，不要抛）。 */
    private static int propInt(String key, int def) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            return (Integer) c.getMethod("getInt", String.class, int.class).invoke(null, key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    /**
     * 本机不因最小化/挂起降档：VirtualDisplay 本来就按槽位尺寸按需渲染，再降只会让恢复时黑一帧。
     * 关窗挂起走 {@code DesktopView.suspendWindow}（保留 VD/进程/输出，只停救援巡检）。
     */
    @Override
    public boolean suspendBackend(boolean on) {
        return false;
    }

    /** 3 参触摸（界面与远端同形）：本机不关心 downTime，按下时刻自己记在 touchDownAt。 */
    @Override
    public void touchDown(float x, float y, long downTime) {
        touchDown(x, y);
    }

    @Override
    public void touchMove(float x, float y, long downTime) {
        touchMove(x, y);
    }

    @Override
    public void touchUp(float x, float y, long downTime) {
        touchUp(x, y);
    }

    @Override
    public void tap(float x, float y) {
        GuestInput gi = in();
        if (gi != null) {
            gi.tap(x, y);
            return;
        }
        gestureAt(x, y, true);          // 兜底（应用内虚拟屏没有注入通道）
    }

    @Override
    public void swipe(float x1, float y1, float x2, float y2, int durMs) {
        GuestInput gi = in();
        if (gi != null) gi.swipe(x1, y1, x2, y2, durMs);
    }

    @Override
    public void touch(int action, float x, float y, long downTime) {
        if (action == 0) touchDown(x, y);
        else if (action == 1) touchMove(x, y);
        else touchUp(x, y);
    }

    @Override
    public void mouse(int action, float x, float y, int buttonState, int meta,
                      float vscroll, float hscroll) {
        GuestInput gi = in();
        if (gi != null) gi.mouse(action, x, y, buttonState, meta, vscroll, hscroll);
    }

    @Override
    public void key(int code) {
        injectKey(code);
    }

    @Override
    public void keyInject(int action, int keyCode, int meta) {
        keyEvent(action == 0, keyCode, meta);
    }

    @Override
    public void sendAsync(boolean async) {
        sendAsyncMode(async);
    }

    @Override
    public void setMousePassthrough(boolean on) {
        GuestInput gi = in();
        if (gi != null) gi.setMousePassthrough(on);
    }

    // ------------------------------------------------------------ 启动 / 停止

    /** 把本窗口的 App 启动到这块虚拟屏。 */
    void launch() {
        final int id = displayId();
        if (id < 0) {
            lastError = "虚拟屏未就绪";
            return;
        }
        launched = false;
        lastError = "";
        currentActivity = candidates().get(Math.min(candIdx, candidates().size() - 1));
        // 直接把 App 启动到这块虚拟屏（shell 身份）。不要绕自家 GuestHost：
        // 那是"同一 tap 内的内部跳转"，系统会把整个 task 判断为可迁移而搬回主屏。
        final String cmd = "am start -W --display " + id + " --user " + userId
                + " -f 0x18000000 -n "
                + pkg + "/" + currentActivity;
        Runnable job = new Runnable() {
            @Override
            public void run() {
                if (released) return;
                String res = ShizukuBridge.run(cmd);
                if (res == null) res = Privilege.sh(cmd);
                final String out = res;
                final boolean ok = out != null && out.contains("Status: ok");
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (released) return;
                        launched = ok;
                        if (!ok) {
                            lastError = out == null
                                    ? "无法启动：" + pkg + "\n需要 Shizuku 授权或平台签名 priv-app"
                                    : ("启动失败：\n" + trim(out));
                            Log.w(TAG, "guest 启动失败 " + pkg + " :: " + trim(out == null ? "" : out));
                        } else {
                            Log.i(TAG, "guest 已启动到 display " + id + " :: " + pkg);
                        }
                        if (invalidate != null) invalidate.run();
                    }
                });
            }
        };
        if (ShizukuBridge.isReady() || Privilege.hasRoot()) {
            ShizukuBridge.exec(job);
        } else {
            // 没有 shell 特权，但本进程自己拥有这块虚拟屏（平台签名持有 INTERNAL_SYSTEM_WINDOW），
            // 可以直接带着 launchDisplayId 启动
            launchDirect(id);
        }
        scheduleRescue(id);          // 逃逸救援：发现它跑到主屏就搬回来

        // 兜底：8 秒还没有任何帧 → 报错
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (released || gotFrame) return;
                lastError = "虚拟屏没有画面（App 可能拒绝在副屏运行）\n" + trim(lastError);
                if (invalidate != null) invalidate.run();
            }
        }, 8000L);
    }

    /** 直接以本进程身份启动到虚拟屏（需要 INTERNAL_SYSTEM_WINDOW + 拥有该 display）。 */
    private void launchDirect(final int id) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                try {
                    android.content.Intent i = new android.content.Intent(
                            android.content.Intent.ACTION_MAIN)
                            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                            .setComponent(new android.content.ComponentName(pkg, currentActivity))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                    | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                    android.app.ActivityOptions o = android.app.ActivityOptions.makeBasic();
                    o.setLaunchDisplayId(id);
                    context.startActivity(i, o.toBundle());
                    launched = true;
                    Log.i(TAG, "直接启动到 display " + id + " :: " + pkg + "/" + activity);
                } catch (Throwable t) {
                    launched = false;
                    lastError = "启动失败：" + t.getClass().getSimpleName() + "\n" + trim(t.getMessage());
                    Log.w(TAG, "直接启动失败 " + pkg, t);
                }
                if (invalidate != null) invalidate.run();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        scheduleRescue(id);
                    }
                }, 1800L);
            }
        });
    }

    /**
     * 逃逸救援：有些 App 的内部跳转（例如 documentsui 的 LauncherActivity → FilesActivity，
     * 带 FLAG_ACTIVITY_NEW_TASK|NEW_DOCUMENT）会无视调用方所在屏、直接把 task 建到**主屏**上，
     * 于是"点在窗口里的 App 突然全屏跑到手机上"。
     *
     * 我们的做法：发现它的 task 落在 Display #0 就
     *   cmd activity display move-stack <taskId> <本窗口的 displayId>
     * 把整个 task 搬进虚拟屏 —— 不用杀进程，App 保持运行，只是被搬回窗口里。
     */
    private int rescueRounds;
    private final Runnable rescueTick = new Runnable() {
        @Override
        public void run() {
            if (released || rescueId < 0) return;
            rescueIfEscaped(rescueId);
            if (++rescueRounds > 40) return;        // ~80s 后停止轮询
            handler.postDelayed(this, 2000L);
        }
    };
    /** 逃生救援开关：false = 只走 Service 侧（默认；见 {@link #scheduleRescue} 注释）。 */
    private static final boolean RESCUE_IN_APP = false;
    private boolean rescueMergedLogged;

    private int rescueId = -1;

    private void scheduleRescue(final int id) {
        // ★ 2026-11-25：**逃逸救援只留 Service 侧一份**（GuestUserService.GuestScreen.rescueIfEscaped）。
        //   以前两边各 2s 轮询同一份 `dumpsys activity activities`：谁先把 task 搬走/杀掉，
        //   另一边就会按旧结果再动作一次（重复搬、误杀、日志互相矛盾）。
        //   Service 侧和建屏在同一进程、能直接 dump+动作，且已经能 notifyError 回传宿主，所以留它。
        if (!RESCUE_IN_APP) {
            if (!rescueMergedLogged) {
                rescueMergedLogged = true;
                Log.i(TAG, "逃逸救援已合并到 shell 侧服务（本侧不再轮询）id=" + id);
            }
            return;
        }
        rescueId = id;
        // 刚启动时 App 常常连续几次内部跳转（微信会自己再拉 task），密集查几次
        long[] delays = {250L, 700L, 1500L};
        for (final long d : delays) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    rescueIfEscaped(id);
                }
            }, d);
        }
        // 之后每 2s 巡检一次，避免"过一会儿又跑了"
        handler.postDelayed(rescueTick, 2500L);
    }

    private void rescueIfEscaped(final int id) {
        if (!RESCUE_IN_APP) return;          // 救援只在 Service 侧做（见 scheduleRescue 注释）
        // 挂起期间不要搬 task：屏还在、App 也还在，搬了反而是「关窗后又跑出来」
        if (released || paused || pkg == null) return;
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                String dump = shell("dumpsys activity activities");
                if (dump == null) return;
                final int task = escapedTaskId(dump, pkg, userId);
                if (task < 0) {
                    Log.i(TAG, "救援检查: " + pkg + " 没在主屏（正常）");
                    return;
                }
                // API 之间命令名有变化：先试新语法，再试旧语法
                String out = shell("cmd activity display move-stack " + task + " " + id);
                boolean ok1 = out != null && !out.contains("Error") && !out.contains("Unknown");
                if (!ok1) {
                    String out2 = shell("am stack move " + task + " " + id);
                    ok1 = out2 != null && !out2.contains("Error") && !out2.contains("Unknown");
                }
                final boolean ok = ok1;
                Log.i(TAG, "救援: " + pkg + " 的 task #" + task + " 逃到主屏 → move-stack 到 display "
                        + id + " ⇒ " + (ok ? "已搬回" : "失败"));
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!ok) {
                            // 搬不回来（部分 ROM 限制跨屏搬 task）→ 先杀掉，绝不让它占着手机屏幕
                            stopApp();
                            final int next = candIdx + 1;
                            if (next < candidates().size()) {
                                candIdx = next;
                                launch();
                            } else {
                                lastError = "这个 App 只在主屏运行（内部跳转无视副屏）\n已自动收回。";
                            }
                        }
                        if (invalidate != null) invalidate.run();
                    }
                });
            }
        });
    }

    /**
     * 在主屏（Display #0）上找到属于 pkg 的 task id；没有则 -1。
     * 注意：Task 行的 "A=" 是 taskAffinity，不一定是包名（浏览器就是 android.task.browser），
     * 所以要用 ActivityRecord 行里的 "pkg/" 判断，再取它所在的 Task 编号。
     */
    private static int escapedTaskId(String dump, String pkg, int userId) {
        // ★ 2026-11-21 修复 false positive（与 GuestUserService 同步）：
        // 旧版 curTask 上下文会被嵌套空 task（sz=0）卡住，误判逃逸 → force-stop guest。
        // 修法：ActivityRecord 行自带 t<N>，直接提取真实 task id，不靠 curTask。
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
            // 应用分身：同包不同用户 → 按 ActivityRecord 行里的 "u<id>" 过滤，不能救错那一份
            if (userId != 0 && !t.contains(" u" + userId + " ")) continue;
            if (t.contains("isExiting") || t.contains("finishing=true")) continue;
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

    private String shell(String cmd) {
        if (!ShizukuBridge.isReady() && !Privilege.hasRoot()) return null;
        String out = ShizukuBridge.run(cmd);
        if (out == null) out = Privilege.sh(cmd);
        return out;
    }

    /** dumpsys activity activities 里，某个包当前 top 的 activity 在哪个 display（-1=没找到）。 */
    private static int displayOfPackage(String dump, String pkg) {
        int cur = -1;
        String needle = "A=";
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
            if (cur >= 0 && t.startsWith("topResumedActivity=") && t.contains(pkg)) {
                return cur;
            }
        }
        return -1;
    }

    @Override
    public void relaunch() {
        if (in() != null) {
            in().relaunch();
            return;
        }
        if (activity == null) return;
        launch();
    }

    @Override
    public void stopApp() {
        stopped = true;
        if (in() != null) {
            in().stopApp();
            return;
        }
        if (pkg == null) return;
        final String cmd = "am force-stop --user " + userId + " " + pkg;
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
            }
        });
        Log.i(TAG, "停止 guest " + pkg);
    }

    // ------------------------------------------------------------ 输入重定向

    /** 一次手势（点/滑）注入本窗口的虚拟屏；坐标相对槽位，按 slot→vd 比例换算。 */
    boolean gesture(RectF slot, float x1, float y1, float x2, float y2, int durationMs) {
        GuestInput gm = in();
        if (gm != null) {
            float sx = vdW / Math.max(1f, slot.width());
            float sy = vdH / Math.max(1f, slot.height());
            float p1x = x1 * sx, p1y = y1 * sy, p2x = x2 * sx, p2y = y2 * sy;
            if (Math.hypot(p2x - p1x, p2y - p1y) < 12f * Math.max(sx, sy)) {
                gm.tap(p1x, p1y);
            } else {
                gm.swipe(p1x, p1y, p2x, p2y, durationMs);
            }
            return true;
        }
        final int id = displayId();
        if (id < 0) return false;
        float sx = vdW / Math.max(1f, slot.width());
        float sy = vdH / Math.max(1f, slot.height());
        final float p1x = x1 * sx, p1y = y1 * sy, p2x = x2 * sx, p2y = y2 * sy;
        final boolean tap = Math.hypot(p2x - p1x, p2y - p1y) < 12f * Math.max(sx, sy);
        final String cmd = tap
                ? "input -d " + id + " tap " + Math.round(p1x) + " " + Math.round(p1y)
                : "input -d " + id + " swipe " + Math.round(p1x) + " " + Math.round(p1y)
                + " " + Math.round(p2x) + " " + Math.round(p2y) + " " + Math.max(60, durationMs);
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
            }
        });
        return true;
    }

    // ---------------------------------------------------------- 鼠标 / 键盘

    private float lastVdX = DEFAULT_VD_W / 2f, lastVdY = DEFAULT_VD_H / 2f;

    /** 当前传输的输入通道；VdMirror（应用内兜底）没有输入注入能力，返回 null。 */
    private GuestInput input() {
        return mirror instanceof GuestInput ? (GuestInput) mirror : null;
    }

    /** 输入分发口：顺便记下注入时刻，供 window layer 算「点击 → 首个新帧」。 */
    private GuestInput in() {
        GuestInput g = input();
        if (g != null) inputAt.set(System.nanoTime());
        return g;
    }

    /** 最近一次输入注入的 nanoTime（0=还没注入过）。 */
    long inputAtNs() {
        return inputAt.get();
    }

    void clearInputMark() {
        inputAt.set(0L);
    }

    void sendAsyncMode(boolean async) {
        if (in() != null) {
            in().sendAsync(async);
        }
    }

    /**
     * 「输入方式」鼠标三档（数值即配置值）：0=触摸（默认） 1=注入鼠标 2=真鼠标(uhid)。
     *
     * <p>per-app 配置，存在 app_cfg 第 6 列。为什么做成 per-app：手机 App 收到 SOURCE_MOUSE 时
     * 有些会不出按压反馈/手势识别变怪；而浏览器/桌面/游戏在有鼠标时体验完全不同。
     * 所以默认保持触摸，用户对某个 App 点一下「注入鼠标」即可。
     *
     * <p>配置兼容：旧值 `1` = 注入鼠标、`0` = 触摸，语义与旧 boolean 完全一致，**无需迁移**。
     */
    private volatile int mouseMode;

    @Override
    public void setMouseMode(int mode) {
        int m = Math.max(0, Math.min(2, mode));
        // ★ 真鼠标(uhid) 档必须有真正的 HID 鼠标设备（服务端默认不建，见 Uhid.createMouse）。
        //   设备不在时这一档是个**空壳**：hover 走 uhidMove() 发不出去 → "鼠标不动、不跟踪"，
        //   而点击又靠 injectMouse 兜底 → 出现"能选中但鼠标不动"这种半残状态（用户实测）。
        //   所以设备不可用时直接降级成「注入鼠标」（绝对定位，hover/拖动都完整）。
        // uhid 鼠标默认启用（用户实测全功能可用）；只有显式关掉 uhid 鼠标时才降级，
        // 避免出现"这一档是个空壳：hover 发不出去、只有点击能靠注入兜底"的半残状态。
        if (m == 2 && propInt("debug.macdesk.uhid_mouse", 1) == 0) {
            Log.i(TAG, "输入方式 win=" + label + " 真鼠标(uhid) 不可用（uhid 鼠标被关掉）→ 降级为注入鼠标");
            m = 1;
        }
        if (mouseMode == m) return;
        mouseMode = m;
        // injectMouse 那套（hover/滚轮/右键真鼠标化）只在 1 档开；0 档降级成触摸
        if (in() != null) in().setMousePassthrough(m == 1);
        Log.i(TAG, "输入方式 win=" + label + " -> " + MouseBind.mouseModeName(m) + " mode=" + m);
    }

    /** 0=触摸 1=注入鼠标 2=真鼠标(uhid)。 */
    @Override
    public int mouseMode() {
        return mouseMode;
    }

    /**
     * 键盘通道（per-app，app_cfg 第 8 列）：0=注入（默认） 1=uhid 真键盘。
     * 默认注入：uhid 键盘会让系统把输入法当“外接键盘”，用户没选就不该改变输入法行为。
     */
    private volatile int keyMode;

    /** 鼠标语义（进程级设置，这里只负责转给 mirror；mirror 晚建也要补推）。 */
    private volatile String mouseScheme;

    @Override
    public String mouseScheme() {
        return mouseScheme == null ? "scrcpy" : mouseScheme;
    }

    @Override
    public void setMouseScheme(String scheme) {
        if (scheme == null || scheme.isEmpty()) return;
        if (scheme.equals(mouseScheme)) return;
        mouseScheme = scheme;
        if (in() != null) in().setMouseScheme(scheme);
        Log.i(TAG, "鼠标语义 win=" + label + " scheme=" + scheme);
    }

    @Override
    public void setKeyMode(int mode) {
        int m = mode == 1 ? 1 : 0;
        if (keyMode == m) return;
        keyMode = m;
        if (in() != null) in().setKeyMode(m);
        Log.i(TAG, "键盘通道 win=" + label + " mode=" + m + (m == 1 ? "(uhid)" : "(注入)"));
    }

    @Override
    public int keyMode() {
        return keyMode;
    }

    /**
     * 右键行为（per-app，app_cfg 第 7 列）：0=返回（默认，老手感） 1=穿透给 App。
     * 触摸档选「穿透」时右键必须走 SOURCE_MOUSE+SECONDARY（见 DesktopView），不能糊成触摸。
     */
    private volatile int rightClick = MouseBind.RIGHT_BACK;

    @Override
    public void setRightClick(int mode) {
        int m = mode == MouseBind.RIGHT_PASSTHROUGH
                ? MouseBind.RIGHT_PASSTHROUGH : MouseBind.RIGHT_BACK;
        if (rightClick == m) return;
        rightClick = m;
        Log.i(TAG, "右键行为 win=" + label + " -> "
                + (m == MouseBind.RIGHT_PASSTHROUGH ? "穿透给 App" : "返回") + " right=" + m);
    }

    @Override
    public int rightClick() {
        return rightClick;
    }

    /**
     * 点击是否走 shell 的 {@code input tap}（见 {@link SurfaceMirror#shellTapEnabled()}）。
     * 走这条路时按下时长由 {@code input tap} 自己保证，宿主**不需要**再补 60ms —— 否则白多一跳延迟。
     */
    boolean shellTapRoute() {
        return mirror instanceof SurfaceMirror && SurfaceMirror.shellTapEnabled();
    }

    void mouseMove(float vx, float vy, int meta) {
        // 双保险：即使上层漏拦，注入层也不允许"按下期间发无按键 hover"。
        // 这一条和 DesktopView.forwardHoverIfMouseMode 的守卫各管一层。
        if (mouseMode == 1 && lastMouseButtonState != 0) {
            // 只有"这次按下还很新"才拦；超过 BUTTON_STALE_MS 一律认定是丢 UP 的残留 →
            // 清掉并继续（否则一次丢 UP 就让 hover 永久失效，用户看到"鼠标用一会儿就不动了"）。
            long held = android.os.SystemClock.uptimeMillis() - lastButtonAt;
            if (held < BUTTON_STALE_MS) {
                return;
            }
            Log.w(TAG, "mouse hover：按键状态卡了 " + held + "ms → 自愈清零 btn=0x"
                    + Integer.toHexString(lastMouseButtonState));
            lastMouseButtonState = 0;
            lastButtonAt = android.os.SystemClock.uptimeMillis();
            if (in() != null) {
                in().mouse(2, vx, vy, 0, 0, 0f, 0f);   // 补一条 UP，把服务端那次手势收掉
            }
        }
        lastVdX = vx;
        lastVdY = vy;
        if (in() != null) {
            in().mouse(0, vx, vy, 0, meta, 0f, 0f);
        }
    }

    /**
     * 真鼠标档：把**相对增量**直接下发（dx/dy 已换算成虚拟屏像素）。
     * 相对量由 DesktopView 按 absolute 位置差算（宿主不捕获指针，mx/my 就是光标位置）。
     */
    @Override
    public void mouseUhid(int buttons, float dx, float dy, float vscroll, float hscroll) {
        if (in() != null) in().mouseUhid(buttons, dx, dy, vscroll, hscroll);
    }

    /** 展开通知栏（鼠标第 5 键绑定；shell 侧走 statusbar 命令，不走按键注入）。 */
    @Override
    public void notif() {
        if (in() != null) in().notif();
    }

    @Override
    public void mouseScroll(float vx, float vy, float vs, float hs, int meta) {
        lastVdX = vx;
        lastVdY = vy;
        if (in() != null) {
            in().mouse(4, vx, vy, 0, meta, vs, hs);
        }
    }

    void mouseButton(float vx, float vy, int buttonState, int meta, boolean press) {lastMouseButtonState = buttonState;
            lastButtonAt = android.os.SystemClock.uptimeMillis();
        lastVdX = vx;
        lastVdY = vy;
        if (in() != null) {
            in().mouse(press ? 1 : 2, vx, vy, buttonState, meta, 0f, 0f);
        } else {
            gestureAt(vx, vy, press);
        }
    }

    // ------------------------------------------------ 触摸注入（鼠标/手指统一走这里）
    //
    // 策略：按下先不注入。
    //   - 60ms 内没有明显移动 → 判定为「点击」→ 用 shell 的 `input -d <id> tap`（实测 100% 可靠）
    //   - 一移动超过阈值 → 判定为「拖动」→ 立刻注入 DOWN 起手，后续 MOVE/UP 都走注入事件流
    // 之前 DOWN/UP 直接注入的瞬放事件会被不少 App 丢弃（表现为"点很多次才一次"）。

    private long touchDownAt;
    private float touchDownX, touchDownY;
    /** 最近一次鼠标按钮位图（按住左键时非 0），用于阻止拖动期间混入 hover。 */
    private volatile int lastMouseButtonState;
    /** 最近一次"按键状态发生变化"的时刻：hover 守卫据此判断状态是不是卡住了。 */
    private volatile long lastButtonAt;
    /** 按键状态多久没变化就当成"丢 UP 的残留"（比最长按键手势容忍度还宽，不会误杀长按拖动）。 */
    private static final long BUTTON_STALE_MS = 1500L;


    public void touchDown(float vx, float vy) {
        lastVdX = vx;
        lastVdY = vy;
        touchDownAt = android.os.SystemClock.uptimeMillis();
        touchDownX = vx;
        touchDownY = vy;
        GuestInput gi = in();
        if (gi == null) return;
        if (mouseMode == 1) {
            // 注入鼠标：按左键按下（带 BUTTON_PRIMARY，App 才知道是鼠标）lastMouseButtonState = android.view.MotionEvent.BUTTON_PRIMARY;
            lastButtonAt = android.os.SystemClock.uptimeMillis();
            gi.mouse(1, vx, vy, android.view.MotionEvent.BUTTON_PRIMARY, 0, 0f, 0f);
            return;
        }
        if (mouseMode == 2) {
            // 真鼠标档由 DesktopView 发 uhid 按钮位图（相对通道没有绝对 DOWN 语义）
            return;
        }
        gi.touch(0, vx, vy, touchDownAt);   // 立即注入，App 秒有按压反馈
    }

    public void touchMove(float vx, float vy) {
        lastVdX = vx;
        lastVdY = vy;
        GuestInput gi = in();
        if (gi == null) return;
        if (mouseMode == 1) {
            // 按住拖动（buttonState 保持左键按下）
            gi.mouse(3, vx, vy, android.view.MotionEvent.BUTTON_PRIMARY, 0, 0f, 0f);
            return;
        }
        if (mouseMode == 2) return;       // 同上：相对位移由 DesktopView 发
        gi.touch(1, vx, vy, touchDownAt);
    }

    public void touchUp(float vx, float vy) {
        GuestInput gi = in();
        if (mouseMode == 2) return;      // 真鼠标档：按钮抬起由 DesktopView 发（只发 HID 位图）
        if (gi != null && mouseMode == 1) {lastMouseButtonState = 0;
            lastButtonAt = android.os.SystemClock.uptimeMillis();
            gi.mouse(2, vx, vy, 0, 0, 0f, 0f);   // 鼠标抬起：不进 touch，也没有 60ms 补齐
            return;
        }
        if (gi != null) {
            gi.touch(2, vx, vy, touchDownAt);
            return;
        }
        // 兜底（应用内虚拟屏）
        final int id = displayId();
        if (id < 0) return;
        int dur = (int) Math.max(60, android.os.SystemClock.uptimeMillis() - touchDownAt);
        boolean tapLike = Math.hypot(vx - touchDownX, vy - touchDownY) < 14f;
        final String cmd = tapLike
                ? "input -d " + id + " tap " + Math.round(touchDownX) + " " + Math.round(touchDownY)
                : "input -d " + id + " swipe " + Math.round(touchDownX) + " " + Math.round(touchDownY)
                + " " + Math.round(vx) + " " + Math.round(vy) + " " + dur;
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
            }
        });
    }

    @Override
    public void mouseButtonAt(float vx, float vy, int buttonState, int meta, boolean press) {lastMouseButtonState = buttonState;
            lastButtonAt = android.os.SystemClock.uptimeMillis();
        lastVdX = vx;
        lastVdY = vy;
        if (in() != null) {
            in().mouse(press ? 1 : 2, vx, vy, buttonState, meta, 0f, 0f);
        }
    }

    /** 多指触摸透传给对应后端（双指缩放等）。 */
    @Override
    public void touchMulti(int action, int actionIndex, int[] pointerIds,
                           float[] xs, float[] ys, long downTime) {
        GuestInput gi = in();
        if (gi == null) return;
        gi.touchMulti(action, actionIndex, pointerIds, xs, ys, downTime);
    }

    /** 没有可信屏（兜底路径）时，用 tap 近似鼠标点击。 */
    private void gestureAt(float vx, float vy, boolean press) {
        if (!press) return;
        final int id = displayId();
        if (id < 0) return;
        final String cmd = "input -d " + id + " tap " + Math.round(vx) + " " + Math.round(vy);
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
            }
        });
    }

    /** 物理/虚拟键盘的按键（带修饰键）。 */
    @Override
    public void keyEvent(boolean down, int keyCode, int meta) {
        if (in() != null) {
            in().keyInject(down ? 0 : 1, keyCode, meta);
        } else if (down) {
            injectKey(keyCode);
        }
    }

    /** 文本输入：写系统剪贴板 + 给 guest 发 Ctrl+V（CJK 只能这么走）。 */
    @Override
    public void sendText(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    context.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("MacDesk", text));
        } catch (Throwable t) {
            Log.w(TAG, "写剪贴板失败", t);
            return;
        }
        Log.i(TAG, "sendText 剪贴板已写入，准备注入 Ctrl+V: " + text);
        Log.i(TAG, "sendText mirror=" + (mirror == null ? "null" : mirror.getClass().getSimpleName()));
        if (in() != null) {
            GuestInput g = in();
            // 1) 先试 KEYCODE_PASTE（API 24+，很多 EditText 直接处理）
            g.keyInject(0, android.view.KeyEvent.KEYCODE_PASTE, 0);
            g.keyInject(1, android.view.KeyEvent.KEYCODE_PASTE, 0);
            // 2) 再补一次 Ctrl+V（部分控件只认快捷键）
            int ctrl = android.view.KeyEvent.META_CTRL_ON;
            g.keyInject(0, android.view.KeyEvent.KEYCODE_CTRL_LEFT, 0);
            g.keyInject(0, android.view.KeyEvent.KEYCODE_V, ctrl);
            g.keyInject(1, android.view.KeyEvent.KEYCODE_V, ctrl);
            g.keyInject(1, android.view.KeyEvent.KEYCODE_CTRL_LEFT, 0);
        }
    }

    boolean injectKey(int keyCode) {
        if (in() != null) {
            in().key(keyCode);
            return true;
        }
        final int id = displayId();
        if (id < 0) return false;
        final String cmd = "input -d " + id + " keyevent " + keyCode;
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                if (ShizukuBridge.run(cmd) == null) Privilege.sh(cmd);
            }
        });
        return true;
    }

    // ------------------------------------------------------- 挂起 / 恢复（关窗 ≠ 结束进程）

    /**
     * 关窗 = **挂起**：App 进程、VirtualDisplay、task、输出 Surface 全都留着。
     *
     * <p>为什么不在这里解绑输出（{@code vd.setSurface(null)}）：实测（realme RMX3841）
     * 解开再重新 {@code setSurface} 之后，SurfaceFlinger 经常**不再给这块屏出新 buffer**
     * （{@code new_fps=0}，SF 的 composition 停在上一次），窗口就永久黑着 —— 试过重设 Surface、
     * 注入点击/按键、{@code am start}、改 display mode 全都救不回来。
     * 所以挂起只做一件事：停掉逃逸救援巡检，并把窗口从视觉上隐掉（{@code MacWindow.suspended}）。
     */
    void suspend() {
        if (released || paused) return;
        paused = true;
        handler.removeCallbacks(rescueTick);
        Log.i(TAG, "挂起 guest " + pkg + " display=" + displayId()
                + "（进程/虚拟屏/输出/Task 全保留，停救援巡检）");
    }

    /** 恢复挂起的会话：不解绑过输出，所以这里只需重启救援巡检。 */
    void resume() {
        if (released || !paused) return;
        paused = false;
        lastError = "";
        int id = displayId();
        Log.i(TAG, "恢复挂起的 guest " + pkg + " display=" + id
                + (id >= 0 ? "（不重建、不再次 am start，画面沿用原输出）" : "（虚拟屏已失效）"));
        if (surfaceMirror != null) surfaceMirror.resume();
        if (id >= 0) scheduleRescue(id);
    }

    /** 被「停止 App」标记过：关窗时要走真正的销毁（force-stop），不能挂起。 */
    boolean isStopped() {
        return stopped;
    }

    boolean isReleased() {
        return released;
    }

    @Override
    public void release() {
        released = true;
        paused = false;
        handler.removeCallbacks(rescueTick);
        handler.removeCallbacksAndMessages(null);
        // ★ 关窗必须释放 guestSurface：TextureView.onSurfaceTextureDestroyed 的触发时机
        // 依赖 HWUI，不可靠；不显式 detach 会让 Surface/BufferQueue 随窗口数线性泄漏
        // （2026-11-21 实测：10 窗口 PSS 5.7→44MB，关窗不回落）。
        detachGuestSurface();
        if (mirror != null) mirror.release();
    }

    private static String trim(String s) {
        if (s == null) return "";
        s = s.trim();
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
