package com.macwin.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.Log;

/**
 * 一个"仿 macOS 窗口"的数据 + 自绘实现。
 * 只负责几何、动画状态与绘制；输入命中测试由 DesktopView 通过 hitTest() 调用。
 */
final class MacWindow {

    static final int KIND_VIDEO = 0;   // 视频窗口：MediaCodec 直渲
    static final int KIND_GENERIC = 1; // 普通自绘内容
    static final int KIND_GUEST = 2;   // 虚拟屏窗口：本机 App 跑在 VirtualDisplay 里
    /**
     * 不是窗口：点了就执行一个动作（目前只有「截图」→ ScreenshotTool）。
     * 放在 MacWindow 里只是为了和另外几个 kind 共用一套"内置项"的表示方式，
     * 真正执行动作的地方在 DesktopView.spawnWindow()/launchApp() 的入口处。
     */
    static final int KIND_ACTION = 3;

    static final int HIT_NONE = 0;
    static final int HIT_CLOSE = 1;
    static final int HIT_MIN = 2;
    static final int HIT_MAX = 3;
    static final int HIT_TITLE = 4;
    static final int HIT_BODY = 5;
    static final int HIT_RESIZE = 6;
    static final int HIT_BADGE = 7;    // 标题栏右侧徽标（点它改 dpi / 缩放率）
    static final int HIT_NAV_BACK = 8; // guest 导航：返回
    static final int HIT_NAV_HOME = 9; // guest 导航：桌面
    static final int HIT_NAV_TASK = 10;// guest 导航：多任务（保留，控制台用）
    static final int HIT_CONSOLE = 11; // 顶部小箭头 → 控制台

    // 四角把手（小米小窗式的“拖角改大小”）：0 = 没命中
    static final int RESIZE_NONE = 0;
    static final int RESIZE_TL = 1;
    static final int RESIZE_TR = 2;
    static final int RESIZE_BL = 3;
    static final int RESIZE_BR = 4;
    /** 角把手边带宽度（dp）：太小点不中，太大又抢了窗口内容区的点击。 */
    /**
     * 角把手热区边带（dp）。用户要求：**不画出来**、而且不能太大，否则会抢掉 App 内容的
     * 四角点的点击（全屏键常在右下角）。10dp + “单击穿透（拖才 resize）”就是可接受的平衡。
     */
    static final float RESIZE_BAND_DP = 10f;

    static final float TITLE_H_DP = 34f;
    static final float CORNER_DP = 12f;
    static final float LIGHT_R_DP = 6.5f;

    final String title;
    final String subtitle;
    final int kind;
    final int accent;

    /** 这个窗口跑的是哪个 App（guest 窗口） */
    String pkg;
    /** 该 App 所在的 Android 用户（应用分身非 0；同一包名可能是两份）。 */
    int userId;
    String activity;
    /** 任务栏/标题用的应用图标 */
    android.graphics.Bitmap appIcon;
    /** 通用窗口的内容行（系统信息等），null 则画默认占位 */
    String[] info;

    /** 视频内容槽位（像素，随窗口动画每帧更新），供 SurfaceView 定位 */
    final RectF slot = new RectF();
    /** 视频宽高比（来自解码器） */
    float videoAspect = 16f / 9f;
    /**
     * guest 窗口的内容宽高比；{@code <=0.01} = “跟随窗口铺满”（无 letterbox，默认）。
     * 由 DesktopView 每帧按 {@link VirtualAppDisplay#fitAspect()} 写入。
     */
    float guestAspect = -1f;
    /** 当前屏是否已被托管 App 转成横屏（平台按 App 的 orientation 请求旋转 VD）。 */
    boolean rotLand;
    /** 旋转防抖闸门：2 秒内翻转 ≥4 次就冻结 1.5 秒（只认第一次，见 DesktopView.syncRotation）。 */
    int rotFlips;
    long rotFirstFlipMs;
    long rotGuardUntilMs;
    /** 精确旋转值 0..3（窗口几何、纹理摆放、触摸换算**共用**这一份，避免帧间不同步）。 */
    int rot;
    /**
     * 当前的全屏是"横屏自动触发的"还是"用户手动点的"。
     * 只有自动触发的那种，才会在 App 回到竖屏时自动退出全屏 ——
     * 否则用户手动点全屏后，App 一转竖屏就把用户的全屏取消掉（这是之前的 bug）。
     */
    boolean autoMaximized;
    /** 用户指定的方向：-1=跟随 App（自动），0=强制竖屏，1=强制横屏。 */
    int forcedRotation = -1;
    /** 转横之前的竖窗几何：退出全屏时原样还回去。 */
    final RectF preRotFrame = new RectF();
    boolean hasPreRotFrame;
    /** 是否正在实时播放（true 时槽位由 SurfaceView 占位，本类只画边框） */
    boolean live;
    /**
     * 拖角进行中且该窗口是“铺满”模式：纹理临时用 cover（等比放大裁切）填满视口。
     *
     * <p>为什么需要：拖动期间我们**不提交虚拟屏几何**（避免连续重布局把 guest 拖死），
     * 此时 VD 比例还是旧的；若仍用 min 内缩就会出现黑边（看起来像“比例没跟随窗口”）。
     * 改用 cover 则画面全程填满，松手那一刻几何一次到位——那时 VD 比例已等于窗口比例，
     * cover 与 fit 完全等价，所以也不会有跳变。多出的像素由 drawChild 按窗口外框裁掉。
     */
    boolean liveCover;
    /** 标题栏右侧的解码器徽标，例如 "avc · HW · 1280×720 · 30fps" */
    String badge;
    /** guest 窗口的失败原因（画在占位态里） */
    String guestError;
    /**
     * guest 窗口能否接收注入（虚拟屏还在 + 已经有画面）。由 DesktopView 每帧按
     * {@link VirtualAppDisplay#inputReady()} 写入；会话恢复出来的旧窗口 VD 已不存在，这里为 false，
     * {@link #hitTest} 直接返回 HIT_NONE，点击落到底下的窗口或桌面。
     */
    boolean inputReady = true;
    /** SurfaceView 当前是否上屏（用于状态变化日志） */
    boolean surfaceShown = true;
    /** 暂停原因（occluded/minimized/animating），用于占位态提示 */
    String pausedReason;

    /**
     * 窗口内容渲染器（把内容画进内容槽位）。**由调用方按次传入**，本类不持有：
     * 分层模式的内容是 window layer 里的 TextureView，canvas 上什么都不画（传 null）。
     */
    interface SlotRenderer {
        void drawInto(Canvas c, RectF slot);
    }

    /** guest 导航键（‹ ↻ ⏹）的命中矩形，在标题栏左侧 */
    final RectF[] nav = {new RectF(), new RectF(), new RectF()};
    /** Windows 风格控制按钮（− □ ✕），在标题栏右侧 */
    final RectF[] caption = {new RectF(), new RectF(), new RectF()};

    /** 目标几何（拖拽/最大化时修改） */
    final RectF target = new RectF();
    /** 当前动画几何（每帧向 target 逼近） */
    final RectF anim = new RectF();
    /** 最大化前的几何，用于还原 */
    final RectF restore = new RectF();
    /** 对应的 Dock 图标位置，最小化动画飞向它（由 DesktopView 每帧写入） */
    final RectF dockIcon = new RectF();

    int createdSeq;              // 创建顺序（任务栏按钮按它稳定排列，不随焦点变化）
    boolean hovered;
    boolean maximized;
    boolean focused;
    boolean closing;
    boolean minimized;
    /**
     * 关窗挂起中（scrcpy 那样的「关窗不结束进程」）：窗口对象、WindowLayer、TextureView、
     * SurfaceTexture 全部保留，VirtualDisplay 也一直有输出 —— 只是**不可见、不可点**。
     * 恢复时把这个标志清掉、重新 focus，画面就在一帧内回来（不重建屏、不再次 am start）。
     */
    boolean suspended;
    float open;      // 0..1 打开进度
    float minimize;  // 0..1 最小化进度
    long lastTapMs;
    /**
     * 最近一次落在 **guest 内容**上的点（桌面坐标，与 onTouchEvent 同一套）和时间。
     *
     * <p>右上角 ⌨ 召唤键盘时在这里补一次轻点：输入框重新拿焦点就会自己请求输入法。
     * 记桌面坐标而不是虚拟屏坐标，是为了直接用 {@code beginGuestTouch(w, x, y)} 重放 ——
     * 反算（虚拟屏 → 桌面）要走 texGeom 的逆变换，横屏/铺满时极易算错。
     */
    float lastTouchX, lastTouchY;
    long lastTouchAt;

    MacWindow(String title, String subtitle, int kind, int accent) {
        this.title = title;
        this.subtitle = subtitle;
        this.kind = kind;
        this.accent = accent;
    }

    void setFrame(float l, float t, float r, float b) {
        // 调试：谁在改窗口几何（`setprop debug.macdesk.geom_trace 1`）。
        // 远端窗口"几何被莫名其妙改回去"这类问题，光看数值对不出来，必须看调用点。
        if (GEOM_TRACE) {
            StackTraceElement[] st = new Throwable().getStackTrace();
            StringBuilder sb = new StringBuilder(96);
            for (int i = 1; i < Math.min(st.length, 7); i++) {
                sb.append(i == 1 ? "" : " <- ").append(st[i].getMethodName())
                        .append(':').append(st[i].getLineNumber());
            }
            android.util.Log.i("MacDesk", "geomtrace win=" + title
                    + " -> " + Math.round(l) + "," + Math.round(t) + ","
                    + Math.round(r) + "," + Math.round(b) + " at " + sb);
        }
        target.set(l, t, r, b);
    }

    private static final boolean GEOM_TRACE = readProp("debug.macdesk.geom_trace");

    private static boolean readProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            return "1".equals(String.valueOf(get.invoke(null, key, "0")).trim());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 用 dt 秒做指数平滑；返回 true 表示仍在动画中（需要再要一帧）。 */
    boolean update(float dt) {
        float k = 1f - (float) Math.exp(-20f * dt);
        boolean moving = false;
        float dx = (target.left - anim.left);
        float dy = (target.top - anim.top);
        float dw = (target.right - anim.right);
        float dh = (target.bottom - anim.bottom);
        if (Math.abs(dx) > 0.4f || Math.abs(dy) > 0.4f || Math.abs(dw) > 0.4f || Math.abs(dh) > 0.4f) {
            anim.left += dx * k;
            anim.top += dy * k;
            anim.right += dw * k;
            anim.bottom += dh * k;
            moving = true;
        } else {
            anim.set(target);
        }

        float wantOpen = closing ? 0f : 1f;
        if (Math.abs(wantOpen - open) > 0.002f) {
            open += (wantOpen - open) * Math.min(1f, dt * 14f);
            moving = true;
        } else {
            open = wantOpen;
        }

        float wantMin = minimized ? 1f : 0f;
        if (Math.abs(wantMin - minimize) > 0.002f) {
            minimize += (wantMin - minimize) * Math.min(1f, dt * 16f);
            moving = true;
        } else {
            minimize = wantMin;
        }
        return moving;
    }

    /** 内置窗口（视频/系统信息）用标题判断是否已存在 */
    boolean builtinTitle() {
        return kind != KIND_GUEST;
    }

    boolean alive() {
        return !(closing && open < 0.01f);
    }

    // ------------------------------------------------------------------ 绘制

    /** 旧路径（desktop_renderer=legacy_canvas）：一次画完整窗口，内容由调用方给。 */
    void draw(Canvas c, Ui ui) {
        draw(c, ui, null);
    }

    void draw(Canvas c, Ui ui, SlotRenderer content) {
        drawUnder(c, ui, content);
        drawOver(c, ui);
    }

    /**
     * 这一帧的有效几何（动画/open 缩放/minimize 位移都已折算）写进 out。
     * 返回值 = 窗口不透明度 0..255；≤3 表示这一帧完全不可见，别画。
     *
     * 分层模式的 window layer 要和 chrome 用**同一套**几何摆纹理，所以必须收敛到这一个函数。
     */
    int computeFrame(RectF out) {
        out.set(anim);
        if (suspended) return 0;      // 挂起：整窗 alpha 0（WindowLayer 据此把纹理设成 INVISIBLE）
        if (minimize > 0.001f) {
            float e = easeInOut(minimize);
            out.left += (dockIcon.left - out.left) * e;
            out.top += (dockIcon.top - out.top) * e;
            out.right += (dockIcon.right - out.right) * e;
            out.bottom += (dockIcon.bottom - out.bottom) * e;
        }
        if (open < 0.999f) {
            float s2 = 0.94f + 0.06f * open;
            float cx = out.centerX(), cy = out.centerY();
            float hw = out.width() * s2 * 0.5f, hh = out.height() * s2 * 0.5f;
            out.set(cx - hw, cy - hh, cx + hw, cy + hh);
        }
        // ★ 全透明必须到 0：旧公式 (1 - minimize*0.88) 在 minimize=1 时留下 12% 不透明度，
        //   最小化完成后窗口会以半透明残影贴在任务栏按钮上（用户报的"状态栏上有半透明画面"）。
        int a = (int) (255 * open * (1f - minimize));
        return a <= 3 ? 0 : a;
    }

    /**
     * 窗口底层：阴影 + 内容底色 + 内容（含占位/错误态）。
     * 分层模式里它由 window layer 的第一个子 View 画，纹理/位图内容压在它上面。
     */
    void drawUnder(Canvas c, Ui ui, SlotRenderer content) {
        RectF f = new RectF();
        int alpha = computeFrame(f);
        if (alpha <= 3) return;

        // 满屏窗口：直角、无阴影，画面 1:1 铺满，不留任何缝隙
        boolean full = maximized;
        float radius = full ? 0f : ui.dp(9f);

        boolean layered = alpha < 250;
        if (layered) {
            RectF lb = new RectF(f);
            lb.inset(-ui.dp(20f), -ui.dp(20f));
            c.saveLayerAlpha(lb, alpha);
        }

        drawChromeBack(c, ui, f, full, radius);

        // 内容区就是整个窗口（没有标题栏）
        int sc = c.save();
        clipWindow(c, f, full, radius);
        drawContent(c, ui, new RectF(f), content);
        c.restoreToCount(sc);

        if (layered) c.restore();
    }

    // ------------------------------------------------------- chrome 缓存（阴影 / 圆角底色）

    /**
     * 「与内容无关的 chrome」位图：阴影（{@link Ui#softShadow} 的 9 层圆角矩形）+ 圆角底色
     * （{@link Ui#vGradient} 的最多 180 条色带）。
     *
     * <p>为什么值得缓存：这两笔合计把**整个窗口面积**反复混合十来遍，而拖动时窗口位置每帧都变、
     * chrome 每帧重画（{@code WindowLayer.sync()} 的几何变化）。它们只跟窗口尺寸 / 圆角 / 是否最大化
     * 有关，与内容、焦点、位置无关 —— 拖动过程中尺寸不变，所以一张位图整个拖动只需建一次。
     *
     * <p>尺寸在变时不重建（拖角改大小、开合/最小化动画）：那种帧每帧一个新尺寸，建位图比直接画
     * 还贵，于是退回原来的逐笔路径（视觉与之前完全一致）。
     */
    private Bitmap chromeCache;
    /** 缓存对应的窗口尺寸（浮点：拖动时逐位相同，动画中逐帧变）。 */
    private float chromeW, chromeH;
    /** 缓存对应的「是否最大化」（圆角/有无阴影只由它决定）。 */
    private boolean chromeFull;
    /** 位图里给阴影留的边（像素）：阴影最多外扩 dp(spread)+dp(dy)，再加 1px 余量。 */
    private int chromeMargin;
    /** 上一帧的窗口尺寸：两者逐位相同 = 尺寸这一帧没在动，才允许用/建缓存。 */
    private float chromeLastW = -1f, chromeLastH = -1f;
    /**
     * 回滚开关：{@code setprop debug.macdesk.chrome_cache 0}（重启 App 生效）→ 退回每帧重画。
     */
    private static final boolean CHROME_CACHE =
            GuestBackend.debugFlag("debug.macdesk.chrome_cache", true);

    /** 阴影/底色的画法唯一实现（缓存路径与直画路径共用，保证两者像素一致）。 */
    private void paintChromeBack(Canvas c, Ui ui, RectF f, boolean full, float radius) {
        if (!full) ui.softShadow(c, f, radius, 12f, 5f, 11);
        int sc = c.save();
        clipWindow(c, f, full, radius);
        ui.vGradient(c, f.left, f.top, f.right, f.bottom, 0xFF1E1E24, 0xFF121215);
        c.restoreToCount(sc);
    }

    /**
     * 窗口区域裁剪（全屏 = 矩形，窗口化 = 圆角）。
     *
     * <p>拖动时这两条裁剪每帧都被用一次（内容裁剪 + 底色裁剪），所以路径提到字段上只 reset，
     * 不再每帧 new Path + GC。
     */
    private final Path clipScratch = new Path();

    private void clipWindow(Canvas c, RectF f, boolean full, float radius) {
        if (full) {
            c.clipRect(f);
            return;
        }
        clipScratch.reset();
        clipScratch.addRoundRect(f, radius, radius, Path.Direction.CW);
        c.clipPath(clipScratch);
    }

    /** 画阴影 + 圆角底色：能用缓存就一次贴图，否则直画。 */
    private void drawChromeBack(Canvas c, Ui ui, RectF f, boolean full, float radius) {
        float w = f.width(), h = f.height();
        // 为什么比较**浮点**而不是取整像素：窗口最大化/开合动画里尺寸每帧都在变，
        // 但取整后可能好几帧同值 —— 拿取整值判定的话会在动画中反复重建大位图（实测一次动画重建 4 张
        // 2492×1172 ≈ 11MB 的位图，反而更卡）。
        boolean sizeMoving = Math.abs(w - chromeLastW) > 0.01f || Math.abs(h - chromeLastH) > 0.01f;
        chromeLastW = w;
        chromeLastH = h;
        if (!CHROME_CACHE || sizeMoving) {
            paintChromeBack(c, ui, f, full, radius);
            return;
        }
        if (chromeCache == null || chromeFull != full
                || Math.abs(w - chromeW) > 0.01f || Math.abs(h - chromeH) > 0.01f) {
            String reason = chromeCache == null ? "first" : (chromeFull != full ? "maximized" : "size");
            rebuildChromeBack(ui, w, h, full, radius, reason);
        }
        c.drawBitmap(chromeCache, f.left - chromeMargin, f.top - chromeMargin, ui.bitmap);
    }

    private void rebuildChromeBack(Ui ui, float w, float h, boolean full, float radius, String reason) {
        long t0 = System.nanoTime();
        // 全屏不画阴影（{@link #paintChromeBack} 的 full 分支），所以位图不需要给阴影留边
        int m = full ? 0 : (int) Math.ceil(ui.dp(12f) + ui.dp(5f)) + 1;
        int bw = (int) Math.ceil(w) + 2 * m, bh = (int) Math.ceil(h) + 2 * m;
        Bitmap bmp = Bitmap.createBitmap(Math.max(1, bw), Math.max(1, bh), Bitmap.Config.ARGB_8888);
        paintChromeBack(new Canvas(bmp), ui, new RectF(m, m, m + w, m + h), full, radius);
        Bitmap old = chromeCache;
        chromeCache = bmp;
        chromeMargin = m;
        chromeW = w;
        chromeH = h;
        chromeFull = full;
        if (old != null && old != bmp) old.recycle();
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        Log.i("MacDesk", "chrome cache=rebuild reason=" + reason + " win=" + title
                + " size=" + bw + "x" + bh + " ms=" + ms);
    }

    /**
     * 窗口顶层：边框 / 控制台把手 / 缩放手柄。
     * 分层模式里它由 window layer 的**最后一个**子 View 画，所以压在纹理之上（把手仍然可点可见）。
     */
    void drawOver(Canvas c, Ui ui) {
        RectF f = new RectF();
        int alpha = computeFrame(f);
        if (alpha <= 3) return;

        boolean full = maximized;
        float radius = full ? 0f : ui.dp(9f);
        boolean layered = alpha < 250;
        if (layered) {
            RectF lb = new RectF(f);
            lb.inset(-ui.dp(20f), -ui.dp(20f));
            c.saveLayerAlpha(lb, alpha);
        }

        // 边框：1 物理像素。全屏时**不画**——画了就会在贴边的画面外露出一条 1px 亮线
        ui.stroke.setStrokeWidth(1f);
        ui.stroke.setColor(focused ? 0x55FFFFFF : (hovered ? 0x33FFFFFF : 0x1FFFFFFF));
        if (!full) {
            c.drawRoundRect(f, radius, radius, ui.stroke);
        }

        // 顶部中间的小透明把手（点它展开控制台）
        drawConsoleHandle(c, ui, f);

        // 右上角三颗状态键：最小化 / 最大化 / 关闭（画在这一层 = 压在纹理之上，全屏时也点得到）
        drawChromeButtons(c, ui, f);

        // ★ 四角把手**故意不画**：它只是热区，任何可见标记都会挡内容/分散注意力。
        // 想确认手感的话看日志 `resize 待判定` / `resize 开始`。
        if (layered) c.restore();
    }

    /** 右上角状态键的索引（与 {@link #chromeMask} 的位一一对应）。 */
    static final int CHROME_MIN = 0;
    static final int CHROME_MAX = 1;
    static final int CHROME_CLOSE = 2;
    /** 默认三颗全开（位 0=最小化 1=最大化 2=关闭）。per-app 存在 app_cfg 第 9 列。 */
    static final int CHROME_ALL = 7;

    /**
     * 会话恢复专用：这一行上次是"关着（收起）"的，等虚拟屏就绪后立刻挂起它，
     * 让桌面恢复成"窗口还在、只是收起来了"的状态（见 DesktopView.syncGuest）。
     */
    boolean restoreSuspended;

    /** 哪些状态键要画/要响应（位掩码）。0 = 三颗全关，只影响这三颗键，不影响其它 chrome。 */
    int chromeMask = CHROME_ALL;

    boolean chromeOn(int which) {
        return (chromeMask & (1 << which)) != 0;
    }

    void setChromeOn(int which, boolean on) {
        if (on) chromeMask |= (1 << which);
        else chromeMask &= ~(1 << which);
    }

    /** 右上角三颗状态键的几何（− / □ / ✕）：绘制与命中测试共用同一套。 */
    private final RectF btnMin = new RectF();
    private final RectF btnMax = new RectF();
    private final RectF btnClose = new RectF();
    private final RectF tmpR = new RectF();

    /**
     * 布局右上角三颗状态键（最小化 / 最大化 / 关闭），与 Qt 版（androdesk `GuestWindow` 标题栏右侧
     * − □ ✕）语义一致，但**尽量小**：13dp 见方、间距 2dp、离边 4dp。
     *
     * <p>为什么不用标题栏：MacDesk 的窗口没有标题栏（内容是铺满的），三颗键只能浮在内容上，
     * 所以必须小到几乎不挡 App。绘制和 {@link #hitTest} 必须共用这一套几何 ——
     * 历史教训是控制台箭头"视觉 34×12dp、热区 46×16dp"，多出来的那圈把 App 的点击吞了。
     *
     * @return false = 窗口太小，不画也不响应（否则三颗键会占掉半屏）
     */
    boolean layoutChromeButtons(RectF f, Ui ui) {
        btnMin.setEmpty();
        btnMax.setEmpty();
        btnClose.setEmpty();
        if (chromeMask == 0) return false;              // 三颗全关：一个都不摆
        // ★ 2026-11-25 用户要求"再小一些，四分之一大小"：13dp → **6.5dp**
        //   （线性减半 = 面积四分之一）。再小就点不准了：本机密度 ≈2.8，6.5dp ≈ 18px。
        float s = ui.dp(6.5f);
        if (f.width() < s * 6f || f.height() < s * 5f) return false;
        float gap = ui.dp(1.5f), m = ui.dp(2.5f);
        float top = f.top + m, right = f.right - m;
        // 从右往左摆**启用**的那些（关闭永远在最右）。关掉的留空、剩下的自动靠右收紧 ——
        // 这样用户单独关掉中间那颗时不会有空洞，也不会误点到已经不存在的按钮。
        if (chromeOn(CHROME_CLOSE)) {
            btnClose.set(right - s, top, right, top + s);
            right -= s + gap;
        }
        if (chromeOn(CHROME_MAX)) {
            btnMax.set(right - s, top, right, top + s);
            right -= s + gap;
        }
        if (chromeOn(CHROME_MIN)) {
            btnMin.set(right - s, top, right, top + s);
        }
        return true;
    }

    /** 取某一颗状态键的矩形（0=最小化 1=最大化 2=关闭；测试里读它来点中心点）。 */
    RectF chromeBtnRect(int which, RectF f, Ui ui) {
        if (!layoutChromeButtons(f, ui)) return null;
        RectF r = which == CHROME_MIN ? btnMin : which == CHROME_MAX ? btnMax : btnClose;
        return r.isEmpty() ? null : r;            // 被用户关掉的键 = 没有几何
    }

    /** 画右上角三颗状态键。悬停时关闭键变红（Qt 版同款），其余用半透明黑底保证白底内容上也看得见。 */
    void drawChromeButtons(Canvas c, Ui ui, RectF f) {
        if (!layoutChromeButtons(f, ui)) return;
        int bg = focused ? 0x59000000 : 0x33000000;
        float rad = ui.dp(1.8f);                        // 6.5dp 的键：圆角跟着缩，否则像个圆点
        int fg = focused ? 0xF2FFFFFF : 0x99FFFFFF;
        ui.stroke.setStrokeWidth(Math.max(1f, ui.dp(0.75f)));
        ui.stroke.setColor(fg);

        // − 最小化（被用户关掉的键 rect 为空 → 不画也不响应）
        if (!btnMin.isEmpty()) {
            ui.roundRect(c, btnMin, rad, bg);
            float cx = btnMin.centerX(), cy = btnMin.centerY(), h = btnMin.width() * 0.25f;
            c.drawLine(cx - h, cy, cx + h, cy, ui.stroke);
        }

        // □ 最大化 / 还原（全屏时画一个错开的方框表示"还原"）
        if (!btnMax.isEmpty()) {
            ui.roundRect(c, btnMax, rad, bg);
            float cx = btnMax.centerX(), cy = btnMax.centerY(), q = btnMax.width() * 0.18f;
            if (maximized) {
                float o = q * 0.65f;
                tmpR.set(cx - q - o, cy - q - o, cx + q - o, cy + q - o);
            } else {
                tmpR.set(cx - q, cy - q, cx + q, cy + q);
            }
            c.drawRect(tmpR, ui.stroke);
        }

        // ✕ 关闭
        if (!btnClose.isEmpty()) {
            ui.roundRect(c, btnClose, rad, hovered && focused ? 0xC8E81123 : bg);
            float cx = btnClose.centerX(), cy = btnClose.centerY(), h = btnClose.width() * 0.20f;
            c.drawLine(cx - h, cy - h, cx + h, cy + h, ui.stroke);
            c.drawLine(cx - h, cy + h, cx + h, cy - h, ui.stroke);
        }

    }

    /**
     * 顶部中间的控制台把手：一点点大的半透明箭头（不占内容空间）。
     *
     * <p>2026-11-25 按用户要求调整：**更透明（白线 60% 不透明度）+ 更小更窄**
     * （胶囊底也从 34dp 收到跟命中矩形一样宽）。底色压到 12~20% 黑，
     * 这样只在深色内容上淡淡一条、白底内容上也不会显得脏。
     */
    void drawConsoleHandle(Canvas c, Ui ui, RectF f) {
        RectF h = consoleHandle(f, ui);
        if (h.width() <= 0) return;
        float cx = h.centerX();
        float cy = h.centerY();
        float aw = ui.dp(4.2f);
        ui.fill.setShader(null);
        ui.fill.setColor(focused ? 0x33000000 : 0x1F000000);
        c.drawRoundRect(h, h.height() / 2f, h.height() / 2f, ui.fill);
        ui.stroke.setStrokeWidth(Math.max(1.3f, ui.dp(1f)));
        // 60% 不透明度的白：只在需要的时候"隐约"提示这里能点
        ui.stroke.setColor(focused ? 0x99FFFFFF : 0x66FFFFFF);
        c.drawLine(cx - aw, cy - aw * 0.55f, cx, cy + aw * 0.55f, ui.stroke);
        c.drawLine(cx, cy + aw * 0.55f, cx + aw, cy - aw * 0.55f, ui.stroke);
    }

    /** 控制台把手的命中矩形（顶部正中，宽 46dp / 高 16dp）。 */
    /**
     * 控制台箭头几何：窗口**内侧**顶部中央的一条（用户明确要求挂内侧，不放到外部）。
     * 单击即开控制台；关闭程序走面板里的「关闭窗口」/「停止 App」。
     */
    RectF consoleHandle(RectF f, Ui ui) {
        // ★ 热区必须和**看得见的那颗小胶囊**一样大。原来是 46×16dp（视觉 34×12dp），
        //   比视觉大一圈，压在 App 标题栏/地址栏中央时会把用户的点击吞掉。
        //   2026-11-25 再收窄：26×9dp（更小更窄，用户要求）。
        float w = Math.min(ui.dp(26f), f.width() * 0.22f);
        float h = Math.min(ui.dp(9f), f.height() * 0.06f);
        return new RectF(f.centerX() - w / 2f, f.top, f.centerX() + w / 2f, f.top + h);
    }

    /**
     * 顶部**可拖拽带**：只在控制台箭头周围，宽度 = {@link #DRAG_BAND_MUL} 倍箭头宽，
     * 高度是原来的一半（窗口化 18dp→9dp，全屏 14dp→7dp）。
     *
     * <p>用户要求（2026-11-25）：不要把 App 顶部那一整条都当成窗口拖拽区 —— 那条通常是
     * App 自己的标题/状态栏/地址栏，拖动带太宽会把它的点击吃掉。
     *
     * <p>2026-11-28（用户：拖拽带要**调宽**，高度不要动）：原半边宽是 1.5 倍箭头宽，
     * 实测窗口 523px 宽时水平只有 ±58px，手指很容易点空。现在在半边宽上再放 1.5 倍
     * → {@code MUL = 2.25}（总宽 4.5 倍箭头宽、约为窗口宽度的 1/3）。
     * 可用 {@code debug.macdesk.drag_band} 临时调（乘数 = 半边宽 / 箭头宽），不用重编译：
     * 1.5 = 旧行为，2.25 = 当前默认，3.0 = 更宽。
     */
    static final float DRAG_BAND_MUL = readDragBandMul();

    private static float readDragBandMul() {
        try {
            // android.os.SystemProperties 不在 SDK stub 里，只能反射（服务侧已有同样写法）
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, "debug.macdesk.drag_band", "2.25");
            float f = Float.parseFloat(String.valueOf(v).trim());
            return Math.max(0.5f, Math.min(8f, f));
        } catch (Throwable t) {
            return 2.25f;
        }
    }

    boolean inDragBand(RectF f, Ui ui, float x, float y) {
        RectF h = consoleHandle(f, ui);
        float half = h.width() * DRAG_BAND_MUL;          // 半边宽 = MUL 倍箭头宽（默认 2.25 = 旧版的 1.5 倍）
        float bottom = f.top + ui.dp(maximized ? 7f : 9f);
        return x >= h.centerX() - half && x <= h.centerX() + half
                && y >= f.top && y <= bottom;
    }

    /** 计算视频槽位几何（与 drawContent 共用），DesktopView 用它摆放 SurfaceView。 */
    void computeSlot(Ui ui) {
        if (kind == KIND_GUEST) {
            guestSlot(anim, guestAspect, slot);
            return;
        }
        float inset = ui.dp(10f);
        RectF s2 = new RectF(anim.left + inset, anim.top + inset,
                anim.right - inset, anim.bottom - inset);
        float aspect = videoAspect > 0.1f ? videoAspect : 16f / 9f;
        float w = Math.max(1f, s2.width()), h = Math.max(1f, s2.height());
        if (w / h > aspect) w = h * aspect; else h = w / aspect;
        float cx = s2.centerX(), cy = s2.centerY();
        slot.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
    }

    /**
     * guest 内容槽位。
     *
     * <p>{@code aspect <= 0.01} → **跟随窗口铺满**：槽位就是内容区（只内缩 1px 让边框压在上面），
     * 虚拟屏尺寸 = 槽位像素 → 渲染比例 1:1，不再有 9:16 黑边。
     * 否则（“保持比例”）沿用旧行为：按 aspect 等比居中，窗口不同比例时留黑边。
     *
     * <p>frame 传哪一帧的有效几何，槽位就落在哪一帧上（分层模式摆纹理时用得到）。
     */
    static void guestSlot(RectF frame, float aspect, RectF out) {
        // 铺满模式（全屏 / 跟随窗口）：槽位就是窗口本身，**不内缩那 1px**
        // —— 内缩会跟"1px 边框"叠出一条 1 像素亮边，全屏时看着就是"没完全填满、还有一条缝"
        if (aspect <= 0.01f) {
            out.set(frame);
            return;
        }
        RectF area = new RectF(frame);
        area.inset(1f, 1f);
        float w = Math.max(1f, area.width()), h = Math.max(1f, area.height());
        if (w / h > aspect) w = h * aspect; else h = w / aspect;
        float cx = area.centerX(), cy = area.centerY();
        out.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f);
    }

    private void drawContent(Canvas c, Ui ui, RectF content, SlotRenderer slotContent) {
        if (content.width() < ui.dp(80) || content.height() < ui.dp(40)) return;

        if (kind == KIND_VIDEO) {
            RectF video = new RectF(slot);
            float cx = video.centerX(), cy = video.centerY();

            if (!live && pausedReason != null) {
                // 被遮挡/最小化/动画中：明确告诉用户是"暂停"而不是坏了
                ui.vGradientRound(c, video, ui.dp(6f), 0xFF0B0B0D, 0xFF17171B);
                ui.stroke.setStrokeWidth(1f);   // 1 物理像素
                ui.stroke.setColor(0x22FFFFFF);
                c.drawRoundRect(video, ui.dp(6f), ui.dp(6f), ui.stroke);
                if (video.height() > ui.dp(70f)) {
                    ui.label(c, pausedReason, cx, cy + ui.dp(3f), 10f, 0x99FFFFFF,
                            ui.medium, Paint.Align.CENTER);
                    if (video.height() > ui.dp(110f)) {
                        ui.label(c, "移开上层窗口即自动恢复", cx, cy + ui.dp(22f), 9f,
                                0x66FFFFFF, ui.mono, Paint.Align.CENTER);
                    }
                }
            } else if (!live) {
                // 没有实时画面时（打开动画中/最小化/解码失败）画占位
                ui.vGradientRound(c, video, ui.dp(6f), 0xFF0B0B0D, 0xFF17171B);
                ui.stroke.setStrokeWidth(1f);   // 1 物理像素
                ui.stroke.setColor(0x22FFFFFF);
                c.drawRoundRect(video, ui.dp(6f), ui.dp(6f), ui.stroke);
            } else {
                // 实时画面由 SurfaceView 提供（会在此处"穿透"），这里只补一圈内阴影边框
                ui.stroke.setStrokeWidth(1f);   // 1 物理像素
                ui.stroke.setColor(0x33000000);
                c.drawRect(video, ui.stroke);
            }

            // 播放按钮（仅占位态）
            float r = live ? 0f : Math.min(ui.dp(26f), Math.min(video.width(), video.height()) * 0.16f);
            if (r > ui.dp(9f)) {
                ui.circle(c, cx, cy, r, Ui.alpha(accent, 210));
                ui.circle(c, cx, cy - r * 0.18f, r * 0.86f, Ui.alpha(Ui.mix(accent, 0xFFFFFFFF, 0.22f), 190));

                Path tri = new Path();
                tri.moveTo(cx - r * 0.28f, cy - r * 0.42f);
                tri.lineTo(cx + r * 0.46f, cy);
                tri.lineTo(cx - r * 0.28f, cy + r * 0.42f);
                tri.close();
                ui.fill.setColor(0xF2FFFFFF);
                c.drawPath(tri, ui.fill);
            }

            // 槽位说明（仅占位态）
            if (!live && video.height() > ui.dp(90f)) {
                float baseY = video.bottom - ui.dp(30f);
                ui.label(c, "MediaCodec → Surface 直渲", video.centerX(), baseY,
                        10f, 0xCCFFFFFF, ui.medium, Paint.Align.CENTER);
                ui.label(c, "zero-copy · 硬解 · 循环播放", video.centerX(), baseY + ui.dp(15f),
                        9f, 0x77FFFFFF, ui.mono, Paint.Align.CENTER);
            }
        } else if (kind == KIND_GUEST) {
            RectF area = new RectF(slot);
            if (!live && pausedReason != null) {
                ui.vGradientRound(c, area, ui.dp(6f), 0xFF0E1016, 0xFF1A1D26);
                ui.stroke.setStrokeWidth(1f);   // 1 物理像素
                ui.stroke.setColor(0x22FFFFFF);
                c.drawRoundRect(area, ui.dp(6f), ui.dp(6f), ui.stroke);
                if (area.height() > ui.dp(70f)) {
                    ui.label(c, pausedReason, area.centerX(), area.centerY() - ui.dp(4f),
                            10.5f, 0x99FFFFFF, ui.medium, Paint.Align.CENTER);
                    ui.label(c, "移开上层窗口即自动恢复", area.centerX(),
                            area.centerY() + ui.dp(16f), 9f, 0x66FFFFFF, ui.mono, Paint.Align.CENTER);
                }
            } else if (!live) {
                ui.vGradientRound(c, area, ui.dp(6f), 0xFF0E1016, 0xFF1A1D26);
                ui.stroke.setStrokeWidth(1f);   // 1 物理像素
                ui.stroke.setColor(0x22FFFFFF);
                c.drawRoundRect(area, ui.dp(6f), ui.dp(6f), ui.stroke);
                if (area.height() > ui.dp(70f)) {
                    float cy0 = area.centerY();
                    if (guestError != null) {
                        ui.label(c, "虚拟屏无法承载本机 App", area.centerX(), cy0 - ui.dp(22f),
                                11f, 0xFFFFB4AB, ui.medium, Paint.Align.CENTER);
                        String[] lines = wrap(guestError, 54);
                        float y = cy0 - ui.dp(2f);
                        for (int li = 0; li < Math.min(lines.length, 4); li++) {
                            ui.label(c, lines[li], area.centerX(), y, 8.5f, 0x99FFFFFF,
                                    ui.mono, Paint.Align.CENTER);
                            y += ui.dp(13f);
                        }
                    } else {
                        ui.label(c, "VirtualDisplay 虚拟屏", area.centerX(), cy0 - ui.dp(6f),
                                11f, 0xCCFFFFFF, ui.medium, Paint.Align.CENTER);
                        ui.label(c, "已经就绪，等 guest 内容", area.centerX(), cy0 + ui.dp(16f),
                                9f, 0x77FFFFFF, ui.mono, Paint.Align.CENTER);
                    }
                }
            } else {
                // 回滚路径（frame_transport=image_reader / legacy_canvas）才在 canvas 上画镜像帧；
                // 分层+纹理模式下 slotContent 为 null，内容是 window layer 里的 TextureView。
                if (slotContent != null) {
                    float rad = maximized ? 0f : ui.dp(6f);
                    Path clip = new Path();
                    clip.addRoundRect(area, rad, rad, Path.Direction.CW);
                    int sc = c.save();
                    c.clipPath(clip);
                    slotContent.drawInto(c, area);
                    c.restoreToCount(sc);
                }
                // 窗口边框只占 1 物理像素（用户要求）：以前 0.8dp @480dpi ≈ 2.4px，看着粗
                ui.stroke.setStrokeWidth(1f);
                ui.stroke.setColor(0x33000000);
                c.drawRoundRect(area, ui.dp(6f), ui.dp(6f), ui.stroke);
            }
        } else {
            // 通用内容占位
            RectF inner = new RectF(content);
            inner.inset(ui.dp(16f), ui.dp(14f));
            ui.stroke.setStrokeWidth(1f);   // 1 物理像素
            ui.stroke.setColor(0x14FFFFFF);
            c.drawRoundRect(inner, ui.dp(8f), ui.dp(8f), ui.stroke);

            if (info != null && info.length > 0) {
                ui.text.setTypeface(ui.mono);
                ui.text.setTextSize(ui.dp(9.6f));
                ui.text.setTextAlign(Paint.Align.LEFT);
                float y = inner.top + ui.dp(18f);
                for (String line : info) {
                    if (y > inner.bottom - ui.dp(4f)) break;
                    boolean head = line.startsWith("#");
                    ui.text.setTypeface(head ? ui.medium : ui.mono);
                    ui.text.setColor(head ? 0xFF8ECDFF : 0xCCFFFFFF);
                    c.drawText(head ? line.substring(1) : line, inner.left + ui.dp(12f), y, ui.text);
                    y += ui.dp(head ? 20f : 15f);
                }
                ui.text.setTextAlign(Paint.Align.LEFT);
            } else {
                ui.label(c, subtitle, content.centerX(), content.centerY() - ui.dp(4f),
                        12f, 0x99FFFFFF, ui.regular, Paint.Align.CENTER);
                ui.label(c, "自绘内容区 · " + Math.round(anim.width() / ui.d) + "×" +
                                Math.round((anim.height() - ui.dp(TITLE_H_DP)) / ui.d) + " dp",
                        content.centerX(), content.centerY() + ui.dp(16f),
                        9.5f, 0x55FFFFFF, ui.mono, Paint.Align.CENTER);
            }
        }
    }

    /** Windows 风格标题栏按钮：− □ ✕（扁平方块）。 */
    /** 计算 guest 导航键几何（绘制与命中测试共用，避免两套算法不一致）。 */
    /**
     * 四角把手命中（小米小窗式）：只认**四个角**的方形热区，不认整条边。
     *
     * <p>为什么不给整条边：边框只有 1px 可见，整条边的热区会把 guest 内容区的边缘点击吞掉（
     * App 里的返回键、列表滑动都靠边）；四个 22dp 的角既好点又几乎不抢内容。
     */
    int resizeCorner(float x, float y, Ui ui) {
        if (maximized || suspended || closing) return RESIZE_NONE;
        if (open < 0.9f || minimize > 0.05f) return RESIZE_NONE;
        RectF f = anim;
        if (!f.contains(x, y)) return RESIZE_NONE;
        float b = Math.min(ui.dp(RESIZE_BAND_DP), Math.min(f.width(), f.height()) * 0.25f);
        boolean left = x <= f.left + b, right = x >= f.right - b;
        boolean top = y <= f.top + b, bottom = y >= f.bottom - b;
        if (top && left) return RESIZE_TL;
        if (top && right) return RESIZE_TR;
        if (bottom && left) return RESIZE_BL;
        if (bottom && right) return RESIZE_BR;
        return RESIZE_NONE;
    }

    /**
     * 四角把手：**不画任何东西**（用户要求透明）。
     *
     * <p>保留方法是因为以前在这里画“L 形角标”，删掉实现太容易被误以为是漏了；
     * 热区在 {@link #resizeCorner} 里算，与绘制完全解耦。
     */
    private void drawResizeGrip(Canvas c, Ui ui, RectF f, float radius) {
        // intentionally empty: 角把手不可见
    }

    /**
     * 纹理摆放/触摸换算的**唯一几何来源**（两处必须用同一份，否则"看到的位置"和"点到的位置"对不上）。
     *
     * <p>返回 {@code {s, offX, offY, visW, visH}}：
     * <ul>
     *   <li>{@code s}：VD 像素 → 屏幕像素的缩放；</li>
     *   <li>{@code visW/visH}：旋转后内容的视觉宽高；</li>
     *   <li>{@code offX/offY}：内容相对槽位的偏移。</li>
     * </ul>
     *
     * <p><b>默认恒取 min（等比缩进槽位内）。</b>「铺满」从来不是靠放大裁切实现的，而是让虚拟屏
     * 自己跟随窗口比例（{@code VirtualAppDisplay.recomputeTarget} 的 fillMode 分支让 VD 比例 == 槽位
     * 比例）—— 那时 {@code sx == sy}，缩进与铺满等价。无条件用 max 只会把画面顶出窗口
     * （实测最大化时放大到 1.99 倍、上下各溢出 1600px，压在壁纸/任务栏上）。
     *
     * <p>{@code cover=true} 只给**拖动过程中的铺满窗口**用（见 {@link #liveCover}）：那时虚拟屏还没
     * resize，只能靠放大裁切把视口填满；多出来的像素由 {@code WindowLayer.drawChild} 按窗口外框裁掉。
     *
     * <p>旋转后用**有效像素**（横屏时宽高互换）算缩放，因为平台是把内容转进 buffer 的。
     */
    static float[] texGeom(RectF slot, int rot, float vw, float vh, boolean cover) {
        boolean land = (rot & 1) == 1;
        float visW = land ? vh : vw;      // 旋转后用户看到的宽
        float visH = land ? vw : vh;
        float sx = slot.width() / Math.max(1f, visW);
        float sy = slot.height() / Math.max(1f, visH);
        float sMin = Math.min(sx, sy), sMax = Math.max(sx, sy);
        // 比例几乎相等时取较大的缩放：VD 会被 MAX_SIDE 夹过（4096×1832 vs 槽位 2412×1080），
        // 两轴差 0.1% 就会在某一侧留下一条 1px 的缝。用大的那个 = 多裁掉不到 1px，看不出，但绝不漏缝。
        float s = (sMax - sMin) <= sMax * 0.005f ? sMax : (cover ? sMax : sMin);
        float offX = (slot.width() - s * visW) / 2f;
        float offY = (slot.height() - s * visH) / 2f;
        return new float[]{s, offX, offY, visW, visH};
    }

    // -------------------------------------------------------------- 命中测试

    int hitTest(float x, float y, Ui ui) {
        if (suspended) return HIT_NONE;               // 挂起的窗口不该拦住任何点击
        if (open < 0.75f || minimize > 0.12f) return HIT_NONE;
        RectF f = anim;
        // ★ 控制台箭头挂在窗口**上沿外侧**，不在 guest 内容里，所以"单击即开"是安全的。
        // （之前的毛病是箭头压在 guest 顶部中央：一击就开面板，面板又盖住内容 → 像点了没反应）
        if (consoleHandle(f, ui).contains(x, y)) return HIT_CONSOLE;
        if (!f.contains(x, y)) return HIT_NONE;
        // ★ 右上角三颗状态键**优先级最高**（在拖拽带之前判）：它们落在窗口顶部右侧。
        //   拖拽带现在只有箭头周围那一小段（见 inDragBand），但仍先判三颗键更稳妥 ——
        //   窗口很窄时两者可能重叠，那时"点了没反应"是最糟的结果。全屏同样保留。
        if (layoutChromeButtons(f, ui)) {
            if (!btnMin.isEmpty() && btnMin.contains(x, y)) return HIT_MIN;
            if (!btnMax.isEmpty() && btnMax.contains(x, y)) return HIT_MAX;
            if (!btnClose.isEmpty() && btnClose.contains(x, y)) return HIT_CLOSE;
        }
        boolean bodyUsable = !(kind == KIND_GUEST && !inputReady);
        if (!maximized) {
            if (resizeCorner(x, y, ui) != RESIZE_NONE) return HIT_RESIZE;
            // 标题带/拖拽在"黑窗"（虚拟屏没了、guest 没就绪）时也**必须可用** ——
            // 旧写法在这里直接 HIT_NONE，结果那块窗口既不能拖也不能改大小，
            // 用户只会觉得"窗口拖不动"（只能去点关闭）。内容区仍然不吃点击（穿透给下层）。
            if (inDragBand(f, ui, x, y)) return HIT_TITLE;
        }
        // ★ 2026-11-24：全屏**不能靠拖动退出**（用户要求），但**双击顶部要能退出**（Windows 同款）。
        //   所以全屏保留一条很窄的"标题带"（14dp）：单击吞掉并提示，双击还原窗口化；
        //   它不进 MODE_DRAG，所以拖着顶部滑动不会把窗口缩小。
        if (maximized) {
            if (inDragBand(f, ui, x, y)) return HIT_TITLE;
            return bodyUsable ? HIT_BODY : HIT_NONE;
        }
        return bodyUsable ? HIT_BODY : HIT_NONE;
    }

    /** 简单按字符宽度折行（CJK 按 2 个宽度算），供占位态显示错误信息。 */
    static String[] wrap(String src, int maxWidth) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String para : src.split("\n")) {
            StringBuilder line = new StringBuilder();
            int w = 0;
            for (int i = 0; i < para.length(); i++) {
                char ch = para.charAt(i);
                int cw = ch < 0x2E80 ? 1 : 2;
                if (w + cw > maxWidth && line.length() > 0) {
                    out.add(line.toString());
                    line.setLength(0);
                    w = 0;
                }
                line.append(ch);
                w += cw;
            }
            if (line.length() > 0) out.add(line.toString());
        }
        return out.toArray(new String[0]);
    }

    static float easeInOut(float t) {
        t = Math.max(0f, Math.min(1f, t));
        return t * t * (3f - 2f * t);
    }
}
