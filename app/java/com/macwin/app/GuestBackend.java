package com.macwin.app;

/**
 * 桌面窗口背后**一份后端**：本机虚拟屏（{@link VirtualAppDisplay}）与远端设备窗口
 * （{@code com.macwin.app.device.RemoteWindow}）都实现它。
 *
 * <p>为什么要有这一层（R15）：在这之前 DesktopView 里有<b>两张并列的表</b>
 * （本机 guests / 远端 remote-guests），于是「窗口管理 + 下拉箭头面板 +
 * 输入分派 + 关窗/挂起」每一条链都得写两遍。两份实现必然越走越偏，实测症状就是这个：
 * 远端窗口点顶部中央的 ⌄ 弹出的是"先聚焦一个 App 窗口"（因为面板只认本机那张表）。
 * 现在只留一张 {@code Map<MacWindow, GuestBackend>}，凡是两类窗口<b>行为一致</b>的东西都走这里。
 *
 * <p>只有"像素怎么上车"仍归后端自己（本机：VirtualDisplay 直连 TextureView；远端：H.264 解码
 * 流写进 TextureView 的 BufferQueue），那是真的不同 —— 见 {@code DesktopView.syncGuest} 里
 * 唯一剩下的那处分派。
 *
 * <p>为什么不 {@code extends Mirror}：{@link Mirror} 是"把像素画进我给的 canvas"的**本机取景器**
 * 接缝（{@code drawInto} + ImageReader/AIDL 建屏）。远端像素由解码器直接写进 TextureView，
 * canvas 上一个像素都没有；硬塞进来只会得到四个空方法，反而看不出哪里是假的。
 * 输入侧共用 {@link GuestInput}：触摸/按键/动作的语义两类窗口完全一样。
 *
 * <p><b>能力只有一个来源</b>（用户明确要求）：{@link #caps()}。面板<b>只</b>按它渲染 ——
 * 代价为 {@link Cost#REOPEN} 的项照常可点、行尾追加一句"会重启该 App"；真做不到的项才置灰写原因。
 * 任何 {@code if (本机) … else (远端) …} 的渲染分支都是欠账（R16 之前有 15 处，现在 0 处）。
 */
public interface GuestBackend extends GuestInput {

    /** 本机虚拟屏（一块 VirtualDisplay 一个窗口）。 */
    int KIND_LOCAL = 0;
    /** 远端设备上的一个窗口（一台设备一条 {@code RemoteSession}，窗口只占一个 winId）。 */
    int KIND_REMOTE = 1;

    /** 后端种类。只在"这条通道/这份能力确实只有一家有"的地方用，别拿它当分叉的借口。 */
    int kind();

    /** 种类名（日志 key=value 用：{@code kind=local} / {@code kind=remote}）。 */
    String kindName();

    // ------------------------------------------------------------------ 屏（几何/面板共用）

    /** 当前屏的像素宽度（本机 = VD buffer；远端 = 对端 VD）。 */
    int vdW();

    /** 当前屏的像素高度。 */
    int vdH();

    /** 当前屏密度。 */
    int dpi();

    /** 虚拟显示 id（本机 = VirtualDisplay id；远端 = 对端 displayId），&lt;0 = 未知/还没建好。 */
    int displayId();

    /** 改密度（像素不变）。代价见 {@link Caps#dpi}。 */
    void setDpi(int dpi);

    /**
     * 一次性改「分辨率 + 密度」（面板点一下就落到这里）。
     *
     * <p>为什么不拆成 setSize + setDpi 两次调：远端每发一条 RESIZE 都要重建编码器并重发 CSD
     * （100~500ms 空窗），同时改像素和密度时拆开会白黑两次。
     */
    void setVdSpec(int w, int h, int dpi);

    /** 这个后端接受的 VD 尺寸（像素）合法域：返回 {@code {w, h}}，越界时是夹取后的值。 */
    int[] clampVdSpec(int w, int h);

    /**
     * 用户设定/对端实际的**标称**规格 {@code {w, h}}（面板下拉的"当前选中项"、自定义的起点按它算）。
     *
     * <p>为什么不能用 {@link #vdW()}/{@link #vdH()}：本机那是**生效像素**（标称 × k，跟着槽位和缩放每帧变），
     * 拿它比对预设永远对不上（面板会显示"没选中任何一项"）；远端两者相同，所以只有本机需要区分。
     */
    int[] nominalVdSpec();

    /** 锁定分辨率：true = VD 不跟窗口像素变（画面交给宿主缩放）。 */
    boolean strictRes();

    void setStrictRes(boolean on);

    /** 渲染缩放百分比（VD 像素 = 槽位像素 / zoom）。 */
    int zoomPct();

    void setZoomPct(int pct);

    /** 面板滑条的值（本机全屏时强制 100%；远端 = 设定值）。 */
    int effectiveZoom();

    /** **实测**的宿主缩放%（槽位/VD×100）。被像素预算削过时会 > {@link #zoomPct()}，面板据此标「触顶」。 */
    int actualZoomPct();

    /** 旋转后实际可见的宽高比（横屏时是档案比例的倒数）。 */
    float effAspect();

    /**
     * 强制转屏（面板「方向」三档）：{@code -1} = 跟随 App，{@code 0} = 竖屏，{@code 1} = 横屏。
     *
     * <p>为什么执行者必须落在后端上、而不是宿主统一拼命令：三档的**语义**一样，但命令要在
     * <b>那块屏自己所属的权限域</b>里发 —— 本机是宿主用 Shizuku 对自己建的 VirtualDisplay 发
     * {@code cmd window user-rotation -d <id>}，远端是对端 shell 在它自己的 displayId 上发同一串命令。
     * 宿主改自己的窗口管理器不会让对端 VD 转向，那是个假控件。
     *
     * <p>这里不回报成功/失败：转没转由事实源确认（本机 {@code Display.getRotation()} 轮询，
     * 远端 {@code peerRot} 轮询），本方法只负责把意图送到。
     */
    void rotate(int mode);

    /**
     * 这块屏是不是已经吃满**像素预算**（再拉大窗口只是放大画面、不会加像素）。
     * 本机是主屏像素预算；远端是编码预算（{@code RemoteWindow.clampSpec} 的 1600 边 / 2.2M 像素）——
     * 两者是两条不同的预算，但"触顶"的语义一样，面板用同一套标签。
     */
    boolean capped();

    // ------------------------------------------------------------------ 输入（右键/滚轮/多指）

    /** 输入方式：0=触摸 1=注入鼠标 2=真鼠标(uhid，只有 {@link Caps#uhidMouse} 的后端有)。 */
    void setMouseMode(int mode);

    /**
     * 鼠标语义（**per-App**）：{@code scrcpy} / {@code mouse} / {@code touch}。
     * 决定"左键按下拖动"翻译成一根手指还是真鼠标事件，见 InputInjector.mouse()。
     */
    void setMouseScheme(String scheme);

    /** 当前鼠标语义（面板显示 + 落盘 app_cfg 第 10 列用）。 */
    String mouseScheme();

    /** 右键行为：{@link #RIGHT_BACK} / {@link #RIGHT_PASSTHROUGH}。 */
    int rightClick();

    void setRightClick(int mode);

    /** 滚轮：坐标是 VD 像素，{@code vs/hs} 已按"滚轮方向"设置取反（不要再翻一次）。 */
    void mouseScroll(float vx, float vy, float vs, float hs, int meta);

    /** 鼠标按键（右键/中键/侧键）：{@code press=false} 是抬起。{@code buttonState} 用 {@code MouseBind.BTN_*}。 */
    void mouseButtonAt(float vx, float vy, int buttonState, int meta, boolean press);

    /** 按键（带按下/抬起）：鼠标第 4/5 键绑定成返回/主页时用它补 UP。 */
    void keyEvent(boolean down, int keyCode, int meta);

    /** 把一段文本送进这块屏上的 App（本机 = 剪贴板 + Ctrl+V；远端 = 服务端 {@code TEXT} 注入）。 */
    void sendText(String text);

    /** 输入方式三档：0=触摸 1=注入鼠标 2=真鼠标(uhid，只有 {@link Caps#uhidMouse} 的后端才有这一档)。 */
    int mouseMode();

    /** 键盘通道：0=注入 1=uhid 真键盘（只有 {@link Caps#uhidKeyboard} 的后端有 1 这一档）。 */
    int keyMode();

    /** 已经有帧了没有（决定窗口"在动/静止"指示）。 */
    boolean hasFrame();

    /** 这条输入通道现在能收注入吗（不要求"已经有帧"：静止画面恰恰需要第一下点击去唤醒）。 */
    boolean inputReady();

    /** 窗口徽标/日志用的状态行。面板与徽标都读这一份，不许各拼一套。 */
    String describe();

    // ------------------------------------------------------------------ 能力 / 代价（面板的唯一来源）

    /**
     * 一项能力的生效代价。
     *
     * <p>{@link #LIVE} = 选中立即生效（本机 {@code vd.resize}、远端 {@code RESIZE} 命令）；
     * {@link #REOPEN} = 也能选中立即生效，但代价是"重建会话 + 重启对端 App"（≈1.5s），
     * 所以面板必须把这句话写在行尾。"真做不到"不用代价表示，而是 {@link Caps} 里对应的
     * boolean 能力位（目前只有 uhid 两档），面板据它置灰并写原因。
     */
    enum Cost { LIVE, REOPEN }

    /**
     * 渲染缩放的合法域/默认值（<b>唯一来源</b>）。
     *
     * <p>为什么放在接缝上而不是各自写死：面板对两类窗口是<b>同一行滑条</b>，值域必须同一份，
     * 否则"本机 25~200、远端另一套"迟早对不上（用户 R16：面板要逐行一致）。
     */
    int ZOOM_MIN = 25, ZOOM_MAX = 200, ZOOM_DEFAULT = 50;

    /** 右键行为（值必须与 {@code MouseBind.RIGHT_*} 一致）：0 = 返回，1 = 穿透给 App。 */
    int RIGHT_BACK = 0, RIGHT_PASSTHROUGH = 1;

    /**
     * 一个后端的全部能力与代价。字段默认值就是"本机虚拟屏"那一档（全 LIVE / 全开）。
     *
     * <p>唯一的允许差异是 {@link #uhidKeyboard} 与 {@link #uhidMouse}：远端根本没有 uhid 通道，
     * 那是真做不到，不是欠账。其余各项远端都必须为 {@code true}（代价可以是 REOPEN）。
     */
    final class Caps {
        /** 改密度。 */
        public Cost dpi = Cost.LIVE;
        /** 改分辨率（像素）。 */
        public Cost resize = Cost.LIVE;
        /** 渲染缩放（VD = 槽位 / zoom）。 */
        public Cost zoom = Cost.LIVE;
        /** 锁定分辨率（关掉后 VD 跟着窗口像素走）。 */
        public boolean strictRes = true;
        public boolean rightClick = true;
        public boolean wheel = true;
        /** 多指（双指缩放）。 */
        public boolean multiTouch = true;
        /** 「方向」这一行（强制横/竖屏）。真做不到的后端才置 false（此时面板置灰并写原因）。 */
        public boolean forcedRotation = true;
        /** 「输入 → 文本」。 */
        public boolean textInput = true;
        /** uhid 真键盘（远端 false：协议没有这条通道）。 */
        public boolean uhidKeyboard = true;
        /** uhid 真鼠标（远端 false）。 */
        public boolean uhidMouse = true;

        /** 一行日志：{@code dpi:LIVE resize:LIVE zoom:LIVE rightClick:1 wheel:1 mt:1 …}（验收就是 grep 它）。 */
        public String line() {
            return "dpi:" + cost(dpi) + " resize:" + cost(resize) + " zoom:" + cost(zoom)
                    + " rightClick:" + bit(rightClick) + " wheel:" + bit(wheel)
                    + " mt:" + bit(multiTouch) + " rot:" + bit(forcedRotation)
                    + " text:" + bit(textInput) + " uhidKb:" + bit(uhidKeyboard)
                    + " uhidMouse:" + bit(uhidMouse);
        }

        public static String cost(Cost c) {
            return c == null ? "NO" : c.name();
        }

        public static int bit(boolean b) {
            return b ? 1 : 0;
        }
    }

    /** 这个后端的全部能力/代价（面板只按它渲染，不按 {@link #kind()} 分叉）。 */
    Caps caps();

    /**
     * 读 {@code debug.macdesk.*} 布尔开关（隐藏 API，只能反射；读不到就用 {@code def}）。
     *
     * <p>为什么放在接缝上：回滚开关（{@code remote_resize} / {@code remote_parity_ui} 等）
     * 既要被能力表读、又要被日志读，落在两个包里各写一份反射必然有一天读串。
     */
    static boolean debugFlag(String key, boolean def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = String.valueOf(get.invoke(null, key, def ? "1" : "0")).trim();
            return !("0".equals(v) || "false".equalsIgnoreCase(v));
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------------ 视口（保持比例 / 铺满）

    /** true = 保持比例（留黑边）；false = 铺满（多出的内容裁掉）。本机 = fitAspect，远端 = fill=fit。 */
    boolean fitAspect();

    /** 切换视口填充。只改宿主侧几何，**不动对端 VD**。 */
    void setFitAspect(boolean on);

    // ------------------------------------------------------------------ 触摸（VD 像素）

    /**
     * 手指按下/移动/抬起：坐标一律是该窗口**虚拟屏像素**（由 DesktopView 的 {@code slotToVd} 换算）。
     *
     * <p>本机实现按「输入方式」分档（触摸/注入鼠标/uhid），远端实现直接注入 TOUCH，
     * 所以 DesktopView 只有一条输入链，不再按窗口种类分叉。
     */
    void touchDown(float x, float y, long downTime);

    void touchMove(float x, float y, long downTime);

    void touchUp(float x, float y, long downTime);

    /**
     * 最小化/挂起态落到后端：能省电的后端在这里真的降档。
     *
     * <p>远端 = 服务端 {@code CLOSE}（编码器降到 5fps 并丢帧，屏保留）；本机 = 不做
     * （VirtualDisplay 已经按槽位尺寸按需渲染，再降档只会让恢复时黑一帧）。
     *
     * @param on true = 进入挂起，false = 恢复
     * @return true = 这次状态真的变了（调用方据此打一行日志，不必自己去重）
     */
    boolean suspendBackend(boolean on);

    /** 释放后端持有的资源（关窗路径唯一入口）。 */
    void release();
}
