package com.macwin.app;

/**
 * 一个 App 的**显式三指标档案**：虚拟屏宽 × 高（像素）+ 密度（dpi）。
 *
 * <p>这三个量是**互相独立**的旋钮，共同决定 App 在自己的虚拟屏上看到的逻辑空间：
 * <pre>
 *   逻辑宽 dp = w * 160 / dpi       逻辑高 dp = h * 160 / dpi
 * </pre>
 *
 * <h3>与窗口尺寸的关系（本项目的几何模型）</h3>
 * 档案只描述"这块屏有多大"，**不描述它显示在桌面上的多大**。两者之间是一个恒定的屏幕缩放
 * <pre>
 *   s = REF_H / h                     // 该 App 恒定的"虚拟屏像素 → 桌面像素"比
 *   k = 内容区高 / REF_H              // 窗口缩放系数（拖窗口改它）
 *   VD 像素 = (w·k, h·k)  @ dpi       // 分辨率按窗口缩放**等比**变，dpi 不变
 *   内容区  = VD 像素 · s
 * </pre>
 * 推论（这是采用这套模型的原因）：
 * <ul>
 *   <li>拖动窗口只改 k：VD 分辨率等比变、dpi 不变 → App 的逻辑尺寸跟着变（窗口大=看得更多，
 *       桌面语义），而屏幕上文字/控件的**物理大小不变**（因为 s 恒定）；</li>
 *   <li>想整体放大/缩小 App 的观感 → 改 {@code dpi}（逻辑空间变小 = 控件变大），或改 {@code h}
 *       （同时改 k=1 的基准尺寸与 s）；</li>
 *   <li>想换一种"屏幕规格"（平板/宽屏/本机 1:1）→ 改 {@code w×h}。</li>
 * </ul>
 *
 * <p><b>为什么是 public</b>：远端窗口（{@code com.macwin.app.device.RemoteWindow}）也要读同一份档案 ——
 * 「锁定分辨率」在本机与远端必须是**同一个定义**（VD = 档案 w×h@dpi），否则同一个开关两种行为。
 * 这里只放大可见性，不改语义（与之前 {@code Mirror}/{@code GuestInput} 提升为 public 同一类边界例外）。
 */
public final class ScreenProfile {

    /** 默认档案：1080×1920 @320dpi（540×960dp，手机竖屏）。三个量的默认值就是"刚才那一套"。 */
    static final int DEF_W = 1080;
    static final int DEF_H = 1920;
    static final int DEF_DPI = 320;

    /**
     * k = 1 时的内容区高度（桌面像素）。窗口默认打开就是这个高度 → VD 恰好等于档案本身。
     * 它同时定死了该 App 的屏幕缩放 s = REF_H / h（默认 960/1920 = 0.5，即半尺寸显示）。
     */
    static final int REF_H = 960;

    /** 平台硬限制（实测 realme RMX3841）：可 resize task 的最小边 220dp。 */
    static final int MIN_TASK_DP = 220;
    /** VirtualDisplay / buffer 的尺寸上限（保守取 4096，超过会分配失败）。 */
    static final int MAX_SIDE = 4096;

    public final int w, h, dpi;

    public ScreenProfile(int w, int h, int dpi) {
        this.w = w;
        this.h = h;
        this.dpi = dpi;
    }

    static ScreenProfile def() {
        return new ScreenProfile(DEF_W, DEF_H, DEF_DPI);
    }

    /** 该档案在 k=1 时占的内容区宽度（桌面像素）。 */
    int displayW() {
        return Math.max(1, Math.round((float) REF_H * w / Math.max(1, h)));
    }

    /** 该档案在 k=1 时占的内容区高度（桌面像素）= {@link #REF_H}。 */
    int displayH() {
        return REF_H;
    }

    /** 虚拟屏宽高比（窗口内容区锁定的比例，"保持比例"模式下靠它算 letterbox）。 */
    float aspect() {
        return (float) w / Math.max(1, h);
    }

    /** 恒定屏幕缩放：虚拟屏像素 → 桌面像素。 */
    float displayScale() {
        return (float) REF_H / Math.max(1, h);
    }

    /** 单边最小像素：平台要求 task 最小边 220dp，换算成本档案 dpi 下的像素。 */
    int minSidePx() {
        return (int) Math.ceil(MIN_TASK_DP * dpi / 160f);
    }

    ScreenProfile withW(int nw) {
        return new ScreenProfile(nw, h, dpi);
    }

    ScreenProfile withH(int nh) {
        return new ScreenProfile(w, nh, dpi);
    }

    /** 只换 dpi（远端窗口也要用同一条路径把 dpi 写回档案，故提升可见性）。 */
    public ScreenProfile withDpi(int nd) {
        return new ScreenProfile(w, h, nd);
    }

    /**
     * 把三项夹进合法域。**越界要显式提示、不要静默夹**（用户能看见自己填错了），
     * 所以这里只做几何上非夹不可的部分，调用方负责 log/提示差异。
     */
    ScreenProfile clamped() {
        int d = Math.max(72, Math.min(960, dpi));
        int min = (int) Math.ceil(MIN_TASK_DP * d / 160f);
        int nw = Math.max(min, Math.min(MAX_SIDE, w));
        int nh = Math.max(min, Math.min(MAX_SIDE, h));
        // 面积上限：4096×4096 是 buffer 分配的安全上界
        long area = (long) nw * nh;
        if (area > (long) MAX_SIDE * MAX_SIDE) {
            double f = Math.sqrt((double) MAX_SIDE * MAX_SIDE / area);
            nw = Math.max(min, (int) Math.floor(nw * f));
            nh = Math.max(min, (int) Math.floor(nh * f));
        }
        return new ScreenProfile(nw, nh, d);
    }

    boolean isValid() {
        ScreenProfile c = clamped();
        return c.w == w && c.h == h && c.dpi == dpi;
    }

    /** 逻辑尺寸（dp），日志/面板里给用户看。 */
    int dpW() {
        return Math.round(w * 160f / Math.max(1, dpi));
    }

    int dpH() {
        return Math.round(h * 160f / Math.max(1, dpi));
    }

    @Override
    public String toString() {
        return w + "x" + h + "@" + dpi;
    }

    /** 面板/日志用的紧凑描述：{@code 1080×1920@320 · 540×960dp · 0.50×} */
    String describe() {
        return w + "×" + h + "@" + dpi + " · " + dpW() + "×" + dpH() + "dp · "
                + String.format(java.util.Locale.US, "%.2f", displayScale()) + "×";
    }

    boolean same(ScreenProfile o) {
        return o != null && o.w == w && o.h == h && o.dpi == dpi;
    }

    /**
     * 步进：把三项各加一个增量（自定义模式用），结果**夹进合法域**。
     * 夹取是必要的：每边至少 220dp（平台 mMinSizeOfResizeableTaskDp），面积 ≤ 4096²。
     */
    static ScreenProfile step(ScreenProfile cur, int dw, int dh, int ddpi) {
        ScreenProfile p = new ScreenProfile(cur.w + dw, cur.h + dh, cur.dpi + ddpi);
        return p.clamped();
    }

    /** 这块屏是不是横的（宽 > 高）。面板下拉用它给预设打「横屏」标记。 */
    boolean isLandscape() {
        return w > h;
    }

    /**
     * 宽松解析：{@code 1920x1080} / {@code 1920x1080@320} / {@code 1920*1080*320} /
     * {@code 1920 1080 320} 都接受。
     *
     * <p>**省掉 dpi 时用 {@code defDpi}**：用户想改的通常只是「多大一块屏」，密度是上一档就定好的
     * 观感，不该被迫再填一次（这也是「键盘输入」比逐格点省事的关键 —— 只打 {@code 1920x1080} 就够）。
     */
    static ScreenProfile parseLoose(String s, int defDpi) {
        if (s == null) return null;
        String t = s.trim().toLowerCase(java.util.Locale.US);
        if (t.isEmpty()) return null;
        String[] a = t.split("[x×*@,\\s]+");
        try {
            if (a.length >= 3) {
                return new ScreenProfile(Integer.parseInt(a[0]), Integer.parseInt(a[1]),
                        Integer.parseInt(a[2]));
            }
            if (a.length == 2) {
                return new ScreenProfile(Integer.parseInt(a[0]), Integer.parseInt(a[1]),
                        Math.max(72, defDpi));
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** 解析 {@code 1080x1920@320}（也接受 {@code 1080*1920*320} / 空格分隔）。失败返回 null。 */
    static ScreenProfile parse(String s) {
        if (s == null) return null;
        String t = s.trim().toLowerCase(java.util.Locale.US);
        if (t.isEmpty()) return null;
        try {
            String[] a = t.split("[x×*@,\\s]+");
            if (a.length < 3) return null;
            return new ScreenProfile(Integer.parseInt(a[0]), Integer.parseInt(a[1]),
                    Integer.parseInt(a[2]));
        } catch (Throwable ignore) {
            return null;
        }
    }

    /**
     * 内置预设（面板「分辨率」下拉）。第一个是默认。
     *
     * <p>顺序 = 竖屏手机 → **常规横屏** → 平板/本机。
     * 横屏那一段是这次补的：桌面类/浏览器/游戏/视频 App 的布局都按横屏写，把它们塞进一块竖屏
     * 虚拟屏里只会得到一条居中窄带，必须直接给一块横的屏（宽>高），App 才会走横屏布局。
     * dpi 都特意挑成「130~960dp 的常见逻辑尺寸」，不要出现 300dp 的怪值。
     */
    static final ScreenProfile[] PRESETS = {
            // ---- 手机竖屏（最常用来跑普通 App）----
            new ScreenProfile(1080, 1920, 320),     // 默认：5.4" 手机 540×960dp
            new ScreenProfile(720, 1280, 240),      // 小屏手机 480×853dp
            new ScreenProfile(1080, 2340, 420),     // 18:9 全面屏 411×891dp
            new ScreenProfile(1080, 2400, 420),     // 20:9 长屏手机 411×914dp
            new ScreenProfile(1440, 2560, 560),     // 高分手机 16:9
            new ScreenProfile(1440, 3200, 560),     // 高分手机 20:9
            // ---- 横屏 16:9（视频/游戏/桌面最常用，1080p 排第一档）----
            new ScreenProfile(1920, 1080, 240),     // 1080p · 1280×720dp（最通用）
            new ScreenProfile(1920, 1080, 320),     // 1080p · 960×540dp
            new ScreenProfile(1280, 720, 240),      // 720p · 853×480dp（省资源）
            new ScreenProfile(2560, 1440, 320),     // 1440p / 2K · 1280×720dp
            new ScreenProfile(1600, 900, 240),      // 900p · 1066×600dp
            // ---- 横屏 16:10 / 3:2（桌面/平板感）----
            new ScreenProfile(1920, 1200, 240),     // 16:10 · 1280×800dp
            new ScreenProfile(1680, 1050, 240),     // 16:10 · 1120×700dp
            new ScreenProfile(1280, 800, 240),      // 16:10 小 · 853×533dp
            new ScreenProfile(2160, 1440, 320),     // 3:2 · 1080×720dp
            // ---- 宽屏 / 超宽 / 手机横过来 ----
            new ScreenProfile(2400, 1080, 420),     // 20:9 长条 · 914×411dp
            new ScreenProfile(2560, 1080, 320),     // 21:9 · 1280×540dp
            new ScreenProfile(1600, 720, 240),      // 20:9 小 · 1066×480dp
            // ---- 平板 / 4:3 / 本机 ----
            new ScreenProfile(2048, 1536, 320),     // 平板 4:3 · 1024×768dp
            new ScreenProfile(1024, 768, 160),      // 老平板 4:3 · 1024×768dp 1:1 像素
            new ScreenProfile(2412, 1080, 480),     // 本机 1:1（横屏桌面）
    };

    /**
     * 宿主像素预算夹取（**本机与远端必须调用同一个函数**）。
     *
     * <p>为什么必须是同一个函数：本机 {@code VirtualAppDisplay.recomputeTarget} 与远端
     * {@code RemoteWindow.layout} 都是"槽位/zoom 反算 → 按预算缩放"。原来两边各写一份浮点运算，
     * 同一窗口实测得到 1773×1170 与 1774×1170 —— 差 1px，看起来像数值噪声，但它会让
     * "两边完全一致"这条验收永远差一点。数学收成一处，就不可能再漂。
     *
     * <p>做法：同一个系数 f 作用在两轴（比例不变）；f 用 double 算、最后才取整。
     *
     * @param budget 像素上限；≤0 表示不限制
     */
    public static int[] clampToBudget(int w, int h, long budget) {
        int nw = Math.max(1, w), nh = Math.max(1, h);
        if (budget <= 0) return new int[]{nw, nh};
        long want = (long) nw * nh;
        if (want <= budget) return new int[]{nw, nh};
        double f = Math.sqrt((double) budget / (double) want);
        return new int[]{Math.max(1, (int) Math.round(nw * f)),
                Math.max(1, (int) Math.round(nh * f))};
    }

    /**
     * 最小边夹取：平台 task 最小边 {@link #MIN_TASK_DP}（220dp）换算成当前 dpi 的像素，
     * 等比放大整块屏（**本机与远端同一个函数**，理由同 {@link #clampToBudget}）。
     */
    public static int[] clampMinSide(int w, int h, int dpi) {
        int nw = Math.max(1, w), nh = Math.max(1, h);
        int minSide = Math.max(1, (int) Math.ceil(MIN_TASK_DP * Math.max(1, dpi) / 160f));
        minSide = Math.min(MAX_SIDE, minSide);
        long mn = Math.min(nw, nh);
        if (mn >= minSide) return new int[]{nw, nh};
        double f = minSide / (double) mn;
        return new int[]{Math.max(1, (int) Math.round(nw * f)),
                Math.max(1, (int) Math.round(nh * f))};
    }

    /**
     * 宽高对齐到偶数（H.264 4:2:0 与多数 GPU 的 buffer 要求）。
     *
     * <p>为什么共享：远端必须偶数（编码器要），本机历史允许奇数，于是同一个窗口
     * 出现 1773×1170（本机）vs 1774×1170（远端）—— 差 1px 的"不一致"。
     * 两边统一向上取偶，数值就完全一致，且对渲染无可见影响。
     */
    public static int evenAlign(int v) {
        int n = Math.max(2, v);
        return (n & 1) == 0 ? n : n + 1;
    }

    /** dpi 循环档位（"密度"这一项单独调）。 */
    static final int[] DPI_STEPS = {120, 160, 213, 240, 320, 420, 480, 560};
}