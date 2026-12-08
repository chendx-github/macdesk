package com.macwin.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import com.macwin.app.device.DeviceMenuRow;
import com.macwin.app.device.DeviceRegistry;
import com.macwin.app.device.RemoteApp;
import com.macwin.app.device.RemoteTarget;
import com.macwin.app.device.RemoteWindow;
import com.macwin.app.device.UsbDevices;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 自绘桌面（Windows 风格）：壁纸 + 底部极小任务栏 + 开始磁贴 + 窗口层。
 * 每个 App 窗口都跑在**自己的一块虚拟屏**上，画面镜像绘制进 canvas。
 */
public class DesktopView extends View {

    /** 字段：USB 热插拔/授权广播的接收者（跟 View 生命周期成对注册/注销，见 registerUsbReceiver）。 */
    private BroadcastReceiver usbReceiver;
    /** USB 分区行内容的签名：只在变化时打日志（见 addUsbRows）。 */
    private String usbRowsLogSig = "";

    private static final int MODE_IDLE = 0;
    private static final int MODE_DRAG = 1;
    private static final int MODE_RESIZE = 2;
    private static final int MODE_PRESS_LIGHT = 3;
    private static final int MODE_GUEST_TOUCH = 4;
    private static final int MODE_MENU_SCROLL = 5;
    private static final int MODE_DESK_ICON = 7;     // 桌面图标按下（长按候选）
    private static final int MODE_DESK_DRAG = 8;     // 桌面图标拖拽中
    private static final int MODE_MENU_DRAG = 9;     // 从开始菜单拖出磁贴
    private static final int MODE_SUPPRESSED = 10;   // 已被监视器代触发，吞掉系统迟到的那一次
    private static final int MODE_TITLE_PENDING = 12;
    /** 正在拖设置面板里的滑条（1px 精度，跟手）。 */
    private static final int MODE_PANEL_SLIDER = 13; // guest 窗口顶部带按下：等 MOVE 超阈值才判拖拽
    /**
     * 角把手按下：**先当点击**。等 MOVE 超过阈值才真的变成 resize。
     *
     * <p>为什么必须延迟判定：很多 App 的“全屏”键就在画面右下角，四角热区如果按下去就直接进
     * resize，那一次点击就被吃掉了（实测点 (1468,984) 只出 `resize 开始`，不出 `guest touch DOWN`）。
     * 小米小窗也是这个行为：点角 = 点内容，拖角 = 改大小。
     */
    private static final int MODE_RESIZE_PENDING = 16;   // ★ 必须与 MODE_PANEL_SLIDER(13) 不同值！
    /** 任务栏按钮按下：先当点击，长按=弹菜单，横拖=重排顺序。 */
    private static final int MODE_BAR_PENDING = 14;
    private static final int MODE_BAR_DRAG = 15;

    /** 合成点击的按下时长：太短会被部分 App 当噪声丢掉（与 {@code SurfaceMirror.TAP_HOLD_MS} 一致）。 */
    private static final long TAP_HOLD_MS = 20L;
    /**
     * **最小按下时长**：guest 侧从 DOWN 到 UP 至少要按住这么久。
     *
     * <p>为什么需要它：真鼠标的"抬起"在这台机器上只以 {@code ACTION_BUTTON_RELEASE} 出现，
     * 而且紧跟在 {@code ACTION_DOWN}/{@code BUTTON_PRESS} 之后 —— 我们立刻转发 UP 的话，
     * guest 收到的按下时长只有几毫秒，很多 App（按钮/列表项）会把它当噪声丢掉：
     * 表现就是"有按压反馈但不触发"，而手指长按（100ms+）就能触发。
     * 所以把 UP 推迟到至少 {@value #MIN_HOLD_MS}ms，等价于一次正常的轻点。
     */
    private static final long MIN_HOLD_MS = 60L;

    /**
     * 把一个 guest 窗口的**密度**循环到下一档（三个指标里的 dpi 这一项），并持久化。
     *
     * <p>只改密度、不改分辨率：App 的逻辑空间（dp）跟着变 → 控件整体变大/变小，
     * 分辨率（像素）不动。
     *
     * <p>两类窗口同一套：能不能改只看 {@link GuestBackend.Caps#dpi} 的代价。REOPEN 档下
     * （远端 RESIZE 不可用 = 会重启对端 App）**不在徽标上做** —— 标题栏上的一次误触不该重启别人的 App，
     * 所以只提示去面板里点。LIVE 档（本机 / 远端 RESIZE 可用）立刻生效。
     */
    private void cycleGuestDensity(MacWindow w, GuestBackend g) {
        if (g == null || w == null) return;
        int cur = g.dpi();
        int next = ScreenProfile.DPI_STEPS[0];
        for (int d : ScreenProfile.DPI_STEPS) {
            if (d > cur + 1) {
                next = d;
                break;
            }
        }
        GuestBackend.Caps caps = g.caps();
        if (caps.dpi != GuestBackend.Cost.LIVE) {
            android.util.Log.i("MacDesk", "density 跳过 徽标 kind=" + g.kindName()
                    + " win=" + w.title + " dpi=" + cur + " cost="
                    + GuestBackend.Caps.cost(caps.dpi) + "（会重启该 App：只允许从面板里点）");
            showHint("改密度会重启该 App：请用 ⌄ 面板的「密度」一行");
            return;
        }
        applyGuestDpi(w, g, next, "徽标");
        w.badge = g.describe();
    }

    /** 把一个 guest 窗口的整份档案落地（面板/adb 用），并持久化。 */
    void applyProfile(MacWindow w, VirtualAppDisplay g, ScreenProfile p) {
        if (g == null || p == null) return;
        ScreenProfile c = p.clamped();
        if (!c.same(p)) {
            android.util.Log.w("MacDesk", "profile 越界已夹取 " + p + " -> " + c
                    + "（min=" + c.minSidePx() + "px max=" + ScreenProfile.MAX_SIDE + "）");
        }
        g.setProfile(c);
        saveAppProf(appIdOf(w), c);
        w.badge = g.describe();
        android.util.Log.i("MacDesk", "profile 落地 win=" + w.title + " " + c.describe());
    }

    // ------------------------------------------------- 分辨率：文本／键盘输入

    /**
     * 文本输入通道（由 MainActivity 注入成系统输入框）。
     *
     * <p>**为什么不自己画输入框**：数字 + 字母 x/@ 的键入要跟软键盘、输入法、物理键盘三套
     * 输入源都兼容，自己画一套又要处理焦点/候选词（本项目的旧教训），标准 EditText 一次到位。
     * 顺带好处：对话框是独立窗口，不受 `DesktopRootLayout` detach/attach 丢焦点影响。
     */
    interface Prompt {
        void show(String title, String hint, String initial,
                  java.util.function.Consumer<String> onOk);
    }

    private Prompt prompt;

    void setPrompt(Prompt p) {
        this.prompt = p;
    }

    /**
     * 点「键盘输入」：弹系统输入框（预填当前规格），确认后落地。
     *
     * <p>接 {@link GuestBackend} 而不是 {@code VirtualAppDisplay}：两类窗口的面板是同一行
     * （「键盘输入」对远端同样有意义 —— 预设盖不到的组合不该只能靠两个步进点）。
     */
    private void promptProfileInput(final MacWindow w, final GuestBackend g) {
        if (g == null) return;
        int[] nom = g.nominalVdSpec();
        final ScreenProfile cur = new ScreenProfile(nom[0], nom[1], g.dpi());
        if (prompt == null) {
            showHint("没有输入通道；用实体键盘在「分辨率」标签直接打也一样");
            return;
        }
        prompt.show("自定义分辨率", "宽×高，或 宽×高@dpi（例 1920x1080@320）",
                cur.w + "x" + cur.h + "@" + cur.dpi,
                new java.util.function.Consumer<String>() {
                    @Override
                    public void accept(String s) {
                        applyProfileText(w, g, s, "对话框");
                    }
                });
    }

    /**
     * 把一段用户输入（{@code 1920x1080} / {@code 1920x1080@320}）落成档案。
     *
     * <p>省 dpi 时沿用**当前** dpi：改分辨率不该顺手把用户调好的字体观感一起改掉。
     * 落地后进「自定义」态，让宽/高/密度三个步进跟新值一致，后续微调接着点就行。
     */
    private void applyProfileText(final MacWindow w, final GuestBackend g,
                                 String text, String source) {
        if (g == null) return;
        ScreenProfile p = ScreenProfile.parseLoose(text, g.dpi());
        if (p == null) {
            android.util.Log.w("MacDesk", "分辨率输入解析失败 source=" + source + " text=" + text);
            showHint("看不懂「" + text + "」，例：1920x1080@320");
            invalidate();
            return;
        }
        appCustom = true;
        customDraft = p;
        applyGuestSpec(w, g, p, "文本:" + source);
        // 日志/提示都用**夹取后**的值：用户填了越界的数（比如宽高拼在一起变成 2560x1440720），
        // 真正落地的是夹取结果，提示里必须说实际值，不能拿他填的原值假装成功。
        int[] nom = g.nominalVdSpec();
        ScreenProfile got = new ScreenProfile(nom[0], nom[1], g.dpi());
        android.util.Log.i("MacDesk", "profile 文本输入 source=" + source + " win=" + w.title
                + " kind=" + g.kindName() + " 输入=" + text + " -> " + got.describe()
                + (got.same(p) ? "" : "（已夹取/异步生效，原值 " + p + "）"));
        showHint("分辨率 " + got.w + "×" + got.h + " @" + got.dpi + "dpi = "
                + got.dpW() + "×" + got.dpH() + "dp");
        invalidate();
    }

    /** tab 顺序在 {@link #appRows()} 里固定：显示=0 分辨率=1 输入=2 操作=3。 */
    private static final int TAB_RES = 1;

    /**
     * 面板打开时的键盘分派（Activity 与 View 两条入口共用这个函数，与 {@link #handleZoomKey} 同理）。
     *
     * <p>规则：停在「分辨率」标签 → 键打进分辨率缓冲（带回车确认）；其它标签 → 沿用旧的
     * 「数字 = 渲染缩放」。两者不能同时吃，否则"输 1920 变成缩放 192%"这种误操作。
     */
    boolean handlePanelKey(KeyEvent e) {
        if (appPanel == null || !appPanel.open) return false;
        if (appPanel.expanded == TAB_RES && handleResTypingKey(e)) return true;
        return handleZoomKey(e);
    }

    /** 分辨率输入缓冲（例如 {@code 1920x1080@320}）。 */
    private final StringBuilder resTyping = new StringBuilder();

    private boolean handleResTypingKey(KeyEvent e) {
        // 某些输入源（adb `input text`、输入法提交）一次送一整串字符
        if (e.getAction() == KeyEvent.ACTION_MULTIPLE && e.getCharacters() != null) {
            StringBuilder sb = new StringBuilder();
            String chars = e.getCharacters();
            for (int i = 0; i < chars.length() && sb.length() < 16; i++) {
                char ch = chars.charAt(i);
                if ((ch >= '0' && ch <= '9') || ch == 'x' || ch == 'X' || ch == '*' || ch == '@') {
                    sb.append(ch);
                }
            }
            if (sb.length() == 0) return false;
            resTyping.setLength(0);
            resTyping.append(sb);
            commitResTyping();
            return true;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (resTyping.length() == 0) return false;
            commitResTyping();
            return true;
        }
        if (code == KeyEvent.KEYCODE_ESCAPE) {
            if (resTyping.length() == 0) return false;
            android.util.Log.i("MacDesk", "分辨率输入取消 " + resTyping);
            resTyping.setLength(0);
            showHint("已取消分辨率输入");
            return true;
        }
        if (code == KeyEvent.KEYCODE_DEL) {
            if (resTyping.length() == 0) return false;
            resTyping.setLength(resTyping.length() - 1);
            showHint("分辨率输入 " + resTyping + "（回车确认）");
            return true;
        }
        int c = e.getUnicodeChar();
        char ch = (char) c;
        if (ch >= '0' && ch <= '9') {
            if (resTyping.length() >= 16) resTyping.setLength(0);
            resTyping.append(ch);
        } else if (ch == 'x' || ch == 'X' || ch == '*') {
            resTyping.append('x');
        } else if (ch == '@') {
            resTyping.append('@');
        } else {
            return false;                 // 其它键放行（字母/快捷键照旧进 guest）
        }
        showHint("分辨率输入 " + resTyping + "（回车确认）");
        return true;
    }

    private void commitResTyping() {
        if (resTyping.length() == 0) return;
        String s = resTyping.toString();
        resTyping.setLength(0);
        MacWindow w = panelWindow();
        VirtualAppDisplay g = (w == null) ? null : guestOf(w);
        if (g == null) return;
        applyProfileText(w, g, s, "键盘");
    }

    private final Ui ui;
    private final Taskbar taskbar;
    /** 完整应用清单（开始菜单的先祖列表；搜索过滤只影响 {@link #apps}）。 */
    private List<AppCatalog.App> appsAll = new ArrayList<>();
    /** 开始菜单当前显示的应用（= appsAll 按搜索词过滤后的视图）。 */
    private List<AppCatalog.App> apps = new ArrayList<>();
    /** 开始菜单搜索词（拼音/首字母都支持，见 {@link AppSearch}）。 */
    private String menuQuery = "";
    /** 主 Activity 注入：弹出搜索输入框（拿到文字就回调 setMenuQuery）。 */
    private Runnable searchRequest;
    private final List<MacWindow> windows = new ArrayList<>();

    private final float[] insets = new float[4];
    private final RectF windowArea = new RectF();

    private int mode = MODE_IDLE;
    private MacWindow active;
    private float grabDx, grabDy;
    /** 拖角缩放：命中的角 + 对角锚点（小米小窗式：拖哪个角，就对角的点动）。 */
    private int resizeCorner = MacWindow.RESIZE_NONE;
    private final float[] resizeAnchor = new float[2];
    /** >0 → 等比缩放（保持档案比例）；0 → 自由比例。 */
    private float resizeAspect;
    /** 角把手按下的点：用来判“点一下”还是“拖”。 */
    private float resizeDownX, resizeDownY;
    private long downTime;
    private int pressLight = -1;
    /** 当前主手势投给谁（本机/远端同一份：注入方法都在 {@link GuestBackend} 上）。 */
    private GuestBackend touchGuest;
    /** 正在拖的滑条：面板 + 行号（MODE_PANEL_SLIDER 期间有效）。 */
    private SettingsPanel sliderPanel;
    private int sliderRow = -1;
    private float guestDownX, guestDownY;
    /** guest 窗口顶部带按下但还没判定的窗口（MODE_TITLE_PENDING）。 */
    private MacWindow titlePending;
    private float titleDownX, titleDownY;
    /** 顶部带单击转发给 guest 的延迟 UP（按下时长与 SurfaceMirror.tap 一致）。 */
    private Runnable pendingTapUp;
    private float menuDownX, menuDownY, menuScrollLastY;
    private boolean menuScrolled;
    private int pressedTile = -1;
    /** 设备页签里按下的行号（抬手才算"点击"，拖动则算滚动 —— 与磁贴同一套判定）。 */
    private int pressedDeviceRow = -1;
    /**
     * 按下时**手指下面那一行到底是谁**（不是坐标）。
     *
     * <p>为什么必须记对象：拔手时如果再去 `deviceRowAt(x,y)` 按坐标重新定位，而这一瞬间行列表
     * 已经变了（展开/刷新/热插拔都会变），同一个坐标现在指的就是**另一行**（最常见的后果：
     * 想点设备行 → 夹到了一个 App 行 → 开窗并收起菜单，看起来就是"点了设备行菜单直接关掉"）。
     * 按下时抓到的那一行才是用户真正点的那一行。
     */
    private DeviceMenuRow pressedDeviceRowObj;
    /** 按下时右侧动作区是否命中（连接/断开 按钮）；抬手时沿用这个判定，不再重算。 */
    private boolean pressedDeviceRowAction;
    /** 设备页签里按下的 App **格子序号**（抬手才算"点击"；拖动算滚动 —— 与磁贴/设备行同一套判定）。 */
    private int pressedDeviceApp = -1;
    private MacWindow pressedWindowBtn;
    /** 长按任务栏窗口按钮 → 关闭窗口 的定时器。 */
    private Runnable barCloseLongPress;
    /** 任务栏按钮右键/长按弹出的窗口菜单。 */
    private final SettingsPanel winMenu = new SettingsPanel();
    private MacWindow winMenuFor;
    private float barDownX, barDownY;
    private boolean pressedStart, pressedTray;

    /** 右下角面板：**只放与单个 App 无关的设置**（桌面 / 系统 / 信息）。 */
    private final SettingsPanel trayPanel = new SettingsPanel();
    /** 顶部箭头面板：**只放这个 App 自己的设置**（分辨率/密度/适配/全屏/动作）。 */
    private final SettingsPanel appPanel = new SettingsPanel();
    /** appPanel 当前对着哪个窗口。 */
    private MacWindow appPanelFor;
    /**
     * App 面板的“自定义三指标”模式：分辨率/密度改成 [−] 值 [+] 的步进输入。
     * 改动只落在草稿 {@link #customDraft} 上，点「应用」才真正下发 —— 否则连点十下
     * 就连发十次 vd.resize（虽有 500ms 限流，也会让 App 反复重排）。
     */
    private boolean appCustom;
    private ScreenProfile customDraft;
    /**
     * 远端窗口的「改规格」草稿（面板里选了分辨率/密度、还没点「应用」）。
     *
     * <p>为什么必须有这一步：远端改屏规格 = 受控 reopen（STOP → 新规格 OPEN → 重新 am start），
     * **会重启对端 App**。本机改档案只是 vd.resize，远端不能"选一下就重启"，所以选只写这份草稿，
     * 点「应用规格（会重启该 App）」才真下发。草稿只属于那一次操作，开面板时清空。
     */
    private ScreenProfile remoteSpecDraft;
    /** 下一帧要补一条 {@code remote: geom why=fit-toggle} 的窗口（切换到帧末才拿得到新槽位）。 */
    private MacWindow geomLogOnFrame;
    private boolean barPinned;
    private long barRevealUntil;
    /**
     * 全屏时呼出底部任务栏：**在底边热区停留满 2 秒 → 就绪 → 再点一下打开**。
     *
     * <p>2026-11-24 用户重申的要求 + 实测反馈：
     * <ul>
     *   <li>检测区原来是**1 物理像素**（`y >= H-1`），真机上根本点不到 → "完全无法打开任务栏"；
     *       现在放宽到 {@link #barHotPx()}（3dp 且不小于 8px），并在日志里打出实际高度；</li>
     *   <li>语义不是"按住 2 秒立刻弹"，而是<b>停留 2 秒让它就绪、再点一下才打开</b>；</li>
     *   <li>鼠标能悬停 → 悬停满 2s 进入就绪，之后点一下底边即呼出；</li>
     *   <li>手指没有 hover → 按住满 2s 直接呼出（否则触摸设备无路可走）。</li>
     * </ul>
     */
    private long barDwellFrom;              // 进入热区开始计时的时刻（0 = 不在热区）
    private boolean barDwellPressed;        // 这段停留是"按住"还是"悬停"
    private boolean barArmed;               // 停留满 2s：等一次点击来真正呼出
    private static final long BAR_HOLD_REVEAL_MS = 2000L;
    private static final long BAR_REVEAL_MS = 5000L;

    /** 底边热区高度（dp，可调试调整）。用户："1 像素太小，可以加大一点点"。 */
    private float barHotDp = 3f;

    /** 底边热区高度（物理像素）：至少 8px，避免又变成"点不到"。 */
    private float barHotPx() {
        return Math.max(8f, ui.dp(barHotDp));
    }

    /** 调试：改底边热区高度（--ef bar_hot_dp 4）。 */
    void setBarHotDp(float dp) {
        barHotDp = Math.max(1f, Math.min(24f, dp));
        barDwellCancel();
        android.util.Log.i("MacDesk", "底边热区 = " + (int) barHotPx() + "px（"
                + barHotDp + "dp）");
        invalidate();
    }

    private boolean inBarHotZone(float y) {
        return getHeight() > 0 && y >= getHeight() - barHotPx();
    }

    /** 维护"底边停留"计时：进热区开始、离开/抬手取消；满 2s → 就绪（或手指直接呼出）。 */
    private void barDwellTick(boolean inside, boolean pressed) {
        if (!inside || taskbarVisible()) {
            barDwellCancel();
            return;
        }
        if (barDwellFrom != 0L) {
            // 按住的过程中如果变成悬停（手指抬起但鼠标还在），以"按住"为准不改状态
            if (pressed) barDwellPressed = true;
            return;
        }
        barDwellFrom = SystemClock.uptimeMillis();
        barDwellPressed = pressed;
        removeCallbacks(barDwellArm);
        postDelayed(barDwellArm, BAR_HOLD_REVEAL_MS);
        android.util.Log.i("MacDesk", "底边热区停留开始（" + (pressed ? "按住" : "悬停")
                + "，热区=" + (int) barHotPx() + "px）满 " + BAR_HOLD_REVEAL_MS + "ms 就绪");
    }

    private void barDwellCancel() {
        if (barDwellFrom != 0L) {
            long held = SystemClock.uptimeMillis() - barDwellFrom;
            if (held > 300L) {
                android.util.Log.i("MacDesk", "底边停留取消（" + held + "ms 未满 "
                        + BAR_HOLD_REVEAL_MS + "ms）");
            }
        }
        barDwellFrom = 0L;
        removeCallbacks(barDwellArm);
    }

    private final Runnable barDwellArm = new Runnable() {
        @Override
        public void run() {
            if (barDwellFrom == 0L) return;
            if (barDwellPressed) {
                // 手指：没有 hover，按住满 2s 就直接呼出（唯一的触摸路径）
                revealBar("按住满 " + BAR_HOLD_REVEAL_MS + "ms");
                return;
            }
            barArmed = true;
            showHint("任务栏已就绪：点一下底边打开");
            android.util.Log.i("MacDesk", "底边停留满 " + BAR_HOLD_REVEAL_MS
                    + "ms → 任务栏就绪（等一次点击）");
        }
    };

    /** 呼出任务栏并保持一段时间。 */
    private void revealBar(String why) {
        barRevealUntil = SystemClock.uptimeMillis() + BAR_REVEAL_MS;
        barArmed = false;
        barDwellFrom = 0L;
        removeCallbacks(barDwellArm);
        android.util.Log.i("MacDesk", "任务栏呼出（" + why + "）保持 "
                + (BAR_REVEAL_MS / 1000) + "s");
        invalidate();
    }
    /**
     * 滚轮方向。**默认 false = Windows 一致**（滚轮往前推 = 内容向上/往回滚）。
     *
     * <p>★ 2026-11-24 修正：**Windows 档 = 原样透传**，自然滚动档才取反。
     * 旧实现把两者弄反了（Windows 档取反、自然档原样），表现就是"选了 Windows 还是反的"。
     *
     * <p>依据：Android 的 {@code AXIS_VSCROLL} **正值 = 滚轮往外推（向上）**，
     * AOSP 的 {@code View.onGenericMotionEvent()} 自己会取一次负号再 {@code scrollBy}；
     * 参考实现 scrcpy 也是原样透传（{@code app/src/input_manager.c}：
     * {@code .vscroll = event->y}，SDL 的 wheel.y 正值同样是"远离用户"），
     * 服务端直接把它写进 {@code AXIS_VSCROLL}。所以**不加工**才与手机上的原生 App、
     * 以及 Windows 的手感一致。
     *
     * <p>旧注释声称"实测本机真鼠标符号相反"——那条结论是错的：当时比较的对象是
     * 已经被自己取反过的开始菜单滚动，不是系统原生 App。
     */
    private boolean wheelNatural;

    /**
     * 鼠标语义的**默认值**（实际值 per-App，落盘在 app_cfg 第 10 列）。
     * scrcpy = 左键按下/拖动当一根手指（scrcpy 的 sdk 语义）；mouse = 全真鼠标；touch = 无条件触摸。
     */
    private static final String[] MOUSE_SCHEME_VALUES = {"scrcpy", "mouse", "touch"};
    private static final String[] MOUSE_SCHEME_NAMES = {
            "scrcpy（左键=手指）", "真鼠标（全鼠标语义）", "触摸（无条件）"};
    /**
     * App 请求横屏（= 典型"进入全屏播放/游戏"）时，窗口自动最大化，从而让任务栏自动隐藏。
     * 默认开：用户要的就是"App 全屏时状态栏/任务栏让位"。
     */
    // 默认关：用户要求"App 请求横屏 -> 窗口按比例变成横屏窗口"（而不是直接全屏留黑边）。
    // 想"横屏即全屏"的可以在托盘里打开。
    private boolean autoFullscreenOnLand = false;

    /**
     * 远端画面的编码码率（kbps）：0 = 按分辨率自动（设备侧公式），非 0 = 用户在面板里指定的值。
     *
     * <p>为什么做成全局一档而不是逐 App 一列：设备侧一块屏一只编码器，但用户调的是"这台 TV 上看
     * 远端够不够清晰"这件事，逐 App 存会让同一个 App 在两台设备上表现不一致、也没法在面板里一次
     * 看清当前值。落盘在 app prefs（{@code enc_bitrate_kbps}），重开窗口后由
     * {@link #applyEncoderTuning} 重新下发。
     */
    private int encBitrateKbps = 0;
    /** 设备侧视频出口缓冲帧数：0 = 默认（2 帧），非 0 = 用户指定（1..8）。见 {@link #encBitrateKbps}。 */
    private int encBufferFrames = 0;
    /**
     * 软键盘（IME）盖住的高度。开始菜单搜索时会弹键盘，键盘会整屏盖住菜单 ——
     * 把任务栏/菜单整体抬到键盘上沿之上，用户才能边打字边看到结果。
     */
    private int imeBottom;
    /** 自绘搜索键盘是否打开（不用系统输入法：OEM 的全屏 IME 会把整个菜单顶掉）。 */
    private boolean searchOpen;
    /** 搜索打开时直接吃实体键盘（不再有自绘键盘/软键盘）。 */
    /** 宿主 MainActivity 的 taskId（由 Activity 注入）：用来把输入焦点切回主屏。 */
    private int hostTaskId = -1;
    /** 抢焦点节流时间戳。 */
    private long lastFocusStealAt;
    /** 失焦看护：上一次巡检时窗口是不是也没焦点（用于退避）。 */
    private boolean focusGuardBlind;

    void setHostTask(int taskId) {
        hostTaskId = taskId;
    }

    /**
     * 失焦看护（空闲巡检）：本机（MIUI）会把宿主窗口的输入焦点**自己置成 false**，
     * 而此时 WMS 那边 `mCurrentFocus` 还是我们的 MainActivity —— 状态是错的，但
     * ViewRootImpl 已经 believe 没焦点，于是**按键在进 dispatchKeyEvent 之前就被丢掉**：
     * <pre>
     *   W VRI[MainActivity]: Dropping event (no window focus):KeyEvent {
     *       action=ACTION_DOWN, keyCode=KEYCODE_Q,
     *       metaState=META_CTRL_ON|META_ALT_ON ... }
     * </pre>
     * 实测（小米 2410DPN6CC / A17）：失焦期间 Ctrl+Alt+Q 截图、实体键盘输入全部失效，
     * 手点一下桌面（触摸路径里的 {@link #bringHostFocusBack}）才恢复。
     *
     * <p>所以补一条空闲巡检：没手指按着、又不是搜索打字中，就自己把焦点抢回来。
     * 之所以可以用 `am task focus` 反复抢：它只改焦点顺序、不走转场，不会打断 guest 操作；
     * 抢不回来（连着两轮还是没焦点）就退避到 4s，避免每秒白烧一次 WMS 焦点计算。
     */
    private static final long FOCUS_GUARD_MS = 2000L;
    private static final long FOCUS_GUARD_BACKOFF_MS = 6000L;

    /**
     * 开关：失焦看护**默认关**，用 `debug.macdesk.focus_guard=1` 打开（建屏时读一次，热路径不读属性）。
     *
     * <p>为什么默认关：`am task focus` 本身会让窗口焦点抖一下（实测手动执行后
     * `窗口焦点=false→true`），而在焦点已经混乱的机器上（大量残留虚拟屏、别的桌面会话也在建屏），
     * 反复抢焦点会把 `ANR ... Reason:Input dispatching timed out
     * (Application does not have a focused window)` 放大成真 ANR —— 小米 A17 实测
     * 2026-11-25 打这台机时连吃了 4 次 ANR。所以这条看护只能作为**排查手段**手动开。
     */
    private final boolean focusGuardEnabled = propOn("debug.macdesk.focus_guard", false);

    /**
     * 回滚开关（spec §6）：{@code debug.macdesk.remote_parity_ui}（默认 1）。
     *
     * <p>0 = 面板回到旧的"选规格只写草稿、再点『应用规格』才下发"两步写法。
     * 默认开才是本次的目标：分辨率/密度/渲染缩放**选中立即生效**，只有代价（会不会重启对端 App）
     * 写在行尾 —— 用户要的是"能改但慢"，而不是"要按两次"。
     */
    private static final boolean PARITY_UI = propOn("debug.macdesk.remote_parity_ui", true);

    /** 读 {@code debug.macdesk.*} 布尔开关（隐藏 API，只能反射；读不到就用 def）。 */
    private static boolean propOn(String key, boolean def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            get.setAccessible(true);
            Object r = get.invoke(null, key, def ? "1" : "0");
            return !"0".equals(String.valueOf(r));
        } catch (Throwable t) {
            return def;
        }
    }

    private final Runnable focusGuardTick = new Runnable() {
        @Override
        public void run() {
            if (!isAttachedToWindow() || !focusGuardEnabled) return;   // 卸载/关开关后不再自续
            boolean focused = hasWindowFocus();
            long delay = FOCUS_GUARD_MS;
            if (focused) {
                focusGuardBlind = false;
            } else {
                delay = focusGuardBlind ? FOCUS_GUARD_BACKOFF_MS : FOCUS_GUARD_MS;
                boolean first = !focusGuardBlind;
                focusGuardBlind = true;
                // 手势进行中绝不抢（会 CANCEL 掉正在按的手指，见 bringHostFocusBack 注释）；
                // 没有 shell 时不抢（回退路径是 `am start`，每秒一次会变成转场风暴）；
                // 窗口不可见（切到后台 / 别的 App 在上面）也绝不抢 —— 那会把用户的当前 App 抢掉。
                if (!gestureInFlight() && getWindowVisibility() == View.VISIBLE
                        && (ShizukuBridge.isReady() || Privilege.hasRoot())) {
                    if (first) {
                        android.util.Log.i("MacDesk", "焦点看护: 宿主失焦 → 抢回（失焦时按键会被 VRI 丢弃）");
                    }
                    bringHostFocusBack();
                }
            }
            postDelayed(this, delay);
        }
    };

    // ------------------------------------------------------------ 输入
    private long lastEscAt;
    private boolean guestKeyGrab = true;      // Esc×2 可临时关掉，把输入抢回桌面
    private String hintText;
    private long hintUntil;
    private Runnable textInputCallback;
    /** MainActivity 注入：触发一次截图（托盘菜单入口；键盘焦点不可用时的兜底）。 */
    private Runnable screenshotCallback;
    /** MainActivity 注入：「键盘」内置项 → 开关虚拟键盘面板（vk 在 Activity 里建，DesktopView 拿不到）。 */
    private Runnable vkToggleCallback;
    private boolean upDone;
    /** 输入探针：am broadcast -a com.macwin.app.DEBUG --ez probe true 打开 */
    private boolean inputProbe;
    /** 原生鼠标模式：完全不拦截鼠标事件（对照排查用），系统自带指针接管 */
    // ---- 独占鼠标（真鼠标/uhid 相对模式）----
    // 语义（用户定稿）：一旦进入独占，指针被 View 的 pointer capture **锁在本应用内**，
    // 不能再跑到别的窗口/桌面上；只有按下"退出键"（默认 Esc，可配）才释放。
    private boolean exclusiveEnabled = true;      // 独占功能总开关（调试可关）
    private boolean exclusiveMouse = false;       // 当前是否已锁定
    private MacWindow exclusiveWin;
    private int exclusiveExitKey = KeyEvent.KEYCODE_ESCAPE;

    void setExclusiveEnabled(boolean on) {
        exclusiveEnabled = on;
        if (!on && exclusiveMouse) exitExclusive("disabled");
        android.util.Log.i("MacDesk", "独占鼠标 enabled=" + (on ? 1 : 0));
    }

    void setExclusiveExitKey(int code) {
        exclusiveExitKey = code;
        android.util.Log.i("MacDesk", "独占鼠标 退出键 keycode=" + code);
    }

    boolean exclusiveActive() { return exclusiveMouse; }

    /** 调试/面板入口：true = 把焦点窗口锁进独占；false = 立即释放。 */
    void setExclusiveMouse(boolean on) {
        if (!on) { exitExclusive("debug"); return; }
        MacWindow w = focusedWindow();
        if (w == null) {
            android.util.Log.w("MacDesk", "独占鼠标：没有焦点窗口");
            return;
        }
        enterExclusive(w, "debug");
    }

    private void enterExclusive(MacWindow w, String why) {
        if (exclusiveMouse) return;
        if (!exclusiveEnabled || w == null) return;
        exclusiveMouse = true;
        exclusiveWin = w;
        try {
            requestPointerCapture();          // API26+：光标被锁在本 View，不再离开应用
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "独占鼠标 requestPointerCapture 失败", t);
        }
        showHint("独占鼠标：已锁定到 " + w.title + "；按退出键(Esc)解除");
        android.util.Log.i("MacDesk", "独占鼠标 进入 win=" + w.title
                + " key=" + exclusiveExitKey + " why=" + why);
        invalidate();
    }

    private void exitExclusive(String why) {
        if (!exclusiveMouse) return;
        exclusiveMouse = false;
        exclusiveWin = null;
        uhidButtons = 0;
        try {
            releasePointerCapture();
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "独占鼠标 releasePointerCapture 失败", t);
        }
        showHint("独占鼠标已解除");
        android.util.Log.i("MacDesk", "独占鼠标 退出 why=" + why);
        invalidate();
    }

    /** 系统收回捕获（切窗口/失焦等）时同步状态，避免"标记还在但已经没锁住"。 */
    @Override
    public void onPointerCaptureChange(boolean hasCapture) {
        super.onPointerCaptureChange(hasCapture);
        android.util.Log.i("MacDesk", "独占鼠标 capture=" + (hasCapture ? 1 : 0)
                + " state=" + (exclusiveMouse ? 1 : 0));
        if (!hasCapture && exclusiveMouse) {
            exclusiveMouse = false;
            exclusiveWin = null;
            uhidButtons = 0;
        }
    }

    /** 捕获到的指针事件：SOURCE_MOUSE_RELATIVE，getX/getY 已经是**相对增量**。 */
    @Override
    public boolean onCapturedPointerEvent(MotionEvent e) {
        if (!exclusiveMouse || exclusiveWin == null) return super.onCapturedPointerEvent(e);
        VirtualAppDisplay g = guestOf(exclusiveWin);
        if (g == null) {
            exitExclusive("no-backend");
            return true;
        }
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_MOVE) {
            g.mouseUhid(uhidButtons, e.getX(), e.getY(), 0f, 0f);
        } else if (act == MotionEvent.ACTION_BUTTON_PRESS || act == MotionEvent.ACTION_DOWN) {
            // 按下进入独占时 beginGuestTouch 已经发过一次左键，别重复发（App 会看到两次 DOWN）
            if ((uhidButtons & MouseBind.BTN_PRIMARY) == 0) {
                uhidButton(g, exclusiveWin, MouseBind.BTN_PRIMARY, true, "capture-press");
            }
        } else if (act == MotionEvent.ACTION_BUTTON_RELEASE || act == MotionEvent.ACTION_UP) {
            if ((uhidButtons & MouseBind.BTN_PRIMARY) != 0) {
                uhidButton(g, exclusiveWin, MouseBind.BTN_PRIMARY, false, "capture-release");
            }
        } else if (act == MotionEvent.ACTION_SCROLL) {
            g.mouseUhid(uhidButtons, 0f, 0f,
                    e.getAxisValue(MotionEvent.AXIS_VSCROLL),
                    e.getAxisValue(MotionEvent.AXIS_HSCROLL));
        }
        return true;
    }

    private volatile boolean rawMouse;

    private void probe(String ch, MotionEvent e) {
        if (!inputProbe) return;
        long now = SystemClock.uptimeMillis();
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE
                || e.getAction() == MotionEvent.ACTION_HOVER_MOVE) {
            if (now - lastProbeAt < 400L) return;
        }
        lastProbeAt = now;
        android.util.Log.i("MacDesk", "[probe] " + ch
                + " src=0x" + Integer.toHexString(e.getSource())
                + " act=" + e.getAction()
                + " btn=" + e.getButtonState()
                + " tool=" + (e.getPointerCount() > 0 ? e.getToolType(0) : -1)
                + " at " + (int) e.getX() + "," + (int) e.getY()
                + " rel=" + (int) e.getAxisValue(MotionEvent.AXIS_RELATIVE_X) + ","
                + (int) e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y));
    }

    void setRawMouse(boolean on) {
        rawMouse = on;
        inputProbe = on || inputProbe;
        android.util.Log.i("MacDesk", "原生鼠标模式=" + on
                + (on ? "（我们不拦截，系统指针接管）" : "（自绘桌面接管）"));
    }

    /**
     * 输入诊断：am broadcast -a com.macwin.app.DEBUG --ez input_diag true
     *
     * 把最近一次 DOWN 的完整信息（通道/来源/设备/工具/遮挡标志）直接画在屏幕上，
     * 并统计落在"底部防误触带"里的 DOWN 次数——这样"底部点不动"到底是
     * 系统没派发给我们、还是我们收到了但没处理，一眼可判。
     */
    private boolean inputDiag;
    private String diagL1 = "等待触摸…", diagL2 = "";
    private long diagBottomBand, diagAll;
    private long diagLastAt;

    // ------------------------------------------------ 自家处理点击（补厂商吞掉的底部点击）

    /**
     * 屏幕底部这条带是系统手势导航的强制区（本机实测 ~44px）。手指落在里面的
     * **短按**会被系统当成手势起点：要么迟迟不发给窗口，要么整段吞掉。
     * 输入监视器（spy）拿的是分发早期的旁路拷贝，系统抢不走，所以：
     *   监视器看到 DOWN 落在任务栏上 → 等 380ms → 若窗口那边一直没收到同一次按下
     *   → 我们**自己**判定这次点击并执行（开始按钮/窗口按钮/托盘）。
     *   同时把随后 1.2s 内落在任务栏上的重复事件吞掉，避免"点两次才开"。
     */
    private static final int RESCUE_WAIT_MS = 380;
    private long spyDownAt, winDownAt, suppressUntil;
    private int spyDownX, spyDownY, winDownX, winDownY, suppressX;
    private long spyEvents, spyRescued;

    private final Runnable spyCheck = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (winDownAt == spyDownAt) return;                 // 已经收到过了
            if (now - spyDownAt < RESCUE_WAIT_MS - 40L) return;  // 这一次不算
            // 窗口是否收到了**同一次**按下：按"时间差 + 同一点"判，不看谁先谁后。
            // 监视器拿的是旁路拷贝，它的到达时间（spyDownAt）既可能早于也可能过于窗口自己的
            // DOWN（winDownAt）—— 原来写成 `winDownAt >= spyDownAt`，只要监视器后到就不会命中，
            // 于是同一次点击被**代触发一遍**，在设备页签里表现为“点一下设备行 → 展开后又被
            // 第二个事件当成另一行 → 菜单直接关掉”。
            if (winDownAt != 0 && Math.abs(winDownAt - spyDownAt) < RESCUE_WAIT_MS
                    && Math.abs(winDownX - spyDownX) < ui.dp(40f)) {
                return;                                          // 窗口确实收到了同一次
            }
            if (rescueBarTap(spyDownX, spyDownY)) {
                suppressUntil = now + 1200L;
                suppressX = spyDownX;
                spyRescued++;
                android.util.Log.i("MacDesk", "[rescue] 监视器代触发 x=" + spyDownX
                        + " y=" + spyDownY + "（窗口 " + (now - spyDownAt) + "ms 内没收到）");
                if (inputDiag) {
                    showHint("防误触带内：已由输入监视器代触发");
                }
            }
        }
    };

    /** 按监视器给的坐标，自己执行任务栏上的点击语义。 */
    private boolean rescueBarTap(int x, int y) {
        if (!taskbarVisible()) return false;
        int hit = taskbar.hit(x, y, apps);
        switch (hit) {
            case Taskbar.HIT_START:
                taskbar.menuOpen = !taskbar.menuOpen;
                if (taskbar.menuOpen) {
                    setMenuQuery("");
                    bringHostFocusBack();     // 焦点可能还在 guest 的虚拟屏上
                } else {
                    closeSearch();
                }
                if (taskbar.menuOpen) taskbar.menuScroll = 0;
                trayPanel.open = false;
                break;
            case Taskbar.HIT_TRAY:
                trayPanel.open = !trayPanel.open;
                taskbar.menuOpen = false;
                break;
            case Taskbar.HIT_WINDOW:
                if (taskbar.hitWindow != null) focus(taskbar.hitWindow);
                break;
            case Taskbar.HIT_MENU_TILE:
                if (taskbar.hitIndex >= 0 && taskbar.hitIndex < apps.size()) {
                    launchApp(apps.get(taskbar.hitIndex));
                }
                break;
            case Taskbar.HIT_MENU_TAB:
                onMenuTabTap();
                break;
            case Taskbar.HIT_MENU_DEVICE_ROW:
                onMenuDeviceRowTap();
                break;
            case Taskbar.HIT_MENU_DEVICE_TILE:
                tapDeviceApp(taskbar.hitDeviceApp);
                break;
            case Taskbar.HIT_MENU_BLANK:
                taskbar.menuOpen = false;
                break;
            default:
                return false;
        }
        invalidate();
        return true;
    }

    /** 监视器事件入口（shell 侧旁路拷来的输入）。 */
    private void onSpyEvent(int action, int x, int y, int toolType, int deviceId) {
        shellSpySeenAt = SystemClock.uptimeMillis();
        spyEvents++;
        if (action == MotionEvent.ACTION_DOWN) {
            spyDownAt = SystemClock.uptimeMillis();
            spyDownX = x;
            spyDownY = y;
            removeCallbacks(spyCheck);
            postDelayed(spyCheck, RESCUE_WAIT_MS);
        }
        if (inputDiag) postInvalidate();
    }

    void setInputDiag(boolean on) {
        inputDiag = on;
        saveConfig();
        android.util.Log.i("MacDesk", "输入诊断=" + on);
        invalidate();
    }

    private void diag(MotionEvent e, String ch) {
        if (!inputDiag) return;
        int flags = e.getFlags();
        boolean obs = (flags & 2) != 0;          // FLAG_WINDOW_IS_OBSCURED
        boolean part = (flags & 4) != 0;         // FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        diagAll++;
        if (e.getY() > getHeight() - ui.dp(13f)) diagBottomBand++;
        diagLastAt = SystemClock.uptimeMillis();
        String act;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: act = "DOWN"; break;
            case MotionEvent.ACTION_UP: act = "UP"; break;
            case MotionEvent.ACTION_MOVE: act = "MOVE"; break;
            case MotionEvent.ACTION_HOVER_ENTER: act = "HOVER_IN"; break;
            case MotionEvent.ACTION_HOVER_MOVE: act = "HOVER"; break;
            case MotionEvent.ACTION_HOVER_EXIT: act = "HOVER_OUT"; break;
            case MotionEvent.ACTION_BUTTON_PRESS: act = "BTN_DOWN"; break;
            case MotionEvent.ACTION_BUTTON_RELEASE: act = "BTN_UP"; break;
            case MotionEvent.ACTION_SCROLL: act = "SCROLL"; break;
            case MotionEvent.ACTION_CANCEL: act = "CANCEL"; break;
            default: act = "a" + e.getActionMasked();
        }
        diagL1 = ch + " " + act + " y=" + (int) e.getY() + " x=" + (int) e.getX()
                + "  src=0x" + Integer.toHexString(e.getSource())
                + " dev=" + e.getDeviceId()
                + " tool=" + (e.getPointerCount() > 0 ? e.getToolType(0) : -1);
        boolean press = "DOWN".equals(act) || "BTN_DOWN".equals(act);
        if (press) {
            // 关键：诊断不只画在屏上，也写日志——这样用户真手指点一次，
            // 我用 adb logcat 就能看到"事件到底有没有送到应用"
            android.util.Log.i("MacDesk", "[diag] " + diagL1 + " flags=0x"
                    + Integer.toHexString(flags) + (obs ? " OBSCURED" : "")
                    + (part ? " PARTIAL" : ""));
        }
        diagL2 = "flags=0x" + Integer.toHexString(flags)
                + (obs ? " OBSCURED" : "") + (part ? " PARTIAL" : "")
                + "  总DOWN=" + diagAll + " 底带DOWN=" + diagBottomBand
                + " 监视=" + spyEvents + " 代触发=" + spyRescued
                + " | 底部策略: " + bottomModeText()
                + " 屏=" + getWidth() + "x" + getHeight()
                + " 排除区=" + getSystemGestureExclusionRects();
        postInvalidate();
    }

    void inputProbe(boolean on) {
        inputProbe = on;
        android.util.Log.i("MacDesk", "输入探针=" + on);
    }

    // ---------------------------------------------------------------- 帧率探针（诊断）

    /**
     * 强制每帧自触发重绘，用来量宿主桌面的**真实帧率**。
     *
     * <p>为什么必须有这个开关：桌面是事件/动画驱动的 —— 没人操作时 {@code onDraw} 根本不跑
     * （TV 上实测空闲 5 秒 0 帧）。直接读 {@link #fps} 或 gfxinfo 会得到“0 帧/秒”，
     * 那不代表画不动，只代表没东西要画。只有让画面每帧都变，帧率才有意义，
     * 也才能和独立探针（tools/fpsprobe）的档位横向对比。
     *
     * <p>用法：{@code am broadcast -a com.macwin.app.DEBUG --ez fps_probe true}
     * 日志：{@code MacDesk fps_probe drawn=xx.x/s ...}（每 2s 一行，与探针同口径）。
     */
    private boolean fpsProbe;
    private long fpsProbeFrames;
    private long fpsProbeAt;

    void setFpsProbe(boolean on) {
        fpsProbe = on;
        fpsProbeFrames = 0;
        fpsProbeAt = 0L;
        android.util.Log.i("MacDesk", "fps_probe=" + on + " renderer="
                + (layeredRenderer ? "view_hierarchy" : "legacy_canvas")
                + " windows=" + windows.size() + " 屏=" + getWidth() + "x" + getHeight());
        if (on) invalidate();
    }
    private long lastProbeAt;
    /** 最近一次真正的 ACTION_DOWN 时刻（用于判断 BUTTON_PRESS 是否需要补按下） */
    private long lastRealDownAt;
    /**
     * 侧键（右键/中键/侧键）按下后的一小段窗口里，系统会把这次鼠标点击**再合成一条触摸流**
     * 送进来（因为 hover 必须交给 super，系统才肯把鼠标点击翻译成手指事件）。
     * 那条合成流会变成一次真实点击 → 用户看到"右键返回的同时 App 又被点了一下"。
     * 这里记下截止时间，把这条合成流整条吞掉。
     */
    private long suppressSideClickUntil;
    /** 侧键最近一次被处理的时刻（两条通道去重用，见 handleSidePress）。 */
    private long lastSideHandledAt;
    /** 当前这条触摸流是否正被上面那个闸门吞掉（吞到 UP 为止）。 */
    private boolean suppressSideClickGesture;
    /**
     * 右键/中键/侧键的按下态（mouse-bind 决定）：抬起时按同一结果补发，
     * 避免再算一遍 bind（Shift 可能在按下与抬起之间变化）。
     */
    private GuestBackend bindGuest;
    private MacWindow bindWindow;
    private int bindBits;
    private int bindKey;        // 被绑成导航键时的 keycode（抬起补 UP）；0 = 走鼠标通道
    /** 最近一次触摸坐标（DOWN/MOVE/hover 更新；接收尾与长按都要用） */
    private final float[] lastTouch = new float[2];
    // 桌面图标系统（Windows 风格：左侧网格、可拖拽、快速启动）
    private DeskIcon longPressCandidate;
    private boolean longPressFired;
    /** 图标"拿起"动画进度 0..1（拖拽时放大 + 浮起阴影，手机桌面那种手感）。 */
    float deskLift;
    /** 图标按下的落点（判断"是长按还是手滑"用，不能复用菜单的 menuDownX/Y）。 */
    private float deskDownX, deskDownY;

    /** 桌面图标：长按多久才允许拖动（ms）。 */
    private static final long DESK_LONG_PRESS_MS = 420L;
    /** 未长按时允许的抖动（dp）；超过就取消，图标不会跟着跑。 */
    private static final float DESK_DRAG_CANCEL_DP = 10f;

    private final Runnable deskLongPress = new Runnable() {
        @Override
        public void run() {
            if (longPressCandidate != null && mode == MODE_DESK_ICON) {
                longPressFired = true;
                deskDrag = longPressCandidate;
                float[] at = lastTouch;
                dragOffX = clamp(at[0] - deskDrag.rect.left, 0, deskDrag.rect.width());
                dragOffY = clamp(at[1] - deskDrag.rect.top, 0, deskDrag.rect.height());
                mode = MODE_DESK_DRAG;
                showHint("拖到目标格子松开");
                invalidate();
            }
        }
    };
    private final Runnable menuLongPress = new Runnable() {
        @Override
        public void run() {
            if (pressedTile >= 0 && mode == MODE_MENU_SCROLL && !menuScrolled
                    && pressedTile < apps.size()) {
                AppCatalog.App app = apps.get(pressedTile);
                // ★ 手机桌面语义：长按磁贴 → **立刻收起开始菜单**，图标直接"上台"进入桌面拖拽，
                // 跟着手指走；松手就插到最近的格子（旧行为：菜单不动、只在松手时把图标塞到左上角）。
                taskbar.menuOpen = false;
                taskbar.menuScroll = 0;
                setMenuQuery("");
                menuDragApp = app;
                pressedTile = -1;
                menuScrolled = false;
                DeskIcon lifted = new DeskIcon(app.label, app.pkg, app.activity,
                        app.icon, app.accent,
                        // isStart 只能给「我的电脑」：以前这里把 builtin 填进 isStart，拖出来的
                        // 内置项（截图/键盘）点一下就变成“打开开始菜单”，而且画成齿轮图标。
                        app.builtin ? DeskIcon.ACT_BUILTIN : DeskIcon.ACT_APP, false);
                deskIcons.add(lifted);
                deskDrag = lifted;
                deskLift = 0f;
                mode = MODE_DESK_DRAG;
                android.util.Log.i("MacDesk", "菜单拖拽上台 app=" + app.label
                        + " icons=" + deskIcons.size());
                invalidate();
            }
        }
    };

    // 桌面图标系统（Windows 风格：左侧网格、可拖拽、快速启动）
    static final int CELL_W_DP = 44;    // 图标格宽（DesktopBackgroundView 绘制也用）
    static final int CELL_H_DP = 54;    // 图标格高（图标+标签）
    private final List<DeskIcon> deskIcons = new ArrayList<>();
    private final RectF pcIcon = new RectF();   // 兼容旧引用（不再直接使用）
    private boolean pcSelected;
    private DeskIcon deskDrag;                  // 正在拖拽的桌面图标
    private float dragOffX, dragOffY;
    private AppCatalog.App menuDragApp;         // 从开始菜单拖出来的磁贴
    private android.graphics.Point menuDragCell;
    private float guestVdX, guestVdY;      // 上一次 guest 触摸位置（VD 坐标），抬手必须用同一处
    /** 按下时命中的窗口：抬手必须用它换算坐标（active 窗口中途可能被 raise/切换） */
    private MacWindow touchWindow;
    private long guestDownAt;              // guest 触摸按下时刻
    // guest 触摸 MOVE 节流（≤60Hz，防止高频注入刷爆 shell 服务）
    private long moveThrottleAt;

    // ------------------------------------------------------ 多窗口并发多点触控
    //
    // 为什么要有这张表：系统把所有手指塞进**同一条** MotionEvent 送给本 View，而注入侧一条手势
    // 只有一份状态（VirtualAppDisplay 靠 touchDownAt 把 DOWN/MOVE/UP 串起来）。要让「两根手指落在
    // 两个窗口、各自一条完整手势」，只能在宿主侧**按落点把指针分流**：同一 guest 的指针仍整组
    // 一起发（保双指缩放），不同 guest 之间互不干扰。
    //
    // 与 touchGuest/touchWindow 的分工：那三个标量仍然是「主手势」状态（chrome 的 hover、
    // guestKeyGrab、finishGuestTouch 都依赖它们），表里的指针才是多窗口并发的真身。

    /** 一根宿主指针（MotionEvent 的 pointerId）→ 它投给了哪个 guest。 */
    private static final class GuestPtr {
        VirtualAppDisplay g;
        MacWindow w;
        int hostId;
        /** 投给 guest 时用的 pointer id：按下期间稳定（guest 侧的事件流靠它认人）。 */
        int guestId;
        float lastX, lastY;
        long downTime;
        /** 最近活动时刻：看门狗按指针判超时，A 的 MOVE 不会给 B 续期。 */
        long lastActiveAt;
    }

    private final android.util.SparseArray<GuestPtr> guestPtrs = new android.util.SparseArray<>();
    /** 「指针没归属」日志的节流时间戳（丢弃必须可见，但不能刷屏）。 */
    private long mtDropLogAt;
    /** 多指自测：手势被系统抢走时只报一次。 */
    private boolean mtSelfTestBroken;
    // 点击的可靠性由 shell `input tap` 保证（原子事件）

    private boolean animating;
    private final Runnable hudTick = new Runnable() {
        @Override
        public void run() {
            if (players.isEmpty() && guests.isEmpty()) return;
            invalidate();
            postDelayed(this, 500L);
        }
    };
    private FrameLayout surfaceHost;
    private final Map<MacWindow, VideoPlayer> players = new IdentityHashMap<>();

    /**
     * <b>唯一</b>一张 guest 表：本机虚拟屏（{@link VirtualAppDisplay}）与远端设备窗口
     * （{@link RemoteWindow}）都在这里，值是两者的共同抽象 {@link GuestBackend}。
     *
     * <p>R15 之前这里是两张并列的表（本机 guests / 远端 remote-guests），于是窗口管理、
     * 下拉箭头面板、输入分派、关窗挂起每条链都得写两遍 —— 两份实现必然越走越偏（实测：远端窗口
     * 点顶部 ⌄ 弹出"先聚焦一个 App 窗口"）。现在只有一张表，类型判断只剩"这条通道确实只有一家有"
     * 的地方（本机 uhid 光标、本机多指分流表）。
     *
     * <p>远端的内容层另有 {@link #remoteTextures}：纹理挂在**该窗口自己的 WindowLayer** 里
     * （z-order 与遮挡由层容器保证），DesktopView 只负责每帧摆位与裁切窗口。
     */
    private final Map<MacWindow, GuestBackend> guests = new IdentityHashMap<>();
    /**
     * 远端窗口的内容层（裁切容器 + 纹理）。R7 起值不再是裸的 TextureView：crop（铺满裁切）需要一层
     * 按槽位裁切的容器，而 {@code WindowLayer.drawChild} 的裁剪只认得它自己的 texture 字段（不可改）。
     */
    private final Map<MacWindow, RemoteTex> remoteTextures = new IdentityHashMap<>();

    /**
     * 远端窗口的内容层：**视口裁切容器** + 里面的 TextureView。
     *
     * <p>为什么要多一层容器：{@code crop}（铺满裁切）时纹理比窗口大，多出来的部分必须被裁掉。
     * 本机 guest 的纹理由 {@code WindowLayer.drawChild} 按窗口外框裁，而那条裁剪只认它自己的
     * {@code texture} 字段（WindowLayer 不可改），所以远端自带一层裁切。
     *
     * <p>为什么容器是**全屏 + 自己裁**，而不是把容器做成“视口大小”：后者要每帧改 layout 尺寸，
     * 而本方法跑在 onDraw 里 —— 绘制期间 requestLayout 会被系统丢弃（{@code window-geometry.md}
     * 里记录过同一个坑），窗口动画/拖动时视口就会停在旧尺寸上。裁切矩形是纯绘制参数，每帧改不花钱。
     */
    private static final class RemoteViewport extends FrameLayout {
        /** 视口（容器坐标系 = 屏坐标）：槽位矩形。 */
        final RectF viewport = new RectF();
        float radius;
        private final android.graphics.Path clipPath = new android.graphics.Path();

        RemoteViewport(Context c) {
            super(c);
            setClipChildren(true);
        }

        /**
         * 每帧更新视口/圆角：**真的变了才让自己重录**（不变时不产生任何工作）。
         *
         * <p>为什么必须在这里 invalidate，而不是只改 {@link #viewport} 字段：下面 {@code dispatchDraw}
         * 里的裁剪是画进**本容器自己的 display list** 的绘制参数，不是 View 属性 —— 改字段而不重录，
         * 旧裁剪区就留在原地。实测（2026-11-28）：拖动远端窗口右移 300px 后，窗口 chrome 走了、
         * 画面被旧裁剪区裁在旧位置，只剩左边缘窄窄一条，其余空白。子 View 的 x/y/scaleX/rotation
         * 是 RenderNode 属性、会自己更新，救不了这层烘焙好的裁剪。
         *
         * <p>与 {@code WindowLayer.sync()} 里 {@code if (changed) invalidate()} 同一个理由（本窗窗口
         * 那侧是 {@code drawChild} 的 clipPath，本仓 2026-11-22 修过同一个 bug）。
         *
         * @return true = 这一帧槽位/圆角真的变了（调用方据此打取证日志）
         */
        boolean setViewport(RectF slot, float r) {
            boolean radiusChanged = Math.abs(r - radius) > 0.5f;
            if (!radiusChanged && viewport.equals(slot)) return false;
            if (radiusChanged) radius = r;
            viewport.set(slot);
            invalidate();
            return true;
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            int sc = canvas.save();
            if (radius > 0.5f) {
                clipPath.reset();
                clipPath.addRoundRect(viewport, radius, radius,
                        android.graphics.Path.Direction.CW);
                canvas.clipPath(clipPath);
            } else {
                canvas.clipRect(viewport);
            }
            super.dispatchDraw(canvas);
            canvas.restoreToCount(sc);
        }
    }

    /** 远端窗口的纹理 + 它的裁切容器（纹理尺寸钉成 VD 像素，缩放/旋转只动 View 变换）。 */
    private static final class RemoteTex {
        final RemoteViewport box;
        /** 内容 View：默认 {@link android.view.SurfaceView}（解码直出子 Surface，SF 合成）；
         *  回滚档 {@code debug.macdesk.remote_surface=0} 时是 {@link android.view.TextureView}。 */
        final View view;
        /** 仅 TextureView 档非 null（需要 setDefaultBufferSize 之类的纹理专属调用）。 */
        final android.view.TextureView tv;
        final boolean surface;
        int vdW, vdH;
        /** 「画面跟手」取证日志的状态（只影响日志，不参与渲染）。 */
        long followLogAt;
        int followFrames;
        boolean followPending;

        RemoteTex(RemoteViewport box, View view, android.view.TextureView tv, boolean surface,
                  int vdW, int vdH) {
            this.box = box;
            this.view = view;
            this.tv = tv;
            this.surface = surface;
            this.vdW = vdW;
            this.vdH = vdH;
        }
    }
    /** syncRemoteGuest 用的临时矩形（避免每帧 new RectF）。 */
    private final RectF remoteFrame = new RectF();
    /** texGeom 的输入：以 0,0 为原点的槽位尺寸（几何与位置无关，位置单独处理）。 */
    private final RectF remoteSlotAt0 = new RectF();
    /** 远端窗口**绘制**用的槽位（来自 computeFrame，含最小化/开合动画）；{@code w.slot} 是触摸用的。 */
    private final RectF remoteDrawSlot = new RectF();
    /** 设备表（开始菜单「设备」tab 的数据源）。 */
    private DeviceRegistry devices;
    /** 视口缩放的调试状态：最近一次 dump 过的窗口几何（每帧只比较不分配）。 */
    private long remoteStatsAt;
    private final java.util.Map<MacWindow, Long> remoteStatsBase = new IdentityHashMap<>();
    /** 设备 tab 当前展开的是哪台设备的 App 列表（null = 设备列表）。 */
    private RemoteTarget devicesOpen;

    /** 全屏时用于算虚拟屏几何的"最终槽位"（drawing 仍用动画中的 slot）。 */
    private final RectF geoSlot = new RectF();

    /**
     * 挂起表（关窗 ≠ 结束进程，scrcpy 那样）：key = pkg → 那个**仍然活着**的窗口。
     *
     * <p>挂起时窗口留在 {@code windows} 里，所以 WindowLayer/TextureView/SurfaceTexture 和
     * VirtualDisplay 的输出全程不拆（拆了再装，SurfaceFlinger 常常不再给这块屏出新 buffer →
     * 恢复后是黑窗，实测）。再打开同一 App 只需清掉 suspended 标记 + focus。
     *
     * <p>上限 {@link #MAX_SUSPENDED}：超出的最旧的那一个走真正的 destroy（force-stop）。
     */
    private final java.util.LinkedHashMap<String, MacWindow> suspendedWindows =
            new java.util.LinkedHashMap<>();
    static final int MAX_SUSPENDED = 2;

    private long lastFrameNs;
    private long fpsStartNs;
    private int frameCount;
    private float fps;
    private String glRenderer = "GPU";
    private String clockText = "";
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.US);
    /**
     * 旋转轮询（250ms，与绘制完全解耦）。
     *
     * <p>为什么不能只靠 onDraw：窗口静止/被遮挡/挂起时 onDraw 根本不跑，而托管 App 的方向变化
     * 是**随时**可能发生的（播放器点全屏）。只靠绘制里顺带刷新，就会出现"App 已经转了、
     * 宿主还是 0"的长期错位 —— 竖着的画面被塞进横窗口，看起来就是"画面被拉得很宽"。
     * 这里独立轮询，发现变化就 invalidate，剩下的交给 syncRotation。
     */
    private final Runnable rotTick = new Runnable() {
        @Override
        public void run() {
            if (!guests.isEmpty()) {
                boolean changed = false;
                for (java.util.Map.Entry<MacWindow, GuestBackend> en : guests.entrySet()) {
                    // 只有本机虚拟屏有"平台旋转"这回事（远端是 peerRot，由 syncRemoteFrame 写）
                    VirtualAppDisplay lg = localOf(en.getValue());
                    if (lg == null) continue;
                    if (lg.pollRotation() != en.getKey().rot) changed = true;
                }
                if (changed) invalidate();
            }
            postDelayed(this, 250L);
        }
    };

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            String t = clockFmt.format(new Date());
            if (!t.equals(clockText)) {
                clockText = t;
                invalidate();
            }
            watchSession();          // 桌面会话：几何/开关一变就落盘
            postDelayed(this, 1000L);
        }
    };

    // ------------------------------------------------ 分层渲染（V4）

    /** 回滚开关：settings 里的 desktop_renderer；V5 起缺省 view_hierarchy（legacy_canvas 可回滚） */
    private static final String PREF_RENDERER = "desktop_renderer";
    static final String RENDERER_LEGACY = "legacy_canvas";
    static final String RENDERER_HIERARCHY = "view_hierarchy";

    /** true = 各层各画各的（DesktopRootLayout 的 child 顺序决定 z）；false = 全画在本 View 的 canvas 上 */
    private boolean layeredRenderer;

    /**
     * 画面传输开关（第三个独立回滚开关，见 .wiki/plan/v0-v6-migration.md）：
     *   surface_texture —— 虚拟屏直接输出到 window layer 的 TextureView（V5 默认）
     *   image_reader    —— 回滚：shell 侧 JPEG/TCP（GuestMirror）或应用内 ImageReader（VdMirror）+ canvas 位图
     */
    private static final String PREF_TRANSPORT = "frame_transport";
    static final String TRANSPORT_SURFACE = "surface_texture";
    static final String TRANSPORT_IMAGE = "image_reader";
    private String frameTransport = TRANSPORT_SURFACE;

    private final DesktopBackgroundView background;
    private final DesktopOverlay overlay;
    private DesktopRootLayout rootLayout;

    /**
     * 桌面密度：**第一次启动时快照下来，之后永不改变**。
     *
     * <p>为什么必须固定：桌面图标是"格子"模型（col/row × {@code CELL_W_DP}dp），
     * 一旦 {@code DisplayMetrics.density} 变了（系统改显示大小/字体缩放、或者宿主 Activity 被
     * 抛到某块虚拟屏上跑——那块屏 dpi 与我们不同），格子的像素尺寸跟着变 →
     * {@code deskCols()/deskRows()} 变化 → 原来在第 8 列的图标被挤回最后一列 →
     * **一堆图标叠在一起**，而且每次启动都要重排。
     *
     * <p>所以这里把 dpi 存进 settings（key {@code desk_dpi}），后续只用这个值做 dp→px，
     * 桌面在任何 dpi 环境下都是同一套几何。想重新取一次当前设备密度：
     * {@code adb shell am broadcast -a com.macwin.app.DEBUG --ez reset_desk_dpi true}
     */
    private static final String PREF_DESK_DPI = "desk_dpi";

    /** 固定桌面密度（返回的是 density，不是 dpi）。 */
    private float pinnedDensity() {
        int sysDpi = getResources().getDisplayMetrics().densityDpi;
        int saved = cfg().getInt(PREF_DESK_DPI, 0);
        if (saved <= 0) {
            saved = Math.max(160, Math.min(640, sysDpi));
            cfg().edit().putInt(PREF_DESK_DPI, saved).apply();
            android.util.Log.i("MacDesk", "桌面密度首次固定 dpi=" + saved + "（系统 dpi=" + sysDpi + "）");
        } else if (saved != sysDpi) {
            android.util.Log.i("MacDesk", "桌面密度用固定值 dpi=" + saved
                    + "（系统 dpi=" + sysDpi + "，不跟随）");
        }
        deskDpi = saved;
        return saved / 160f;
    }

    /** 已固定的桌面 dpi（供面板/系统信息显示）。 */
    private int deskDpi = 160;

    int deskDpi() {
        return deskDpi;
    }

    /** 调试：把固定密度重新快照成当前设备密度（会重排一次桌面）。 */
    void resetDeskDpi() {
        int sysDpi = Math.max(160, Math.min(640, getResources().getDisplayMetrics().densityDpi));
        cfg().edit().putInt(PREF_DESK_DPI, sysDpi).apply();
        android.util.Log.i("MacDesk", "桌面密度已重设 dpi=" + sysDpi + "（重启桌面生效）");
    }

    public DesktopView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        ui = new Ui(pinnedDensity());
        taskbar = new Taskbar(ui);
        // 任务栏按钮顺序/固定集合变了 → 立刻落盘（重启后位置不跳）
        taskbar.onPersist = new Runnable() {
            @Override
            public void run() {
                saveConfig();
            }
        };
        background = new DesktopBackgroundView(context, this);
        overlay = new DesktopOverlay(context, this);
        clockText = clockFmt.format(new Date());
        fpsStartNs = System.nanoTime();
        glRenderer = GlInfo.renderer();
        appsAll = AppCatalog.get(context);
        apps = new ArrayList<>(appsAll);
        AppSearch.prewarm(appsAll);      // 后台预热拼音，避免搜索时主线程卡死（ANR）
        // 应用分身（ColorOS「多开」）装在独立 Android 用户里，PackageManager 默认查不到，
        // 要用 shell 身份扫一遍；扫到就异步刷新开始菜单，不阻塞启动。
        AppCatalog.scanOtherUsers(context, new Runnable() {
            @Override
            public void run() {
                appsAll = AppCatalog.get(context);
                apps = new ArrayList<>(appsAll);
                AppSearch.prewarm(appsAll);
                layoutChrome();
                invalidate();
                android.util.Log.i("MacDesk", "开始菜单已刷新 n=" + appsAll.size());
                retrySkippedSession();      // 分身窗口在首次恢复时找不到，这里补一次
            }
        });
        GuestServerProcess.boot(context);
        ShizukuBridge.init(context, new Runnable() {
            @Override
            public void run() {
                // 控制面（shell uid 的 GuestUserService）在 Shizuku 就绪后再绑，
                // 否则首窗口建屏会撞上"Shizuku 还没起来"
                GuestServiceClient client = GuestServiceClient.get(getContext());
                client.setListener(new GuestServiceClient.Listener() {
                    @Override
                    public void onServiceState(boolean connected, int generation) {
                        // 控制面进程死了，它持有的虚拟屏也随之销毁 → 挂起的 App 的 task 会被系统
                        // 迁到主屏（就是用户最讨厌的「App 突然全屏跑到手机上」）。这里主动回收。
                        if (!connected) reclaimSuspendedWindows("控制面断开");
                    }

                    @Override
                    public void onError(int id, String message) {
                    }

                    @Override
                    public void onSurfaceDropped(int id) {
                    }
                });
                client.bind();
                postInvalidate();
            }
        });
        InputSpyLocal.tryStart(getContext(), new InputSpyLocal.Listener() {
            @Override
            public void onSpyEvent(int action, int x, int y, int toolType, int deviceId) {
                DesktopView.this.onSpyEvent(action, x, y, toolType, deviceId);
            }
        });
        GuestMirror.setSpyListener(new GuestMirror.SpyListener() {
            @Override
            public void onSpyEvent(int action, int x, int y, int toolType, int deviceId) {
                DesktopView.this.onSpyEvent(action, x, y, toolType, deviceId);
            }
        });
        loadDeskIcons();
        loadConfig();
        // 设备表（R6）：状态/App 列表变化 → 重画开始菜单（连接是异步的，不能靠用户再点一下才刷新）
        devices = DeviceRegistry.get(context);
        devices.setListener(new DeviceRegistry.Listener() {
            @Override
            public void onDevicesChanged() {
                layoutChrome();
                invalidate();
            }
        });
        layeredRenderer = !RENDERER_LEGACY.equals(
                cfg().getString(PREF_RENDERER, RENDERER_HIERARCHY));
        android.util.Log.i("MacDesk", "渲染后端=" + (layeredRenderer ? RENDERER_HIERARCHY : RENDERER_LEGACY)
                + " 画面传输=" + frameTransport);
        background.setVisibility(layeredRenderer ? VISIBLE : GONE);
        overlay.setVisibility(layeredRenderer ? VISIBLE : GONE);
    }

    // ------------------------------------------------ 分层渲染：委托与被委托

    DesktopBackgroundView backgroundView() { return background; }

    DesktopOverlay overlayView() { return overlay; }

    /** 由 DesktopRootLayout 构造时回调：挂上容器后立即对齐层可见性 */
    void attachRootLayout(DesktopRootLayout root) {
        rootLayout = root;
        root.setLayered(layeredRenderer);
        invalidate();
    }

    /**
     * 切换渲染后端并持久化。
     * 调试：am broadcast -a com.macwin.app.DEBUG --es desktop_renderer view_hierarchy|legacy_canvas
     */
    void setRendererMode(String value) {
        boolean layered = RENDERER_HIERARCHY.equals(value);
        // commit 而不是 apply：这是回滚开关，切完立刻杀进程也必须生效
        cfg().edit().putString(PREF_RENDERER,
                layered ? RENDERER_HIERARCHY : RENDERER_LEGACY).commit();
        android.util.Log.i("MacDesk", "渲染后端=" + (layered ? RENDERER_HIERARCHY : RENDERER_LEGACY));
        if (layered == layeredRenderer) return;
        layeredRenderer = layered;
        background.setVisibility(layered ? VISIBLE : GONE);
        overlay.setVisibility(layered ? VISIBLE : GONE);
        if (rootLayout != null) rootLayout.setLayered(layered);
        invalidate();
    }

    /**
     * 切换画面传输并持久化（第三个回滚开关）。
     * 调试：am broadcast -a com.macwin.app.DEBUG --es frame_transport surface_texture|image_reader
     *
     * <p>已开的窗口**不**重建（传输入口在 VirtualAppDisplay 构造时定），
     * 切换后关闭再打开窗口即生效。
     */
    void setFrameTransport(String value) {
        String v = TRANSPORT_IMAGE.equals(value) ? TRANSPORT_IMAGE : TRANSPORT_SURFACE;
        cfg().edit().putString(PREF_TRANSPORT, v).commit();
        if (v.equals(frameTransport)) return;
        frameTransport = v;
        android.util.Log.i("MacDesk", "画面传输=" + v + "（已开的窗口不重建，重开窗口生效）");
        showHint("画面传输已切到 " + v + "（重开窗口生效）");
        invalidate();
    }

    String frameTransport() {
        return frameTransport;
    }

    /**
     * 是否走纹理传输：需要分层渲染（内容住在 window layer 里）+ 开关打开 + Shizuku 控制面可用。
     * 任何一条不满足就回 image_reader（旧链路），而不是给用户一个黑窗口。
     */
    private boolean useTextureTransport() {
        return layeredRenderer && TRANSPORT_SURFACE.equals(frameTransport) && ShizukuBridge.isReady();
    }

    /**
     * 本窗口的**本机**虚拟屏（远端窗口 / 没有窗口 → null）。
     *
     * <p>window layer 用它挂纹理（本机纹理直连 VD）；只有本机才有的能力（profile/缩放/uhid 光标/
     * 多指分流表）也走它。统一抽象见 {@link GuestBackend}，不要在别处再按窗口种类分叉。
     */
    VirtualAppDisplay guestOf(MacWindow w) {
        return localOf(guests.get(w));
    }

    /** 本窗口的后端（本机或远端，无则 null）：**窗口管理与输入分派的唯一入口**。 */
    GuestBackend guest(MacWindow w) {
        return w == null ? null : guests.get(w);
    }

    /** 本机后端（不是本机窗口 → null）。 */
    private static VirtualAppDisplay localOf(GuestBackend g) {
        return g instanceof VirtualAppDisplay ? (VirtualAppDisplay) g : null;
    }

    /** 远端后端（不是远端窗口 → null）。 */
    private static RemoteWindow remoteOf(GuestBackend g) {
        return g instanceof RemoteWindow ? (RemoteWindow) g : null;
    }

    /** 所有本机窗口（远端的不算：it 只服务"本机虚拟屏才有的东西"，比如广播注入模式/像素预算）。 */
    private java.util.List<VirtualAppDisplay> localGuests() {
        java.util.List<VirtualAppDisplay> out = new java.util.ArrayList<>();
        for (GuestBackend g : guests.values()) {
            VirtualAppDisplay lg = localOf(g);
            if (lg != null) out.add(lg);
        }
        return out;
    }

    /** 本机窗口数（每帧都会读：不分配 List）。 */
    private int localGuestCount() {
        int n = 0;
        for (GuestBackend g : guests.values()) {
            if (g instanceof VirtualAppDisplay) n++;
        }
        return n;
    }

    /**
     * 这个窗口的 canvas 内容渲染器：只有**非纹理**传输才给。
     * 分层+纹理模式下内容是 TextureView，canvas 上一个像素都不画（返回 null）。
     */
    MacWindow.SlotRenderer contentRenderer(MacWindow w) {
        final VirtualAppDisplay g = guestOf(w);
        if (g == null || g.usesTexture()) return null;
        return new MacWindow.SlotRenderer() {
            @Override
            public void drawInto(Canvas c, RectF slot) {
                g.drawInto(c, slot);
            }
        };
    }

    // -------------------------- 分层视图读取的只读状态（状态本身仍住在本控制器）

    Ui ui() { return ui; }

    Taskbar taskbar() { return taskbar; }



    Map<MacWindow, GuestBackend> guests() { return guests; }

    List<MacWindow> windows() { return windows; }

    List<AppCatalog.App> apps() { return apps; }

    void setSearchRequest(Runnable r) {
        this.searchRequest = r;      // 保留注入点（调试/自动化仍可用）
    }

    /**
     * 打开搜索：**不弹任何软键盘**，把焦点抢到桌面 View，直接吃实体键盘输入。
     *
     * <p>为什么不用输入法：这台机器的 IME 会进全屏模式把开始菜单整个顶掉，而且 inset 报 0；
     * 自绘键盘又占掉半屏。用户有实体键盘，用键盘最省事。
     */
    void openSearch() {
        searchOpen = true;
        setMenuQuery("");
        setFocusableInTouchMode(true);
        requestFocus();
        bringHostFocusBack();
        removeCallbacks(searchFocusTick);
        postDelayed(searchFocusTick, 400L);
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "搜索打开（实体键盘输入，不弹软键盘）");
    }

    /**
     * 把**输入焦点**从虚拟屏抢回宿主。
     *
     * <p>踩过的坑：在 VD 上启动/恢复一个 guest App 后，系统的 `FocusedWindows` 会变成
     * `displayId=<VD>, name=…Settings`，于是实体键盘全部送给 guest —— 开始菜单的搜索框一个字符都进不来
     * （实测只进第一个字符：那一下焦点还在主屏）。
     *
     * <p>两手准备：
     * <ol>
     *   <li>进程内 {@code REORDER_TO_FRONT}（singleTask，不会新建实例，几乎立即）；</li>
     *   <li>shell 兜底 {@code am start -n …MainActivity}（实测这一步才稳定把焦点切回 display 0）。</li>
     * </ol>
     */
    /**
     * 触摸 guest 之后**把输入焦点抢回宿主**（延迟执行，避免转场吃掉按键）。
     *
     * <p>为什么必须做：每块虚拟屏都带 {@code OWN_FOCUS}，所以"点一下窗口"就会把系统的
     * focused display 切到那块 VD，实体键盘随之直接送给那个 guest —— 于是打开 A、B 两个
     * 需要输入的 App 时，键盘事件一半被系统直接送给当前 VD、一半经我们注入给 active 窗口，
     * 看起来就是"几个键随机分到不同 App"。抢回来后所有按键都先到宿主，再由我们**确定性地**
     * 投给 active 窗口。
     *
     * <p>延迟 700ms + 1.5s 节流：触摸刚结束就抢焦点会走一次转场，转场期间的按键会丢。
     */
    private long lastFocusReclaimAt;
    /** 键盘目标：最近一次被聚焦的 guest 窗口。按键只投给它（见 focus() 里的注释）。 */
    private MacWindow keyTarget;
    private final Runnable focusReclaim = new Runnable() {
        @Override
        public void run() {
            bringHostFocusBack();
        }
    };

    /** 是否还有手指/指针按着（多窗口并发的指针表 + 旧的单手势状态）。 */
    private boolean gestureInFlight() {
        return guestPtrs.size() > 0 || touchGuest != null;
    }

    private void scheduleFocusReclaim() {
        long now = SystemClock.uptimeMillis();
        if (now - lastFocusReclaimAt < 2000L) return;
        lastFocusReclaimAt = now;
        removeCallbacks(focusReclaim);
        postDelayed(focusReclaim, 700L);
    }

    private void bringHostFocusBack() {
        // ★ 手势进行中**绝不**抢焦点：`am task focus` 会触发焦点/转场变化，
        //   系统会给正在进行的触摸手势发 ACTION_CANCEL —— 两根手指分别按着两个 App 时，
        //   这一下就把两个手势同时干掉了（表现就是"同时操作多个 App 又失效了"）。
        //   改成：等手全部抬起（idle）之后再抢，最多晚一点点，但不打断操作。
        if (gestureInFlight()) {
            removeCallbacks(focusReclaim);
            postDelayed(focusReclaim, 800L);
            return;
        }
        long now = SystemClock.uptimeMillis();
        // ★ 2026-11-26 修 ANR：**宿主已经有窗口焦点时什么都不用做**。
        //   以前每碰一次 guest 就排一次 `am task focus`，哪怕焦点本来就在宿主身上 —— 纯属白抢。
        //   抢焦点会让系统在"焦点还没落定"的窗口上派发输入，5 秒超时就是用户看到的闪退：
        //   `dumpsys activity exit-info` 记到 reason=6(ANR)
        //   `Input dispatching timed out (Application does not have a focused window)`。
        //   这条早退把绝大多数抢焦点调用直接消掉（真需要抢时才抢）。
        if (hasWindowFocus()) {
            if (now - lastFocusSkipLogAt > 5000L) {
                lastFocusSkipLogAt = now;
                android.util.Log.i("MacDesk", "抢焦点跳过：宿主已有焦点");
            }
            return;
        }
        if (now - lastFocusStealAt < 250L) return;     // 节流：am task focus 很轻，250ms 足够
        lastFocusStealAt = now;
        final int tid = hostTaskId;
        ShizukuBridge.exec(new Runnable() {
            @Override
            public void run() {
                // `am task focus` 只改焦点顺序、**不重启 Activity**，比 am start 轻得多
                // （实测 am start 会走一次转场，转场期间的按键全丢）。
                String out = tid > 0 ? ShizukuBridge.run("am task focus " + tid) : null;
                // ★ 不再用 `am start` 兜底：它会走一次转场，转场期间窗口没有焦点，
                //   正是 "Input dispatching timed out (Application does not have a focused window)"
                //   那条 ANR 的温床。抢失败就算了，下一次触摸会再排一次。
                android.util.Log.i("MacDesk", "抢输入焦点 task=" + tid + " -> "
                        + (out == null ? "无 shell" : out.replace('\n', ' ').trim()));
            }
        });
    }

    private long lastSearchKeyAt;
    /** "抢焦点跳过"日志节流（避免每帧刷屏）。 */
    private long lastFocusSkipLogAt;

    /**
     * 搜索态的**焦点看护**：往虚拟屏注入触摸后，系统可能把 focused display 切到 VD，
     * 实体键盘随之跑到 guest 去。这里**只在用户停手 1.5s 后**才补抢一次，
     * 避免打字中途抢焦点（会走转场，把按键吃掉）。
     */
    private final Runnable searchFocusTick = new Runnable() {
        @Override
        public void run() {
            if (!searchOpen) return;
            boolean idle = SystemClock.uptimeMillis() - lastSearchKeyAt > 1500L;
            if (idle && !hasWindowFocus()) {
                android.util.Log.i("MacDesk", "搜索看护：闲置且焦点丢失 → 抢回");
                bringHostFocusBack();
            }
            postDelayed(this, 500L);
        }
    };

    private void closeSearch() {
        if (!searchOpen) return;
        removeCallbacks(searchFocusTick);
        searchOpen = false;
        setMenuQuery("");
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "搜索关闭");
    }

    boolean searchOpen() {
        return searchOpen;
    }

    /** 打开搜索时不再占屏幕（用实体键盘）。保留接口给布局用。 */
    int keyboardHeight() {
        return 0;
    }

    String menuQuery() {
        return menuQuery;
    }

    /** 设置搜索词（主 Activity 的输入框实时回调）：过滤 + 让面板滚回顶部。 */
    void setMenuQuery(String q) {
        String v = q == null ? "" : q.trim();
        if (v.equals(menuQuery)) return;
        menuQuery = v;
        refreshAppFilter();
        taskbar.menuScroll = 0;
        layoutChrome();
        invalidate();
        // 结构调整可能把本 View detach 过 → 焦点丢失后按键就收不到了；另外 guest 会反复
        // 把 focused display 抢回虚拟屏，所以每次搜索词变化都顺手把焦点抢回来（am task focus 很轻）。
        if (searchOpen) {
            requestFocus();
            bringHostFocusBack();
        }
        android.util.Log.i("MacDesk", "搜索词=\"" + v + "\" 命中=" + apps.size() + "/" + appsAll.size());
    }

    /** 按当前搜索词重建 {@link #apps}（空词 = 全部）。 */
    private void refreshAppFilter() {
        if (menuQuery.isEmpty()) {
            apps = new ArrayList<>(appsAll);
        } else {
            java.util.List<AppCatalog.App> out = new ArrayList<>();
            for (AppCatalog.App a : appsAll) {
                if (AppSearch.matches(a, menuQuery)) out.add(a);
            }
            apps = out;
        }
        taskbar.searchText = menuQuery;
    }

    // ---------------------------------------------------------------- 开始菜单「设备」tab（R6）

    /**
     * 每帧重建设备页签的行（菜单没开或不在设备页时清空 —— 不在绘制路径上做无用功）。
     *
     * <p>行的内容全部来自设备注册表：本机 → 已保存目标 → ＋ 添加设备；
     * 展开某台设备时改成「‹ 返回 + 该设备的 App 列表」。
     */
    private void syncDeviceRowsForMenu() {
        if (!taskbar.menuOpen || taskbar.tab != Taskbar.TAB_DEVICES) {
            if (!taskbar.deviceRows.isEmpty()) {
                taskbar.deviceRows = java.util.Collections.emptyList();
            }
            if (!taskbar.deviceApps.isEmpty()) {
                taskbar.deviceApps = java.util.Collections.emptyList();
            }
            return;
        }
        java.util.List<DeviceMenuRow> rows = new ArrayList<>();
        if (devicesOpen != null) {
            rows.add(DeviceMenuRow.back(devicesOpen.label));
            java.util.List<RemoteApp> list = devices.apps(devicesOpen);
            // App 走**网格**（与开始菜单 app 页同一套格子），文字行只留「‹ 返回设备」+ 空态说明
            taskbar.deviceApps = list;
            if (list.isEmpty()) {
                // 空列表必须可见地说明“在加载/为什么没有”，不能是一个空白页
                String why = devicesOpen.state == RemoteTarget.CONNECTED
                        ? (devicesOpen.lastError != null && !"-".equals(devicesOpen.lastError)
                        ? "列 App 失败：" + devicesOpen.lastError : "加载中…")
                        : "未连接（先点「连接」）";
                rows.add(DeviceMenuRow.note(why, devicesOpen.key()));
            }
        } else {
            taskbar.deviceApps = java.util.Collections.emptyList();
            rows.add(DeviceMenuRow.local(devices.localTitle(), devices.localSubtitle()));
            // USB 分区放在 Wi-Fi 目标**之前**：用户刚插上东西时，它必须在第一屏就能看到，
            // 而不是被一串已保存的 ip:port 挤到需要滚动的位置。
            addUsbRows(rows);
            for (RemoteTarget t : devices.targets()) {
                // USB 目标不在 Wi-Fi 区重复出现：它们在 USB 分区里按**实时枚举**显示
                // （否则同一台设备会出两行，而且 USB 那行还带厂商/接口信息）
                if (t.isUsb()) continue;
                rows.add(DeviceMenuRow.target(t));
            }
            rows.add(DeviceMenuRow.add());
        }
        taskbar.deviceRows = rows;
    }

    /**
     * 设备 tab 的 USB 分区：标题行 + 每个物理 USB 设备一行 +（必要时）诊断行。
     *
     * <p>行的来源是**实时枚举**而不是已保存目标：插上就要立刻看见；"插过一下就永久留一行"是噪声。
     * 已保存的 USB 目标由枚举行代表（{@code devices.findUsb(row)} 负责回填连接状态）。
     */
    private void addUsbRows(java.util.List<DeviceMenuRow> rows) {
        if (!devices.usbScanned()) {
            // 第一次打开设备 tab 时扫描已经在排，这里先给一行"检测中"（不能是空白）
            rows.add(DeviceMenuRow.note("USB 设备（OTG · host）", "检测中…"));
            return;
        }
        rows.add(DeviceMenuRow.note("USB 设备（OTG · host）", "usb_state " + devices.usbStateText()));
        java.util.List<UsbDevices.Row> usb = devices.usbRows();
        String pending = devices.usbPendingDevice();
        int adb = 0;
        for (UsbDevices.Row r : usb) {
            if (r.adb) adb++;
            RemoteTarget t = r.adb && r.granted ? devices.findUsb(r) : null;
            rows.add(DeviceMenuRow.usb(r, t, pending.equals(r.deviceName)));
        }
        if (usb.isEmpty()) {
            rows.add(DeviceMenuRow.note("未检测到 USB 设备", devices.usbEmptyReason()));
        } else if (adb == 0) {
            rows.add(DeviceMenuRow.note("没有可用的 adb 设备", UsbDevices.noAdbReason(usb.size())));
        }
        // 只在内容真的变了时打一行：syncDeviceRowsForMenu 每帧都跑，无条件打会把 logcat 刷满
        String sig = usb.size() + "/" + adb + "/" + pending + "/" + devices.usbEmptyReason();
        if (!sig.equals(usbRowsLogSig)) {
            usbRowsLogSig = sig;
            android.util.Log.i("MacDesk", "usbscan: rows total=" + usb.size() + " adb=" + adb
                    + " pending=" + (pending.isEmpty() ? "-" : pending)
                    + " empty=\"" + devices.usbEmptyReason() + "\"");
        }
    }

    /** 点菜单顶部的「应用 | 设备」。 */
    private void onMenuTabTap() {
        int nt = taskbar.hitTab;
        if (nt < 0 || nt == taskbar.tab) return;
        taskbar.tab = nt;
        taskbar.menuScroll = 0;
        devicesOpen = null;
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "menu tab=" + (nt == Taskbar.TAB_DEVICES ? "devices" : "apps")
                + " devices=" + devices.targets().size());
    }

    /** 点设备页签里的一行（监视器代触发路径：用当前行号）。 */
    private void onMenuDeviceRowTap() {
        int i = taskbar.hitDeviceRow;
        if (i < 0 || i >= taskbar.deviceRows.size()) return;
        onMenuDeviceRowTap(i, taskbar.deviceRows.get(i), taskbar.hitDeviceAction);
    }

    /** 点设备页签里的第 {@code index} 个 App 格子 = 打开那个 App（与设备行点击最终是同一个动作）。 */
    private void tapDeviceApp(int index) {
        if (index < 0 || index >= taskbar.deviceApps.size()) return;
        onRemoteAppTap(taskbar.deviceApps.get(index));
    }

    /** 两行是不是"同一行"（行对象每帧重建，不能比引用：kind + 标题相同即同一行）。 */
    private static boolean sameRow(DeviceMenuRow a, DeviceMenuRow b) {
        if (a == null || b == null) return a == b;
        return a.kind == b.kind && a.title.equals(b.title);
    }

    /**
     * 执行一行的点击。
     *
     * @param row         **按下时**手指下面那一行（不是抬手时按坐标重新数出来的那一行）
     * @param actionZone  按下时右侧动作区（连接/断开）是否命中
     */
    private void onMenuDeviceRowTap(int i, DeviceMenuRow row, boolean actionZone) {
        if (row == null) return;
        switch (row.kind) {
            case DeviceMenuRow.KIND_BACK:
                devicesOpen = null;
                taskbar.menuScroll = 0;
                syncDeviceRowsForMenu();
                layoutChrome();
                invalidate();
                android.util.Log.i("MacDesk", "menu devices 返回设备列表");
                break;
            case DeviceMenuRow.KIND_ADD:
                android.util.Log.i("MacDesk", "menu devices 点「添加设备」");
                requestAddDevice();
                break;
            case DeviceMenuRow.KIND_TARGET:
                onTargetTap((RemoteTarget) row.payload, actionZone);
                break;
            case DeviceMenuRow.KIND_USB:
                // 已授权的 adb 设备行 payload **就是 RemoteTarget**（见 DeviceMenuRow.usb），
                // 所以它跟 Wi-Fi 行（KIND_TARGET）走**完全同一条**展开路径：
                // onTargetTap → 已连接就展开 App 列表，否则连接。不为 USB 另写一套展开逻辑。
                if (row.payload instanceof RemoteTarget) {
                    onTargetTap((RemoteTarget) row.payload, actionZone);
                } else {
                    onUsbRowTap((UsbDevices.Row) row.payload);
                }
                break;
            case DeviceMenuRow.KIND_NOTE:
                // 说明行（分区标题 / 空态诊断）只用来读，点了就再刷新一次枚举
                devices.rescanUsb("tap note row");
                break;
            default:
                break;
        }
    }

    /**
     * 点一台远端目标：右侧动作区 = 连接/断开；行体 = 已连接就展开它的 App 列表，未连接就直接连。
     *
     * <p>为什么行体也连：设备页签里最常用的动作就是“连接”，逼用户先瞄准右侧小按钮只会多一次失败点击。
     */
    private void onTargetTap(RemoteTarget t, boolean actionZone) {
        if (t == null) return;
        if (actionZone || t.state != RemoteTarget.CONNECTED) {
            if (t.state == RemoteTarget.CONNECTED) {
                devices.disconnect(t);
                devicesOpen = null;
                android.util.Log.i("MacDesk", "menu devices 断开 target=" + t.key());
            } else if (t.state != RemoteTarget.CONNECTING) {
                devices.connect(t);
                android.util.Log.i("MacDesk", "menu devices 连接 target=" + t.key());
            }
            syncDeviceRowsForMenu();
            layoutChrome();
            invalidate();
            return;
        }
        // 已连接：展开它的 App 列表（第一次就触发一次加载）
        devicesOpen = t;
        taskbar.menuScroll = 0;
        devices.loadApps(t);
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "menu devices 展开 target=" + t.key()
                + " apps=" + devices.apps(t).size());
    }

    /**
     * 点一个 USB 设备行：非 adb 设备没有动作；adb 未授权 → 弹系统授权窗；已授权 → 走连接。
     *
     * <p>为什么 adb 行要走 {@link #onTargetTap}："连接 → 展开 App 列表 → 点 App 开窗"
     * 这条链路必须与 Wi-Fi 行完全一致（R6 的窗口/输入/关窗/heal 都在那一条上）。
     */
    /**
     * 点一个**还没登记成目标**的 USB 行：未授权 → 弹系统授权窗；已授权 → 建目标并连接。
     *
     * <p>已授权且目标已存在时不会走到这里 —— 那一行的 payload 就是 {@link RemoteTarget}，
     * 点击直接进 {@link #onTargetTap}（与 Wi-Fi 行同一条路），见 {@code onMenuDeviceRowTap}。
     */
    private void onUsbRowTap(UsbDevices.Row r) {
        if (r == null) {
            android.util.Log.i("MacDesk", "menu devices usb 行不可操作 reason=不是 adb 设备（详情看行的副标题）");
            return;
        }
        if (!r.adb) return;
        if (!r.granted) {
            android.util.Log.i("MacDesk", "menu devices usb 请求授权 vid_pid="
                    + RemoteTarget.usbId(r.vid, r.pid) + " device=" + r.deviceName);
            devices.requestUsbPermission(r);
            syncDeviceRowsForMenu();
            layoutChrome();
            invalidate();
            return;
        }
        // 首次点“连接”：先把这一行登记成目标（写在持久化里，与 Wi-Fi 目标同形）
        RemoteTarget t = devices.usbTargetFor(r);
        if (t == null) return;
        android.util.Log.i("MacDesk", "menu devices usb 新建目标 target=" + t.key()
                + " bus_dev=" + t.busDev + " 转入 onTargetTap（与 Wi-Fi 行同一路径）");
        onTargetTap(t, taskbar.hitDeviceAction);
    }

    /** 点某台远端设备上的 App：开成一个桌面窗口（OPEN 是阻塞的，由注册表放到后台线程）。 */
    private void onRemoteAppTap(RemoteApp app) {
        final RemoteTarget t = devicesOpen;
        if (app == null || t == null) return;
        // spec §8.1：远端 VD 在**开窗那一次**就按 zoom 算好（vd = 出生槽位 / zoom），
        // 不靠开窗后再 RESIZE / 再反推 —— 否则用户能看到“开窗黑一下 + 面板显示怪值”。
        final int zoom = remoteCfgZoom(app, t);
        final int[] slot = remoteBirthSlot(app, t);
        android.util.Log.i("MacDesk", "menu devices 打开 App target=" + t.key()
                + " pkg=" + app.pkg + " act=" + app.activity
                + " zoom=" + zoom + "% slot_est=" + slot[0] + "x" + slot[1]);
        taskbar.menuOpen = false;
        invalidate();
        devices.openWindow(t, app, slot[0], slot[1], zoom, new DeviceRegistry.WindowCallback() {
            @Override
            public void onOpened(RemoteWindow w) {
                spawnRemoteWindow(w);
            }

            @Override
            public void onFailed(RemoteTarget tt, String reason) {
                showHint("远端打开失败：" + reason);
                android.util.Log.w("MacDesk", "远端窗口打开失败 target="
                        + (tt == null ? "-" : tt.key()) + " err=" + reason);
            }
        });
    }

    /** ＋ 添加设备：复用宿主已有的系统输入框（支持软键盘/输入法/实体键盘）。 */
    void requestAddDevice() {
        if (prompt == null) {
            android.util.Log.w("MacDesk", "menu devices 添加失败 reason=宿主输入框未注入");
            return;
        }
        prompt.show("添加远端设备", "ip:port（adb 端口，例 127.0.0.1:5557）", "",
                new java.util.function.Consumer<String>() {
                    @Override
                    public void accept(String s) {
                        RemoteTarget t = devices.add(s);
                        if (t == null) {
                            android.util.Log.w("MacDesk", "menu devices 添加失败 spec=" + s);
                            showHint("地址无效：" + s);
                            return;
                        }
                        devices.connect(t);
                        syncDeviceRowsForMenu();
                        layoutChrome();
                        invalidate();
                        android.util.Log.i("MacDesk", "menu devices 添加 target=" + t.key()
                                + "（已发起连接）");
                    }
                });
    }

    /**
     * 调试/自动化入口：直接添加并连接一台远端设备（{@code --es add_device 127.0.0.1:5557}）。
     */
    void debugAddDevice(String spec) {
        final RemoteTarget t = devices.add(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "add_device ok=0 spec=" + spec);
            return;
        }
        android.util.Log.i("MacDesk", "add_device ok=1 target=" + t.key()
                + " existing=" + (t.state != RemoteTarget.IDLE ? 1 : 0));
        if (t.state != RemoteTarget.CONNECTED) devices.connect(t);
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
    }

    /**
     * 调试/自动化入口：连接（{@code --es connect_device 127.0.0.1:5557}，或 {@code all}）。
     */
    void debugConnectDevice(String spec) {
        if (spec == null || spec.isEmpty()) return;
        if ("all".equals(spec)) {
            for (RemoteTarget t : devices.targets()) devices.connect(t);
            android.util.Log.i("MacDesk", "connect_device all n=" + devices.targets().size());
            return;
        }
        RemoteTarget t = devices.find(spec);
        if (t == null) t = devices.add(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "connect_device ok=0 spec=" + spec);
            return;
        }
        devices.connect(t);
        android.util.Log.i("MacDesk", "connect_device ok=1 target=" + t.key());
        invalidate();
    }

    /** 调试/自动化入口：删掉一台已保存的目标（{@code --es remove_device 127.0.0.1:5557}）。 */
    void debugRemoveDevice(String spec) {
        RemoteTarget t = devices.find(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "remove_device ok=0 spec=" + spec + " reason=没有这台");
            return;
        }
        devices.remove(t);
        devicesOpen = null;
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "remove_device ok=1 target=" + t.key());
    }

    /** 调试/自动化入口：把一个已保存的目标断开（不带 server 停掉的副作用以外的动作）。 */
    void debugDisconnectDevice(String spec) {
        RemoteTarget t = (spec == null || "all".equals(spec)) ? null : devices.find(spec);
        if (t != null) {
            devices.disconnect(t);
            android.util.Log.i("MacDesk", "disconnect_device target=" + t.key());
            return;
        }
        for (RemoteTarget x : devices.targets()) devices.disconnect(x);
        android.util.Log.i("MacDesk", "disconnect_device all n=" + devices.targets().size());
    }

    /**
     * 调试/自动化入口：直接展开某台**已连接**设备的 App 网格（{@code --es device_apps 127.0.0.1:5557}）。
     *
     * <p>为什么需要它：网格的命中/滚动验收要按坐标点格子，而"展开"这一步本身得先点设备行 ——
     * 坐标一跳（菜单高度/滚动位置变了）自动化就会点偏。这里走的是和真实点击**完全相同**的
     * {@link #onTargetTap}（不是另一条捷径）。
     */
    void debugOpenDeviceApps(String spec) {
        RemoteTarget t = spec == null ? null : devices.find(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "open_device_apps ok=0 spec=" + spec + " reason=没有这台目标");
            return;
        }
        taskbar.menuOpen = true;
        taskbar.tab = Taskbar.TAB_DEVICES;
        taskbar.menuScroll = 0;
        if (t.state != RemoteTarget.CONNECTED) {
            devicesOpen = null;
            syncDeviceRowsForMenu();
            layoutChrome();
            invalidate();
            android.util.Log.w("MacDesk", "open_device_apps ok=0 target=" + t.key()
                    + " state=" + RemoteTarget.stateName(t.state) + "（先 connect_device 连上）");
            return;
        }
        onTargetTap(t, false);
    }

    /** 调试/自动化入口：打开开始菜单并切到「设备」页（{@code --ez devices_tab true}）。 */
    void openDevicesTab() {
        taskbar.menuOpen = true;
        taskbar.tab = Taskbar.TAB_DEVICES;
        taskbar.menuScroll = 0;
        devicesOpen = null;          // 总是从设备列表开始（否则上一轮的展开状态会默默改变所有行号）
        setMenuQuery("");
        // 每次打开都重扫一次 USB：热插拔的广播可能是在本进程不在前台时发生的
        devices.rescanUsb("open devices tab");
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "menu tab=devices devices=" + devices.targets().size()
                + " usb_rows=" + devices.usbRows().size()
                + " rows=" + taskbar.deviceRows.size());
    }

    /**
     * 调试：把当前打开的任务栏窗口菜单（{@code winMenu}）的几何与行带扫出来。
     *
     * <p>为什么要这个：菜单只能靠长按/右键任务栏按钮打开，它的行坐标没有任何日志可读 →
     * adb 自动化只能猜坐标（本轮实测：猜偏了 3 次）。这里直接把"某一行占哪一段 y"打出来，
     * 与 {@code geomDebug} 是同一类东西（供人/脚本读，不是给 UI 用的）。
     */
    void dumpWindowMenu() {
        if (!winMenu.open) {
            android.util.Log.i("MacDesk", "winmenu: open=0（先长按/右键任务栏窗口按钮）");
            return;
        }
        MacWindow w = winMenuFor;
        java.util.List<SettingsPanel.Row> rows = winMenuRows(w);
        RectF btn = w == null ? null : taskbar.buttons.get(w);
        android.util.Log.i("MacDesk", "winmenu: open=1 win=" + (w == null ? "-" : w.title)
                + " rows=" + rows.size() + " anchor=" + (btn == null ? "-" : rectStr(btn))
                + " rect=" + rectStr(winMenu.rect));
        // 沿菜单中线扫一遍命中行号：行带的 y 区间就是这么来的（行高 21dp，步长 4dp 足够）
        StringBuilder sb = new StringBuilder();
        float cx = winMenu.rect.centerX();
        int last = Integer.MIN_VALUE;
        for (float y = winMenu.rect.top; y <= winMenu.rect.bottom; y += ui.dp(4f)) {
            int row = winMenu.hit(ui, rows, cx, y);
            if (row == last) continue;
            last = row;
            if (row >= 0 && row < rows.size()) {
                sb.append(' ').append(Math.round(y)).append('=').append(rows.get(row).key);
            }
        }
        android.util.Log.i("MacDesk", "winmenu: rows_at" + sb);
    }

    /** 调试：把设备表 + 已开的远端窗口（含 decoded/fps）打到日志里。 */
    void dumpDevices() {
        android.util.Log.i("MacDesk", "devices: count=" + devices.targets().size()
                + " local=\"" + devices.localSubtitle() + "\" tab="
                + (taskbar.tab == Taskbar.TAB_DEVICES ? "devices" : "apps")
                + " menuOpen=" + taskbar.menuOpen + " rows=" + taskbar.deviceRows.size()
                + " grid=" + taskbar.deviceApps.size());
        android.util.Log.i("MacDesk", "devices: geom " + taskbar.geomDebug());
        for (RemoteTarget t : devices.targets()) {
            android.util.Log.i("MacDesk", "devices: target=" + t.key() + " label=" + t.label
                    + " state=" + RemoteTarget.stateName(t.state)
                    + " apps=" + devices.apps(t).size()
                    + " lastError=" + (t.lastError == null ? "-" : t.lastError.replace('\n', '|')));
        }
        for (Map.Entry<MacWindow, GuestBackend> en : guests.entrySet()) {
            MacWindow w = en.getKey();
            RemoteWindow rw = remoteOf(en.getValue());
            if (rw == null) continue;                 // 本机窗口不是"设备上的窗口"
            android.util.Log.i("MacDesk", "devices: window title=" + w.title
                    + " winId=" + rw.winId + " pkg=" + rw.app.pkg
                    + " device=" + rw.device + " decoded=" + rw.decodedFrames()
                    + " geom=" + rectStr(w.anim)
                    + " max=" + (w.maximized ? 1 : 0)
                    + " fill=" + RemoteWindow.fillName(rw.fillMode)
                    + " rot=" + w.rot + " vd=" + rw.vdW + "x" + rw.vdH + "@" + rw.dpi
                    + " slot=" + Math.round(w.slot.width()) + "x" + Math.round(w.slot.height())
                    + " live=" + (w.live ? 1 : 0));
        }
        android.util.Log.i("MacDesk", "devices: area=" + rectStr(windowArea));
    }

    /** 调试夹具：造一行 kind=5 的 USB 设备行（{@code --es usb_fixture 18d1:4e11[:serial]}，见 DeviceRegistry）。 */
    void debugUsbFixture(String spec) {
        RemoteTarget t = devices.usbRowFixture(spec);
        android.util.Log.i("MacDesk", "usbtest: fixture_request spec=" + spec
                + " target=" + (t == null ? "-" : t.key()));
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
    }

    /**
     * 调试/自动化：登记一台 USB 目标并尝试连接（{@code --es add_usb 18d1:4e11}）。
     *
     * <p>模拟器上必然失败（枚举不到设备），失败原因会落到 {@code lastError} 并显示在设备行上 ——
     * 这一步要验的就是"USB 建连失败时用户看到的是可读原因，而不是空白"。
     */
    void debugAddUsb(String spec) {
        RemoteTarget t = devices.addUsb(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "add_usb ok=0 spec=" + spec);
            return;
        }
        android.util.Log.i("MacDesk", "add_usb ok=1 target=" + t.key() + " transport=" + t.transportName());
        if (t.state != RemoteTarget.CONNECTED) devices.connect(t);
        syncDeviceRowsForMenu();
        layoutChrome();
        invalidate();
    }

    /**
     * 调试：USB 全量快照（{@code --ez dump_usb true}）。
     *
     * <p>为什么要"排到 800ms 后"再打一遍：枚举（含序列号/权限状态）在后台线程上跑，
     * 立即打只能看到上一次的快照。两条日志一前一后正好能对账"扫描前后"。
     */
    void dumpUsb() {
        final Context c = getContext();
        android.util.Log.i("MacDesk", "usb: dump_request host_supported="
                + (UsbDevices.hostSupported(c) ? 1 : 0)
                + " usb_state=" + UsbDevices.usbState(c)
                + " cached_devices=" + devices.usbRows().size()
                + " scanned=" + (devices.usbScanned() ? 1 : 0)
                + " pending=" + (devices.usbPendingDevice().isEmpty() ? "-" : devices.usbPendingDevice()));
        devices.rescanUsb("dump_usb");
        postDelayed(new Runnable() {
            @Override
            public void run() {
                dumpUsbSnapshot();
            }
        }, 800L);
    }

    private void dumpUsbSnapshot() {
        Context c = getContext();
        java.util.List<UsbDevices.Row> rows = devices.usbRows();
        android.util.Log.i("MacDesk", "usb: host_connected=" + (rows.isEmpty() ? 0 : 1)
                + " devices=" + rows.size()
                + " usb_state=" + devices.usbStateText()
                + " empty=\"" + devices.usbEmptyReason() + "\"");
        for (UsbDevices.Row r : rows) {
            android.util.Log.i("MacDesk", "usb: " + UsbDevices.describeFull(c, r));
        }
        int i = 0;
        for (DeviceMenuRow row : taskbar.deviceRows) {
            if (row.kind != DeviceMenuRow.KIND_USB && row.kind != DeviceMenuRow.KIND_NOTE) {
                i++;
                continue;
            }
            android.util.Log.i("MacDesk", "usb: row[" + i + "] kind=" + row.kind
                    + " title=\"" + row.title + "\" sub=\"" + row.sub + "\""
                    + " action=\"" + row.action + "\" state=" + RemoteTarget.stateName(row.state));
            i++;
        }
        // 几何与 Wi-Fi 行同一份口径：USB 行的矩形就在这一行里（rowN=kind:title:x1,y1,x2,y2）
        android.util.Log.i("MacDesk", "usb: geom " + taskbar.geomDebug());
    }

    /** 调试：当前所有共享 adb 连接（{@code --ez dump_adb true}），排查"是不是漏 unshare 了"。 */
    /**
     * 调试：把**对端 server** 的日志尾部打到宿主 logcat（{@code --ez dump_remote_log true [--es target <spec>]}）。
     *
     * <p>为什么需要：真机上出现「首帧之后不再有包」这类问题时，宿主日志只能证明"对端没发"，
     * 发不出的原因（编码器/表面/CSD）只在设备侧 —— 而 adb 只在宿主进程里，人在电脑上没法直接读。
     */
    /** 调试：在对端跑一条 shell 命令，输出打进宿主 logcat（{@code --es remote_cmd "..."}）。 */
    /** 调试：读远端屏的设备侧诊断行（{@code --ez remote_diag true [--ei win 1]}）。 */
    void dumpRemoteDiag(final String spec, final int winId) {
        final RemoteTarget t = (spec == null || spec.isEmpty())
                ? (devices.targets().isEmpty() ? null : devices.targets().get(0))
                : devices.find(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "remote_diag: 没有目标 spec=" + spec);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String out = devices.remoteDiag(t, winId);
                android.util.Log.i("MacDesk", "=== 对端诊断 " + t.key() + " ===");
                for (String line : String.valueOf(out).split("\\n")) {
                    android.util.Log.i("MacDesk", "RDIAG " + line);
                }
                android.util.Log.i("MacDesk", "=== 对端诊断结束 ===");
            }
        }, "remote-diag").start();
    }

    void runRemoteShell(final String spec, final String cmd) {
        final RemoteTarget t = (spec == null || spec.isEmpty())
                ? (devices.targets().isEmpty() ? null : devices.targets().get(0))
                : devices.find(spec);
        if (t == null || cmd == null || cmd.isEmpty()) {
            android.util.Log.w("MacDesk", "remote_cmd: 参数不全 spec=" + spec + " cmd=" + cmd);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                android.util.Log.i("MacDesk", "=== 对端 shell " + t.key() + " :: " + cmd + " ===");
                String out = devices.remoteShell(t, cmd);
                for (String line : String.valueOf(out).split("\n")) {
                    android.util.Log.i("MacDesk", "RSH " + line);
                }
                android.util.Log.i("MacDesk", "=== 对端 shell 结束 ===");
            }
        }, "remote-shell").start();
    }

    /**
     * 调试：把宿主上的文件推到远端设备（sync: SEND）。
     *
     * <p>用法（TV 侧）：
     * <pre>
     * am broadcast -a com.macwin.app.DEBUG \
     *   --es push_local /data/local/tmp/fpsprobe.apk \
     *   --es push_dest  /data/local/tmp/fpsprobe.apk [--es target usb:s:<serial>]
     * </pre>
     * 为什么需要：远端的 adb 通道在宿主内部，没有外部 adb，装探针只能走这条 sync 推送。
     */
    void debugPushRemote(final String spec, final String localPath, final String remotePath) {
        final RemoteTarget t = (spec == null || spec.isEmpty())
                ? (devices.targets().isEmpty() ? null : devices.targets().get(0))
                : devices.find(spec);
        if (t == null || localPath == null || remotePath == null) {
            android.util.Log.w("MacDesk", "push_local: 参数不全 spec=" + spec
                    + " local=" + localPath + " dest=" + remotePath);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String r = devices.pushFile(t, localPath, remotePath);
                for (String line : String.valueOf(r).split("\n")) {
                    android.util.Log.i("MacDesk", "RPUSH " + line);
                }
            }
        }, "remote-push").start();
    }

    /**
     * 调试：按包名直接给远端设备开窗（不经开始菜单的设备页）。
     * APPS 列表是缓存 → 先刷新，最多重试 10 次（每次 800ms），刚装上的 APK 就能开出来。
     */
    void debugOpenRemoteApp(String spec, String pkg) {
        debugOpenRemoteApp(spec, pkg, 0);
    }

    private void debugOpenRemoteApp(final String spec, final String pkg, final int attempt) {
        if (pkg == null || pkg.isEmpty()) return;
        final RemoteTarget t = (spec == null || spec.isEmpty())
                ? (devices.targets().isEmpty() ? null : devices.targets().get(0))
                : devices.find(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "remote_pkg: 找不到设备 spec=" + spec);
            return;
        }
        RemoteApp hit = null;
        for (RemoteApp a : devices.apps(t)) {
            if (pkg.equals(a.pkg)) {
                hit = a;
                break;
            }
        }
        if (hit != null) {
            devicesOpen = t;
            onRemoteAppTap(hit);
            return;
        }
        if (attempt >= 10) {
            android.util.Log.w("MacDesk", "remote_pkg: 列表里没有 " + pkg
                    + "（已重试 " + attempt + " 次）");
            return;
        }
        devices.loadApps(t);
        postDelayed(new Runnable() {
            @Override
            public void run() {
                debugOpenRemoteApp(spec, pkg, attempt + 1);
            }
        }, 800L);
    }

    void dumpRemoteLog(final String spec) {        final RemoteTarget t = (spec == null || spec.isEmpty())
                ? (devices.targets().isEmpty() ? null : devices.targets().get(0))
                : devices.find(spec);
        if (t == null) {
            android.util.Log.w("MacDesk", "dump_remote_log: 没有目标 spec=" + spec);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String out = devices.remoteLog(t);
                android.util.Log.i("MacDesk", "=== 对端日志 " + t.key() + " ===");
                for (String line : out.split("\n")) {
                    android.util.Log.i("MacDesk", "RLOG " + line);
                }
                android.util.Log.i("MacDesk", "=== 对端日志结束 ===");
            }
        }, "dump-remote-log").start();
    }

    void dumpAdb() {
        java.util.List<String> shared = com.macwin.app.adb.AdbClient.dumpShared();
        android.util.Log.i("MacDesk", "adb: shared count=" + shared.size());
        for (String s : shared) android.util.Log.i("MacDesk", "adb: shared " + s);
    }

    /**
     * 调试/回归入口：只把 USB 共用连接的登记项注销掉，**不动设备状态**，把
     * 「设备显示已连接但共享连接已释放」这个状态精确复现出来
     * （用户报的 `0:不合法` 就是这个状态：再开窗只剩 `usb:… + port 0` 的 TCP 路径）。
     *
     * <p>入口：{@code am broadcast -a com.macwin.app.DEBUG --ez drop_share true}。
     */
    void debugDropUsbShare() {
        for (RemoteTarget t : devices.targets()) {
            if (!t.isUsb()) continue;
            String key = com.macwin.app.adb.AdbClient.shareKey(t.adbHost(), t.adbPort());
            com.macwin.app.adb.AdbClient.unshare(key);
            android.util.Log.w("MacDesk", "drop_share target=" + t.key() + " key=" + key
                    + "（模拟共用连接被释放，设备状态保持不变）");
        }
    }

    /**
     * 调试/自动化入口：强制开/关远端设备的全局音频（{@code --es audio on|off [--es target host:port]}）。
     *
     * <p>为什么需要：正常规则是“有窗口才开”，而验收要分别验“设备侧采集真的出了声”与
     * “关掉之后手机恢复外放”——这两件事都要能在不开关窗口的情况下单独触发。
     */
    void debugRemoteAudio(String mode, String target) {
        if (mode == null) return;
        String m = mode.trim().toLowerCase(java.util.Locale.US);
        if (!"on".equals(m) && !"off".equals(m)) {
            android.util.Log.w("MacDesk", "raud: debug ok=0 mode=" + mode + "（只接受 on|off）");
            return;
        }
        devices.debugAudio(m, target);
        android.util.Log.i("MacDesk", "raud: debug audio=" + m
                + " target=" + (target == null || target.isEmpty() ? "all" : target));
    }

    /** 调试：共享连接的引用计数自检（{@code --ez adb_share_selfcheck true [--es share_host host:port]}）。 */
    void debugAdbShareCheck(String hostPort) {
        devices.adbShareSelfCheck(hostPort);
    }

    /** 调试：USB 行文案自检（{@code --ez usb_selfcheck true}，只打日志、不碰硬件）。 */
    void debugUsbSelfCheck() {
        devices.usbRowSelfCheck();
    }

    /**
     * 调试：把“连接一台 USB 手机”的动作拆段执行，看哪一段会让设备重新枚举。
     *
     * <p>用法：{@code am broadcast -a com.macwin.app.DEBUG --ei usb_probe <n>}
     * 步骤含义见 {@link com.macwin.app.adb.UsbProbe}。devnum 的前后对比由外部 shell 读取
     * （{@code /sys/bus/usb/devices/<port>/devnum}）—— App 侧不碰 sysfs（SELinux 不一定给读权限）。
     */
    void debugUsbProbe(final int step) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String r = com.macwin.app.adb.UsbProbe.run(getContext(), 0x2717, 0xff08, step);
                android.util.Log.i("MacDesk", "USBSTEP step=" + step + " result=" + r);
            }
        }, "usb-probe").start();
    }

    /**
     * 调试：USB 连一遍（{@code --ez usb_connect true [--es usb_target 18d1:4e11]}）。
     *
     * <p>整套步骤（枚举 → 权限 → claim → CNXN → shell）在 device-io 后台线程上跑，
     * 日志标签统一是 {@code usbprobe: step=...}。
     */
    void debugUsbConnect(String spec) {
        android.util.Log.i("MacDesk", "usbprobe: requested target="
                + (spec == null || spec.isEmpty() ? "-" : spec));
        devices.usbProbe(spec);
    }

    // ------------------------------------------------- 远端窗口的视口（R7：fit/crop + 旋转 + 重建屏）

    /**
     * 切换一个远端窗口的视口填充（只改宿主侧几何，**不动对端 VD**）。
     *
     * <p>fit：槽位按可见比例内缩（留黑边）；crop：槽位 = 整个窗口，纹理按 cover 放大、溢出被容器裁掉。
     * 两种模式下输入换算（{@link #slotToVd}）读的是同一份 texGeom 参数，所以"看到 = 点到"。
     *
     * <p>UI 上**没有**第二个入口：用户在窗口顶部 ⌄ 面板里点「保持比例」，走的是
     * {@code GuestBackend.setFitAspect}（本机/远端同一行控件）。这里只服务 adb 调试入口。
     */
    private void applyRemoteFill(MacWindow w, RemoteWindow rw, int mode) {
        if (rw == null) return;
        rw.setFillMode(mode);
        winMenu.open = false;
        invalidate();
        logRemoteGeom(w, rw, "fill");
    }

    /**
     * 远端窗口当前该显示的规格：有草稿就用草稿（面板里选过但还没确认），否则就是对端 VD 现在的值。
     */
    private ScreenProfile remoteSpecOf(RemoteWindow rw) {
        return remoteSpecDraft != null
                ? remoteSpecDraft
                : new ScreenProfile(rw.vdW, rw.vdH, rw.dpi);
    }

    /**
     * 行尾代价标签（spec §2）：{@code REOPEN} → " · 会重启该 App"，{@code LIVE} → 空。
     *
     * <p>这就是"能改但慢"与"点了就变"在 UI 上的<b>唯一</b>差别 —— 不是第二行、不是第二个按钮。
     */
    private static String costTag(GuestBackend.Cost c) {
        return c == GuestBackend.Cost.REOPEN ? " · 会重启该 App（≈1.5s）" : "";
    }

    /**
     * 改屏规格的**唯一落地口**（分辨率下拉/密度下拉/自定义/键盘输入，两类窗口共用）。
     *
     * <p>走哪条由 {@link GuestBackend.Caps} 决定，UI 不按窗口种类分叉：
     * <ul>
     *   <li>{@code LIVE} → 立刻生效：本机 {@code vd.resize}，远端 {@code RESIZE}（服务端真重建编码器）；</li>
     *   <li>{@code REOPEN} → 受控 reopen（重建会话 + 重新 am start = 重启对端 App），
     *       面板行尾已经写着这句代价。</li>
     * </ul>
     * 回滚开关 {@code debug.macdesk.remote_parity_ui=0} 时，**远端窗口一律**退回旧的
     * "只写草稿、再点『应用规格』"两步（判据是窗口种类而不是代价：T01 全绿时远端 caps 全是 LIVE，
     * 按代价判会让这个开关变成无操作）。本机 rw 恒 null，行为与开关无关。
     */
    private void applyGuestSpec(MacWindow w, GuestBackend g, ScreenProfile p, String source) {
        if (w == null || g == null || p == null) return;
        GuestBackend.Caps caps = g.caps();
        // 分辨率与密度各算各的代价：只动 dpi 时按 caps.dpi，动了像素才按 caps.resize。
        // 比对的是**标称**规格（本机 = 档案）：本机的 vdW/vdH 是生效像素，拿它比会把"只改密度"
        // 误判成"改分辨率"。
        int[] nom = g.nominalVdSpec();
        boolean movesPixels = p.w != nom[0] || p.h != nom[1];
        GuestBackend.Cost cost = movesPixels ? caps.resize : caps.dpi;
        RemoteWindow rw = remoteOf(g);
        // 回滚开关只看"是不是远端窗口"（rw != null），不看代价：T01 全绿时远端 caps 全是 LIVE，
        // 若再加 cost != LIVE，`remote_parity_ui=0` 就永远不生效 —— 而那正是要拿它做 A/B 的场景
        // （spec §6：0 = 面板回到旧的"应用规格两步"写法）。本机 rw 恒 null，行为与开关无关。
        if (!PARITY_UI && rw != null) {
            // 旧写法（回滚开关）：只记草稿，等用户点「应用规格」那一行才真下发
            remoteSpecDraft = p;
            android.util.Log.i("MacDesk", "remote: spec draft win=" + rw.winId
                    + " old=" + rw.vdW + "x" + rw.vdH + "@" + rw.dpi
                    + " draft=" + p.w + "x" + p.h + "@" + p.dpi
                    + "（parity_ui=0：还要点「应用规格」）");
            invalidate();
            return;
        }
        int[] c = g.clampVdSpec(p.w, p.h);
        ScreenProfile want = new ScreenProfile(c[0], c[1], p.dpi);
        if (cost != GuestBackend.Cost.LIVE) {
            if (rw == null) {
                android.util.Log.w("MacDesk", "applyGuestSpec ok=0 source=" + source
                        + " reason=reopen_without_remote win=" + w.title);
                return;
            }
            // 不在这里打"提交"：applyRemoteSpecNow 还有两道门（拖动/动画/最小化、规格没变）会拒绝，
            // 先打就会留下"提交了但什么都没下发"的假日志（A2/A3 的 grep 先命中它）
            applyRemoteSpecNow(w, rw, want, source);
            return;
        }
        // LIVE：本机走档案（会写 app_prof，per-app 持久化），远端直接下发 RESIZE
        VirtualAppDisplay lg = localOf(g);
        if (lg != null) {
            applyProfile(w, lg, want);
        } else {
            g.setVdSpec(want.w, want.h, want.dpi);
            saveGuestCfg(w, g, "spec");
        }
        android.util.Log.i("MacDesk", (movesPixels ? "分辨率" : "密度") + " 提交 win=" + w.title
                + " kind=" + g.kindName() + " dpi=" + want.dpi
                + " vd=" + want.w + "x" + want.h
                + " cost=" + GuestBackend.Caps.cost(cost) + " source=" + source);
        w.badge = g.describe();
        invalidate();
    }

    /**
     * 只改密度（像素不变）。**像素"不变"要按后端自己的口径算**，不能一律拿 {@code vdW/vdH}：
     * <ul>
     *   <li>本机：{@code vdW/vdH} 是"生效像素"（档案 × k，被槽位和缩放算过），
     *       拿它当档案写回去就等于偷偷改了分辨率 —— 必须落在**档案**的 w/h 上；</li>
     *   <li>远端：{@code vdW/vdH} 就是对端 VD 的真实像素，直接沿用。</li>
     * </ul>
     * 这正是"本机档案 vs 远端 VD"这一处真实差异；除它之外两类窗口的行为完全一致。
     */
    private void applyGuestDpi(MacWindow w, GuestBackend g, int dpi, String source) {
        if (w == null || g == null) return;
        GuestBackend.Cost cost = g.caps().dpi;
        VirtualAppDisplay lg = localOf(g);
        if (lg != null && cost == GuestBackend.Cost.LIVE) {
            applyProfile(w, lg, lg.profile().withDpi(dpi));
            // 日志报**请求值**：档案提交是节流的，这一瞬间 g.dpi() 还是旧的
            android.util.Log.i("MacDesk", "密度 提交 win=" + w.title + " kind=" + g.kindName()
                    + " dpi=" + dpi + " vd=" + g.vdW() + "x" + g.vdH()
                    + " cost=" + GuestBackend.Caps.cost(cost) + " source=" + source);
            return;
        }
        applyGuestSpec(w, g, new ScreenProfile(g.vdW(), g.vdH(), dpi), source);
    }

    /**
     * 面板里那行「应用规格」：它就是远端改规格的**显式确认**（选只写草稿，点它才重启对端 App）。
     *
     * <p>为什么单独一行而不是"选完就下发"：本机改档案只是 {@code vd.resize}，远端是受控 reopen
     * （STOP 旧 winId → 新规格 OPEN → 重新 am start），**会重启对端 App**。所以必须用户点头才执行；
     * 这一行同时用标签把后果写在面板上（用户 R18 要求）。
     */
    private SettingsPanel.Row remoteSpecApplyRow(final MacWindow w, final RemoteWindow rw) {
        ScreenProfile cur = new ScreenProfile(rw.vdW, rw.vdH, rw.dpi);
        ScreenProfile d = remoteSpecOf(rw);
        String val = d.same(cur) ? "选上面两项后点这里" : d.w + "×" + d.h + "@" + d.dpi;
        return SettingsPanel.Row.action("应用规格（会重启该 App）", val, new Runnable() {
            @Override
            public void run() {
                applyRemoteSpec(w, rw);
            }
        });
    }

    /**
     * 把面板里选的远端规格真的下发（受控 reopen，会重启对端 App）。
     *
     * <p>两道门（缺一不可）：
     * <ul>
     *   <li>只有用户点了「应用规格」才走到这里 —— 选项本身只写草稿；</li>
     *   <li>拖动/开合动画/最小化中一律拒绝：对端重启会让画面掉几秒，正在拖窗口或还没开完时重启
     *       只会让人以为卡死了。面板只能在静止时点到，这层是兼底（调试入口也走它）。</li>
     * </ul>
     */
    private void applyRemoteSpec(MacWindow w, RemoteWindow rw) {
        ScreenProfile p = remoteSpecDraft;
        if (p == null) {
            showHint("规格没变：先选新的分辨率/密度");
            android.util.Log.i("MacDesk", "remote: spec apply skip=1 source=panel win=" + rw.winId
                    + " reason=没有草稿 vd=" + rw.vdW + "x" + rw.vdH + "@" + rw.dpi);
            return;
        }
        applyRemoteSpecNow(w, rw, p, "panel");
    }

    /**
     * 受控 reopen 的唯一落地口（面板与调试广播都走它）：先过"规格是否真变了"与"窗口是否处于
     * 动画/拖动"两道门，再交给后端排队（{@code RemoteWindow.setSpec} → 设备 io 线程）。
     *
     * @param p       目标规格（会被 {@link RemoteWindow#clampSpec} 夹进合法域）
     * @param source  日志来源（{@code panel} / {@code debug}）
     */
    private void applyRemoteSpecNow(MacWindow w, RemoteWindow rw, ScreenProfile p, String source) {
        ScreenProfile cur = new ScreenProfile(rw.vdW, rw.vdH, rw.dpi);
        if (p.same(cur)) {
            showHint("规格没变：先选新的分辨率/密度");
            android.util.Log.i("MacDesk", "remote: spec apply skip=1 source=" + source
                    + " win=" + rw.winId + " reason=规格没变 vd="
                    + cur.w + "x" + cur.h + "@" + cur.dpi);
            return;
        }
        // ★ 会重启对端 App：拖动/开合动画/最小化中绝不触发（面板只能在静止时点到，这层是兼底）
        if (mode == MODE_DRAG || mode == MODE_RESIZE || mode == MODE_RESIZE_PENDING
                || w.closing || w.minimized || w.open < 0.985f) {
            android.util.Log.i("MacDesk", "remote: spec apply 拒绝 source=" + source
                    + " win=" + rw.winId + " reason=窗口在拖动/开合动画/最小化中 mode=" + mode
                    + " open=" + String.format(java.util.Locale.US, "%.3f", w.open)
                    + " minimized=" + (w.minimized ? 1 : 0));
            showHint("等窗口静止再改规格（会重启该 App）");
            return;
        }
        int[] c = RemoteWindow.clampSpec(p.w, p.h);
        // "提交"只在**真下发**时打（两道门都过了）：以前它在上游先打，被门禁拒掉时日志里会出现
        // "密度 提交 … cost=REOPEN"却一个字节都没发出去，A2/A3 的 grep 会先命中那条假成功。
        // 代价恒为 REOPEN：这条链的落地动作是 RemoteWindow.setSpec（重建会话 + 重启对端 App），
        // 不管 caps 里写的是不是 LIVE（{@code remote_parity_ui=0} 时 LIVE 的远端也走这条路）。
        int[] nomNow = rw.nominalVdSpec();
        boolean movesPixels = p.w != nomNow[0] || p.h != nomNow[1];
        android.util.Log.i("MacDesk", (movesPixels ? "分辨率" : "密度") + " 提交 win=" + w.title
                + " kind=" + rw.kindName() + " dpi=" + p.dpi
                + " vd=" + c[0] + "x" + c[1]
                + " cost=" + GuestBackend.Caps.cost(GuestBackend.Cost.REOPEN)
                + " source=" + source);
        android.util.Log.i("MacDesk", "remote: spec apply source=" + source + " win=" + rw.winId
                + " pkg=" + rw.app.pkg
                + " old=" + cur.w + "x" + cur.h + "@" + cur.dpi
                + " new=" + c[0] + "x" + c[1] + "@" + p.dpi
                + "（用户已确认；对端 STOP 旧屏 → 新规格 OPEN → 重新 am start）");
        remoteSpecDraft = null;
        // REOPEN 会重建 RemoteWindow；档案若只改 VD、不写 app_prof，重建后 strict=true 会
        // 按旧档案把屏又 resize 回去（15 Pro 几何探针实测：请求 540x1200，重开后回 900x1600）。
        // 先更新当前窗口与持久档案，让新会话恢复同一规格，而不是旧值。
        ScreenProfile applied = new ScreenProfile(c[0], c[1], p.dpi);
        rw.setProfile(applied);
        saveAppProf(appId(rw.app.pkg, rw.app.activity, 0), applied);
        // 面板收起：对端会重启，面板留在屏上只会让人以为"点了没反应"
        appPanel.open = false;
        appPanelFor = null;
        rw.setSpec(c[0], c[1], p.dpi);
        showHint("改规格中…会重启该 App（" + c[0] + "×" + c[1] + "@" + p.dpi + "）");
        invalidate();
    }

    /**
     * 按窗口当前宽高比受控重建这块 VD（**会重启对端 App**，只能由显式动作调）。
     *
     * <p>用窗口外框（{@code anim}）而不是槽位：fit 模式的槽位比例 ≈ 旧 VD 比例，拿它算永远是“规格没变”。
     */
    private void reopenRemoteForWindow(MacWindow w, RemoteWindow rw, String reason) {
        if (w == null || rw == null) return;
        int aw = Math.max(1, Math.round(w.anim.width()));
        int ah = Math.max(1, Math.round(w.anim.height()));
        android.util.Log.i("MacDesk", "remote: reopen requested reason=" + reason
                + " win=" + rw.winId + " window=" + aw + "x" + ah
                + "（会重启该 App：对端 STOP → 新规格 OPEN → am start）");
        devices.reopenWindow(rw, aw, ah, reason);
    }

    /**
     * 远端窗口的几何对账（一条日志说清模式/旋转/槽位/缩放/偏移）：
     * 验收里 fit↔crop 的差异（留边 vs 裁切的数量）就从这里读，不需要截图目测。
     */
    /** 本机/远端几何对账日志的临时矩形（只有对账用，不参与绘制/命中）。 */
    private final RectF geoSlot2 = new RectF();
    private final RectF slotAt0 = new RectF();
    /** 每个窗口上次打过的对账签名：值没变就不重复打（这条链每帧都跑）。 */
    private final java.util.HashMap<MacWindow, String> geomParitySig = new java.util.HashMap<>();

    /**
     * 本机窗口与远端窗口**同格式**的几何对账行。
     *
     * <p>为什么需要：{@code WIN ...} 只给槽位/VD，"是否留黑边、画面在槽位里怎么摆"取决于
     * {@code texGeom(cover)} —— 这一层以前两边各打各的（远端有 tex follow、本机没有），
     * 用户报"锁定分辨率后黑边/填充不一致"时只能靠推理。现在同一行里给出：
     * 槽位、VD、可见宽高比、缩放 s、偏移、是否 cover 填充。
     * 两边 fill/s/off 一致 ⇒ 显示必然一致。
     */
    private void logGeometryParity(MacWindow w, int vdW, int vdH, float aspect, boolean fill,
                                   float s, float offX, float offY) {
        int slotW = Math.round(w.slot.width()), slotH = Math.round(w.slot.height());
        String sig = vdW + "x" + vdH + "/" + slotW + "x" + slotH + "/" + fill + "/"
                + String.format(java.util.Locale.US, "%.3f", s) + "/" + w.rot;
        if (sig.equals(geomParitySig.get(w))) return;
        geomParitySig.put(w, sig);
        android.util.Log.i("MacDesk", "GEO win=" + w.title
                + " kind=" + (remoteOf(guest(w)) != null ? "remote" : "local")
                + " rot=" + w.rot
                + " slot=" + slotW + "x" + slotH
                + " vd=" + vdW + "x" + vdH
                + " aspect=" + String.format(java.util.Locale.US, "%.4f", aspect)
                + " fill=" + (fill ? 1 : 0)
                + " s=" + String.format(java.util.Locale.US, "%.3f", s)
                + " off=" + Math.round(offX) + "," + Math.round(offY)
                + " max=" + (w.maximized ? 1 : 0));
    }

    private void logRemoteGeom(MacWindow w, RemoteWindow rw, String why) {
        if (w == null || rw == null) return;
        boolean crop = rw.fillMode == RemoteWindow.FILL_CROP;
        RectF at0 = new RectF(0f, 0f, Math.max(1f, w.slot.width()), Math.max(1f, w.slot.height()));
        float[] gm = MacWindow.texGeom(at0, w.rot, rw.vdW, rw.vdH, crop);
        android.util.Log.i("MacDesk", "remote: geom why=" + why + " win=" + rw.winId
                + " pkg=" + rw.app.pkg
                + " fill=" + RemoteWindow.fillName(rw.fillMode) + " rot=" + w.rot
                + " slot=" + Math.round(w.slot.width()) + "x" + Math.round(w.slot.height())
                + "@" + (int) w.slot.left + "," + (int) w.slot.top
                + " vd=" + rw.vdW + "x" + rw.vdH
                + " s=" + String.format(Locale.US, "%.4f", gm[0])
                + " off=" + String.format(Locale.US, "%.1f", gm[1]) + ","
                + String.format(Locale.US, "%.1f", gm[2])
                + " vis=" + Math.round(gm[3]) + "x" + Math.round(gm[4]));
    }

    /**
     * 调试/自动化入口：远端窗口的视口填充（{@code --es remote_fit fit|crop}）。
     *
     * <p>焦点窗口是远端窗就只改它；否则应用到所有远端窗（方便 adb 一次性驱动）。
     */
    void setRemoteFillDebug(String mode) {
        int m = "crop".equalsIgnoreCase(mode == null ? "" : mode.trim())
                ? RemoteWindow.FILL_CROP : RemoteWindow.FILL_FIT;
        MacWindow f = focusedWindow();
        RemoteWindow frw = remoteOf(guest(f));
        if (frw != null) {
            android.util.Log.i("MacDesk", "remote: fill debug target=focused win=" + frw.winId);
            applyRemoteFill(f, frw, m);
            return;
        }
        int n = 0;
        for (Map.Entry<MacWindow, GuestBackend> en : guests.entrySet()) {
            RemoteWindow rw = remoteOf(en.getValue());
            if (rw == null) continue;
            rw.setFillMode(m);
            logRemoteGeom(en.getKey(), rw, "fill");
            n++;
        }
        android.util.Log.i("MacDesk", "remote: fill debug target=all n=" + n
                + " mode=" + RemoteWindow.fillName(m));
        invalidate();
    }

    /** 调试/自动化入口：按窗口比例重建焦点的远端屏（{@code --ez remote_reopen true}，会重启 App）。 */
    void reopenFocusedRemote(String reason) {
        MacWindow w = focusedWindow();
        RemoteWindow rw = remoteOf(guest(w));
        if (rw == null) {
            android.util.Log.w("MacDesk", "remote: reopen requested ok=0 reason=没有焦点的远端窗口");
            return;
        }
        reopenRemoteForWindow(w, rw, reason);
    }

    MacWindow active() { return active; }

    String clockText() { return clockText; }

    String glRenderer() { return glRenderer; }

    float fps() { return fps; }

    boolean animating() { return animating; }

    boolean barVisible() { return taskbarVisible(); }

    boolean isBarPinned() { return barPinned; }

    /** 调试：直接设置「任务栏常显」（adb 驱动测试用，省得去点托盘面板）。 */
    void setBarPinned(boolean on) {
        if (barPinned == on) return;
        barPinned = on;
        saveConfig();
        android.util.Log.i("MacDesk", "任务栏常显=" + on);
        invalidate();
    }

    RectF windowAreaRect() { return windowArea; }

    List<DeskIcon> deskIcons() { return deskIcons; }

    DeskIcon deskDrag() { return deskDrag; }

    float dragOffX() { return dragOffX; }

    float dragOffY() { return dragOffY; }

    boolean pcSelected() { return pcSelected; }

    float lastTouchX() { return lastTouch[0]; }

    float lastTouchY() { return lastTouch[1]; }

    AppCatalog.App menuDragApp() { return menuDragApp; }

    float deskLift() {
        return deskLift;
    }

    String hintText() { return hintText; }

    long hintUntil() { return hintUntil; }

    void clearHint() { hintText = null; }

    boolean inputDiag() { return inputDiag; }

    String diagL1() { return diagL1; }

    String diagL2() { return diagL2; }

    // ------------------------------------------------------------ 生命周期/布局

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        // 诊断用：搜索期间的焦点抖动是"实体键盘时好时坏"的关键信号
        android.util.Log.i("MacDesk", "窗口焦点=" + hasWindowFocus
                + (searchOpen ? " (搜索中)" : ""));
        // ★ 这里**故意不**因为"没有焦点"就收尾手势（历史包袱，写清楚免得后人再加回去）：
        //   前一版在失焦后延迟 250ms/1s 收尾，本意是兜底"UP 丢了"。但长按是**静止手势**——
        //   几秒钟一个事件都没有，而本机窗口焦点会自己抖（MIUI `wms.Input focus has changed
        //   to null display=0`），于是"失焦 + 一段时间无事件"必然成立 → 长按在 1 秒左右被我们
        //   松开（用户原话："第一次长按 OK，后续长按只有很短的时间就松开了"）。
        //   实测根因：长按是"静止手势"，一秒钟可以一个事件都没有；而本机窗口焦点会自己抖
        //   （MIUI `wms.Input focus has changed to null`），于是"失焦 + 1 秒无事件"必然成立
        //   → 长按被我们在 ~1 秒时松开（用户原话："第一次长按 OK，后续长按只有很短就松开了"）。
        //   现在只保留两道兜底：① 120 秒看门狗（真的丢了 UP 才救）；② 下一次 DOWN 时
        //   `beginGuestTouch` 会把上一家的残留手势收掉（手势切换点才是确定能判断的时刻）。
    }


    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(clockTick);
        post(rotTick);
        postDelayed(focusGuardTick, FOCUS_GUARD_MS);
        registerUsbReceiver();
    }

    @Override
    protected void onDetachedFromWindow() {
        finishAllGuestPtrs(lastTouch[0], lastTouch[1], "View 卸载");
        endGuestTouch();
        removeCallbacks(clockTick);
        removeCallbacks(rotTick);
        removeCallbacks(focusGuardTick);
        unregisterUsbReceiver();
        super.onDetachedFromWindow();
    }

    /**
     * USB 热插拔 + 授权回调（运行时注册，跟着 View 生命周期走）。
     *
     * <p>为什么只能在运行时注册：{@code ACTION_USB_PERMISSION} 是本 App 自造的 action（系统弹窗
     * 把结果发给我们给的 PendingIntent），只有运行时接收者收得到；而 ATTACHED/DETACHED 如果写进
     * 清单会让"App 没在前台"也被拉起进程，对桌面宿主没有意义。
     *
     * <p>为什么用 {@code RECEIVER_EXPORTED}（33+ 必填）：这条权限广播由**系统**代发（不从我们的
     * 进程出声），与 R8 探针实测跑通的做法一致；安全性由 {@code UsbManager.hasPermission} 兜底 ——
     * 广播只是"叫醒我们去重查"，不可信。
     */
    private void registerUsbReceiver() {
        if (usbReceiver != null) return;
        usbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                String dev = d == null ? "-" : d.getDeviceName();
                if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                    devices.onUsbAttached(dev);
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                    devices.onUsbDetached(dev);
                } else if (com.macwin.app.adb.AdbUsb.ACTION_USB_PERMISSION.equals(action)) {
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    devices.onUsbPermission(granted, dev);
                    showHint(granted ? "USB 已授权，可以连接了" : "USB 授权被拒绝（再点该设备行重试）");
                }
                invalidate();
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(com.macwin.app.adb.AdbUsb.ACTION_USB_PERMISSION);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                getContext().registerReceiver(usbReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                getContext().registerReceiver(usbReceiver, f);
            }
            android.util.Log.i("MacDesk", "usbscan: receiver ok=1（ATTACHED/DETACHED + ACTION_USB_PERMISSION）");
        } catch (Throwable e) {
            usbReceiver = null;
            android.util.Log.w("MacDesk", "usbscan: receiver ok=0 err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
        }
    }

    private void unregisterUsbReceiver() {
        BroadcastReceiver r = usbReceiver;
        usbReceiver = null;
        if (r == null) return;
        try {
            getContext().unregisterReceiver(r);
            android.util.Log.i("MacDesk", "usbscan: receiver unregister（View 卸载）");
        } catch (Throwable ignore) {
        }
    }

    /** MainActivity 注入：打开系统输入法，把文字发到当前窗口。 */
    void setTextInputCallback(Runnable r) {
        textInputCallback = r;
    }

    /** MainActivity 注入：托盘菜单里的「截图」（不走键盘，焦点被系统收走时也能用）。 */
    void setScreenshotCallback(Runnable r) {
        screenshotCallback = r;
    }

    /** MainActivity 注入：开始菜单/桌面上的「键盘」内置项 → toggle 虚拟键盘面板。 */
    void setVkToggleCallback(Runnable r) {
        vkToggleCallback = r;
    }

    /**
     * 把一段文本送进当前焦点窗口的 guest。
     *
     * <p>两类窗口同一个接缝（{@link GuestBackend#sendText}）：本机 = 剪贴板 + Ctrl+V，
     * 远端 = 服务端 {@code TEXT}（KeyCharacterMap 逐字注入）。真做不到的后端（{@code caps().textInput
     * = false}）在这里就拒绝并说原因，不假装发过。
     */
    void sendTextToFocused(String text) {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        android.util.Log.i("MacDesk", "sendTextToFocused win=" + (w == null ? "null" : w.title)
                + " kind=" + (g == null ? "-" : g.kindName()) + " text=" + text);
        if (g == null) return;
        if (!g.caps().textInput) {
            android.util.Log.i("MacDesk", "sendTextToFocused ok=0 kind=" + g.kindName()
                    + " reason=no_text_channel");
            showHint("这个窗口没有文本输入通道");
            return;
        }
        g.sendText(text);
        showHint("已发送 " + text.length() + " 个字符");
    }

    void attachSurfaceHost(FrameLayout host) {
        this.surfaceHost = host;
    }

    void setImeBottom(int px) {
        int v = Math.max(0, px);
        if (v == imeBottom) return;
        imeBottom = v;
        android.util.Log.i("MacDesk", "IME 高度=" + v);
        layoutChrome();
        invalidate();
    }

    void setSafeInsets(int l, int t, int r, int b) {
        if (insets[0] == l && insets[1] == t && insets[2] == r && insets[3] == b) return;
        insets[0] = l;
        insets[1] = t;
        insets[2] = r;
        insets[3] = b;
        layoutChrome();
        invalidate();
    }

    /** 挖孔/刘海的真实区域（屏幕坐标）。桌面图标只避开它，不整体让位。 */
    private final RectF cutRect = new RectF();

    void setCutoutRect(float l, float t, float r, float b) {
        cutRect.set(l, t, r, b);
        layoutChrome();
        invalidate();
    }

    private float insetL() { return insets[0]; }
    float insetT() { return insets[1]; }
    private float insetR() { return insets[2]; }
    private float insetB() { return insets[3]; }
    private float gestureBottom;            // 全面屏手势区高度（任务栏必须避开）
    private float barInsBottom;             // 任务栏实际使用的底部安全距离
    /**
     * HyperOS `AntiMistakeTouchView` 覆盖的物理底部高度（实测 20px = 10dp）。
     * 任务栏贴底后，手指落在这一带会被厂商防误触吃掉，所以可点内容整体上移这么多。
     * 调试：am broadcast -a com.macwin.app.DEBUG --ef dead_band <dp>
     */
    /**
     * 任务栏底部让位高度。0 = **完全贴底**（用户选定）：
     * 整条任务栏就是屏幕物理最底那条，开始按钮/窗口按钮都压在这条上。
     * 代价：系统手势导航强制区（实测 ~44px）内的**短按**会被系统当成手势起点，
     * 表现为"要点两次/要长按"；这是系统行为，应用侧排不掉。
     * 想避开可设 22~24dp（把可点内容抬到带子之上）：--ef dead_band 24
     */
    private float deadBandDp = 0f;
    /** 有没有输入监视器：有 → 贴底 + 自家判定；没有 → 让位 22dp */
    private long shellSpySeenAt;
    private boolean deadBandAuto = true;

    private boolean spyAvailable() {
        return InputSpyLocal.isLive()
                || SystemClock.uptimeMillis() - shellSpySeenAt < 8000L;
    }

    /** 当前生效的让位高度（dp）。**默认贴底**：自动档就是 0，让位是在控制台里显式选的。 */
    private float deadBandEffectiveDp() {
        return deadBandAuto ? 0f : deadBandDp;
    }

    /** 控制台里显示的那一行 */
    String bottomLabel() {
        if (!deadBandAuto) return deadBandDp <= 0f ? "贴底" : "让位 " + (int) deadBandDp + "dp";
        return spyAvailable() ? "贴底·监视" : "贴底";
    }

    /** 循环切换底部点击策略（不用 adb，直接在控制台上选） */
    /** 记住用户选的底部策略（-1 = 自动） */
    private void saveBottomStrategy() {
        saveConfig();
    }

    private void cycleBottomStrategy() {
        if (deadBandAuto || deadBandDp <= 0f) {
            deadBandAuto = false;
            deadBandDp = 22f;
            showHint("底部策略＝让位 22dp：任务栏仍贴底，可点内容避开系统手势强制区"
                    + "（这台机器上短按最稳）");
        } else if (deadBandDp <= 22f) {
            deadBandDp = 30f;
            showHint("底部策略＝让位 30dp：更保守，彻底躲开边缘误触判定");
        } else {
            deadBandAuto = true;                 // 回到默认：贴底
            showHint("底部策略＝贴底（默认）：任务栏整条压在最底；"
                    + "系统手势强制区内的短按可能被当成手势起点");
        }
        saveBottomStrategy();
        layoutChrome();
        invalidate();
    }

    /** 底部点击的处理方式，给 HUD/提示用 */
    private String bottomModeText() {
        if (!deadBandAuto) return deadBandDp <= 0f ? "贴底" : "手动让位 " + deadBandDp + "dp";
        return spyAvailable() ? "贴底 + 监视器代触发" : "贴底（默认）";
    }

    void setDeadBandDp(float dp) {
        if (dp < 0f) {            // -1 = 回到自动
            deadBandAuto = true;
            saveBottomStrategy();
            layoutChrome();
            invalidate();
            android.util.Log.i("MacDesk", "底部策略=自动 → " + bottomModeText());
            return;
        }
        deadBandDp = dp;
        deadBandAuto = false;      // 显式指定就不再自动选
        saveBottomStrategy();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "底部防误触带=" + dp + "dp → bar=" + taskbar.bar
                + " content=" + taskbar.content);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        layoutChrome();
        if (!sessionRestored) {
            postDelayed(new Runnable() {
                @Override
                public void run() {
                    restoreSession();
                }
            }, 300L);      // 等 App 目录与服务端就绪
        }
    }

    // ------------------------------------------------- 配置与会话持久化

    /** 集中放"系统配置 + 桌面会话"的存储（图标位置仍在 desk_icons） */
    private android.content.SharedPreferences cfg() {
        return getContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    /**
     * per-app **适配策略**（prefs `settings` 的 `app_cfg`，多行 {@code id SEP fit}）。
     * 分辨率与密度不在这里 —— 那是 {@code app_prof}（{@link #loadAppProf}）。
     * key 与会话 id 一致（{@code pkg + "/" + activity}）。
     */
    private final Map<String, float[]> appCfg = new java.util.HashMap<>();

    /** 会话/配置共用的 App id（内置项不走这里）。 */
    private static String appId(String pkg, String activity) {
        return pkg + "/" + (activity == null ? "" : activity);
    }

    /**
     * per-app 配置键。**应用分身**（同一 pkg 在别的 Android 用户里）必须和主用户那份分开存，
     * 所以非 0 用户加 {@code "@uid"} 后缀；user 0 保持旧键，历史配置不用迁移。
     */
    private static String appId(String pkg, String activity, int userId) {
        String base = pkg + "/" + (activity == null ? "" : activity);
        return userId == 0 ? base : base + "@" + userId;
    }

    /** 某个窗口自己的 per-app 配置键（自动带 user）。 */
    private static String appIdOf(MacWindow w) {
        return appId(w.pkg, w.activity, w.userId);
    }

    private void loadAppCfg() {
        appCfg.clear();
        // 迁捙：旧版 app_cfg 的 [1] 是“跟随窗口 vs 保持比例”的 1:1 旧语义（窗口拉大就拉大 VD）。
        // 新模型下 1:1 已不存在（VD = 档案 × k，屏幕缩放 s 恒定），旧值会把内容区拉成
        // 窗口的怪比例（实测：718×980 的窗口 → VD 1436×1959）。所以一次性作废旧表。
        int ver = cfg().getInt("app_cfg_ver", 1);
        if (ver < 2) {
            cfg().edit().remove("app_cfg").putInt("app_cfg_ver", 2).apply();
            android.util.Log.i("MacDesk", "app_cfg 已作废（旧 1:1 语义），全部回默认：保持档案比例");
            return;
        }
        String raw = cfg().getString("app_cfg", "");
        if (raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            String[] f = line.split(SEP);
            if (f.length < 3) continue;
            try {
                float rot = f.length > 3 ? Float.parseFloat(f[3]) : -1f;
                float strict = f.length > 4 ? Float.parseFloat(f[4]) : 0f;
                float zoom = f.length > 5 ? Float.parseFloat(f[5]) : 100f;
                // 列定义（0 基）：0=固定0 1=保持比例 2=方向 3=锁定分辨率 4=缩放% 5=鼠标档
                //   6=右键行为 7=键盘档 —— 旧行缺 6/7 列就用默认 0（旧配置不能崩）
                float mouse = f.length > 6 ? Float.parseFloat(f[6]) : 0f;   // 0=触摸 1=注入鼠标 2=真鼠标
                float right = f.length > 7 ? Float.parseFloat(f[7]) : 0f;   // 0=返回 1=穿透
                float key = f.length > 8 ? Float.parseFloat(f[8]) : 0f;     // 0=注入 1=uhid
                // 第 9 列 = 右上角三颗状态键的开关掩码（位 0/1/2 = −/□/✕）。老行没有这列 → 三颗全开
                // 第 3 位是已删除的「⌨」键（历史遗留）→ 读进来就掩掉，免得日志里满天飞 chrome=15
                float chrome = (f.length > 9 ? (int) Float.parseFloat(f[9])
                        : MacWindow.CHROME_ALL) & MacWindow.CHROME_ALL;
                appCfg.put(f[0], new float[]{Float.parseFloat(f[1]), Float.parseFloat(f[2]),
                        rot, strict, zoom, mouse, right, key, chrome});
            } catch (Throwable t) {
                android.util.Log.w("MacDesk", "app_cfg 行解析失败: " + line, t);
            }
        }
        android.util.Log.i("MacDesk", "app_cfg 已加载 n=" + appCfg.size());
    }

    /**
     * 把整张 app_cfg 表写回 prefs（行数很少，apply() 是异步的）。
     *
     * <p>以前每个保存点各自手写一遍列，新增一列要改 3 处、漏一处就把别人的列清零。
     * 现在只有这一处拼串：**列顺序** = [1]适配 [2]方向 [3]锁定分辨率 [4]缩放% [5]鼠标档
     * [6]右键 [7]键盘档 [8]窗口按钮掩码。
     */
    private void writeAppCfg() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, float[]> e : appCfg.entrySet()) {
            float[] v = e.getValue();
            sb.append(e.getKey()).append(SEP)
                    .append(f2(v.length > 0 ? v[0] : 0f)).append(SEP)
                    .append(Math.round(v.length > 1 ? v[1] : 1f)).append(SEP)
                    .append(v.length > 2 ? Math.round(v[2]) : -1).append(SEP)
                    .append(v.length > 3 ? Math.round(v[3]) : 0).append(SEP)
                    .append(v.length > 4 ? Math.round(v[4]) : 100).append(SEP)
                    .append(v.length > 5 ? Math.round(v[5]) : 0).append(SEP)
                    .append(v.length > 6 ? Math.round(v[6]) : 0).append(SEP)
                    .append(v.length > 7 ? Math.round(v[7]) : 0).append(SEP)
                    .append(v.length > 8 ? Math.round(v[8]) : MacWindow.CHROME_ALL)
                    .append('\n');
        }
        cfg().edit().putString("app_cfg", sb.toString()).apply();
    }

    /**
     * 某个窗口的配置键（{@code app_cfg} 那一行）。<b>本机与远端必须分开</b>（spec §3-T02.7）：
     * 同一台手机上本机开着的"计算器"和远端设备上的"计算器"是两块完全不同的屏，
     * 用同一把 {@code pkg/activity} 键会让远端的一次操作把本机那行的 zoom/锁定分辨率改掉（实测踩过）。
     *
     * <p>远端用设备维度键 {@code pkg/activity@#device}：仍是同一张表（省一套读写），
     * 但与本机的行**互不影响**，本机的键一个字节都不动。
     */
    private String cfgIdOf(MacWindow w, GuestBackend g) {
        RemoteWindow rw = remoteOf(g);
        if (rw != null) return remoteCfgId(rw.app.pkg, rw.app.activity, rw.device);
        return appIdOf(w);
    }

    /**
     * 面板里改过的 per-app 配置落盘（**唯一出口**）：本机写 {@code pkg/activity}，
     * 远端写设备维度键，两边不会互相踩。
     */
    private void saveGuestCfg(MacWindow w, GuestBackend g, String why) {
        if (w == null || g == null) return;
        String id = cfgIdOf(w, g);
        saveAppCfg(g, id);
        android.util.Log.i("MacDesk", "app_cfg 保存 why=" + why + " win=" + w.title
                + " kind=" + g.kindName() + " id=" + id);
    }

    /** 适配策略变了就重写整张表（本机/远端同一个实现：这两类后端的这些列语义已经完全一致）。 */
    private void saveAppCfg(GuestBackend g, String id) {
        if (g == null || id == null) return;
        // 旧版本的 [0] 是缩放百分比，现在保留 0 位并固定为 0（只剩 [1] = 适配）
        float rot = -1f, chrome = MacWindow.CHROME_ALL;
        float[] prev = appCfg.get(id);
        if (prev != null && prev.length > 2) rot = prev[2];
        if (prev != null && prev.length > 8) chrome = prev[8];
        // ★ 2026-11-26 修：锁定分辨率（第 4 列）原来**只保留旧值、从不写入当前值**
        //   （`strict = prev[3]`），于是面板里一开一关都存不进去 —— 重启后永远回到 0。
        //   现在直接写 g.strictRes()。
        float schemeCode = 0f;
        for (int i = 0; i < MOUSE_SCHEME_VALUES.length; i++) {
            if (MOUSE_SCHEME_VALUES[i].equals(g.mouseScheme())) schemeCode = i;
        }
        appCfg.put(id, new float[]{0f, g.fitAspect() ? 1f : 0f, rot,
                g.strictRes() ? 1f : 0f,
                g.zoomPct(), g.mouseMode(), g.rightClick(), g.keyMode(), chrome,
                schemeCode});
        writeAppCfg();
        android.util.Log.i("MacDesk", "app_cfg 已保存 id=" + id + " kind=" + g.kindName()
                + " fit=" + g.fitAspect() + " strict=" + g.strictRes()
                + " zoom=" + g.zoomPct() + " mouse=" + g.mouseMode()
                + " right=" + g.rightClick() + " key=" + g.keyMode()
                + " chrome=" + (int) chrome);
    }

    /**
     * 单独保存"右上角三颗状态键"的开关（per-app）。
     * 关掉的键既**不画**也**不吃点击**（几何为空），剩下的自动靠右收紧。
     *
     * <p>远端窗口也落盘（spec §3-T02.5），但用**设备维度键**（{@link #cfgIdOf}）：
     * 状态键是窗口外观，属于用户偏好；用本机那把键写就会把本机同一个 App 的三颗键改掉。
     */
    private void saveAppCfgChrome(MacWindow w) {
        if (w == null || w.pkg == null) return;
        saveAppCfgChromeFor(cfgIdOf(w, guest(w)), w.chromeMask, w);
    }

    /** 按 id 存窗口按钮掩码（自检也要用它做一次"存→读"往返验证，所以单独抽出来）。 */
    private void saveAppCfgChromeFor(String id, int mask, MacWindow w) {
        ensureAppCfgRow(w, id);
        float[] v = appCfg.get(id);
        if (v == null || v.length < 9) return;
        v[8] = mask;
        writeAppCfg();
        android.util.Log.i("MacDesk", "app_cfg 窗口按钮已保存 id=" + id + " chrome=" + mask
                + "（位0=最小化 位1=最大化 位2=关闭）");
    }

    /** 没有历史行时先补一行默认值，保证后续按索引改列不会越界。 */
    private void ensureAppCfgRow(MacWindow w, String id) {
        float[] v = appCfg.get(id);
        if (v != null && v.length >= 9) return;
        // ★ 渲染缩放这一列不能凭空写 100：spec §8.1 之后**开窗就按这一列算 VD**（vd = 槽位/zoom），
        //   写成 100 会让一个 50% 的窗口下次开成 vd=槽位/1.0（再被 clamp 到 1600 边 → 实际只有 ~60%，
        //   像素面积翻 4 倍）。没历史行就取**后端现值**（本机/远端都一样）。
        GuestBackend g = guest(w);
        float fit = 1f, rot = -1f, strict = 0f, zoom = GuestBackend.ZOOM_DEFAULT,
                mouse = 0f, right = 0f, key = 0f;
        if (g != null) {
            fit = g.fitAspect() ? 1f : 0f;
            strict = g.strictRes() ? 1f : 0f;
            zoom = g.zoomPct();
            mouse = g.mouseMode();
            right = g.rightClick();
            key = g.keyMode();
        }
        if (v != null) {
            if (v.length > 1) fit = v[1];
            if (v.length > 2) rot = v[2];
            if (v.length > 3) strict = v[3];
            if (v.length > 4) zoom = v[4];
            if (v.length > 5) mouse = v[5];
            if (v.length > 6) right = v[6];
            if (v.length > 7) key = v[7];
        }
        appCfg.put(id, new float[]{0f, fit, rot, strict, zoom, mouse, right, key,
                w == null ? MacWindow.CHROME_ALL : w.chromeMask});
    }

    /** 单独保存某个 App 的方向选择（-1/0/1），不影响其它列。 */
    private void saveAppCfgRotation(MacWindow w, int mode) {
        if (w == null || w.pkg == null) return;
        // ★ 远端窗口必须写**设备维度键**（{@link #cfgIdOf}）：方向三档对远端刚开放（spec §8.2），
        //   写本机 pkg 键会把这个窗口的方向污染给同包的本机 App（验收 A6 跨污染）。
        GuestBackend g = guest(w);
        String id = g != null ? cfgIdOf(w, g) : appIdOf(w);
        float[] prev = appCfg.get(id);
        // ★ 没有历史行时**按后端现值补齐其它列**（照 {@code saveAppCfg} 的写法），而不是写常量：
        //   原实现把 zoom 写成 100，而 §8.1 之后这一列**开窗就用来算 VD** —— 用户在一个没有配置行的
        //   远端窗口上点一次「方向」（或关一颗状态键 → ensureAppCfgRow）就把 50% 改成 100%，
        //   下次开窗 VD 直接按 1.0 算（被 clamp 后实际缩放只有 ~60%，验收 A9 必挂）。
        float fit, strict, zoom, mouse, right, key;
        if (prev != null) {
            fit = prev.length > 1 ? prev[1] : 1f;
            strict = prev.length > 3 ? prev[3] : 0f;
            zoom = prev.length > 4 ? prev[4] : GuestBackend.ZOOM_DEFAULT;
            mouse = prev.length > 5 ? prev[5] : 0f;
            right = prev.length > 6 ? prev[6] : 0f;
            key = prev.length > 7 ? prev[7] : 0f;
        } else if (g != null) {
            fit = g.fitAspect() ? 1f : 0f;
            strict = g.strictRes() ? 1f : 0f;
            zoom = g.zoomPct();
            mouse = g.mouseMode();
            right = g.rightClick();
            key = g.keyMode();
        } else {
            fit = 1f;
            strict = 0f;
            zoom = GuestBackend.ZOOM_DEFAULT;
            mouse = 0f;
            right = 0f;
            key = 0f;
        }
        float chrome = (prev != null && prev.length > 8) ? prev[8] : MacWindow.CHROME_ALL;
        appCfg.put(id, new float[]{0f, fit, mode, strict, zoom, mouse, right, key, chrome});
        writeAppCfg();
        android.util.Log.i("MacDesk", "app_cfg 方向已保存 id=" + id + " rot=" + mode
                // 键名用 zoom_pct=（不是 zoom=）：A6 对账拿 “zoom=” grep 本机行的缩放，
                // 这行说的是另一把（设备维度）键，别让两边混进同一条 grep 里。
                + " zoom_pct=" + Math.round(zoom) + "%");
    }

    /** 关窗是否"挂起保留"（默认关 = 真关，释放虚拟屏与内存）。 */
    private static boolean suspendOnClose() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            get.setAccessible(true);
            Object r = get.invoke(null, "debug.macdesk.suspend_on_close", "0");
            return "1".equals(String.valueOf(r).trim());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 每 App 上次的**窗口几何**（按屏幕比例存：l,t,w,h 都是 0..1）。
     *
     * <p>为什么要单独记：用户定稿"关窗就不保留（释放资源）"，但再打开同一个 App 时必须回到
     * 上次的位置和大小。挂在 app_cfg 的列上会让那张表越来越难读，所以单独一张
     * {@code app_geom}（一行一个 id）。
     */
    private final Map<String, float[]> appGeom = new java.util.HashMap<>();

    /** 会话/几何一起落盘（节流见 saveSession）；这里只拼串，不判断频率。 */
    private void writeAppGeom() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, float[]> e : appGeom.entrySet()) {
            float[] v = e.getValue();
            if (v == null || v.length < 4) continue;
            sb.append(e.getKey()).append('\t')
                    .append(f2(v[0])).append('\t')
                    .append(f2(v[1])).append('\t')
                    .append(f2(v[2])).append('\t')
                    .append(f2(v[3])).append('\n');
        }
        cfg().edit().putString("app_geom", sb.toString()).apply();
    }

    private void loadAppGeom() {
        appGeom.clear();
        String raw = cfg().getString("app_geom", "");
        if (raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 5) continue;
            try {
                appGeom.put(f[0], new float[]{Float.parseFloat(f[1]), Float.parseFloat(f[2]),
                        Float.parseFloat(f[3]), Float.parseFloat(f[4])});
            } catch (Throwable ignore) {
            }
        }
        android.util.Log.i("MacDesk", "app_geom 已加载 n=" + appGeom.size());
    }

    private boolean sessionEnabled = true;
    private boolean sessionRestored;
    private String lastSessionSig = "\u0000";     // 变化检测
    /**
     * 会话落盘节流：两次写盘至少间隔 {@link #SESSION_MIN_INTERVAL_MS}。
     *
     * <p>用户明确要求"记录频率别影响性能和寿命"：拖窗口时签名每帧都在变，如果每次变都写
     * SharedPreferences，就是持续写 flash。这里做成：① 变化后延迟 700ms 才写（拖拽停顿才落盘）；
     * ② 两次写盘强制间隔 ≥3s（拖拽一秒钟内最多写一次）；③ `apply()` 异步，不阻塞主线程。
     */
    private static final long SESSION_MIN_INTERVAL_MS = 3000L;
    private long lastSessionWriteAt;
    private int sessionWrites;
    private final Runnable saveSession = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            long wait = SESSION_MIN_INTERVAL_MS - (now - lastSessionWriteAt);
            if (wait > 0L && lastSessionWriteAt > 0L) {
                removeCallbacks(saveSession);
                postDelayed(saveSession, wait);
                return;
            }
            writeSession();
        }
    };

    private void loadConfig() {
        android.content.SharedPreferences p = cfg();
        taskbar.sizeIndex = Math.max(0, Math.min(Taskbar.SIZES_DP.length - 1,
                p.getInt("bar_size", 1)));
        barPinned = p.getBoolean("bar_pinned", false);
        sessionEnabled = p.getBoolean("session_restore", true);
        float band = p.getFloat("bottom_band_dp", -1f);
        if (band < 0f) {
            deadBandAuto = true;
        } else {
            deadBandAuto = false;
            deadBandDp = band;
        }
        inputDiag = p.getBoolean("input_diag", false);
        wheelNatural = p.getBoolean("wheel_natural", false);
        // 任务栏按钮顺序与"固定"（按包名/标题记，重启后位置不跳）
        taskbar.orderKeys.clear();
        for (String k : splitKeys(p.getString("bar_order", ""))) taskbar.orderKeys.add(k);
        taskbar.pinnedKeys.clear();
        for (String k : splitKeys(p.getString("bar_pinned_keys", ""))) taskbar.pinnedKeys.add(k);
        vdBudgetOverridePx = (long) p.getFloat("vd_budget_mp", 0f) * 1_000_000L;
        autoFullscreenOnLand = p.getBoolean("auto_fullscreen_land", false);
        encBitrateKbps = p.getInt("enc_bitrate_kbps", 0);
        encBufferFrames = p.getInt("enc_buffer_frames", 0);
        frameTransport = TRANSPORT_IMAGE.equals(p.getString(PREF_TRANSPORT, TRANSPORT_SURFACE))
                ? TRANSPORT_IMAGE : TRANSPORT_SURFACE;
        loadAppCfg();
        loadAppProf();
        loadAppGeom();
    }

    /** 任何配置开关一变就调用（写盘很便宜，apply() 是异步的） */
    private void saveConfig() {
        cfg().edit()
                .putInt("bar_size", taskbar.sizeIndex)
                .putBoolean("bar_pinned", barPinned)
                .putBoolean("session_restore", sessionEnabled)
                .putFloat("bottom_band_dp", deadBandAuto ? -1f : deadBandDp)
                .putBoolean("input_diag", inputDiag)
                .putBoolean("wheel_natural", wheelNatural)
                .putBoolean("auto_fullscreen_land", autoFullscreenOnLand)
                .putString("bar_order", joinKeys(taskbar.orderKeys))
                .putString("bar_pinned_keys", joinKeys(taskbar.pinnedKeys))
                .putFloat("vd_budget_mp", vdBudgetOverridePx / 1_000_000f)
                .putInt("enc_bitrate_kbps", encBitrateKbps)
                .putInt("enc_buffer_frames", encBufferFrames)
                .apply();
    }

    /** 用 '\u0001' 拼接/拆分 key 列表（和图标持久化一样的做法）。 */
    private static String joinKeys(java.util.Collection<String> keys) {
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            if (k == null || k.isEmpty()) continue;
            sb.append(k).append('\u0001');
        }
        return sb.toString();
    }

    private static java.util.List<String> splitKeys(String raw) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String k : raw.split("\u0001")) {
            if (!k.isEmpty()) out.add(k);
        }
        return out;
    }

    /**
     * 会话签名：窗口集合 / 几何 / 全屏 / 挂起态 / 缩放 任一变了就变。
     *
     * <p>★ 2026-11-25：**挂起窗（=关掉的窗口）也要进签名**。以前这里 `suspended` 直接跳过，
     * 于是"关掉一个窗口"根本不会触发落盘，下次启动那个窗口就凭空消失 —— 用户报的
     * "关掉窗口就当成退出了"就是这么来的。
     */
    private String sessionSig() {
        StringBuilder sb = new StringBuilder();
        for (MacWindow w : windows) {
            if (w.closing) continue;
            VirtualAppDisplay g = guestOf(w);
            sb.append(w.pkg).append(',').append(w.title).append(',')
                    .append(w.maximized ? 1 : 0).append(',')
                    .append(w.suspended ? 1 : 0).append(',')
                    .append((int) w.target.left).append(',')
                    .append((int) w.target.top).append(',')
                    .append((int) w.target.width()).append(',')
                    .append((int) w.target.height()).append(',')
                    .append(g == null ? 0 : g.dpi()).append(',')
                    .append(g == null ? 0 : g.zoomPct()).append(';');
        }
        return sb.toString();
    }

    /** 每秒由 clockTick 调一次：签名变了就延迟落盘（拖窗口时不会写爆磁盘） */
    private void watchSession() {
        if (!sessionEnabled || !sessionRestored) return;
        String sig = sessionSig();
        if (sig.equals(lastSessionSig)) return;
        lastSessionSig = sig;
        removeCallbacks(saveSession);
        postDelayed(saveSession, 700L);
    }

    /** 把当前注入模式广播给所有活着的 guest 连接（A/B 测试用） */
    void refreshGuestsAsync() {
        boolean v = GuestServerProcess.touchAsync;
        for (VirtualAppDisplay g : localGuests()) {
            g.sendAsyncMode(v);
        }
        android.util.Log.i("MacDesk", "注入模式=" + (v ? "异步直通" : "同步等待"));
        showHint(v ? "触摸：异步直通（灵敏）" : "触摸：同步等待（对比用）");
    }

    /** 调试：清掉上次会话（下次启动不恢复窗口） */
    /**
     * 调试：把**输入状态机**的关键变量打成一行。
     *
     * <p>为什么需要：用户报"用久了之后所有窗口都拖不动角、重启才好" —— 这类"全局锁死"用几何
     * 日志看不出来，因为窗口几何完全正常，坏的是 {@link #mode} 之类的状态。双击这个 dump
     * 能一眼看出是哪个状态位卡住了（尤其是 mode 与 active/sliderPanel 不一致）。
     */
    void dumpInputState() {
        android.util.Log.i("MacDesk", "STATE mode=" + modeName(mode)
                + " active=" + (active == null ? "-" : active.title)
                + " touchGuest=" + (touchGuest != null ? title(touchWindow) : "-")
                + " resizeCorner=" + resizeCorner
                + " slider=" + (sliderPanel == null ? "-" : (sliderPanel == appPanel ? "app" : "tray"))
                + "/" + sliderRow
                + " titlePending=" + (titlePending == null ? "-" : titlePending.title)
                + " upDone=" + upDone
                + " pressedBtn=" + (pressedWindowBtn == null ? "-" : pressedWindowBtn.title)
                + " appPanel=" + appPanel.open + " trayPanel=" + trayPanel.open
                + " menu=" + taskbar.menuOpen
                + " suppressMs=" + (suppressUntil - SystemClock.uptimeMillis())
                + " winMenu=" + winMenu.open
                + " windows=" + windows.size() + " suspended=" + suspendedWindows.size());
    }

    /** 调试：对每个窗口的四个角做**命中自检**（不打触摸，纯函数调用）。 */
    void resizeProbe() {
        if (windows.isEmpty()) {
            android.util.Log.i("MacDesk", "RPROBE 没有窗口");
            return;
        }
        for (MacWindow w : windows) {
            android.util.Log.i("MacDesk", "RPROBE " + w.title
                    + " max=" + (w.maximized ? 1 : 0) + " susp=" + (w.suspended ? 1 : 0)
                    + " closing=" + (w.closing ? 1 : 0)
                    + " open=" + String.format(java.util.Locale.US, "%.3f", w.open)
                    + " min=" + String.format(java.util.Locale.US, "%.3f", w.minimize)
                    + " anim=" + (int) w.anim.left + "," + (int) w.anim.top + ","
                    + (int) w.anim.right + "," + (int) w.anim.bottom
                    + " target=" + (int) w.target.left + "," + (int) w.target.top + ","
                    + (int) w.target.right + "," + (int) w.target.bottom
                    + " TL=" + w.resizeCorner(w.anim.left + 2, w.anim.top + 2, ui)
                    + " TR=" + w.resizeCorner(w.anim.right - 3, w.anim.top + 2, ui)
                    + " BL=" + w.resizeCorner(w.anim.left + 2, w.anim.bottom - 3, ui)
                    + " BR=" + w.resizeCorner(w.anim.right - 3, w.anim.bottom - 3, ui));
        }
    }

    private static String title(MacWindow w) {
        return w == null ? "-" : w.title;
    }

    private static String modeName(int m) {
        switch (m) {
            case MODE_IDLE: return "IDLE";
            case MODE_DRAG: return "DRAG";
            case MODE_RESIZE: return "RESIZE";
            case MODE_PRESS_LIGHT: return "PRESS_LIGHT";
            case MODE_GUEST_TOUCH: return "GUEST_TOUCH";
            case MODE_MENU_SCROLL: return "MENU_SCROLL";
            case MODE_DESK_ICON: return "DESK_ICON";
            case MODE_DESK_DRAG: return "DESK_DRAG";
            case MODE_MENU_DRAG: return "MENU_DRAG";
            case MODE_SUPPRESSED: return "SUPPRESSED";
            case MODE_TITLE_PENDING: return "TITLE_PENDING";
            case MODE_RESIZE_PENDING: return "RESIZE_PENDING";
            case MODE_BAR_PENDING: return "BAR_PENDING";
            case MODE_BAR_DRAG: return "BAR_DRAG";
            default: return String.valueOf(m);
        }
    }

    /** 调试：把所有窗口的几何打成一行日志（log 断言用，不必截图）。 */
    void dumpWindows() {
        for (MacWindow w : windows) {
            // 屏规格一律读**后端**（本机 VD / 远端对端 VD 都有）；档案/缩放这些本机专有项才用 g
            GuestBackend b = guest(w);
            VirtualAppDisplay g = localOf(b);
            RemoteWindow rw0 = remoteOf(b);
            android.util.Log.i("MacDesk", "WIN title=" + w.title
                    + " kind=" + (b == null ? "-" : b.kindName())
                    // rot = 当前生效的旋转（远端来自 peerRot 轮询）：A10 的"窗口真的跟着转"靠这一位对账
                    + " rot=" + w.rot
                    + " anim=" + (int) w.anim.left + "," + (int) w.anim.top + ","
                    + (int) w.anim.right + "," + (int) w.anim.bottom
                    + " slot=" + (int) w.slot.left + "," + (int) w.slot.top + ","
                    + (int) w.slot.right + "," + (int) w.slot.bottom
                    + " slotPx=" + Math.round(w.slot.width()) + "x" + Math.round(w.slot.height())
                    + " vd=" + (b == null ? "-" : b.vdW() + "x" + b.vdH() + "@" + b.dpi())
                    + " prof=" + (g != null ? g.profile().toString()
                            : (rw0 != null && rw0.profileForDump() != null
                                    ? rw0.profileForDump().toString() : "-"))
                    + " dp=" + (g == null ? "-" : g.profile().dpW() + "x" + g.profile().dpH())
                    // effDp = **实际生效**的逻辑空间（= VD像素 × 160 / 当前dpi），profile.dp 只是档案
                    + " effDp=" + (b == null ? "-"
                    : Math.round(b.vdW() * 160f / Math.max(1, b.dpi()))
                    + "x" + Math.round(b.vdH() * 160f / Math.max(1, b.dpi())))
                    // zoom/eff/capped/strict/fit 一律读**后端**（b），不再只读本机 VirtualAppDisplay：
                    // 远端窗口这几项以前在 dump 里全是 "-"，parity 逐项对比根本没法对账。
                    + " zoom=" + (b == null ? "-" : b.zoomPct() + "%")
                    + "/eff" + (b == null ? "-" : b.effectiveZoom() + "%")
                    + "/act" + (b == null ? "-" : b.actualZoomPct() + "%")
                    + " s=" + (b == null || b.vdW() <= 0 ? "-"
                    : String.format(java.util.Locale.US, "%.3f", w.slot.width() / b.vdW()))
                    // capped=1 → 虚拟屏已被主屏像素预算削过（窗口再大只是放大，不再加内部像素）
                    + " capped=" + (b == null ? "-" : (b.capped() ? 1 : 0))
                    + " budget=" + (g == null ? "-"
                    : String.format(java.util.Locale.US, "%.2fM",
                    (float) getWidth() * getHeight() / 1_000_000f))
                    + " fit=" + (b == null ? "-" : (b.fitAspect() ? 1 : 0))
                    // fillMode 也必须打出来：它是"铺满裁切"这个远端专有开关，会**覆盖** fit 的显示口径，
                    // 不出现在 dump 里就会变成"两边都写着 fit=1，画面却不一样"的悬案。
                    + " fillmode=" + (rw0 == null ? "-" : RemoteWindow.fillName(rw0.fillMode))
                    // strict = 锁定分辨率（per-app，app_cfg 第 4 列）。放在 dump 里才能验证"存/读"往返
                    + " strict=" + (b == null ? "-" : (b.strictRes() ? 1 : 0))
                    + " pkg=" + w.pkg
                    + " max=" + (w.maximized ? 1 : 0) + " closing=" + (w.closing ? 1 : 0)
                    + " minimize=" + String.format(java.util.Locale.US, "%.3f", w.minimize)
                    + " alpha=" + w.computeFrame(new RectF())
                    + " suspended=" + (w.suspended ? 1 : 0)
                    // chrome=右上角三颗状态键的掩码（7=全开；位0=− 位1=□ 位2=✕）
                    + " chrome=" + w.chromeMask
                    + " barBtn=" + rect(taskbar.buttons.get(w)));
        }
        android.util.Log.i("MacDesk", "SUSPENDED n=" + suspendedWindows.size() + " keys="
                + suspendedWindows.keySet() + " max=" + MAX_SUSPENDED);
    }

    /** 调试：直接给焦点窗口的虚拟屏下发几何（实验用，绕过档案×k 的换算）。 */
    void forceVd(String spec) {
        MacWindow w = focusedWindow();
        VirtualAppDisplay g = (w == null) ? null : guestOf(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "调试强制几何：没有 guest 窗口");
            return;
        }
        ScreenProfile p = ScreenProfile.parse(spec);
        if (p == null) {
            android.util.Log.w("MacDesk", "调试强制几何：解析失败 " + spec);
            return;
        }
        g.requestGeometry(p.w, p.h, p.dpi);
        g.setDragging(true);          // 跳过去抖
        g.tick(android.os.SystemClock.elapsedRealtime());
        g.setDragging(false);
        android.util.Log.i("MacDesk", "调试强制几何 win=" + w.title + " -> " + p);
        invalidate();
    }

    /** 调试：设置焦点窗口的「输入方式」0=触摸 1=注入鼠标 2=真鼠标（adb 驱动测试用）。 */
    void setMouseModeFocused(int mode) {
        MacWindow w = focusedWindow();
        VirtualAppDisplay g = (w == null) ? null : guestOf(w);
        if (w == null) {
            android.util.Log.w("MacDesk", "输入方式调试：没有 guest 窗口");
            return;
        }
        if (g == null) {
            // 远端窗口：同一条概念走后端自己的入口（RemoteWindow.setMouseMode），
            // 不写 app_cfg —— 远端窗口没有本机服务端字段，那个档案对它无意义。
            RemoteWindow rw = remoteOf(guest(w));
            if (rw == null) {
                android.util.Log.w("MacDesk", "输入方式调试：没有 guest 窗口");
                return;
            }
            rw.setMouseMode(mode);
            android.util.Log.i("MacDesk", "输入方式调试 kind=remote win=" + w.title + " -> "
                    + MouseBind.mouseModeName(rw.mouseMode()) + " mode=" + rw.mouseMode());
            invalidate();
            return;
        }
        g.setMouseMode(mode);
        saveAppCfg(g, appIdOf(w));
        android.util.Log.i("MacDesk", "输入方式调试 win=" + w.title + " -> "
                + MouseBind.mouseModeName(g.mouseMode()) + " mode=" + g.mouseMode());
        invalidate();
    }

    /** 调试：设置焦点窗口的右键行为 0=返回 1=穿透给 App。 */
    void setRightClickFocused(int mode) {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "右键行为调试：没有 guest 窗口");
            return;
        }
        g.setRightClick(mode);
        saveGuestCfg(w, g, "right");
        android.util.Log.i("MacDesk", "右键行为调试 win=" + w.title + " kind=" + g.kindName()
                + " -> right=" + g.rightClick());
        invalidate();
    }

    /** 调试：设置焦点窗口的键盘通道 0=注入 1=uhid 真键盘。 */
    void setKeyModeFocused(int mode) {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "键盘通道调试：没有 guest 窗口");
            return;
        }
        // 远端没有 uhid 键盘（caps.uhidKb=0）：此时“说两句就好”，不假装生效
        if (mode == 1 && !g.caps().uhidKeyboard) {
            android.util.Log.w("MacDesk", "键盘通道调试：该后端没有 uhid 键盘 kind="
                    + g.kindName() + "（恒为注入），忽略");
            return;
        }
        g.setKeyMode(mode);
        saveGuestCfg(w, g, "key");
        android.util.Log.i("MacDesk", "键盘通道调试 win=" + w.title + " kind=" + g.kindName()
                + " mode=" + g.keyMode());
        invalidate();
    }

    /** 调试：固定/取消固定焦点窗口（验证"固定到任务栏"是否持久化）。 */
    void togglePinFocused() {
        MacWindow w = focusedWindow();
        if (w == null) {
            android.util.Log.w("MacDesk", "pin: 没有焦点窗口");
            return;
        }
        taskbar.setPinned(w, !taskbar.pinned.contains(w));
        saveConfig();
        android.util.Log.i("MacDesk", "pin win=" + w.title + " -> "
                + (taskbar.pinned.contains(w) ? "已固定" : "取消固定")
                + " keys=" + taskbar.pinnedKeys);
        invalidate();
    }

    /** 调试：设置焦点窗口的渲染缩放百分比（adb 驱动测试用）。 */
    /**
     * 设置远端画面码率（kbps，0 = 自动）：面板「画面码率」与调试广播的**唯一落地口**。
     *
     * <p>落到所有已打开的远端窗口（每块屏一只编码器，用户调的是这台 TV 整体画质），
     * 并记进 prefs 供下次开窗时由 {@link #applyEncoderTuning} 重放 —— 否则重开窗口会静默回到自动档，
     * 用户会以为"设置丢了"。
     */
    void setEncoderBitrateKbps(int kbps) {
        int v = kbps <= 0 ? 0 : Math.max(1500, Math.min(12000, kbps));
        encBitrateKbps = v;
        saveConfig();
        int n = 0;
        for (MacWindow w : windows) {
            RemoteWindow rw = remoteOf(guest(w));
            if (rw == null) continue;
            rw.setVideoBitrateBps(v == 0 ? 0 : v * 1000);
            n++;
        }
        android.util.Log.i("MacDesk", "画面码率 -> " + (v == 0 ? "自动" : v + "kbps")
                + " 已下发 windows=" + n);
        showHint(v == 0 ? "画面码率：自动（按分辨率）" : "画面码率：" + (v / 1000) + " Mbps");
        invalidate();
    }

    /** 设置设备侧视频出口缓冲帧数（0 = 自动/2 帧）：面板「画面缓冲」与调试广播的唯一落地口。 */
    void setEncoderBufferFrames(int frames) {
        int v = frames <= 0 ? 0 : Math.max(1, Math.min(8, frames));
        encBufferFrames = v;
        saveConfig();
        int n = 0;
        for (MacWindow w : windows) {
            RemoteWindow rw = remoteOf(guest(w));
            if (rw == null) continue;
            rw.setVideoBufferFrames(v == 0 ? 2 : v);
            n++;
        }
        android.util.Log.i("MacDesk", "画面缓冲 -> " + (v == 0 ? "自动(2帧)" : v + "帧")
                + " 已下发 windows=" + n);
        showHint(v == 0 ? "画面缓冲：自动（2 帧）" : "画面缓冲：" + v + " 帧");
        invalidate();
    }

    /** 新窗口/重连后重放码率与缓冲设置（不重放就等于用户设置静默丢失）。 */
    void applyEncoderTuning(RemoteWindow rw) {
        if (rw == null) return;
        if (encBitrateKbps > 0) rw.setVideoBitrateBps(encBitrateKbps * 1000);
        if (encBufferFrames > 0) rw.setVideoBufferFrames(encBufferFrames);
        if (encBitrateKbps > 0 || encBufferFrames > 0) {
            android.util.Log.i("MacDesk", "画面调参重放 win=" + rw.winId
                    + " bitrate=" + (encBitrateKbps == 0 ? "自动" : encBitrateKbps + "kbps")
                    + " buffer=" + (encBufferFrames == 0 ? "自动" : encBufferFrames + "帧"));
        }
    }

    /** 调试入口：改变焦点远端窗口的编码码率（kbps）；等价于面板「画面码率」。 */
    void setRemoteVideoBitrateFocused(int kbps) {
        if (remoteOf(guest(focusedWindow())) == null) {
            android.util.Log.w("MacDesk", "video bitrate 调试：焦点不是远端窗口");
            return;
        }
        setEncoderBitrateKbps(kbps);
    }

    /** 调试入口：改变设备侧视频出口缓冲帧数；等价于面板「画面缓冲」。 */
    void setRemoteVideoBufferFocused(int frames) {
        if (remoteOf(guest(focusedWindow())) == null) {
            android.util.Log.w("MacDesk", "video buffer 调试：焦点不是远端窗口");
            return;
        }
        setEncoderBufferFrames(frames);
    }

    void setZoomFocused(int pct) {
        MacWindow w = focusedWindow();
        // ★ 2026-11-28：走 GuestBackend（不再只认本机）—— 远端窗口的渲染缩放本轮已接上
        //   （VD = 槽位/zoom，选中即生效），调试入口必须与面板同一条链，否则自动化测不到。
        GuestBackend g = guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "zoom 调试：没有 guest 窗口");
            return;
        }
        g.setZoomPct(pct);
        saveGuestCfg(w, g, "zoom");
        android.util.Log.i("MacDesk", "zoom 调试 win=" + w.title + " kind=" + g.kindName()
                + " -> " + g.zoomPct() + "%");
        invalidate();
    }

    /**
     * 调试：覆盖虚拟屏的像素预算（单位：百万像素）。
     *
     * <p>为了能 A/B 验证"封顶到底省了多少"：`--ef vd_budget_mp 12` 相当于关掉封顶（旧行为），
     * `--ef vd_budget_mp 0` 回到正常（= 主屏实际像素）。
     */
    private long vdBudgetOverridePx;

    void setVdBudgetMp(float mp) {
        vdBudgetOverridePx = mp > 0f ? (long) (mp * 1_000_000f) : 0L;
        saveConfig();          // 像素预算也要持久化（重启后 A/B 条件不变）
        android.util.Log.i("MacDesk", "像素预算覆盖=" + (vdBudgetOverridePx <= 0
                ? "主屏 " + getWidth() + "x" + getHeight()
                : String.format(java.util.Locale.US, "%.2fMpx", mp)));
        for (VirtualAppDisplay g : localGuests()) {
            g.setPixelBudgetPx(budgetPx());
        }
        invalidate();
    }

    /** 当前生效的像素预算（px）：手动覆盖优先，否则 = 主屏实际像素。 */
    private long budgetPx() {
        if (vdBudgetOverridePx > 0L) return vdBudgetOverridePx;
        return (long) Math.max(1, getWidth()) * Math.max(1, getHeight());
    }

    /** 调试：设置焦点窗口的全屏状态（与面板「全屏」走同一条路径）。 */
    void setMaximizedFocused(boolean max) {        MacWindow w = focusedWindow();
        if (w == null) {
            android.util.Log.w("MacDesk", "maximize 调试：没有焦点窗口");
            return;
        }
        if (w.maximized == max) {
            android.util.Log.i("MacDesk", "maximize 调试：已经 max=" + max + " win=" + w.title);
            return;
        }
        android.util.Log.i("MacDesk", "maximize 调试 win=" + w.title + " -> " + max);
        toggleMaximize(w);
        w.autoMaximized = false;
        invalidate();
    }

    /**
     * 调试：按标题直接设置某个窗口的几何（`--es wgeom "Via:0,0,1640,1007"`）。
     *
     * <p>为什么需要：验证「退出全屏还原」这类几何逻辑时，必须能把窗口摆回一个**已知的**
     * 起始矩形；靠 tap 拖拽既慢又不可复现（还会把用户的窗口尺寸搞乱）。
     */
    void setWindowGeometryDebug(String spec) {
        if (spec == null) return;
        int c = spec.lastIndexOf(':');
        if (c <= 0) {
            android.util.Log.w("MacDesk", "wgeom: 格式应为 标题:l,t,r,b → " + spec);
            return;
        }
        String title = spec.substring(0, c).trim();
        String[] f = spec.substring(c + 1).split(",");
        if (f.length < 4) {
            android.util.Log.w("MacDesk", "wgeom: 需要 4 个数字 → " + spec);
            return;
        }
        MacWindow target = null;
        for (MacWindow w : windows) {
            if (!w.closing && title.equals(w.title)) {
                target = w;
                break;
            }
        }
        if (target == null) {
            android.util.Log.w("MacDesk", "wgeom: 找不到窗口 " + title);
            return;
        }
        try {
            float l = Float.parseFloat(f[0].trim()), t = Float.parseFloat(f[1].trim());
            float r = Float.parseFloat(f[2].trim()), b = Float.parseFloat(f[3].trim());
            target.maximized = false;
            target.autoMaximized = false;
            target.setFrame(l, t, r, b);
            target.anim.set(target.target);
            target.restore.set(target.target);
            android.util.Log.i("MacDesk", "wgeom 落地 " + title + " -> " + rectStr(target.target));
            invalidate();
        } catch (Throwable t2) {
            android.util.Log.w("MacDesk", "wgeom: 解析失败 " + spec, t2);
        }
    }

    /** 调试：设置焦点窗口的「锁定分辨率」（`--ez strict true|false`，与面板开关同一条路径）。 */
    void setStrictResFocused(boolean strict) {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "strict 调试：没有 guest 窗口");
            return;
        }
        g.setStrictRes(strict);
        saveGuestCfg(w, g, "strict");
        android.util.Log.i("MacDesk", "strict 调试 win=" + w.title + " kind=" + g.kindName()
                + " 锁定分辨率=" + strict + " vd=" + g.vdW() + "x" + g.vdH() + "@" + g.dpi()
                + " zoom=" + g.zoomPct() + "%");
        invalidate();
    }

    /** 调试：把 per-app 显示档案打成一行日志（log 断言用，不必截图）。 */
    void dumpProfiles() {
        android.util.Log.i("MacDesk", "PROF n=" + appProf.size() + " ref_h=" + ScreenProfile.REF_H
                + " default=" + ScreenProfile.def());
        for (Map.Entry<String, ScreenProfile> e : appProf.entrySet()) {
            ScreenProfile p = e.getValue();
            android.util.Log.i("MacDesk", "PROF id=" + e.getKey() + " prof=" + p
                    + " dp=" + p.dpW() + "x" + p.dpH()
                    + " display=" + p.displayW() + "x" + p.displayH()
                    + " scale=" + String.format(java.util.Locale.US, "%.3f", p.displayScale()));
        }
    }

    /**
     * 调试（adb）：给当前焦点窗口的档案改一项（三项分开调，走与面板完全相同的路径）。
     *
     * <p>用法：{@code adb shell am broadcast -a ... --es profile "1080x2400@420"}
     * 或 {@code --eia "1200,0"} 之类的单维修改（这里只实现整份档案，避免歧义）。
     */
    void setProfileFocused(String spec) {
        MacWindow w = focusedWindow();
        VirtualAppDisplay g = (w == null) ? null : guestOf(w);
        if (w == null) {
            android.util.Log.w("MacDesk", "调试设档案：没有 guest 窗口");
            return;
        }
        if (g == null) {
            // 远端窗口：同一句档案字串 → 受控 reopen（reason=spec，会重启对端 App）。
            // 与面板「应用规格」同一条链，调试/自动化不走第二套。
            RemoteWindow rw = remoteOf(guest(w));
            if (rw == null) {
                android.util.Log.w("MacDesk", "调试设档案：没有 guest 窗口");
                return;
            }
            ScreenProfile p = ScreenProfile.parseLoose(spec,
                    Math.max(72, Math.min(960, rw.dpi)));
            if (p == null) {
                android.util.Log.w("MacDesk", "调试设档案：解析失败 " + spec);
                return;
            }
            // 与面板同一条下发链（含"静止才允许"那道门）：调试/自动化不走第二套
            applyRemoteSpecNow(w, rw, p, "debug");
            return;
        }
        // 用宽松解析：`--es profile 1920x1080` 只给宽高也行（缺 dpi 沿用当前值），
        // 和面板里的「键盘输入」走同一套规则，便于对账。
        ScreenProfile p = ScreenProfile.parseLoose(spec, g.profile().dpi);
        if (p == null) {
            android.util.Log.w("MacDesk", "调试设档案：解析失败 " + spec);
            return;
        }
        applyProfile(w, g, p);
        invalidate();
    }

    /** 调试：给焦点窗口设方向（--ei rot 1 横屏 / 0 竖屏 / -1 自动）。 */
    void setRotationFocused(int mode) {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "调试设方向：没有 guest 窗口");
            return;
        }
        if (!g.caps().forcedRotation) {
            android.util.Log.w("MacDesk", "调试设方向：该后端不支持强制转屏 kind=" + g.kindName());
            return;
        }
        w.forcedRotation = mode;
        // 强制转屏是两类窗口都有的能力（spec §8.2）：执行者不同，三档语义一致
        setGuestRotation(g, mode);
        saveAppCfgRotation(w, mode);
        android.util.Log.i("MacDesk", "调试设方向 win=" + w.title + " kind=" + g.kindName()
                + " rot=" + mode);
        invalidate();
    }

    /** 调试：循环 dpi 档位（等价于点标题栏徽标）。 */
    void cycleDpiFocused() {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        if (g != null) {
            cycleGuestDensity(w, g);
            invalidate();
        }
    }

    void setFitFocused(boolean fit) {
        MacWindow w = focusedWindow();
        GuestBackend g = guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "调试设适配：没有 guest 窗口");
            return;
        }
        g.setFitAspect(fit);
        saveGuestCfg(w, g, "fit");
        android.util.Log.i("MacDesk", "调试设适配 win=" + w.title + " kind=" + g.kindName()
                + " fit=" + g.fitAspect());
        invalidate();
    }

    private static String rect(RectF r) {
        return r == null ? "null"
                : ((int) r.left + "," + (int) r.top + "," + (int) r.right + "," + (int) r.bottom);
    }

    /** 调试：关掉所有窗口（走真实 closeWindow 路径，用于验证关窗时 task 不逃逸）。 */
    void closeAllWindows() {
        int n = 0;
        for (MacWindow w : new java.util.ArrayList<>(windows)) {
            if (!w.closing) {
                closeWindow(w);
                n++;
            }
        }
        android.util.Log.i("MacDesk", "调试：关闭全部窗口 " + n + " 个");
        invalidate();
    }

    void forgetSession() {
        cfg().edit().remove("session").apply();
        android.util.Log.i("MacDesk", "已清空桌面会话");
        showHint("已清空上次会话记录");
    }

    void setSessionRestore(boolean on) {
        sessionEnabled = on;
        saveConfig();
        android.util.Log.i("MacDesk", "会话恢复=" + on);
        showHint(on ? "下次启动会恢复窗口" : "下次启动不恢复窗口");
    }

    /** 某些地方（改 dpi）希望立刻留档，不等签名轮询 */
    private void scheduleSaveSessionNow() {
        lastSessionSig = sessionSig();
        removeCallbacks(saveSession);
        postDelayed(saveSession, 300L);
    }

    /** 立即写会话（Activity onPause / 退出时调） */
    void persistNow() {
        saveConfig();
        if (sessionEnabled && sessionRestored) writeSession();
    }

    /**
     * 几何按**屏幕比例**存，这样旋转/换分辨率后还能落回合理位置。
     *
     * <p>★ 2026-11-25：**关掉（挂起）的窗口也要写**，并带上 `susp` 标记与当时的缩放百分比 ——
     * 语义定成"关窗 = 收起来，不是退出"：下次启动它还在（以收起状态），点开始菜单一下就回来，
     * 分辨率/大小/位置/缩放全部沿用。只有"停止 App"（force-stop / destroy）才把它从会话里删掉。
     */
    private void writeSession() {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        lastSessionWriteAt = SystemClock.uptimeMillis();
        sessionWrites++;
        StringBuilder sb = new StringBuilder();
        int suspCount = 0;
        int remoteSkipped = 0;      // 远端窗口不进 session（见下面的注释）
        for (MacWindow win : windows) {
            if (win.closing) continue;
            // 挂起开关打开时（旧语义）挂起窗仍写进会话；默认"关窗即释放"下不会有挂起窗
            if (win.suspended) {
                if (!suspendOnClose()) continue;
                suspCount++;
            }
            // ★ 远端窗口不进会话（spec §3-T02.7）：它的 id 是 pkg/activity，跟本机同一个 App 撞键 ——
            //   一次远端操作会把本机那条记录（窗口矩形/密度/缩放）整行覆盖掉。而且远端窗口本来
            //   也没法在启动时恢复（要等设备连上、由 DeviceRegistry 重建），写进去只会污染本机会话。
            GuestBackend bg = guest(win);
            if (remoteOf(bg) != null) {
                remoteSkipped++;
                continue;
            }
            String id;
            if (win.kind == MacWindow.KIND_GUEST) {
                if (win.pkg == null) continue;
                id = win.pkg + "/" + (win.activity == null ? "" : win.activity);
            } else {
                id = "builtin:" + (win.kind == MacWindow.KIND_VIDEO ? "video" : "info");
            }
            VirtualAppDisplay g = guestOf(win);
            sb.append(id).append('\t')
                    .append(win.maximized ? 1 : 0).append('\t')
                    .append(f2(win.target.left / w)).append('\t')
                    .append(f2(win.target.top / h)).append('\t')
                    .append(f2(win.target.width() / w)).append('\t')
                    .append(f2(win.target.height() / h)).append('\t')
                    .append(g == null ? 0 : g.dpi()).append('\t')
                    .append(g == null ? "-" : g.profile().toString()).append('\t')
                    // 第 9 列 = 应用所在的 Android 用户（应用分身 != 0），恢复时才能找回同一份
                    .append(win.userId).append('\t')
                    // 第 10 列 = 是否处于"已收起（挂起）"状态（老会话没这列 → 0 = 打开着）
                    .append(win.suspended ? 1 : 0).append('\t')
                    // 第 11 列 = 当时的渲染缩放百分比（窗口自己的快照，profile 在 app_prof 里另存）
                    .append(g == null ? VirtualAppDisplay.DEFAULT_ZOOM : g.zoomPct()).append('\n');
        }
        // ★ 把"恢复不下而停放"的行拼回去：否则下一次落盘就把它们彻底丢了
        //   （用户语义：关掉的窗口要一直记得，直到"停止 App"为止）。
        //   同 id 已经有活的窗口行 → 丢弃停放行，避免出现两条。
        int parkedKept = 0;
        for (String line : sessionParked) {
            String[] pf = line.split("\t");
            if (pf.length < 1 || idUsedByLiveWindow(pf[0])) continue;
            sb.append(line).append('\n');
            parkedKept++;
        }
        // ★ 关窗就释放资源（用户定稿），所以"上次的窗口几何"必须按 App 单独记住：
        //   关窗/换窗口之后用户再打开同一个 App，要落回原来的位置和大小。
        //   顺便只在**窗口化**（非全屏）时记，否则全屏一次就会把窗口化尺寸记成整屏。
        for (MacWindow win : windows) {
            if (win.closing || win.suspended || win.maximized) continue;
            if (win.kind != MacWindow.KIND_GUEST || win.pkg == null) continue;
            // 远端窗口同理不进 app_geom：键同样是 pkg/activity（会覆盖本机同一个 App 的窗口矩形）
            if (remoteOf(guest(win)) != null) continue;
            appGeom.put(appId(win.pkg, win.activity, win.userId), new float[]{
                    win.target.left / w, win.target.top / h,
                    win.target.width() / w, win.target.height() / h});
        }
        writeAppGeom();
        cfg().edit().putString("session", sb.toString()).apply();
        android.util.Log.i("MacDesk", "会话已保存 #" + sessionWrites + "："
                + countLines(sb.toString()) + " 行（打开 " + (countLines(sb.toString()) - suspCount - parkedKept)
                + " · 收起 " + suspCount + " · 停放 " + parkedKept
                + " · 远端跳过 " + remoteSkipped + "）");
    }

    /** 这个会话 id 当前是不是已经有窗口（打开或收起）在内存里。 */
    private boolean idUsedByLiveWindow(String id) {
        if (id == null || id.isEmpty()) return false;
        for (MacWindow win : windows) {
            if (win.closing) continue;
            // 远端窗口的 id 也是 pkg/activity，但它**不进 session**（见 saveSession 的注释）：
            // 把它算成"这个 id 有活窗口"会让本机同一个 App 的停放行被误删。
            if (remoteOf(guest(win)) != null) continue;
            String wid;
            if (win.kind == MacWindow.KIND_GUEST) {
                if (win.pkg == null) continue;
                wid = win.pkg + "/" + (win.activity == null ? "" : win.activity);
            } else {
                wid = "builtin:" + (win.kind == MacWindow.KIND_VIDEO ? "video" : "info");
            }
            if (wid.equals(id)) return true;
        }
        return false;
    }

    private static String f2(float v) {
        return String.format(java.util.Locale.US, "%.4f", v);
    }

    private static int countLines(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    /** 首次有尺寸时恢复窗口会话 */
    /** 会话恢复时"找不到应用"的行（多半是应用分身还没扫到）→ 扫完再补一次。 */
    private final java.util.List<String> sessionSkipped = new java.util.ArrayList<>();

    /**
     * 恢复不下的会话行（收起窗超出上限 / 暂时找不到 App）：**原样留在记录里**，
     * 不占内存也不丢失 —— 这样"关掉的窗口"永远记得住，只是不一定要立刻把它建出来。
     */
    private final java.util.List<String> sessionParked = new java.util.ArrayList<>();
    /** 本次恢复已经重建了几块"收起窗"（每块要占一块虚拟屏）。 */
    private int restoredSusp;

    /** 一次启动最多恢复几块收起窗（0 = 只保留记录、不建屏）。`debug.macdesk.restore_suspended=N` 可调。 */
    private static int maxRestoreSuspended() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class, String.class);
            get.setAccessible(true);
            Object r = get.invoke(null, "debug.macdesk.restore_suspended", "2");
            return Math.max(0, Math.min(6, Integer.parseInt(String.valueOf(r).trim())));
        } catch (Throwable t) {
            return 2;
        }
    }

    private void restoreSession() {
        sessionRestored = true;
        if (!sessionEnabled) return;
        String raw = cfg().getString("session", "");
        if (raw.isEmpty()) return;
        int ok = restoreSessionLines(raw, true);
        lastSessionSig = sessionSig();
        if (ok > 0) showHint("已恢复上次会话：" + ok + " 个窗口");
        android.util.Log.i("MacDesk", "会话恢复：" + ok + "/" + countLines(raw));
    }

    /**
     * 恢复若干行会话。返回成功条数。
     *
     * @param firstPass true = 首次启动恢复（找不到 App 的行先记下来，等分身扫描完再补）
     */
    private int restoreSessionLines(String raw, boolean firstPass) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return 0;
        int ok = 0;
        for (String line : raw.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 6) continue;
            try {
                // 第 9 列（索引 8）= 应用所在的 Android 用户（应用分身）；老会话没这列 → 0
                int sessUser = 0;
                if (f.length > 8) {
                    try {
                        sessUser = (int) Float.parseFloat(f[8]);
                    } catch (Throwable ignore) {
                        sessUser = 0;
                    }
                }
                AppCatalog.App app = appForId(f[0], sessUser);
                if (app == null) {
                    android.util.Log.i("MacDesk", "会话跳过（找不到应用）: " + f[0]
                            + " user=" + sessUser + (firstPass ? "（待分身扫描后重试）" : ""));
                    if (firstPass) sessionSkipped.add(line);
                    continue;
                }
                // 第 10 列（索引 9）= 上次是关着的（挂起）；第 11 列（索引 10）= 当时的缩放%
                boolean sessSusp = f.length > 9 && "1".equals(f[9].trim());
                float sessZoom = -1f;
                if (f.length > 10) {
                    try {
                        sessZoom = Float.parseFloat(f[10]);
                    } catch (Throwable ignore) {
                        sessZoom = -1f;
                    }
                }
                // ★ 2026-11-25 用户定稿"关窗就不继续保留"：上次是关着的行**不再恢复**，
                //   也不留在会话里（下次落盘就干净了）。要它的状态？已经按 App 记下了
                //   （app_geom / app_prof / app_cfg），重新打开就会落回原来的大小/位置/分辨率/缩放。
                if (sessSusp) {
                    android.util.Log.i("MacDesk", "会话：上次关掉的窗口不再保留 id=" + f[0]);
                    continue;
                }
                MacWindow win = spawnWindow(app);
                if (win == null) continue;
                float lf = Float.parseFloat(f[2]) * w;
                float tf = Float.parseFloat(f[3]) * h;
                float wf = Float.parseFloat(f[4]) * w;
                float hf = Float.parseFloat(f[5]) * h;
                if ("1".equals(f[1])) {
                    if (!win.maximized) toggleMaximize(win);
                } else {
                    win.setFrame(lf, tf, lf + wf, tf + hf);
                    win.anim.set(win.target);
                    win.restore.set(win.target);
                }
                VirtualAppDisplay g = guestOf(win);
                if (g != null) {
                    // 第 8 列（索引 7）= 档案 WxH@dpi；老会话没有就退回默认档案
                    ScreenProfile p = f.length > 7 ? ScreenProfile.parse(f[7]) : null;
                    if (p != null) g.setProfile(p);
                    // 上次的缩放也一起还原（窗口自己的快照；app_cfg 的 per-app 值仍优先于"新窗口"）
                    if (sessZoom > 0f) g.setZoomPct(Math.round(sessZoom));
                }
                if (sessSusp) {
                    // 虚拟屏要等 AIDL 建好才有 displayId，所以先打标记，由 syncGuest 在就绪后挂起
                    win.restoreSuspended = true;
                    restoredSusp++;
                }
                ok++;
            } catch (Throwable t) {
                android.util.Log.w("MacDesk", "会话恢复一行失败: " + line, t);
            }
        }
        return ok;
    }

    /** 分身扫描完成后：把首次恢复时"找不到 App"的窗口补恢复一次。 */
    private void retrySkippedSession() {
        if (sessionSkipped.isEmpty()) return;
        String raw = String.join("\n", sessionSkipped);
        sessionSkipped.clear();
        int ok = restoreSessionLines(raw, false);
        if (ok > 0) {
            lastSessionSig = sessionSig();
            android.util.Log.i("MacDesk", "分身会话补恢复：" + ok + " 个窗口");
            invalidate();
        }
    }

    /** 会话里的 id → 目录里的 App（内置项用 builtin:video / builtin:info） */
    /** 按 pkg/activity(+user) 找 App：应用分身与主用户同包名，必须靠 user 区分。 */
    private AppCatalog.App appForId(String id, int userId) {
        // ★ 内置窗（builtin:info / builtin:video）也必须能恢复：以前这里只查非内置项，
        //   于是"系统信息/视频"这类窗口明明写进了会话，重启后永远恢复不出来（会话恢复：0/1）。
        if (id != null && id.startsWith("builtin:")) return appForId(id);
        AppCatalog.App a = appForIdExact(id, userId);
        return a != null ? a : appForIdExact(id, 0);
    }

    private AppCatalog.App appForIdExact(String id, int userId) {
        if (id == null || id.isEmpty()) return null;
        for (AppCatalog.App a : apps) {
            if (a.builtin || a.pkg == null || a.userId != userId) continue;
            if ((a.pkg + "/" + (a.activity == null ? "" : a.activity)).equals(id)) return a;
        }
        return null;
    }

    private AppCatalog.App appForId(String id) {
        if (id == null || id.isEmpty()) return null;
        // 内置项
        if (id.startsWith("builtin:")) {
            // 按 pkg 精确匹配（内置项现在只剩「截图」这种动作；旧会话里的
            // builtin:video / builtin:info 匹配不到就返回 null，调用点会跳过那一行）
            for (AppCatalog.App a : apps) {
                if (a.builtin && id.equals(a.pkg)) return a;
            }
            return null;
        }
        // 完全匹配 pkg/activity
        for (AppCatalog.App a : apps) {
            if (a.pkg != null && (a.pkg + "/" + (a.activity == null ? "" : a.activity)).equals(id)) {
                return a;
            }
        }
        // 回退：按**包名**匹配目录项，Activity 用会话里保存的那个
        // （调试广播打开的 App，activity 可能与目录里的入口不一致）
        int sl = id.indexOf('/');
        String pkg = sl < 0 ? id : id.substring(0, sl);
        String act = sl < 0 ? null : id.substring(sl + 1);
        for (AppCatalog.App a : apps) {
            if (!a.builtin && pkg.equals(a.pkg)) {
                return new AppCatalog.App(a.label, a.pkg,
                        act == null || act.isEmpty() ? a.activity : act,
                        a.icon, false, MacWindow.KIND_GUEST, a.accent);
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 桌面图标

    private android.content.SharedPreferences prefs() {
        return getContext().getSharedPreferences("desk_icons", Context.MODE_PRIVATE);
    }

    private void loadDeskIcons() {
        deskIcons.clear();
        String raw = prefs().getString("icons", "");
        if (raw.isEmpty()) {
            // 默认：我的电脑
            deskIcons.add(new DeskIcon("我的电脑", "", "", null,
                    0xFF2F66B8, DeskIcon.ACT_START, true));
            return;
        }
        for (String line : raw.split("\n")) {
            String[] f = line.split("\u0001");
            if (f.length < 5) continue;
            try {
                int col = Integer.parseInt(f[3]);
                int row = Integer.parseInt(f[4]);
                String pkg = f[1];
                Bitmap icon = null;
                int accent = 0xFF2E9BF0;
                int kind = DeskIcon.ACT_APP;
                boolean isStart = false;
                if (pkg.isEmpty()) {
                    kind = DeskIcon.ACT_START;
                    isStart = true;
                    accent = 0xFF2F66B8;
                } else if (pkg.startsWith("builtin:")) {
                    kind = DeskIcon.ACT_BUILTIN;
                    // 内置项的底色：截图 = 绿、视频 = 红（已删）、其它 = 蓝
                    accent = AppCatalog.PKG_SCREENSHOT.equals(pkg) ? 0xFF34C759
                            : ("builtin:video".equals(pkg) ? 0xFFFF5F57 : 0xFF0A84FF);
                } else {
                    for (AppCatalog.App a : apps) {
                        if (a.pkg != null && a.pkg.equals(pkg)) {
                            icon = a.icon;
                            accent = a.accent;
                            break;
                        }
                    }
                }
                deskIcons.add(new DeskIcon(f[0], pkg, f[2], icon, accent, kind, isStart));
                DeskIcon d = deskIcons.get(deskIcons.size() - 1);
                d.col = col;
                d.row = row;
                // 第 6/7 列 = 自由坐标（新版）；旧数据没有 → 保持 NaN，布局时按 col/row 落一次
                if (f.length >= 7 && !f[5].isEmpty() && !f[6].isEmpty()) {
                    d.freeX = Float.parseFloat(f[5]);
                    d.freeY = Float.parseFloat(f[6]);
                }
            } catch (Throwable ignore) {
            }
        }
        if (deskIcons.isEmpty()) {
            deskIcons.add(new DeskIcon("我的电脑", "", "", null,
                    0xFF2F66B8, DeskIcon.ACT_START, true));
        }
    }

    private void saveDeskIcons() {
        StringBuilder sb = new StringBuilder();
        for (DeskIcon d : deskIcons) {
            sb.append(d.label).append(SEP).append(d.pkg == null ? "" : d.pkg)
                    .append(SEP).append(d.activity == null ? "" : d.activity)
                    .append(SEP).append(d.col).append(SEP).append(d.row)
                    .append(SEP).append(Float.isNaN(d.freeX) ? "" : String.valueOf((int) d.freeX))
                    .append(SEP).append(Float.isNaN(d.freeY) ? "" : String.valueOf((int) d.freeY))
                    .append('\n');
        }
        prefs().edit().putString("icons", sb.toString()).apply();
    }

    /** 调试：清空桌面图标布局，回到默认（我的电脑在左上角）。 */
    /**
     * 调试：把**已持久化**的配置一次打出来（回答"这些配置到底存没存"）。
     * {@code am broadcast -a com.macwin.app.DEBUG --ez dump_config true}
     */
    void dumpConfig() {
        android.content.SharedPreferences p = cfg();
        android.util.Log.i("MacDesk", "CONFIG bar_size=" + taskbar.sizeIndex
                + " bar_pinned=" + barPinned
                + " session_restore=" + sessionEnabled
                + " bottom_band_dp=" + (deadBandAuto ? "auto" : deadBandDp)
                + " input_diag=" + inputDiag
                + " wheel_natural=" + wheelNatural
                + " auto_fullscreen_land=" + autoFullscreenOnLand
                + " desk_dpi=" + deskDpi
                + " renderer=" + p.getString(PREF_RENDERER, "-")
                + " transport=" + frameTransport
                + " vd_budget_mp=" + (vdBudgetOverridePx / 1_000_000f));
        android.util.Log.i("MacDesk", "CONFIG bar_order=" + taskbar.orderKeys
                + " pinned=" + taskbar.pinnedKeys
                + " order(now)=" + taskbar.names());
        String sessionRaw = p.getString("session", "");
        android.util.Log.i("MacDesk", "CONFIG app_cfg 行=" + appCfg.size()
                + " app_prof 行=" + appProf.size()
                // ★ 会话是按 '\n' 分行的（以前这里用 splitKeys 按 \u0001 拆，永远数出 0）
                + " session 行=" + countLines(sessionRaw)
                + " 停放=" + sessionParked.size()
                + " 待补=" + sessionSkipped.size()
                + " 写盘次数=" + sessionWrites
                + " icons=" + deskIcons.size()
                + " icons_backup=" + (!p.getString("icons_backup", "").isEmpty()
                    || !prefs().getString("icons_backup", "").isEmpty()));
        // 每 App 上次的窗口几何（关窗即释放，所以这份记录就是"下次开在哪"的依据）
        String geomRaw = p.getString("app_geom", "");
        android.util.Log.i("MacDesk", "CONFIG app_geom 行=" + countLines(geomRaw));
        for (String line : geomRaw.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            android.util.Log.i("MacDesk", "GEOM " + l.replace('\t', '|'));
        }
        // 会话逐行（列：id | max | l | t | w | h | dpi | profile | userId | susp | zoom%）
        for (String line : sessionRaw.split("\n")) {
            if (line.isEmpty()) continue;
            android.util.Log.i("MacDesk", "SESS " + line.replace('\t', '|'));
        }
        // 原始行（列定义：id SEP 0 SEP fit SEP rot SEP strict SEP zoom SEP mouse SEP right SEP key）
        android.util.Log.i("MacDesk", "CONFIG app_cfg raw="
                + p.getString("app_cfg", "").replace('\n', ';'));
    }

    /** 调试：把桌面图标当前格子/坐标打出来（验证"长按才拖动"用）。 */
    void dumpDeskIcons() {
        StringBuilder sb = new StringBuilder();
        for (DeskIcon d : deskIcons) {
            sb.append(d.label).append("@").append(d.col).append(",").append(d.row)
                    .append(" px=").append((int) d.rect.left).append(",").append((int) d.rect.top)
                    .append(" | ");
        }
        android.util.Log.i("MacDesk", "DESK n=" + deskIcons.size() + " cols=" + deskCols()
                + " rows=" + deskRows() + " cell=" + (int) ui.dp(CELL_W_DP) + "x"
                + (int) ui.dp(CELL_H_DP) + " :: " + sb);
    }

    /**
     * 自测：对第一个桌面图标做一次"**长按 → 拖动 → 松开**"，验证长按门槛与落位。
     * {@code am broadcast -a com.macwin.app.DEBUG --ez icon_drag_test true}
     */
    void runIconDragTest() {
        post(new Runnable() {
            @Override
            public void run() {
                if (deskIcons.isEmpty()) {
                    android.util.Log.w("MacDesk", "iconDrag: 桌面没有图标");
                    return;
                }
                final DeskIcon d = deskIcons.get(0);
                final float sx = d.rect.centerX(), sy = d.rect.centerY();
                final long t0 = SystemClock.uptimeMillis();
                android.util.Log.i("MacDesk", "iconDrag 开始 title=" + d.label
                        + " cell=" + d.col + "," + d.row + " at=" + (int) sx + "," + (int) sy);
                feedEvent(t0, t0, MotionEvent.ACTION_DOWN, sx, sy,
                        android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
                // 长按 600ms 之后再动
                final int steps = 6;
                for (int i = 1; i <= steps; i++) {
                    final int st = i;
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            long t = SystemClock.uptimeMillis();
                            float x = sx + st * (ui.dp(CELL_W_DP) * 0.5f);
                            float y = sy + st * (ui.dp(CELL_H_DP) * 0.5f);
                            feedEvent(t0, t, MotionEvent.ACTION_MOVE, x, y,
                                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
                        }
                    }, 600L + 40L * i);
                }
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        long t = SystemClock.uptimeMillis();
                        float x = sx + steps * (ui.dp(CELL_W_DP) * 0.5f);
                        float y = sy + steps * (ui.dp(CELL_H_DP) * 0.5f);
                        feedEvent(t0, t, MotionEvent.ACTION_UP, x, y,
                                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
                        android.util.Log.i("MacDesk", "iconDrag 结束 title=" + d.label
                                + " cell=" + d.col + "," + d.row);
                        dumpDeskIcons();
                    }
                }, 600L + 40L * (steps + 2));
            }
        });
    }

    /** 重置前的备份 key（`reset_icons` 会先备份，避免"一键回到默认"把用户布局弄丢）。 */
    private static final String PREF_ICONS_BACKUP = "icons_backup";

    /** 调试：清空桌面图标布局，回到默认（我的电脑在左上角）。**先备份**，可 restore_icons 找回。 */
    void resetDeskIcons() {
        String old = prefs().getString("icons", "");
        if (!old.isEmpty()) {
            prefs().edit().putString(PREF_ICONS_BACKUP, old).apply();
            android.util.Log.i("MacDesk", "桌面图标已备份（reset 前）行数=" + old.split("\n").length);
        }
        prefs().edit().remove("icons").apply();
        loadDeskIcons();
        layoutChrome();
        invalidate();
    }

    /** 从备份恢复桌面图标（`--ez restore_icons true`）。 */
    void restoreDeskIconsFromBackup() {
        String bak = prefs().getString(PREF_ICONS_BACKUP, "");
        if (bak.isEmpty()) {
            android.util.Log.w("MacDesk", "restore_icons: 没有备份");
            return;
        }
        prefs().edit().putString("icons", bak).apply();
        loadDeskIcons();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "桌面图标已从备份恢复 n=" + deskIcons.size());
    }

    /**
     * 按"标签@列,行"清单重建桌面图标（恢复手工布局用）。
     * 格式：{@code 我的电脑@0,0;微信@0,3;抖音@1,4}。标签按 AppCatalog 的显示名精确匹配。
     */
    void restoreDeskIconsBySpec(String spec) {
        if (spec == null || spec.trim().isEmpty()) {
            android.util.Log.w("MacDesk", "restore spec 为空");
            return;
        }
        java.util.List<DeskIcon> out = new java.util.ArrayList<>();
        for (String item : spec.split(";")) {
            String it = item.trim();
            if (it.isEmpty()) continue;
            int at = it.lastIndexOf('@');
            if (at <= 0) continue;
            String label = it.substring(0, at).trim();
            String[] cr = it.substring(at + 1).split(",");
            if (cr.length < 2) continue;
            int col, row;
            try {
                col = Integer.parseInt(cr[0].trim());
                row = Integer.parseInt(cr[1].trim());
            } catch (Throwable t) {
                continue;
            }
            // 支持两种写法：
            //   label@col,row                → 按显示名去 AppCatalog 里找
            //   label=pkg/act@col,row        → 直接给包名/Activity（AppCatalog 里找不到时用）
            String explicitPkg = null, explicitAct = null;
            int eq = label.indexOf('=');
            if (eq > 0) {
                explicitPkg = label.substring(eq + 1).trim();
                label = label.substring(0, eq).trim();
                int slash = explicitPkg.indexOf('/');
                if (slash > 0) {
                    explicitAct = explicitPkg.substring(slash + 1).trim();
                    explicitPkg = explicitPkg.substring(0, slash).trim();
                }
            }
            if (label.equals("我的电脑")) {
                DeskIcon d = new DeskIcon("我的电脑", "", "", null,
                        0xFF2F66B8, DeskIcon.ACT_START, true);
                d.col = col;
                d.row = row;
                out.add(d);
                continue;
            }
            AppCatalog.App found = null;
            for (AppCatalog.App a : appsAll) {
                if (a.label != null && a.label.equals(label)) {
                    found = a;
                    break;
                }
            }
            if (found == null && explicitPkg != null) {
                found = new AppCatalog.App(label, explicitPkg, explicitAct, null, false,
                        MacWindow.KIND_GUEST, 0xFF2E9BF0);
            }
            if (found == null) {
                android.util.Log.w("MacDesk", "restore: 找不到 App label=" + label);
                continue;
            }
            DeskIcon d = new DeskIcon(found.label, found.pkg, found.activity, found.icon,
                    found.accent, found.kind, false);
            d.col = col;
            d.row = row;
            out.add(d);
        }
        if (out.isEmpty()) {
            android.util.Log.w("MacDesk", "restore: 一条都没匹配上，保持原样");
            return;
        }
        String old = prefs().getString("icons", "");
        if (!old.isEmpty()) prefs().edit().putString(PREF_ICONS_BACKUP, old).apply();
        deskIcons.clear();
        deskIcons.addAll(out);
        saveDeskIcons();
        layoutChrome();
        invalidate();
        android.util.Log.i("MacDesk", "桌面图标已按清单恢复 n=" + deskIcons.size());
    }

    /**
     * 调试：把可用 App 的「标签=包名/Activity」打出来（恢复桌面图标时对照用）。
     * 一行一个 —— logcat 单行会截断，之前挤成一行导致尾巴上的 App 看不到。
     */
    void dumpApps() {
        android.util.Log.i("MacDesk", "APPS n=" + appsAll.size());
        for (AppCatalog.App a : appsAll) {
            android.util.Log.i("MacDesk", "APP " + a.label + "=" + a.pkg + "/" + a.activity);
        }
    }

    /**
     * 桌面图标 / 菜单拖出的"松开"收尾。真鼠标的抬起走 ACTION_BUTTON_RELEASE
     * （generic 通道），触摸抬起走 ACTION_UP，两条通道都必须调用这里。
     *
     * @return true = 事件已消费（是桌面图标相关的模式）
     */
    private boolean finishDeskInput(float x, float y) {
        if (mode == MODE_DESK_DRAG && deskDrag != null) {
            // 手机语义：拖到任务栏 = 删除快捷方式（App 本身不会卸载）
            if (y > taskbar.bar.top - ui.dp(2f) && deskIcons.size() > 1) {
                String gone = deskDrag.label;
                deskIcons.remove(deskDrag);
                deskDrag = null;
                deskLift = 0f;
                menuDragApp = null;
                mode = MODE_IDLE;
                saveDeskIcons();
                layoutChrome();
                showHint("已移除桌面快捷方式：" + gone);
                android.util.Log.i("MacDesk", "图标删除 title=" + gone);
                invalidate();
                return true;
            }
            // Windows 逻辑：落在松手的位置（减去抓取时的偏移，保持"抓着哪就放哪"）
            placeIconFree(deskDrag, x - dragOffX, y - dragOffY);
            saveDeskIcons();
            deskDrag = null;
            deskLift = 0f;
            menuDragApp = null;
            mode = MODE_IDLE;
            layoutChrome();          // ★ 重新按新格子计算 rect
            invalidate();
            return true;
        }
        if (mode == MODE_DESK_ICON) {
            removeCallbacks(deskLongPress);
            DeskIcon hit = longPressCandidate;
            longPressCandidate = null;
            mode = MODE_IDLE;
            if (!longPressFired && hit != null) {
                if (hit.isStart) {
                    taskbar.menuOpen = true;
                    taskbar.menuScroll = 0;
                    trayPanel.open = false;
                } else if (hit.pkg != null && hit.pkg.startsWith("builtin:")) {
                    // 内置项（含「截图」动作）：按 **pkg** 认，别再靠 label 硬编码 ——
                    // 之前那版写死了「视频测试/系统信息」，换内置项就得改代码（而且必然漏）。
                    AppCatalog.App found = null;
                    for (AppCatalog.App a : apps) {
                        if (a.builtin && hit.pkg.equals(a.pkg)) {
                            found = a;
                            break;
                        }
                    }
                    if (found != null) launchApp(found);
                    else android.util.Log.w("MacDesk", "桌面图标：找不到内置项 pkg=" + hit.pkg);
                } else {
                    launchPackage(hit.pkg);
                }
            }
            invalidate();
            return true;
        }
        if (mode == MODE_MENU_DRAG && menuDragApp != null) {
            AppCatalog.App app = menuDragApp;
            menuDragApp = null;
            mode = MODE_IDLE;
            DeskIcon d = new DeskIcon(app.label, app.pkg, app.activity,
                    app.icon, app.accent,
                    app.builtin ? DeskIcon.ACT_BUILTIN : DeskIcon.ACT_APP, false);
            addDeskIcon(d);
            placeIconFree(d, x - ui.dp(CELL_W_DP) / 2f, y - ui.dp(CELL_H_DP) / 2f);
            saveDeskIcons();
            invalidate();
            return true;
        }
        return false;
    }

    /**
     * 调试：模拟"从开始菜单把某个磁贴拖到桌面并松手"。
     * 走的是与真实拖拽**完全相同**的落位代码（MODE_MENU_DRAG + finishDeskInput 的 drop 分支）；
     * 之所以需要它：`adb shell input` 每个进程只能发一个完整手势，
     * "先长按 600ms 再拖动"这种多段手势没法用 input 命令拼出来（MOVE 会被当成新的 DOWN）。
     */
    void debugMenuDragDrop(String label, float x, float y) {
        AppCatalog.App app = null;
        for (AppCatalog.App a : apps) {
            if (a.label != null && a.label.equals(label)) {
                app = a;
                break;
            }
        }
        if (app == null) {
            android.util.Log.w("MacDesk", "menu_drag_drop: 找不到 App label=" + label);
            return;
        }
        android.util.Log.i("MacDesk", "menu_drag_drop: " + label + " → " + (int) x + "," + (int) y);
        menuDragApp = app;
        mode = MODE_MENU_DRAG;
        if (!finishDeskInput(x, y)) {
            android.util.Log.w("MacDesk", "menu_drag_drop: finishDeskInput 没处理（落位失败）");
            mode = MODE_IDLE;
            menuDragApp = null;
        }
    }

    private DeskIcon deskIconAt(float x, float y) {
        for (DeskIcon d : deskIcons) {
            if (d.rect.contains(x, y)) return d;
        }
        return null;
    }

    /**
     * 桌面图标按下（长按拖拽 / 单击快速启动）。
     * ★ 调用点必须在窗口命中之后：图标是背景层，z-order 在窗口之下，
     * 否则与图标格重叠的窗口点击会被图标吃掉（表现为“点了窗口里的 App 却启动别的 App”）。
     */
    private boolean deskIconDown(float x, float y) {
        DeskIcon hit = deskIconAt(x, y);
        if (hit != null) {
            pcSelected = true;
            longPressCandidate = hit;
            longPressFired = false;
            deskDownX = x;
            deskDownY = y;
            mode = MODE_DESK_ICON;
            removeCallbacks(deskLongPress);
            postDelayed(deskLongPress, DESK_LONG_PRESS_MS);
            invalidate();
            return true;
        }
        if (pcSelected) {
            pcSelected = false;
            invalidate();
        }
        return false;
    }

    /** 这个窗口是否真能把输入注入 guest（KIND_GUEST + 后端已就绪）。本机/远端同一份判据。 */
    private boolean guestClickable(MacWindow w) {
        return w.kind == MacWindow.KIND_GUEST && w.inputReady && guest(w) != null;
    }

    /** 找第一个空格子。 */
    /** 桌面可用列数（手机式：整屏铺满，从左到右、从上到下）。 */
    private int deskCols() {
        float cellW = ui.dp(CELL_W_DP);
        return Math.max(1, (int) ((getWidth() - ui.dp(12f)) / cellW));
    }

    /** 格子的线性序号（手机式排序：先行后列）。 */
    private int cellIndex(int col, int row) {
        return row * deskCols() + col;
    }

    /** 第一个空格子（按桌面顺序：**先从上到下、再从左到右**）。 */
    private int[] freeCell() {
        int rows = deskRows(), cols = deskCols();
        for (int c = 0; c < cols; c++) {
            for (int r = 0; r < rows; r++) {
                boolean taken = false;
                for (DeskIcon d : deskIcons) {
                    if (d.col == c && d.row == r) { taken = true; break; }
                }
                if (!taken) return new int[]{c, r};
            }
        }
        return new int[]{0, rows - 1};
    }

    /**
     * 一次性把旧版“自由坐标”的图标收拾整齐（升到对齐网格后首次启动）。
     *
     * <p>旧数据里存的是任意坐标，直接吸附到最近格子会得到斜着撒开的排布（用户看到的“太随意”）。
     * 所以只做**一次**归位：按原来的从上到下/从左到右顺序，重新按格子行优先紧凑排列；
     * 之后用户再拖拽就按“落点格子”保留，不会再被重新洗牌。
     */
    private void alignDeskIconsOnce() {
        if (cfg().getBoolean(PREF_ICONS_ALIGNED, false)) return;
        java.util.List<DeskIcon> sorted = new java.util.ArrayList<>(deskIcons);
        java.util.Collections.sort(sorted, new java.util.Comparator<DeskIcon>() {
            @Override
            public int compare(DeskIcon a, DeskIcon b) {
                int ra = a.row < 0 ? Integer.MAX_VALUE : a.row;
                int rb = b.row < 0 ? Integer.MAX_VALUE : b.row;
                if (ra != rb) return ra < rb ? -1 : 1;
                int ca = a.col < 0 ? Integer.MAX_VALUE : a.col;
                int cb = b.col < 0 ? Integer.MAX_VALUE : b.col;
                return ca < cb ? -1 : (ca == cb ? 0 : 1);
            }
        });
        int cols = deskCols(), rows = deskRows();
        int i = 0;
        for (DeskIcon d : sorted) {
            d.col = Math.min(cols - 1, i / rows);      // 先从上到下、到底再开下一列（桌面习惯）
            d.row = i % rows;
            i++;
        }
        for (DeskIcon d : deskIcons) {
            deskCellRect(d.col, d.row, d.rect);
            d.freeX = d.rect.left;
            d.freeY = d.rect.top;
        }
        cfg().edit().putBoolean(PREF_ICONS_ALIGNED, true).apply();
        saveDeskIcons();
        android.util.Log.i("MacDesk", "图标网格：旧布局已一次性归位 n=" + deskIcons.size()
                + " cols=" + cols + " cell=" + CELL_W_DP + "x" + CELL_H_DP + "dp");
    }

    /**
     * 把图标的 (col,row) 规整到**当前**网格：越界的、重复的都重新分配到空格。
     *
     * <p>为什么不能直接 {@code d.col = cols - 1}：网格变小（屏幕尺寸或密度变化）时，
     * 所有越界图标会被夹到同一列 —— 用户看到的就是"图标叠在一起"。
     * 这里改成"重新找一个空格"，宁可改变顺序也不重叠、不丢图标。
     */
    private void normalizeDeskCells() {
        int cols = deskCols(), rows = deskRows();
        int total = Math.max(1, cols * rows);
        boolean[] used = new boolean[total];
        java.util.List<DeskIcon> overflow = new java.util.ArrayList<>();
        for (DeskIcon d : deskIcons) {
            if (d.col < 0 || d.row < 0 || d.col >= cols || d.row >= rows) {
                overflow.add(d);
                continue;
            }
            int idx = d.row * cols + d.col;
            if (used[idx]) {
                overflow.add(d);      // 两个图标抢同一格 → 后来的让位
                continue;
            }
            used[idx] = true;
        }
        if (overflow.isEmpty()) return;
        int idx = 0;
        for (DeskIcon d : overflow) {
            while (idx < total && used[idx]) idx++;
            if (idx >= total) break;      // 图标比格子多：剩下的保持原位（至少不丢）
            used[idx] = true;
            d.col = idx % cols;
            d.row = idx / cols;
            idx++;
        }
        saveDeskIcons();
        android.util.Log.i("MacDesk", "图标格子规整 n=" + overflow.size()
                + " cols=" + cols + " rows=" + rows + " cell=" + (int) ui.dp(CELL_W_DP)
                + "x" + (int) ui.dp(CELL_H_DP));
    }

    /** 桌面图标网格开关位的持久化 key（与其它桌面配置同一个 prefs）。 */
    private static final String PREF_ICONS_ALIGNED = "icons_aligned_v1";
    /**
     * 桌面图标：**对齐到网格** —— 松手时吸附到最近的空格子。
     *
     * <p>旧行为是“落在你松手的地方”：想摆整齐得自己对准，实际用起来图标会散成一片（用户反馈
     * “太随意”）。现在保留“拖到哪就放哪”的手感，但落点映射到格子（Windows 开“对齐到网格”同效），
     * 目标格被占就找离它最近的空格，不会两个图标叠在一起。
     */
    private void placeIconFree(DeskIcon icon, float x, float y) {
        int[] cell = snapCell(x, y);
        int[] target = nearestFreeCell(cell[0], cell[1], icon);
        icon.col = target[0];
        icon.row = target[1];
        icon.freeX = gridOriginX() + target[0] * ui.dp(CELL_W_DP);
        icon.freeY = gridOriginY() + target[1] * ui.dp(CELL_H_DP);
        deskCellRectFree(icon);
        android.util.Log.i("MacDesk", "图标对齐落位 title=" + icon.label
                + " cell=" + target[0] + "," + target[1]
                + " at=" + (int) icon.freeX + "," + (int) icon.freeY);
    }

    /** 网格原点（与 layoutChrome 的摆放原点一致）。 */
    private float gridOriginX() {
        return ui.dp(6f);
    }

    private float gridOriginY() {
        return ui.dp(4f);
    }

    /** 屏幕坐标 → 最近的格子（夹进可用行列）。 */
    private int[] snapCell(float x, float y) {
        float cellW = Math.max(1f, ui.dp(CELL_W_DP));
        float cellH = Math.max(1f, ui.dp(CELL_H_DP));
        int cols = deskCols(), rows = deskRows();
        int c = Math.round((x - gridOriginX()) / cellW);
        int r = Math.round((y - gridOriginY()) / cellH);
        return new int[]{Math.max(0, Math.min(cols - 1, c)), Math.max(0, Math.min(rows - 1, r))};
    }

    /** 从 (col,row) 出发按“距离由近到远”找第一个没被占的格子（不含自己）。 */
    private int[] nearestFreeCell(int col, int row, DeskIcon self) {
        int cols = deskCols(), rows = deskRows();
        int best = -1, bestD = Integer.MAX_VALUE;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                boolean taken = false;
                for (DeskIcon d : deskIcons) {
                    if (d == self) continue;
                    if (d.col == c && d.row == r) { taken = true; break; }
                }
                if (taken) continue;
                int dist = Math.abs(c - col) + Math.abs(r - row);
                if (dist < bestD) {
                    bestD = dist;
                    best = r * cols + c;
                }
            }
        }
        if (best < 0) return new int[]{col, row};      // 满屏：允许叠一格
        return new int[]{best % cols, best / cols};
    }

    /** 自由坐标 → 绘制/命中矩形（避开挖孔）。 */
    private void deskCellRectFree(DeskIcon d) {
        float cellW = ui.dp(CELL_W_DP), cellH = ui.dp(CELL_H_DP);
        d.rect.set(d.freeX, d.freeY, d.freeX + cellW - ui.dp(4f), d.freeY + cellH - ui.dp(6f));
        if (!cutRect.isEmpty() && RectF.intersects(d.rect, cutRect)) {
            d.rect.offset(cutRect.right - d.rect.left + ui.dp(4f), 0f);
            d.freeX = d.rect.left;
        }
    }

    private void addDeskIcon(DeskIcon d) {
        int[] cell = freeCell();
        d.col = cell[0];
        d.row = cell[1];
        deskIcons.add(d);
        saveDeskIcons();
        invalidate();
    }

    private void layoutChrome() {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        taskbar.deadBand = ui.dp(deadBandEffectiveDp());
        taskbar.layout((int) w, (int) Math.max(1, h - imeBottom - keyboardHeight()), 0f, 0f, 0f, windows, apps);   // ★ 贴真底边（键盘打开时抬到键盘上沿）

        // 桌面图标：**统一对齐网格**（贴左侧、自上而下、从左到右）
        // 先把格子规整到当前网格：越界的 / 和前面重复的，重新找空格 ——
        // 绝不用"夹到最后一格"（那会让多个图标叠在同一个位置）。
        normalizeDeskCells();
        // 旧数据里可能存着自由坐标（不对齐），这里一律吸附一次 —— 用户要的是整齐。
        float cellW = ui.dp(CELL_W_DP), cellH = ui.dp(CELL_H_DP);
        for (DeskIcon d : deskIcons) {
            if (d.col < 0 || d.row < 0) {
                if (!Float.isNaN(d.freeX)) {
                    int[] cell = snapCell(d.freeX, d.freeY);
                    d.col = cell[0];
                    d.row = cell[1];
                } else {
                    int[] cell = freeCell();
                    d.col = cell[0];
                    d.row = cell[1];
                }
            }
            if (d.col >= deskCols()) d.col = deskCols() - 1;
            if (d.row >= deskRows()) d.row = deskRows() - 1;
            deskCellRect(d.col, d.row, d.rect);
            d.freeX = d.rect.left;            // freeX/freeY 保留为“当前屏幕坐标”，便于持久化
            d.freeY = d.rect.top;
        }
        alignDeskIconsOnce();

        // 窗口可用区 = **整块屏幕**（真正全屏，不留任何缝隙；任务栏自动隐藏时浮在上面）
        windowArea.set(0f, 0f, w, h);

        for (MacWindow win : windows) {
            float ww = win.target.width(), hh = win.target.height();
            float l = clamp(win.target.left, windowArea.left, Math.max(windowArea.left, windowArea.right - ww));
            float t = clamp(win.target.top, windowArea.top, Math.max(windowArea.top, windowArea.bottom - hh));
            if (l != win.target.left || t != win.target.top) win.setFrame(l, t, l + ww, t + hh);
        }
    }

    // ---------------------------------------------------------------- 窗口管理

    /** 从开始菜单启动一个应用：每个 App 一个独立窗口 + 一块独立虚拟屏。 */
    private void launchApp(AppCatalog.App app) {
        android.util.Log.i("MacDesk", "launchApp " + app.label + " builtin=" + app.builtin);
        taskbar.menuOpen = false;
        trayPanel.open = false;
        invalidate();
        // 内置**动作**（目前只有「截图」）：不建窗口，直接调宿主自己的截图工具。
        if (app.kind == MacWindow.KIND_ACTION) {
            runBuiltinAction(app);
            return;
        }
        if (app.builtin) {
            for (int i = windows.size() - 1; i >= 0; i--) {
                MacWindow w = windows.get(i);
                if (!w.closing && w.kind == app.kind && w.builtinTitle()) {
                    focus(w);
                    invalidate();
                    return;
                }
            }
            spawnWindow(app);
            return;
        }
        if (resumeSuspended(app.pkg, app.userId) != null) return;
        for (int i = windows.size() - 1; i >= 0; i--) {
            MacWindow w = windows.get(i);
            // 远端窗口（R6）不能认领本机的同名 App：它跑在**别的设备**上，包名一样但根本不是同一个东西
            // （实测：点开始菜单里的本机 Calendar，会去聚焦靶机上那个 Calendar 窗口）。
            if (remoteOf(guest(w)) != null) continue;
            // ★ 应用分身：包名相同但用户不同是**两个 App**，不能互相认领
            if (!w.closing && w.kind == MacWindow.KIND_GUEST && app.pkg.equals(w.pkg)
                    && w.userId == app.userId) {
                focus(w);
                invalidate();
                return;
            }
        }
        spawnWindow(app);
    }

    /** 调试：直接为任意组件开一个 guest 窗口（不要求在开始菜单里） */
    void openGuestComponent(String pkg, String act, String label) {
        AppCatalog.App app = new AppCatalog.App(label, pkg, act, null, false,
                MacWindow.KIND_GUEST, 0xFF0A84FF);
        post(new Runnable() {
            @Override
            public void run() {
                spawnWindow(app);
            }
        });
    }

    /** 外部（adb）指定要启动的包名：直接开一个窗口 */
    /** 调试：按「包名 + 用户」启动（应用分身测试用）。 */
    void launchPackage(final String pkg, final int userId) {
        for (AppCatalog.App a : appsAll) {
            if (!a.builtin && pkg.equals(a.pkg) && a.userId == userId) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        launchApp(a);
                    }
                });
                return;
            }
        }
        android.util.Log.w("MacDesk", "launchPackage: 找不到 " + pkg + " user=" + userId);
    }

    void launchPackage(String pkg) {
        for (AppCatalog.App a : apps) {
            if (pkg.equals(a.pkg)) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        launchApp(a);
                    }
                });
                return;
            }
        }
        android.util.Log.w("MacDesk", "launchPackage: 找不到可启动的入口 " + pkg);
    }

    /**
     * 执行一个内置动作（AppCatalog 里 builtin=true + KIND_ACTION 的项）。
     * 两个项都是“动作”不是窗口：
     * <ul>
     *   <li>「截图」→ MainActivity 注入的 screenshotCallback（ScreenshotTool.start），
     *       因为截图要用 Activity 的 Window 做 PixelCopy，DesktopView 自己拿不到；</li>
     *   <li>「键盘」→ vkToggleCallback（VirtualKeyboard 也建在 Activity 层）。</li>
     * </ul>
     */
    private void runBuiltinAction(AppCatalog.App app) {
        taskbar.menuOpen = false;
        trayPanel.open = false;
        if (AppCatalog.PKG_SCREENSHOT.equals(app.pkg)) {
            android.util.Log.i("MacDesk", "内置动作：截图（来源=开始菜单/桌面图标）");
            if (screenshotCallback != null) {
                screenshotCallback.run();
                showHint("截图：拖选区域，单击 = 整屏（Esc 取消）");
            } else {
                android.util.Log.w("MacDesk", "截图回调没注入，无法截图");
                showHint("截图不可用（宿主未就绪）");
            }
            invalidate();
            return;
        }
        if (AppCatalog.PKG_VK.equals(app.pkg)) {
            // 虚拟键盘面板：开关都走同一个回调，vk.toggle(!vk.visible()) 在 MainActivity 里算
            android.util.Log.i("MacDesk", "内置动作：键盘（来源=开始菜单/桌面图标）");
            if (vkToggleCallback != null) {
                vkToggleCallback.run();
            } else {
                android.util.Log.w("MacDesk", "键盘回调没注入，无法开关虚拟键盘");
                showHint("虚拟键盘不可用（宿主未就绪）");
            }
            invalidate();
            return;
        }
        android.util.Log.w("MacDesk", "未知内置动作 " + app.pkg);
    }

    private MacWindow spawnWindow(AppCatalog.App app) {
        // 内置动作（截图 / 键盘）不是窗口：任何路径走到这里都只执行动作、不建窗口
        if (app.kind == MacWindow.KIND_ACTION) {
            runBuiltinAction(app);
            return null;
        }
        // 这个 App 只是被挂起了（进程/虚拟屏/输出都还在）→ 恢复原窗口，秒开
        MacWindow resumed = resumeSuspended(app.pkg, app.userId);
        if (resumed != null) return resumed;
        MacWindow w = new MacWindow(app.label, "", app.kind, app.accent);
        w.appIcon = app.icon;
        w.pkg = app.pkg;
        w.activity = app.activity;
        w.userId = app.userId;      // 应用分身 != 0

        // 默认**窗口化**打开（不占满屏），控制台里可一键切全屏
        w.maximized = false;
        // 这个 App 上次的窗口几何（关窗时已记进 app_geom）→ 直接落回原位、原大小
        RectF start = rememberedFrame(appId(app.pkg, app.activity, app.userId), w);
        if (start == null) start = windowedFrame(w);
        w.restore.set(start);
        w.setFrame(start.left, start.top, start.right, start.bottom);
        w.anim.set(start);
        w.open = 0f;
        windows.add(w);
        focus(w);

        if (w.kind == MacWindow.KIND_VIDEO) {
            VideoPlayer p = new VideoPlayer(getContext());
            if (surfaceHost != null) {
                surfaceHost.addView(p.view, new FrameLayout.LayoutParams(1, 1));
            }
            players.put(w, p);
        } else if (w.kind == MacWindow.KIND_GUEST) {
            VirtualAppDisplay v = new VirtualAppDisplay(getContext(), new Runnable() {
                @Override
                public void run() {
                    postInvalidateOnAnimation();
                }
            }, app.pkg, app.activity, app.label, useTextureTransport(), app.userId);
            // per-app 档案/适配：只对这个 App 生效（其他窗口读自己的条目）
            v.setProfile(profileOf(appId(app.pkg, app.activity)));
            float[] ac = appCfg.get(appId(app.pkg, app.activity, app.userId));
            if (ac != null) {
                v.setFitAspect(ac.length > 1 ? ac[1] > 0.5f : true);
                v.setStrictRes(ac.length > 3 && ac[3] > 0.5f);
                // 没有历史配置 → 用默认 50%；有就按用户设的
                if (ac.length > 4 && ac[4] >= VirtualAppDisplay.ZOOM_MIN) {
                    v.setZoomPct(Math.round(ac[4]));
                } else {
                    v.setZoomPct(VirtualAppDisplay.DEFAULT_ZOOM);
                }
                // 输入方式：默认触摸（老配置没有第 6 列 → 0）；1=注入鼠标 2=真鼠标(uhid)
                // 老配置里可能是 2（真鼠标/uhid）；uhid 鼠标不可用时 VirtualAppDisplay 会降级成 1
                v.setMouseMode(ac.length > 5 ? (int) ac[5] : 0);
                // 右键行为 / 键盘通道（老配置没有这两列 → 0=返回 / 注入）
                v.setRightClick(ac.length > 6 ? (int) ac[6] : 0);
                v.setKeyMode(ac.length > 7 ? (int) ac[7] : 0);
                // 鼠标语义（per-app）：app_cfg 第 10 列（下标 9），老配置没有 → 0 = scrcpy
                v.setMouseScheme(MOUSE_SCHEME_VALUES[
                        ac.length > 9 ? Math.max(0, Math.min(2, (int) ac[9])) : 0]);
                // 右上角三颗状态键的开关也在这里恢复（老配置没有第 9 列 → 三颗全开）
                w.chromeMask = (ac.length > 8 ? (int) ac[8] : MacWindow.CHROME_ALL)
                        & MacWindow.CHROME_ALL;   // 掩掉已删除的「⌨」位
                if (ac.length > 2 && ac[2] >= 0f) {
                    final int mode = (int) ac[2];
                    w.forcedRotation = mode;
                    // 虚拟屏要过一会儿才有 displayId，稍后再下发方向
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            setGuestRotation(v, mode);
                        }
                    }, 2500L);
                }
            } else {
                // 默认「保持比例」：内容区按档案比例居中，拖角即等比缩放，黑边恒为 0
                v.setFitAspect(true);
            }
            guests.put(w, v);
        } else {
            w.info = systemInfo();
        }
        removeCallbacks(hudTick);
        postDelayed(hudTick, 500L);
        layoutChrome();
        invalidate();
        return w;
    }

    private String[] systemInfo() {
        int vd = localGuestCount();
        return new String[]{
                "#MacDesk · Windows 风格自绘桌面",
                "版本        v0.6",
                "分辨率      " + getWidth() + " × " + getHeight() + " px",
                "密度        " + deskDpi + " dpi（固定；系统 "
                        + (int) (getResources().getDisplayMetrics().density * 160) + "）",
                "任务栏      " + Taskbar.SIZE_NAMES[taskbar.sizeIndex]
                        + "（" + (int) taskbar.height() + "px）",
                "",
                "窗口        " + windows.size() + " 个",
                "虚拟屏      " + vd + " 块（每窗口一块）",
                "GPU         " + glRenderer,
                "Shizuku     " + ShizukuBridge.status(),
                "",
                "每个 App 都在自己的 VirtualDisplay 里运行，",
                "画面抓帧后镜像绘制进本窗口（scrcpy 思路）。",
        };
    }

    private void refreshInfoWindows() {
        String[] info = systemInfo();
        for (MacWindow w : windows) {
            if (w.kind == MacWindow.KIND_GENERIC) w.info = info;
        }
    }

    private void focus(MacWindow w) {
        boolean changed = (active != w);
        for (MacWindow o : windows) o.focused = (o == w);
        w.focused = true;
        w.minimized = false;
        windows.remove(w);
        windows.add(w);
        active = w;
        // 键盘目标 = 用户最近聚焦的那个窗口。**只用 active 不够**：active 会被任务栏点击、
        // 窗口抬升、旋转等路径改来改去，一旦在两次按键之间变化，按键就会"随机"落到另一个
        // App（用户反馈的原话）。这里把"最近点击/聚焦的 guest 窗口"钉住，按键只认它。
        if (w.kind == MacWindow.KIND_GUEST) keyTarget = w;
        if (changed) {
            // 窗口切换会让系统的 focused display 跟着变（每块 VD 都带 OWN_FOCUS），
            // 实体键盘可能被系统直接送给那块 VD —— 稍后把输入焦点抢回宿主（见 scheduleFocusReclaim）。
            scheduleFocusReclaim();
            android.util.Log.i("MacDesk", "聚焦窗口 win=" + w.title + " kind=" + w.kind
                    + " keyTarget=" + (keyTarget == null ? "-" : keyTarget.title));
        }
    }

    private void raiseFocusable() {
        for (int i = windows.size() - 1; i >= 0; i--) {
            MacWindow w = windows.get(i);
            if (!w.closing && !w.minimized && !w.suspended) {
                focus(w);
                return;
            }
        }
        active = null;
    }

    /**
     * 默认窗口几何：内容区按**档案**在 k=1 时的尺寸（默认 540×960 → VD 恰好 = 1080×1920），
     * 屏幕放不下就占满可用高度，多个窗口错开堆叠。
     */
    /** 上次这个 App 的窗口矩形（按屏幕比例存过）；没有/屏幕太小就返回 null 用默认摆法。 */
    private RectF rememberedFrame(String id, MacWindow w) {
        float[] g = appGeom.get(id);
        if (g == null || g.length < 4) return null;
        float sw = getWidth(), sh = getHeight();
        if (sw <= 0 || sh <= 0) return null;
        RectF r = new RectF(g[0] * sw, g[1] * sh, (g[0] + g[2]) * sw, (g[1] + g[3]) * sh);
        // 尺寸要合理（窗口化时不该是整屏，也不该小到点不中），否则退回默认摆法
        if (r.width() < ui.dp(160f) || r.height() < ui.dp(120f)) return null;
        if (r.width() > windowArea.width() || r.height() > windowArea.height()) return null;
        // 夹回可见区域（分辨率/方向变了以后旧比例可能落到屏外）
        float l = clamp(r.left, windowArea.left, Math.max(windowArea.left, windowArea.right - r.width()));
        float t = clamp(r.top, windowArea.top, Math.max(windowArea.top, windowArea.bottom - r.height()));
        r.offset(l - r.left, t - r.top);
        return r;
    }

    private RectF windowedFrame(MacWindow w) {
        float barH = taskbar.height() + ui.dp(6f);
        float availH = windowArea.height() - barH - ui.dp(12f);
        ScreenProfile prof = (w != null && w.kind == MacWindow.KIND_GUEST && w.pkg != null)
                ? profileOf(appIdOf(w)) : null;
        float aspect = prof != null ? prof.aspect() : 9f / 16f;
        float contentH = prof != null ? prof.displayH() : ScreenProfile.REF_H;
        // 内容区四边各让 1px 给边框（guestSlot 的 inset）：帧比内容大 2px，
        // 这样 k=1 时 VD 恰好等于档案本身（默认 540+2 × 960+2 → 1080×1920@320）。
        float hh = Math.min(availH, contentH + 2f);
        float ww = Math.min((hh - 2f) * aspect + 2f, windowArea.width() - ui.dp(16f));
        int n = 0;
        for (MacWindow o : windows) if (!o.closing) n++;    // 第一个窗口正好居中
        n = Math.min(n, 5);
        float l = windowArea.centerX() - ww / 2f + n * ui.dp(20f);
        float t = windowArea.top + (windowArea.height() - barH - hh) / 2f;
        l = clamp(l, ui.dp(6f), Math.max(ui.dp(6f), windowArea.right - ww - ui.dp(6f)));
        t = clamp(t, ui.dp(4f), Math.max(ui.dp(4f), windowArea.bottom - barH - hh));
        return new RectF(l, t, l + ww, t + hh);
    }

    // --------------------------------------------------- per-app 显示档案

    private static final String SEP = String.valueOf((char) 1);

    /**
     * per-app 显示档案：{@code app_prof} 里一行 {@code id SEP w SEP h SEP dpi}。
     * key 与会话 id 一致（{@code pkg + "/" + activity}），所以改 A 窗口不影响 B 窗口。
     */
    private final Map<String, ScreenProfile> appProf = new java.util.HashMap<>();

    private void loadAppProf() {
        appProf.clear();
        String raw = cfg().getString("app_prof", "");
        if (raw.isEmpty()) return;
        for (String line : raw.split("\n")) {
            String[] f = line.split(SEP);
            if (f.length < 4) continue;
            try {
                ScreenProfile p = new ScreenProfile(Integer.parseInt(f[1]),
                        Integer.parseInt(f[2]), Integer.parseInt(f[3])).clamped();
                appProf.put(f[0], p);
            } catch (Throwable t) {
                android.util.Log.w("MacDesk", "app_prof 行解析失败: " + line, t);
            }
        }
        android.util.Log.i("MacDesk", "app_prof 已加载 n=" + appProf.size());
    }

    ScreenProfile profileOf(String id) {
        ScreenProfile p = id == null ? null : appProf.get(id);
        return p != null ? p : ScreenProfile.def();
    }

    private void saveAppProf(String id, ScreenProfile p) {
        if (id == null || p == null) return;
        appProf.put(id, p);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, ScreenProfile> e : appProf.entrySet()) {
            sb.append(e.getKey()).append(SEP)
                    .append(e.getValue().w).append(SEP)
                    .append(e.getValue().h).append(SEP)
                    .append(e.getValue().dpi).append('\n');
        }
        cfg().edit().putString("app_prof", sb.toString()).apply();
        android.util.Log.i("MacDesk", "app_prof 已保存 id=" + id + " prof=" + p
                + " dp=" + p.dpW() + "x" + p.dpH());
    }

    private void toggleMaximize(MacWindow w) {
        if (!w.maximized) {
            w.restore.set(w.target);
            w.maximized = true;
            w.setFrame(windowArea.left, windowArea.top, windowArea.right, windowArea.bottom);
        } else {
            w.maximized = false;
            w.autoMaximized = false;
            // restore 可能太小/空，也可能方向与当前内容不一致（横屏时点的全屏）→ 统一在这里修
            RectF r = restoreFrameFor(w, w.restore);
            w.restore.set(r);
            w.setFrame(r.left, r.top, r.right, r.bottom);
            w.anim.set(w.target);
            android.util.Log.i("MacDesk", "退出全屏还原 win=" + w.title + " -> "
                    + rectStr(r) + " max=0");
        }
        focus(w);
        invalidate();
        GuestBackend g = guest(w);
        android.util.Log.i("MacDesk", "toggleMaximize kind=" + (g == null ? "-" : g.kindName())
                + " " + w.title
                + " → " + (w.maximized ? "满屏" : "窗口化")
                // 几何与可用区都打出来：远端窗口的「最大化 = 视口等于工作区」靠这两行对账
                + " frame=" + rectStr(w.target) + " area=" + rectStr(windowArea)
                + " max=" + (w.maximized ? 1 : 0));
    }

    /** 任务栏：窗口满屏时自动隐藏，摸到底边短暂呼出；托盘里可切成常显。 */
    /** 屏幕点落在最上层窗口上（含最小化/关闭过滤）。 */
    private MacWindow windowAtPoint(float x, float y) {
        for (int i = windows.size() - 1; i >= 0; i--) {
            MacWindow w = windows.get(i);
            if (w.closing || w.minimized || w.suspended || w.open < 0.9f) continue;
            if (w.anim.contains(x, y)) return w;
        }
        return null;
    }

    private boolean pointInSlot(MacWindow w, float x, float y) {
        return w != null && !w.slot.isEmpty() && w.slot.contains(x, y);
    }

    /**
     * 结束当前 guest 触摸并保证给 guest 发一次 UP。
     * 之前 CANCEL / BUTTON_RELEASE / 丢失 UP 时没有发 UP，
     * guest 一直停在"按下"状态 → 后面每次点击都被当成同一次手势的延续
     * → 表现就是"要点很多下才偶尔生效"。
     */
    private final Runnable touchWatchdog = new Runnable() {
        @Override
        public void run() {
            if (guestPtrs.size() > 0) {
                // 多窗口并发：按 guest 判超时。每根指针都有自己的 lastActiveAt，
                // 所以 A 的 MOVE 不会给 B 续期，B 真丢了 UP 到点就被收尾。
                java.util.ArrayList<VirtualAppDisplay> expired = new java.util.ArrayList<>();
                long now = SystemClock.uptimeMillis();
                for (int i = 0; i < guestPtrs.size(); i++) {
                    GuestPtr p = guestPtrs.valueAt(i);
                    if (now - p.lastActiveAt >= TOUCH_WATCHDOG_MS && !expired.contains(p.g)) {
                        expired.add(p.g);
                    }
                }
                for (VirtualAppDisplay g : expired) {
                    android.util.Log.w("MacDesk", "MT 触摸超时未收到 UP，强制释放 ptrs="
                            + ptrCountOf(g));
                    finishGuestPtrGroup(g, null, "watchdog");
                }
                armTouchWatchdog();          // 还剩指针 → 按剩下的最早期限续期
                return;
            }
            if (touchGuest != null) {
                android.util.Log.w("MacDesk", "触摸超时未收到 UP，强制释放 kind="
                        + touchGuest.kindName());
                endGuestTouch();
            }
        }
    };

    /**
     * 触摸看门狗的判定时长（是**兜底**，不是"按压上限"）。
     *
     * <p>它的唯一职责是：万一 UP/CANCEL 丢了（历史问题：CANCEL、鼠标通道的 BUTTON_RELEASE、
     * 指针捕获变化都可能让 guest 一直停在"按下"状态，之后每次点击都被当成同一次手势），
     * 也要能把按压收回来。
     *
     * <p>**但它绝不能打断合法的长按**。旧的 4 秒会在第 4000ms 强制发 UP ——
     * 实测日志（`input swipe 1200 500 1200 500 6000`）：
     * <pre>
     *   16:24:01.229 guest touch DOWN 540,953
     *   16:24:05.229 触摸超时未收到 UP，强制释放
     *   16:24:05.232 guest touch UP 540,953 held=4001ms   ← 用户还按着，被我们松开了
     * </pre>
     * 于是"按住说话 / 按住连拍 / 游戏中按住开火"这类操作到 4 秒就断。
     * 现在抬到 120 秒（远大于任何真实长按，微信语音上限 60 秒也不会被切），
     * 同时手势进行中每收到 MOVE 就续期，真正的丢失 UP 由焦点丢失/CANCEL/卸载兜底。
     */
    private static final long TOUCH_WATCHDOG_MS = 120_000L;

    private void armTouchWatchdog() {
        removeCallbacks(touchWatchdog);
        if (guestPtrs.size() == 0 && touchGuest == null) return;
        // 指针表非空时按**最早到期**的那根指针排下一次检查（每家的手势各自独立续期）
        long now = SystemClock.uptimeMillis();
        long wait = TOUCH_WATCHDOG_MS;
        for (int i = 0; i < guestPtrs.size(); i++) {
            long at = guestPtrs.valueAt(i).lastActiveAt + TOUCH_WATCHDOG_MS;
            wait = Math.min(wait, Math.max(1L, at - now));
        }
        postDelayed(touchWatchdog, wait);
    }

    /** 抬手：立即发送（点击走 shell tap，本身原子可靠；不要再人为补时长）。 */
    private void finishGuestTouch(MacWindow w, float x, float y) {
        if (w != null && !w.slot.isEmpty()) {
            float[] p = slotToVd(w, x, y);
            endGuestTouch(p[0], p[1]);
        } else {
            endGuestTouch();
        }
    }

    private void endGuestTouch() {
        endGuestTouch(guestVdX, guestVdY);
    }

    private void endGuestTouch(float vx, float vy) {
        removeCallbacks(touchWatchdog);
        // 顶部带单击的延迟 UP 属于上一次手势：新触摸开始/手势结束时都必须撤销
        if (pendingTapUp != null) {
            removeCallbacks(pendingTapUp);
            pendingTapUp = null;
        }
        GuestBackend g = touchGuest;
        touchGuest = null;
        if (g == null) return;
        // 远端后端：没有 shell tap 兜底、也没有 uhid，直接注入一条 TOUCH UP（按下时长由对端自己算）
        if (!(g instanceof VirtualAppDisplay)) {
            long held = SystemClock.uptimeMillis() - guestDownAt;
            g.touchUp(vx, vy, guestDownAt);
            if (mode == MODE_GUEST_TOUCH) mode = MODE_IDLE;
            touchWindow = null;
            android.util.Log.i("MacDesk", "guest touch UP kind=" + g.kindName()
                    + " display=" + g.displayId() + " vd=" + (int) vx + "," + (int) vy
                    + " held=" + held + "ms");
            return;
        }
        VirtualAppDisplay lg = (VirtualAppDisplay) g;
        // ★ 关键：保证 guest 侧的按下时长 ≥ MIN_HOLD_MS。
        //   真鼠标瞬放（DOWN→RELEASE 只隔几 ms）时立刻发 UP，App 会把这次点击当噪声丢掉
        //   （用户实测："有短暂被点中的提示但没触发；偶尔能触发的是按得稍久的那次"）。
        long held = SystemClock.uptimeMillis() - guestDownAt;
        // 鼠标直通：真鼠标的抬脚本就是"瞬放"，不需要（也不能）用 touch 的 MIN_HOLD 补齐
        // 点击走 shell tap：按下时长由 `input tap` 自己保证（原子 DOWN+UP），不需要再拖 60ms
        long delay = (lg.mouseMode() != 0 || lg.shellTapRoute()) ? 0L
                : Math.max(0L, MIN_HOLD_MS - held);
        final VirtualAppDisplay gg = lg;
        final float ux = vx, uy = vy;
        final boolean uhid = lg.mouseMode() == 2;
        final MacWindow uw = touchWindow;      // 日志用（下面会清空）
        if (delay <= 0L) {
            if (uhid) uhidButton(gg, uw, MouseBind.BTN_PRIMARY, false, "左键抬起");
            else gg.touchUp(ux, uy);
            android.util.Log.i("MacDesk", "guest touch UP " + (int) ux + "," + (int) uy
                    + " held=" + held + "ms");
        } else {
            postDelayed(new Runnable() {
                @Override
                public void run() {
                    gg.touchUp(ux, uy);
                    android.util.Log.i("MacDesk", "guest touch UP " + (int) ux + "," + (int) uy
                            + " held=" + (SystemClock.uptimeMillis() - guestDownAt) + "ms(补齐)");
                }
            }, delay);
        }
        if (mode == MODE_GUEST_TOUCH) mode = MODE_IDLE;
        touchGuest = null;
        touchWindow = null;
    }

    /**
     * 窗口内按下：鼠标/手指/BUTTON_PRESS 补发 全走这一个入口。
     * 不依赖 w.live（画面是否在动≠能否输入）。
     */
    /**
     * 窗口内按下：**本机与远端同一个入口**（clamp 进 slot → {@link #slotToVd} → 后端 inject）。
     *
     * <p>只有两处真的只有本机有（所以按 kind 判一下，而不是整条链分叉）：
     * <ul>
     *   <li>uhid 真鼠标档：手指 = 左键位图，位移走相对增量（远端没有 uhid，见 RemoteSession.mouseUhid）；</li>
     *   <li>多指分流表 {@code guestPtrs}：那张表按 VirtualAppDisplay 记指针，远端是单指语义
     *       （服务端一条 TOUCH 流一只手势），登记进去只会被静默丢掉。</li>
     * </ul>
     */
    private void beginGuestTouch(MacWindow w, float x, float y) {
        GuestBackend g = guest(w);
        if (g == null) return;
        if (!w.live) {
            android.util.Log.i("MacDesk", "点击窗口（画面暂停中，仍接受输入）"
                    + " kind=" + g.kindName() + " live=" + w.live
                    + " at=" + (int) x + "," + (int) y);
        }
        guestKeyGrab = true;
        // 上一次若没收到 UP，先补一个 —— 但**只在指针表为空时**：表非空说明别的手指还按着
        // 另一个窗口，把它们收掉就会让那个窗口的 App 收到 CANCEL（多窗口并发的唯一要求）。
        if (guestPtrs.size() == 0) endGuestTouch();
        // letterbox 黑边：窗口比例与 VD 比例不同时 slot 外是黑边，落点 clamp 进 slot 再注入，
        // 这样点黑边也有反馈（不会静默丢弃，也不会把事件送到屏幕外面）
        float inX = clamp(x, w.slot.left + 1f, w.slot.right - 1f);
        float inY = clamp(y, w.slot.top + 1f, w.slot.bottom - 1f);
        if (inX != x || inY != y) {
            android.util.Log.i("MacDesk", "guest 点击 clamp 进 slot " + (int) x + "," + (int) y
                    + " → " + (int) inX + "," + (int) inY
                    + " slot=" + (int) w.slot.left + "," + (int) w.slot.top
                    + "," + (int) w.slot.right + "," + (int) w.slot.bottom);
        }
        float[] p = slotToVd(w, inX, inY);
        guestVdX = p[0];
        guestVdY = p[1];
        // 记在这一个窗口上（不是全局 guestVdX/Y）：⌨ 召唤键盘要“重放最后一击”，
        // 而全局那份会被另一个窗口的点击覆盖。
        w.lastTouchX = inX;
        w.lastTouchY = inY;
        w.lastTouchAt = SystemClock.uptimeMillis();
        guestDownAt = SystemClock.uptimeMillis();
        VirtualAppDisplay lg = localOf(g);
        if (lg != null && lg.mouseMode() == 2) {
            // 真鼠标档：只发 HID 按钮位图 + 记锚点，**不再自动进独占**。
            // 实测（emulator-5554, API 36）：uhid 鼠标设备上 requestPointerCapture 一律失败，
            // InputReader 报 "Cannot request pointer capture, device is not in MODE_POINTER"
            // ——uhid 是"外接相对指针"，不是系统眼里的活动指针设备，捕获接口对它就不可用。
            // 自动进独占只会骗自己（标记锁住了、光标照样跑出窗口），所以改成显式开关。
            if (exclusiveEnabled) enterExclusive(w, "uhid-down");
            uhidAnchor(w, p[0], p[1]);
            uhidButton(lg, w, MouseBind.BTN_PRIMARY, true, "左键按下");
        } else {
            g.touchDown(p[0], p[1], guestDownAt);
        }
        touchGuest = g;
        touchWindow = w;
        mode = MODE_GUEST_TOUCH;
        armTouchWatchdog();
        guestDownX = x - w.slot.left;
        guestDownY = y - w.slot.top;
        android.util.Log.i("MacDesk", "guest DOWN kind=" + g.kindName()
                + " win=" + w.title + " display=" + g.displayId()
                + " vd=" + (int) p[0] + "," + (int) p[1]
                + " rot=" + w.rot + " slot=" + rect(w.slot)
                + " vdgeom=" + g.vdW() + "x" + g.vdH()
                + (lg != null ? " mode=" + MouseBind.mouseModeName(lg.mouseMode()) : ""));
    }

    /**
     * 把当前 MotionEvent 的**全部指针**映射到虚拟屏坐标并转发给 guest。
     *
     * <p>为什么整组一起发：MotionEvent 的多指语义要求一条事件带全部指针 + actionIndex 说明谁变了。
     * 单指手势仍走原来的 touchDown/touchMove/touchUp（快路径、可走 shell tap）。
     *
     * @param action 0=DOWN 1=MOVE 2=UP 3=POINTER_DOWN 4=POINTER_UP
     */
    private boolean forwardMultiTouch(MacWindow w, MotionEvent e, int action, int actionIndex) {
        // ★ 只按 GuestBackend 取：远端也有多指通道（协议 MULTI，T01 已校验），
        //   以前这里只认本机后端，远端窗口的第二根手指直接掉进"未归属"被丢掉。
        GuestBackend g = guest(w);
        if (g == null || !g.caps().multiTouch) return false;
        if (g.mouseMode() != 0) {
            // 鼠标档手势起点是 SOURCE_MOUSE 的 DOWN，再混进触摸多指事件会让 App 收到 CANCEL。
            // 多指手势只属于触摸语义，这条通道在鼠标模式下直接跳过。
            android.util.Log.i("MacDesk", "guest multi 跳过（" + MouseBind.mouseModeName(g.mouseMode())
                    + "档）");
            return false;
        }
        int n = e.getPointerCount();
        if (n <= 0) return false;
        int[] ids = new int[n];
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            ids[i] = e.getPointerId(i);
            float[] p = slotToVd(w, e.getX(i), e.getY(i));
            xs[i] = p[0];
            ys[i] = p[1];
        }
        g.touchMulti(action, actionIndex, ids, xs, ys, guestDownAt);
        android.util.Log.i("MacDesk", "guest multi act=" + action + " idx=" + actionIndex
                + " n=" + n + " ids=" + java.util.Arrays.toString(ids));
        return true;
    }

    // ------------------------------------------------- 每指针手势路由（多窗口并发）

    /** 某个 guest 现在按着几根指针（0 = 这条手势已收尾）。 */
    private int ptrCountOf(VirtualAppDisplay g) {
        int n = 0;
        for (int i = 0; i < guestPtrs.size(); i++) {
            if (guestPtrs.valueAt(i).g == g) n++;
        }
        return n;
    }

    /** guest 内最大指针 id + 1：抬起后的空位不回收，避免和还在按着的指针撞 id。 */
    private int nextGuestIdOf(VirtualAppDisplay g) {
        int max = -1;
        for (int i = 0; i < guestPtrs.size(); i++) {
            GuestPtr p = guestPtrs.valueAt(i);
            if (p.g == g) max = Math.max(max, p.guestId);
        }
        return max + 1;
    }

    /** 这条手势（该 guest）的按下时刻 = 它最早那根指针的 downTime。 */
    private long ptrDownAtOf(VirtualAppDisplay g) {
        long t = 0;
        for (int i = 0; i < guestPtrs.size(); i++) {
            GuestPtr p = guestPtrs.valueAt(i);
            if (p.g != g) continue;
            if (t == 0 || p.downTime < t) t = p.downTime;
        }
        return t == 0 ? SystemClock.uptimeMillis() : t;
    }

    /**
     * 手指落点所属的 guest 窗口：只认**内容区**（`HIT_BODY`）。
     * 标题带/四角/任务栏/面板/桌面图标都不算 —— 那些走旧的单手势代码。
     * letterbox 黑边仍算内容区（旧路径也是 clamp 进 slot 再注入，否则第二根手指压在黑边上就静默丢失）。
     *
     * <p>判据是 {@link #guest(MacWindow)}（本机 + 远端），不是 {@link #guestOf(MacWindow)}：远端窗口
     * 没有 VirtualAppDisplay，用 guestOf 判会让它的第二根手指恒被当成"未归属"丢弃 —— 双指缩放的
     * POINTER_DOWN 永远发不出去，而 MOVE 仍会发 MULTI（服务端照样打 ptrs=2），正好是"日志像成功、
     * 实际不缩放"的假成功。调用方据 {@code guestOf(w)==null} 区分"登记本机指针表"与"整组转发"。
     */
    private MacWindow guestPtrTarget(float x, float y) {
        MacWindow w = windowAtPoint(x, y);
        if (w == null || w.kind != MacWindow.KIND_GUEST) return null;
        if (w.slot.isEmpty()) return null;
        if (w.hitTest(x, y, ui) != MacWindow.HIT_BODY) return null;
        return guest(w) == null ? null : w;
    }

    /**
     * 把一根指针登记给某个 guest，并按「这个 guest 之前有没有指针」决定发 DOWN 还是 POINTER_DOWN。
     *
     * @param primary 是不是本次 ACTION_DOWN 的第一根手指。是 → 照旧占用单手势全局量
     *                （touchGuest/touchWindow/mode），因为 hover、guestKeyGrab、finishGuestTouch、
     *                看门狗都还依赖它们。
     */
    private void addGuestPtr(MacWindow w, VirtualAppDisplay g, int hostId, float x, float y,
                             boolean primary) {
        GuestPtr p = new GuestPtr();
        p.g = g;
        p.w = w;
        p.hostId = hostId;
        p.lastX = x;
        p.lastY = y;
        p.lastActiveAt = SystemClock.uptimeMillis();
        int count = ptrCountOf(g);
        if (count == 0) {
            if (primary) {
                beginGuestTouch(w, x, y);            // 旧路径：clamp + touchDown + 日志 + 看门狗
                p.guestId = 0;
                p.downTime = guestDownAt;
            } else {
                p.guestId = 0;
                p.downTime = p.lastActiveAt;
                beginGuestPtrGesture(w, g, x, y);    // 第二个窗口的第一根手指：只发 DOWN，不碰全局
            }
            guestPtrs.put(hostId, p);
            android.util.Log.i("MacDesk", "MT 指针归属 host=" + hostId + " win=" + w.title
                    + " guestId=" + p.guestId + " cnt=1 act=DOWN"
                    + " primary=" + primary);
        } else {
            // 同一窗口的第二根及以后：一次事件带全部指针（双指缩放靠它）
            p.guestId = nextGuestIdOf(g);
            p.downTime = ptrDownAtOf(g);
            guestPtrs.put(hostId, p);
            android.util.Log.i("MacDesk", "MT 指针归属 host=" + hostId + " win=" + w.title
                    + " guestId=" + p.guestId + " cnt=" + ptrCountOf(g) + " act=POINTER_DOWN");
            sendGuestPointers(g, 3, p);
        }
        armTouchWatchdog();
    }

    /**
     * 第二家 guest 的第一根手指：等价于 {@link #beginGuestTouch} 的注入部分，但**不碰**
     * touchGuest/touchWindow/guestVdX/guestVdY/mode —— 那几个是单份状态，被第二家占了
     * 第一家的收尾（finishGuestTouch/handleUp）就会打到错的人身上。
     */
    private void beginGuestPtrGesture(MacWindow w, VirtualAppDisplay g, float x, float y) {
        scheduleFocusReclaim();   // 触摸 guest 会让系统把焦点切到那块 VD：稍后抢回来（见该方法注释）
        guestKeyGrab = true;
        float inX = clamp(x, w.slot.left + 1f, w.slot.right - 1f);
        float inY = clamp(y, w.slot.top + 1f, w.slot.bottom - 1f);
        float[] v = slotToVd(w, inX, inY);
        g.touchDown(v[0], v[1]);
        android.util.Log.i("MacDesk", "MT guest DOWN(第二家) win=" + w.title
                + " vd=" + (int) v[0] + "," + (int) v[1] + " rot=" + w.rot);
    }

    /**
     * 把**这个 guest 当前全部指针**整组发给它（一条事件带全部指针，actionIndex 指向 changed）。
     * 坐标各自按自己窗口的 slot 换算：不同窗口的几何不同，不能共用一个 slot。
     */
    private void sendGuestPointers(VirtualAppDisplay g, int action, GuestPtr changed) {
        int n = ptrCountOf(g);
        if (n <= 0) return;
        int[] ids = new int[n];
        float[] xs = new float[n];
        float[] ys = new float[n];
        int idx = 0, changedIdx = -1;
        for (int i = 0; i < guestPtrs.size(); i++) {
            GuestPtr p = guestPtrs.valueAt(i);
            if (p.g != g) continue;
            float[] v = slotToVd(p.w, p.lastX, p.lastY);
            ids[idx] = p.guestId;
            xs[idx] = v[0];
            ys[idx] = v[1];
            if (p == changed) changedIdx = idx;
            idx++;
        }
        if (changedIdx < 0) changedIdx = 0;
        g.touchMulti(action, changedIdx, ids, xs, ys, ptrDownAtOf(g));
        android.util.Log.i("MacDesk", "MT guest multi act=" + action + " idx=" + changedIdx
                + " n=" + n + " ids=" + java.util.Arrays.toString(ids)
                + " win=" + (changed == null ? "-" : changed.w.title));
    }

    /** MOVE：更新表里指针的坐标/活动时间，再按 guest 分组逐家发（1 指走 touchMove 旧路径，≥2 指整组发）。 */
    private void dispatchGuestPointerMoves(MotionEvent e) {
        int n = e.getPointerCount();
        long now = SystemClock.uptimeMillis();
        int unknown = 0;
        for (int i = 0; i < n; i++) {
            GuestPtr p = guestPtrs.get(e.getPointerId(i));
            if (p == null) {
                unknown++;
                continue;
            }
            p.lastX = e.getX(i);
            p.lastY = e.getY(i);
            p.lastActiveAt = now;
        }
        if (unknown > 0) logDroppedPointer("MOVE", -1, 0f, 0f, unknown);
        armTouchWatchdog();              // 手势还活着：续期（长按/慢拖不该被兜底定时器切掉）
        if (now - moveThrottleAt < 16L) return;   // ≤60Hz，与旧路径同一阈值
        moveThrottleAt = now;

        IdentityHashMap<VirtualAppDisplay, ArrayList<GuestPtr>> groups = new IdentityHashMap<>();
        for (int i = 0; i < guestPtrs.size(); i++) {
            GuestPtr p = guestPtrs.valueAt(i);
            ArrayList<GuestPtr> list = groups.get(p.g);
            if (list == null) {
                list = new ArrayList<>(2);
                groups.put(p.g, list);
            }
            list.add(p);
        }
        for (Map.Entry<VirtualAppDisplay, ArrayList<GuestPtr>> en : groups.entrySet()) {
            VirtualAppDisplay g = en.getKey();
            ArrayList<GuestPtr> list = en.getValue();
            if (list.size() > 1) {
                sendGuestPointers(g, 1, null);        // ≥2 指：整组发（双指缩放）
                continue;
            }
            GuestPtr p = list.get(0);
            float[] v = slotToVd(p.w, p.lastX, p.lastY);
            if (g == touchGuest) {                    // 主手势继续维护全局 VD 坐标（收尾日志用）
                guestVdX = v[0];
                guestVdY = v[1];
            }
            if (g.mouseMode() == 2) {
                // 真鼠标档不进表（见 addGuestPtr 的调用点），走到这里说明状态不干净：跳过并留证据
                android.util.Log.i("MacDesk", "MT move 跳过 uhid 档 win=" + p.w.title);
                continue;
            }
            // ★ 只剩一根手指时**必须带上它真实的 guestId**。
            //   双指缩放时 ids 一般是 [0,1]，抬起 0 号后剩下的那根 guestId=1；
            //   旧代码这时调 touchMove()/touchUp()，而它们发的永远是**指针 0** ——
            //   于是 guest 那边 0 号已经抬起、却继续收到 0 号的 MOVE/UP，
            //   真正的 1 号指针永远收不到抬起 → 手势卡死（表现为"双指放大后画面僵住"）。
            if (p.guestId == 0) {
                g.touchMove(v[0], v[1]);
            } else {
                g.touchMulti(1, 0, new int[]{p.guestId}, new float[]{v[0]}, new float[]{v[1]},
                        ptrDownAtOf(g));
                android.util.Log.i("MacDesk", "MT move 单指带 id=" + p.guestId
                        + " win=" + p.w.title);
            }
        }
    }

    /**
     * 抬一根指针：该 guest 还有别的指针 → POINTER_UP（按协议仍带抬起的那根），否则 touchUp 收尾。
     * 按下时归属哪个窗口就跟到抬起，中途跨窗口移动也不换主（换主必然让前一家收到 CANCEL）。
     */
    private void removeGuestPtr(int hostId, float x, float y, String why) {
        GuestPtr p = guestPtrs.get(hostId);
        if (p == null) {
            logDroppedPointer(why, hostId, x, y, 0);
            return;
        }
        p.lastX = x;
        p.lastY = y;
        VirtualAppDisplay g = p.g;
        long downAt = ptrDownAtOf(g);
        boolean last = ptrCountOf(g) <= 1;
        if (!last) sendGuestPointers(g, 4, p);
        guestPtrs.remove(hostId);
        android.util.Log.i("MacDesk", "MT 指针抬起 host=" + hostId + " win=" + p.w.title
                + " guestId=" + p.guestId + " left=" + ptrCountOf(g) + " why=" + why);
        if (last) finishGuestPtrs(g, p.w, x, y, downAt, why, p.guestId);
    }

    /** 收掉某一个 guest 的全部指针（不按指针逐个来：UP/CANCEL/看门狗都是整家收尾）。 */
    private void finishGuestPtrGroup(VirtualAppDisplay g, float[] evXY, String why) {
        GuestPtr pivot = null;
        long downAt = ptrDownAtOf(g);
        for (int i = 0; i < guestPtrs.size(); i++) {
            GuestPtr p = guestPtrs.valueAt(i);
            if (p.g == g) pivot = p;
        }
        if (pivot == null) return;
        for (int i = guestPtrs.size() - 1; i >= 0; i--) {
            if (guestPtrs.valueAt(i).g == g) guestPtrs.removeAt(i);
        }
        float px = (evXY != null && g == touchGuest) ? evXY[0] : pivot.lastX;
        float py = (evXY != null && g == touchGuest) ? evXY[1] : pivot.lastY;
        finishGuestPtrs(g, pivot.w, px, py, downAt, why);
    }

    /** ACTION_UP / CANCEL：表里剩下的指针全部收尾（每家一次 UP，日志带 why）。 */
    private void finishAllGuestPtrs(float x, float y, String why) {
        if (guestPtrs.size() == 0) return;
        ArrayList<VirtualAppDisplay> gs = new ArrayList<>();
        for (int i = 0; i < guestPtrs.size(); i++) {
            VirtualAppDisplay g = guestPtrs.valueAt(i).g;
            if (!gs.contains(g)) gs.add(g);
        }
        float[] evXY = new float[]{x, y};
        for (VirtualAppDisplay g : gs) finishGuestPtrGroup(g, evXY, why);
    }

    /**
     * 某个 guest 的手势收尾：发一次 UP（保留旧的 MIN_HOLD 60ms 补齐 —— 瞬放会被 App 当噪声丢弃）。
     * 只有它就是主手势时才顺手复位单手势全局量，否则别家的 mode/touchGuest 会被无辜清掉。
     */
    private void finishGuestPtrs(VirtualAppDisplay g, MacWindow w, float x, float y,
                                 long downAt, String why) {
        finishGuestPtrs(g, w, x, y, downAt, why, 0);
    }

    /**
     * 收尾时也要带真实 guestId（见 dispatchGuestPointerMoves 里的同类注释）：
     * 双指抬起一根后剩下那根 id 是 1，必须用 touchMulti 发 UP，否则 guest 那边永远按着。
     */
    private void finishGuestPtrs(final VirtualAppDisplay g, final MacWindow w, float x, float y,
                                 long downAt, String why, final int pointerId) {
        float[] v = (w != null && !w.slot.isEmpty())
                ? slotToVd(w, x, y) : new float[]{guestVdX, guestVdY};
        final VirtualAppDisplay gg = g;
        final float vx = v[0], vy = v[1];
        long held = SystemClock.uptimeMillis() - downAt;
        long delay = (g.mouseMode() != 0 || g.shellTapRoute()) ? 0L
                : Math.max(0L, MIN_HOLD_MS - held);
        if (delay <= 0L) {
            sendUp(gg, vx, vy, downAt, pointerId);
            android.util.Log.i("MacDesk", "MT guest UP " + (int) vx + "," + (int) vy
                    + " held=" + held + "ms why=" + why + " id=" + pointerId
                    + " win=" + (w == null ? "-" : w.title));
        } else {
            postDelayed(new Runnable() {
                @Override
                public void run() {
                    sendUp(gg, vx, vy, downAt, pointerId);
                    android.util.Log.i("MacDesk", "MT guest UP " + (int) vx + "," + (int) vy
                            + " held=" + (SystemClock.uptimeMillis() - downAt) + "ms(补齐)"
                            + " id=" + pointerId);
                }
            }, delay);
        }
        if (g == touchGuest && ptrCountOf(g) == 0) resetGuestTouchState();
    }

    /** 发一次 UP：id=0 走旧的单指针通道（点击链路完全不变），否则用 touchMulti 带上真实 id。 */
    private void sendUp(VirtualAppDisplay g, float vx, float vy, long downAt, int pointerId) {
        if (pointerId == 0) {
            g.touchUp(vx, vy);
        } else {
            g.touchMulti(2, 0, new int[]{pointerId}, new float[]{vx}, new float[]{vy}, downAt);
        }
    }

    /** 主手势收尾：清干净单手势全局量（表里属于别家的指针不受影响）。 */
    private void resetGuestTouchState() {
        touchGuest = null;
        touchWindow = null;
        if (mode == MODE_GUEST_TOUCH) mode = MODE_IDLE;
    }

    /** 指针没有归属（被丢掉）时必须可见：节流 1s 一条，绝不静默。 */
    private void logDroppedPointer(String act, int hostId, float x, float y, int extra) {
        long now = SystemClock.uptimeMillis();
        if (now - mtDropLogAt < 1000L) return;
        mtDropLogAt = now;
        android.util.Log.i("MacDesk", "MT 指针未归属 act=" + act + " host=" + hostId
                + " at=" + (int) x + "," + (int) y
                + (extra > 0 ? " n=" + extra : "")
                + "（落点不是 guest 内容区，丢弃）");
    }

    private float[] slotToVd(MacWindow w, float x, float y) {
        // 坐标换算必须用**该窗口当前的 VD 像素**（跟着窗口变），不能再用全局常量
        GuestBackend g = guest(w);
        int vw = g != null ? g.vdW() : VirtualAppDisplay.DEFAULT_VD_W;
        int vh = g != null ? g.vdH() : VirtualAppDisplay.DEFAULT_VD_H;
        // ★ 旋转：远端来自对端 VD（{@link RemoteWindow#peerRot}），本机来自 syncRotation；
        //   两边都读 w.rot —— 显示（syncRemoteFrame/WindowLayer）用的也是这一份。
        int rot = w.rot;
        // ★ 与显示共用 MacWindow.texGeom：绘制与触摸必须同一套几何，
        //   否则"看到的位置"和"点到的位置"对不上（横屏时最明显）。
        //   crop（铺满裁切）时必须传 cover=true，否则输入会按“留边”的缩缩放算 —— 看完画面再点就偏了。
        RemoteWindow rw = remoteOf(g);
        // ★ 全屏时远端走 cover 裁切（与本机"全屏强制铺满"对齐，见 syncRemoteFrame 的 fill），
        //   这里必须同步，否则画面铺满了、点击还是按"留边"的比例换算 → 点偏。
        // 显示与触摸**必须同一个 fill**：以 liveCover 为准（它已在 syncRemoteFrame 里
        // 按 follow/pending/CROP 算好），全屏只有在旧行为开关下才 cover。
        // 触摸换算的 cover 必须与**显示**完全同源：只看 liveCover（+ 旧行为回滚开关），
        // 不能再单独看 fillMode/CROP，否则会出现"画面留黑边、点击却按裁切算"的错位。
        boolean cover = w.liveCover || (w.maximized && REMOTE_MAX_FILL);
        float[] gm = MacWindow.texGeom(w.slot, rot, vw, vh, cover);
        float s = gm[0], offX = gm[1], offY = gm[2];
        if (s <= 0.01f) return new float[]{0f, 0f};
        float lx = (x - w.slot.left - offX) / s;
        float ly = (y - w.slot.top - offY) / s;
        // ★ 这里**绝不能**再做一次"逆旋转"。
        //   injectInputEvent 走的是 InputDispatcher，它不经过 InputReader，因此**不做任何
        //   display 变换** —— 注入坐标必须是屏 rotation 之后的**逻辑坐标**（也就是 App 自己
        //   see 到的坐标空间）。横屏时那块屏的 bounds 已经是 1920×1080，App 收到的 x/y 就是
        //   逻辑空间里的 x/y，正好等于"用户看到的"坐标（texGeom 的 visW/visH 就是它）。
        //   实测（探针 InputProbeActivity，2026-11-22）：
        //     rot=1 点视觉左上 → 旧代码算 (1005,68)，探针收到 (1005,68)（应为 ~70,75）；
        //     rot=1 点视觉右下 → 旧代码算 (64,1838) → y 超过 1080，探针**一条都没收到**。
        //   即旧代码把可见坐标转进了竖屏 buffer 空间，属于双重坐标系，横屏必然全错。
        float visW = gm[3], visH = gm[4];
        // 铺满模式会裁掉一部分内容，落点可能越界：夹进逻辑空间
        return new float[]{clamp(lx, 0f, visW - 1f), clamp(ly, 0f, visH - 1f)};
    }

    /**
     * 把一次「落在 guest 窗口顶部带但没移动」的点击转发给 guest。
     * DOWN 立即注入（App 马上有按压反馈），UP 延后 {@link #TAP_HOLD_MS} —— 瞬放事件会被部分 App
     * 当成噪声丢掉（与 {@code SurfaceMirror.tap} 同样的按下时长）。
     */
    private void forwardClickToGuest(MacWindow w, float x, float y) {
        final MacWindow tw = w;
        beginGuestTouch(w, x, y);
        pendingTapUp = new Runnable() {
            @Override
            public void run() {
                pendingTapUp = null;
                if (mode == MODE_GUEST_TOUCH && touchGuest != null) finishGuestTouch(tw, x, y);
            }
        };
        postDelayed(pendingTapUp, TAP_HOLD_MS);
    }

    private void showHint(String text) {
        hintText = text;
        hintUntil = SystemClock.uptimeMillis() + 2200L;
        invalidate();
    }

    /**
     * 把任务栏（以及底部呼出热区）登记为"系统手势排除区"。
     *
     * Android 10+ 官方 API：应用可声明一块区域不接收系统返回/Home 手势，
     * 从而避免厂商手势导航条吃掉底部的点击。必须在每帧之后重新提交，
     * 因为系统只认最近一次提交（切尺寸/旋转都会清空）。
     */
    private void applyGestureExclusions() {
        if (Build.VERSION.SDK_INT < 29) return;
        int h = getHeight(), w = getWidth();
        if (w <= 0 || h <= 0) return;
        int barTop = (int) taskbar.bar.top;
        if (barTop < 0) barTop = 0;
        // ① 任务栏整条 + 上探 6dp（"摸底边呼出"热区）
        int top = Math.max(0, barTop - (int) ui.dp(6f));
        // ② 系统对单个应用有 200dp 高度上限，这里远小于它，可以整条排除
        java.util.List<android.graphics.Rect> rects = new java.util.ArrayList<>(2);
        rects.add(new android.graphics.Rect(0, top, w, h));
        // ③ 左右两角单独再排除一次（部分厂商只认窄条区域，宽条会被忽略）
        int corner = (int) ui.dp(48f);
        rects.add(new android.graphics.Rect(0, top, corner, h));
        rects.add(new android.graphics.Rect(w - corner, top, w, h));
        setSystemGestureExclusionRects(rects);
    }

    /**
     * 任务栏要不要显示。规则（用户定的）：
     * <ul>
     *   <li>桌面上还有**任何一个**非全屏窗口 → 常显；</li>
     *   <li>所有窗口都全屏 → 隐藏（全屏就该满屏）；</li>
     *   <li>没有"真正显示着"的窗口 → 显示。</li>
     * </ul>
     *
     * <p>「真正显示着」= 不在关闭动画里、不是挂起（关窗但保留进程）、不是最小化。
     * 这几个状态必须从统计里剔掉，而且**剔完为空时必须把任务栏叫回来** ——
     * 旧写法剔完直接 `return false`，于是「全屏 App 关掉后任务栏再也不出现」、
     * 「所有窗口都最小化到任务栏后连任务栏也没了（没法还原）」。
     */
    private boolean taskbarVisible() {
        // ★ 用户定稿（2026-11-22）：**只要有全屏窗口、且没开「任务栏常显」，就必须隐藏**。
        //   旧逻辑是"有窗口化窗口就常显"，于是"一块全屏 + 一块窗口化"时任务栏死不掉 ——
        //   全屏就该占满整屏，任务栏是浮在上面的，不该存在。
        //   跳过 closing/suspended/minimized：那三者都已经不占屏幕，不能算全屏。
        boolean vis;
        String why;
        if (barPinned) {
            vis = true;
            why = "常显";
        } else if (taskbar.menuOpen || trayPanel.open || appPanel.open) {
            vis = true;
            why = "面板打开";
        } else if (SystemClock.uptimeMillis() < barRevealUntil) {
            vis = true;
            why = "摸到底边呼出";
        } else {
            vis = true;
            why = "没有窗口";
            for (MacWindow w : windows) {
                if (w.closing || w.suspended || w.minimized) continue;
                if (w.open < 0.9f) continue;                // 还在开合动画里，不算已全屏
                if (w.maximized) {
                    vis = false;
                    why = "全屏 win=" + w.title;
                    break;
                }
                why = "仅有窗口化窗口";
            }
        }
        logBarVisible(vis, why);
        return vis;
    }

    /** 任务栏可见性只在**变化时**打一行（每帧都会问一次，不能逐帧刷屏）。 */
    private void logBarVisible(boolean vis, String why) {
        if (lastBarVisible != null && lastBarVisible == vis) return;
        lastBarVisible = vis;
        android.util.Log.i("MacDesk", "任务栏 " + (vis ? "显示" : "隐藏") + "：" + why
                + "（常显=" + (barPinned ? 1 : 0) + "，全屏窗=" + fullscreenCount() + "）");
    }

    private int fullscreenCount() {
        int n = 0;
        for (MacWindow w : windows) {
            if (!w.closing && !w.suspended && !w.minimized && w.maximized) n++;
        }
        return n;
    }

    private Boolean lastBarVisible;

    /**
     * 顶部小箭头 → 打开**这个窗口自己的**设置面板（贴在窗口顶部内侧）。
     * 箭头语义没变：点一下就把这个窗口的设置摆出来。
     */
    /** 全屏时"单击顶部箭头开面板"延迟判定用（双击则改判为退出全屏）。 */
    private MacWindow consolePending;
    private final Runnable consoleOpenRunnable = new Runnable() {
        @Override
        public void run() {
            MacWindow w = consolePending;
            consolePending = null;
            if (w != null && w.maximized) openSettings(w);
        }
    };

    private void openSettings(MacWindow w) {
        GuestBackend bg = guest(w);
        // 这一行就是"面板对两类窗口逐行一致"的放行断言：caps 是面板唯一的渲染依据（spec §2）。
        android.util.Log.i("MacDesk", "面板 win=" + (w == null ? "-" : w.title)
                + " kind=" + (bg == null ? "-" : bg.kindName())
                + " caps=" + (bg == null ? "-" : bg.caps().line())
                + " parity_ui=" + (PARITY_UI ? 1 : 0)
                // describe() 来自后端本身：远端窗口这里打出来的就是远端会话的状态行
                + " describe=\"" + (bg == null ? "-" : bg.describe()) + "\"");
        appPanelFor = w;
        if (w != null) focus(w);
        appPanel.open = true;
        appCustom = false;
        customDraft = null;
        // 草稿只属于上一次操作：换窗口/重开面板必须清掉，否则会把上一个窗口的规格带到这个窗口
        remoteSpecDraft = null;
        appPanel.expanded = 0;
        appPanel.dropdown = -1;
        trayPanel.open = false;
        layoutChrome();
        invalidate();
    }

    /**
     * 调试（adb）：直接打开焦点窗口的 App 设置面板并停到指定标签。
     *
     * <p>为什么需要：面板之前只能靠“点窗口顶部那个小箭头”打开，adb 自动化测不了，
     * 只能靠人眼看。有了这个入口，键盘输入这种需要“面板已开 + 停在分辨率标签”的链路
     * 才能用 `input text` 整条验证（日志里看 `profile 文本输入 source=键盘`）。
     */
    void openAppPanelDebug(int tab) {
        MacWindow w = focusedWindow();
        if (w == null) {
            android.util.Log.w("MacDesk", "面板调试打开：没有窗口");
            return;
        }
        openSettings(w);
        if (tab >= 0 && appPanel != null) {
            appPanel.expanded = tab;
            appPanel.dropdown = -1;
            layoutChrome();
            invalidate();
        }
        android.util.Log.i("MacDesk", "面板调试打开 win=" + w.title
                + " tab=" + (appPanel == null ? -1 : appPanel.expanded)
                // 面板矩形也打出来：adb 自动化要按坐标点行，靠这个算而不是猜（截图估坐标会点空）
                + " panel=" + (appPanel == null ? "-" : (int) appPanel.rect.left + ","
                + (int) appPanel.rect.top + "," + (int) appPanel.rect.right + ","
                + (int) appPanel.rect.bottom));
    }

    private void closeWindow(MacWindow w) {
        if (w != null) {
            GuestBackend g = guest(w);
            android.util.Log.i("MacDesk", "关窗 kind=" + (g == null ? "-" : g.kindName())
                    + " win=" + w.title + " pkg=" + w.pkg
                    + " display=" + (g == null ? -1 : g.displayId())
                    + " suspended=" + (w.suspended ? 1 : 0));
        }
        if (appPanelFor == w) {
            appPanel.open = false;
            appPanelFor = null;
        }
        if (winMenuFor == w) {
            winMenu.open = false;
            winMenuFor = null;
        }
        // ★ 2026-11-25 用户定稿：**关窗就不保留**（释放虚拟屏/纹理/进程内存），
        //   但"上次的窗口几何 + 档案 + 缩放"会按 App 记在 app_geom / app_prof / app_cfg 里，
        //   下次打开这个 App 直接落回原来的位置和大小。
        //   想回到旧的"关窗只挂起、进程活着"语义：setprop debug.macdesk.suspend_on_close 1
        if (suspendOnClose() && suspendWindow(w)) return;
        w.closing = true;
        raiseFocusable();
        invalidate();
    }

    /**
     * 关窗 = **挂起**（scrcpy 那样的「关窗不结束进程」）。
     * 窗口对象留在 {@code windows} 里、WindowLayer/TextureView 不拆、VirtualDisplay 输出不动，
     * 只把 alpha 打成 0（不可见 + 不吃点击），再打开时一帧内就有画面。
     *
     * @return true = 已挂起（调用方不要再走关闭动画）；false = 照旧关窗销毁
     */
    private boolean suspendWindow(MacWindow w) {
        VirtualAppDisplay g = guestOf(w);
        if (g == null || g.isStopped() || g.isReleased()) return false;
        if (w.kind != MacWindow.KIND_GUEST || w.pkg == null || w.pkg.isEmpty()) return false;
        if (g.displayId() < 0) return false;               // 没有屏可挂
        MacWindow prev = suspendedWindows.remove(suspendKey(w.pkg, w.userId));
        if (prev != null && prev != w) destroySuspended(prev, "同包旧挂起窗被替换");
        g.suspend();                                        // 只停救援巡检 + 标记状态
        w.suspended = true;
        w.minimized = false;
        suspendedWindows.put(suspendKey(w.pkg, w.userId), w);
        android.util.Log.i("MacDesk", "关窗 → 挂起 " + w.title + " (" + w.pkg + ")"
                + " display=" + g.displayId() + " 挂起窗=" + suspendedWindows.size() + "/" + MAX_SUSPENDED);
        while (suspendedWindows.size() > MAX_SUSPENDED) {
            java.util.Iterator<Map.Entry<String, MacWindow>> it = suspendedWindows.entrySet().iterator();
            Map.Entry<String, MacWindow> eldest = it.next();
            it.remove();
            destroySuspended(eldest.getValue(), "挂起窗超上限 " + MAX_SUSPENDED + " 淘汰最旧");
        }
        raiseFocusable();
        invalidate();
        return true;
    }

    /** 把挂起的窗口真正回收：销毁虚拟屏（shell 侧 destroy ⇒ force-stop）+ 从窗口列表移除。 */
    private void destroySuspended(MacWindow w, String why) {
        w.suspended = false;
        w.closing = true;
        final VirtualAppDisplay g = localOf(guests.remove(w));
        windows.remove(w);
        taskbar.buttons.remove(w);
        android.util.Log.i("MacDesk", why + " → 销毁挂起窗口 " + w.title + " (destroy + force-stop)");
        if (g != null) {
            post(new Runnable() {
                @Override
                public void run() {
                    g.release();
                }
            });
        }
        if (players.isEmpty() && guests.isEmpty()) removeCallbacks(hudTick);
        invalidate();
    }

    /**
     * 全屏还原用的窗口矩形：**一律回到全屏前那一刻的原矩形**（只 clamp 平移，不改尺寸）。
     *
     * <p>用户 2026-11-26 定稿：
     * <ul>
     *   <li>「锁定分辨率的也需要恢复到打开前的大小」；</li>
     *   <li>「保持比例一样的回到打开前的窗口状态」。</li>
     * </ul>
     * 所以三种模式（无锁 / 锁定分辨率 / 保持比例）走同一条路：把进全屏前记下的矩形还回去。
     * 锁定分辨率时窗口多大只决定宿主缩放 s（VD 恒为档案），尺寸本来就是用户自己定的；
     * 保持比例时槽位自己按档案比例 letterbox，也不需要我们改窗口。
     *
     * <p>★ 刻意**不看** app 当前的 rotation：旋转是全屏期间的临时态（很多 App 一进全屏就转横、
     * 退出后自己转回竖），拿它定形状就会出现"退出后窗口变成横的、尺寸也对不上"。
     *
     * <p>原矩形无效（窗口一出生就是全屏，宽/高 < 160dp）才退回 {@link #windowedFrame}。
     */
    private RectF restoreFrameFor(MacWindow w, RectF candidate) {
        RectF r = new RectF(candidate);
        boolean valid = r.width() >= ui.dp(160f) && r.height() >= ui.dp(160f);
        if (!valid) r.set(windowedFrame(w));
        RectF out = clampFrameInto(r, windowArea);
        android.util.Log.i("MacDesk", "还原几何：回原矩形 win=" + w.title
                + (valid ? "" : "（原矩形无效 → 用默认窗口尺寸）")
                + " ⇒ " + rectStr(out));
        return out;
    }

    private static String rectStr(RectF r) {
        return (int) r.width() + "x" + (int) r.height()
                + "@" + (int) r.left + "," + (int) r.top;
    }

    /** 把一个窗口矩形等比夹进可用区（尺寸不变，只平移）。 */
    private RectF clampFrameInto(RectF r, RectF area) {
        RectF out = new RectF(r);
        float ww = out.width(), hh = out.height();
        float l = clamp(out.left, area.left, Math.max(area.left, area.right - ww));
        float t = clamp(out.top, area.top, Math.max(area.top, area.bottom - hh));
        out.offsetTo(l, t);
        return out;
    }

    /** 调试入口：按包名恢复一个被关掉（挂起）的窗口（`--es resume_pkg <pkg>`）。 */
    void resumePackageDebug(String pkg) {
        final String p = pkg;
        post(new Runnable() {
            @Override
            public void run() {
                MacWindow w = resumeSuspended(p);
                android.util.Log.i("MacDesk", "调试恢复 pkg=" + p + " ⇒ "
                        + (w == null ? "没有挂起窗" : ("已恢复 " + w.title)));
            }
        });
    }

    /** 打开一个 App：如果它只是被挂起了，就恢复那个窗口（不重建屏、不再次 am start）。 */
    private static String suspendKey(String pkg, int userId) {
        return userId == 0 ? pkg : pkg + "@" + userId;
    }

    private MacWindow resumeSuspended(String pkg) {
        return resumeSuspended(pkg, 0);
    }

    /** 挂起表按「pkg@user」区分：分身与主用户是两份进程，不能互相恢复。 */
    private MacWindow resumeSuspended(String pkg, int userId) {
        if (pkg == null) return null;
        MacWindow w = suspendedWindows.remove(suspendKey(pkg, userId));
        if (w == null) return null;
        if (!windows.contains(w)) return null;
        w.suspended = false;
        VirtualAppDisplay g = guestOf(w);
        int display = g == null ? -1 : g.displayId();
        if (g != null) g.resume();
        focus(w);
        invalidate();
        android.util.Log.i("MacDesk", "恢复挂起的窗口 " + w.title + " (" + pkg + ") display=" + display
                + "（不重建虚拟屏、不再次 am start）");
        return w;
    }

    // ------------------------------------------------------------------ 触摸

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!rawMouse) probe("touch", e);
        int act0 = e.getActionMasked();
        if (act0 == MotionEvent.ACTION_DOWN || act0 == MotionEvent.ACTION_UP
                || act0 == MotionEvent.ACTION_CANCEL) diag(e, "TOUCH");
        float x = e.getX(), y = e.getY();
        long now = SystemClock.uptimeMillis();
        int action = e.getActionMasked();
        // ---------------- 捏合手势（② 两点锚定 / ③ 无锚点镜像拖动） ----------------
        if (ctrlDown && pinchEnabled()) {
            if (action == MotionEvent.ACTION_DOWN) {
                MacWindow pw = windowAtPoint(x, y);
                if (pw != null && !pw.slot.isEmpty()) {
                    if (!pinchAnchored) {
                        // 只按不拖 → 抬手时设锚点；先记为"待定"
                        float[] p = slotToVd(pw, x, y);
                        pinchPending = true;
                        pinchPendingX = p[0];
                        pinchPendingY = p[1];
                        pinchActive = false;
                    } else {
                        anchorPinchBegin(pw, x, y);
                    }
                    return true;
                }
            } else if (action == MotionEvent.ACTION_MOVE && pinchPending) {
                MacWindow pw = windowAtPoint(x, y);
                if (pw != null) {
                    float[] p = slotToVd(pw, x, y);
                    float d = (float) Math.hypot(p[0] - pinchPendingX, p[1] - pinchPendingY);
                    if (d >= 24f) {                 // 拖够 24 逻辑像素：进入镜像捏合
                        pinchPending = false;
                        mirrorPinchBegin(pw, x, y);
                        return true;
                    }
                }
            } else if ((action == MotionEvent.ACTION_MOVE) && pinchActive) {
                MacWindow pw = pinchWin;
                if (pw != null) {
                    if (pinchMode == 2) anchorPinchUpdate(pw, x, y);
                    else if (pinchMode == 3) mirrorPinchUpdate(pw, x, y);
                    return true;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (pinchActive) {
                    pinchEnd("up");
                    return true;
                }
                if (pinchPending) {
                    // 没拖动就抬手 = 方案②的"设第一指"
                    pinchPending = false;
                    pinchAnchored = true;
                    pinchAnchorX = pinchPendingX;
                    pinchAnchorY = pinchPendingY;
                    android.util.Log.i("MacDesk", "捏合(两点) 设锚点 (" + (int) pinchAnchorX
                            + "," + (int) pinchAnchorY + ")：再 Ctrl+按住拖动第二指");
                    return true;
                }
            }
        }
        // ★ 侧键（右键/中键/侧键）会额外合成一条触摸流，它会让 guest 里多出一次点击。
        //   判据：这条触摸流的 DOWN 落在侧键按下后的 suppressSideClickUntil 窗口内。
        //   一旦判定是"合成流"，整条（DOWN→MOVE→UP）都吞掉，不参与任何点击链。
        if (action == MotionEvent.ACTION_DOWN) {
            // ★ 2026-11-24：侧键的合成触摸流**在这里**就按 buttonState 识别，不再只等
            //   ACTION_BUTTON_PRESS 把时间闸门打开。真机上这条触摸 DOWN 往往**先到**，
            //   闸门永远晚一步 → guest 里多一次"按下"；而鼠标的抬起只走 BUTTON_RELEASE、
            //   没有 ACTION_UP 来配对 → guest 停在按下态，500ms 后触发生长按。
            int sideBits = e.getButtonState() & (MouseBind.BTN_SECONDARY
                    | MouseBind.BTN_TERTIARY | MouseBind.BTN_BACK | MouseBind.BTN_FORWARD);
            if (sideBits != 0) {
                lastTouch[0] = x;
                lastTouch[1] = y;
                suppressSideClickGesture = true;
                suppressSideClickUntil = now + 500L;
                // 只在"BUTTON_PRESS 已经把绑定建好"时才跳过，否则这条流就是唯一的处理机会
                boolean alreadyBound = bindGuest != null
                        && SystemClock.uptimeMillis() - lastSideHandledAt < 400L;
                boolean handled = alreadyBound || handleSidePress(sideBits, e.getMetaState(), x, y);
                android.util.Log.i("MacDesk", "侧键合成触摸流在 DOWN 被识别 btn=" + sideBits
                        + " handled=" + handled + " at=" + (int) x + "," + (int) y
                        + "（整条流吞掉，不进 guest 触摸链）");
                return true;
            }
            boolean synthesized = SystemClock.uptimeMillis() < suppressSideClickUntil;
            suppressSideClickGesture = synthesized;
            if (synthesized) {
                android.util.Log.i("MacDesk", "吞掉侧键合成的触摸流（避免右键=返回+点击）"
                        + " left=" + (suppressSideClickUntil - SystemClock.uptimeMillis()) + "ms");
            }
        }
        if (suppressSideClickGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                suppressSideClickGesture = false;
            }
            return true;                 // 吞掉：不聚焦、不命中、不注入
        }
        if (inputDiag && action != MotionEvent.ACTION_MOVE) {
            android.util.Log.i("MacDesk", "[T] " + MotionEvent.actionToString(action)
                    + " src=0x" + Integer.toHexString(e.getSource())
                    + " btn=" + e.getButtonState() + " at=" + (int) x + "," + (int) y);
        }

        if (action == MotionEvent.ACTION_DOWN) {
            downTime = now;
            winDownAt = now;
            winDownX = (int) x;
            winDownY = (int) y;
            upDone = false;
            lastRealDownAt = now;
            lastTouch[0] = x;
            lastTouch[1] = y;
            // 新手势开始：上一次按下的行必须清掉（否则空白/磁贴上按一下，抬手时
            // 会拿上一次那个行对象去执行 —— 那是一条"幽灵点击"）
            pressedDeviceRow = -1;
            pressedDeviceRowObj = null;
            pressedDeviceRowAction = false;
            pressedDeviceApp = -1;
            // 新的 DOWN 到来时表里不该还有指针（上一次的 UP 丢了）：先收尾，不让脏状态把新手势带歪。
            // 不这样的话那家 App 会永远停在“按下”状态，后面每次点击都被当成同一次手势的延续。
            if (guestPtrs.size() > 0) {
                android.util.Log.i("MacDesk", "MT 新 DOWN 但指针表还有 " + guestPtrs.size()
                        + " 根（上一次 UP 丢了），先强制收尾");
                finishAllGuestPtrs(x, y, "新 DOWN 前清表");
            }
        }

        // 0.0) 监视器已经代触发过：吞掉系统迟到的同一次点击，避免开两次
        //
        // 范围含"菜单已展开"：菜单里的行（设备/App）点一下就会改行列表，代触发的那一次
        // 与迟到的系统事件会落在**不同行**上（一条变两条），所以必须把菜单里的重复事件也吞掉。
        if (action == MotionEvent.ACTION_DOWN && mode != MODE_SUPPRESSED
                && SystemClock.uptimeMillis() < suppressUntil
                && (y >= taskbar.bar.top || taskbar.menuOpen)
                && Math.abs(x - suppressX) < ui.dp(40f)) {
            mode = MODE_SUPPRESSED;
            return true;
        }
        if (mode == MODE_SUPPRESSED) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mode = MODE_IDLE;
            }
            return true;
        }
        // 0-1) 任务栏窗口菜单（右键/长按弹出）
        if (action == MotionEvent.ACTION_DOWN && winMenu.open) {
            java.util.List<SettingsPanel.Row> rows = winMenuRows(winMenuFor);
            int row = winMenu.hit(ui, rows, x, y);
            if (row >= 0) {
                handleSettingsHit(winMenu, rows, row);
                return true;
            }
            winMenu.open = false;
            winMenu.dropdown = -1;
            invalidate();
            return true;
        }
        // 0) 设置面板：App 面板（贴在窗口上）优先，其次右下面板
        if (action == MotionEvent.ACTION_DOWN && appPanel.open) {
            java.util.List<SettingsPanel.Row> rows = appRows();
            int row = appPanel.hit(ui, rows, x, y);
            if (appPanel.hitTab >= 0) {          // tab 命中：切组，不要把这次点击当“点面板外”
                int tab = appPanel.hitTab;
                appPanel.expanded = tab;
                appPanel.dropdown = -1;
                appPanel.hitTab = -1;
                android.util.Log.i("MacDesk", "App 设置面板切组 tab=" + tab
                        + " 组=" + sectionTitle(rows, tab));
                invalidate();
                return true;
            }
            if (row >= 0) {
                if (handleSliderHit(appPanel, rows, row, x)) return true;
                handleSettingsHit(appPanel, rows, row);
                return true;
            }
            // ★ 点面板外：收起面板，并且**这次点击继续往下走**（落到窗口/App）。
            //   旧行为是纯吞掉：一旦误触开面板，接下来几次点击全被吃 → 用户感觉"点了没反应"。
            appPanel.open = false;
            appPanel.dropdown = -1;
            appPanelFor = null;
            clearSliderDrag();
            invalidate();
        }
        if (action == MotionEvent.ACTION_DOWN && trayPanel.open) {
            java.util.List<SettingsPanel.Row> rows = trayRows();
            int row = trayPanel.hit(ui, rows, x, y);
            if (trayPanel.hitTab >= 0) {         // 托盘现在不开 tabs，但同样防御：切组不能当“点外面”
                int tab = trayPanel.hitTab;
                trayPanel.expanded = tab;
                trayPanel.dropdown = -1;
                trayPanel.hitTab = -1;
                android.util.Log.i("MacDesk", "托盘设置面板切组 tab=" + tab
                        + " 组=" + sectionTitle(rows, tab));
                invalidate();
                return true;
            }
            if (row >= 0) {
                if (handleSliderHit(trayPanel, rows, row, x)) return true;
                handleSettingsHit(trayPanel, rows, row);
                return true;
            }
            // 点面板外 = 收起；**不再吞掉这一下**，让后面的点击链继续处理
            // （右下角面板贴在桌面右下，穿透一般无害，吞掉的代价是"点了没反应"）
            trayPanel.open = false;
            trayPanel.dropdown = -1;
            clearSliderDrag();
            invalidate();
        }

        // 1) 任务栏 / 开始菜单 / 托盘优先
        //
        // ★ 全屏呼出底边任务栏（2026-11-24 定稿）：
        //   底边热区（{@link #barHotPx()}，原来只有 1 像素，真机点不到）**停留满 2 秒 → 就绪**，
        //   之后再**点一下**才呼出。热区内的这一下**不再无条件吞掉** ——
        //   旧代码 `return true` 让全屏 App 底部一条（视频进度条之类）永远点不到。
        if (action == MotionEvent.ACTION_DOWN && !taskbarVisible()) {
            if (barArmed && inBarHotZone(y)) {
                revealBar("就绪后再点击");
                return true;
            }
            if (inBarHotZone(y)) barDwellTick(true, true);
        }
        if (action == MotionEvent.ACTION_MOVE) {
            barDwellTick(inBarHotZone(y), true);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            barDwellCancel();
        }
        if (action == MotionEvent.ACTION_DOWN && taskbarVisible()) {
            int hit = taskbar.hit(x, y, apps);
            switch (hit) {
                case Taskbar.HIT_START:
                    pressedStart = true;
                    trayPanel.open = false;
                    invalidate();
                    return true;
                case Taskbar.HIT_TRAY:
                    pressedTray = true;
                    taskbar.menuOpen = false;
                    invalidate();
                    return true;
                case Taskbar.HIT_WINDOW:
                    // 任务栏按钮：**点** = 聚焦/最小化；**长按** = 菜单；**横拖** = 重排顺序
                    pressedWindowBtn = taskbar.hitWindow;
                    barDownX = x;
                    barDownY = y;
                    mode = MODE_BAR_PENDING;
                    if (pressedWindowBtn != null && !pressedWindowBtn.closing) {
                        final MacWindow target = pressedWindowBtn;
                        removeCallbacks(barCloseLongPress);
                        barCloseLongPress = new Runnable() {
                            @Override
                            public void run() {
                                if (pressedWindowBtn == target && mode == MODE_BAR_PENDING) {
                                    // ★ 必须清掉按下状态：否则松手时 handleUp 还会走一遍"点击"
                                    //   （最小化/聚焦），长按和点击就同时触发了。
                                    pressedWindowBtn = null;
                                    mode = MODE_IDLE;
                                    openWindowMenu(target);
                                }
                            }
                        };
                        // 550ms：比手感稍长，避免轻点一下弹出菜单（与厂商底部手势的"长按"区分开：
                        // 任务栏整条已经登记进 setSystemGestureExclusionRects，事件会先给我们）
                        postDelayed(barCloseLongPress, 550L);
                    }
                    return true;
                case Taskbar.HIT_MENU_SEARCH:
                    openSearch();
                    pressedTile = -1;
                    return true;
                case Taskbar.HIT_MENU_TAB:
                    // 页签/设备行是“按钮”语义：按下即生效（与磁贴的“按下后可能变滚动”不同）
                    pressedTile = -1;
                    mode = MODE_IDLE;
                    onMenuTabTap();
                    return true;
                case Taskbar.HIT_MENU_DEVICE_ROW:
                case Taskbar.HIT_MENU_DEVICE_TILE:
                    // 与磁贴同一套判定：先按着，**抬手**才算点击（滑一下就是滚列表 ——
                    // 设备页的 App 网格经常超过一屏，按下滑动必须能滚，否则最后一排 App 点不到）
                    pressedTile = -1;
                    pressedDeviceRow = hit == Taskbar.HIT_MENU_DEVICE_ROW ? taskbar.hitDeviceRow : -1;
                    pressedDeviceRowObj = (pressedDeviceRow >= 0 && pressedDeviceRow < taskbar.deviceRows.size())
                            ? taskbar.deviceRows.get(pressedDeviceRow) : null;
                    pressedDeviceRowAction = pressedDeviceRow >= 0 && taskbar.hitDeviceAction;
                    pressedDeviceApp = hit == Taskbar.HIT_MENU_DEVICE_TILE ? taskbar.hitDeviceApp : -1;
                    mode = MODE_MENU_SCROLL;
                    menuDownX = x;
                    menuDownY = menuScrollLastY = y;
                    menuScrolled = false;
                    return true;
                case Taskbar.HIT_MENU_TILE:
                case Taskbar.HIT_MENU_BLANK:
                    // 磁贴上按下也可能是想滚动：先记下位置，滑动超过阈值才判为滚动
                    pressedTile = (hit == Taskbar.HIT_MENU_TILE) ? taskbar.hitIndex : -1;
                    mode = MODE_MENU_SCROLL;
                    menuDownX = x;
                    menuDownY = menuScrollLastY = y;
                    menuScrolled = false;
                    removeCallbacks(menuLongPress);
                    if (pressedTile >= 0) postDelayed(menuLongPress, 500L);
                    return true;
                case Taskbar.HIT_CLOCK:
                    if (taskbar.menuOpen || trayPanel.open) {
                        taskbar.menuOpen = false;
                        trayPanel.open = false;
                        invalidate();
                        return true;
                    }
                    return true;
                default:
                    break;
            }
            if (taskbar.menuOpen) {     // 点菜单外面 = 收起
                taskbar.menuOpen = false;
                invalidate();
                return true;
            }
            if (trayPanel.open) {
                trayPanel.open = false;
                invalidate();
                return true;
            }
        }

        // 2) 窗口 —— 按 z-order 倒序（windows 末尾最上层），必须排在桌面图标之前
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                android.util.Log.i("MacDesk", "DOWN src=0x" + Integer.toHexString(e.getSource())
                        + " tool=" + e.getToolType(0)
                        + " at=" + (int) x + "," + (int) y);
                for (int i = windows.size() - 1; i >= 0; i--) {
                    MacWindow w = windows.get(i);
                    if (w.closing || w.minimized) continue;
                    int hit = w.hitTest(x, y, ui);
                    if (hit == MacWindow.HIT_NONE) {
                        if (!w.inputReady && w.kind == MacWindow.KIND_GUEST
                                && w.anim.contains(x, y)) {
                            android.util.Log.i("MacDesk", "guest 窗口未就绪，点击透传 " + w.title
                                    + " err=" + w.guestError + " at=" + (int) x + "," + (int) y);
                        }
                        continue;
                    }
                    focus(w);
                    pcSelected = false;
                    if (hit == MacWindow.HIT_CLOSE || hit == MacWindow.HIT_MIN
                            || hit == MacWindow.HIT_MAX) {
                        mode = MODE_PRESS_LIGHT;
                        pressLight = hit;
                    } else if (hit == MacWindow.HIT_TITLE) {
                        if (w.maximized) {
                            // ★ 全屏：双击顶部还原窗口化（Windows 逻辑）；单击吞掉并提示，
                            //   绝不进 MODE_DRAG —— 用户要求"全屏不要靠拖动退出全屏"。
                            if (now - w.lastTapMs < 300L) {
                                w.lastTapMs = 0L;
                                titlePending = null;
                                mode = MODE_IDLE;
                                toggleMaximize(w);
                            } else {
                                w.lastTapMs = now;
                                mode = MODE_IDLE;
                                showHint("双击顶部退出全屏");
                            }
                            invalidate();
                            return true;
                        }
                        if (now - w.lastTapMs < 280L) {
                            w.lastTapMs = 0L;
                            titlePending = null;
                            mode = MODE_IDLE;
                            toggleMaximize(w);
                        } else {
                            w.lastTapMs = now;
                            if (guestClickable(w)) {
                                // guest 窗口的顶部带就是 App 自己的标题/状态栏：延迟判定。
                                // 只记 pending；MOVE 超 6dp 才当成拖拽，否则 UP 时把点击转发给 guest。
                                // （旧行为：直接进 MODE_DRAG → 第一次点击白吞，第二次变最大化）
                                titlePending = w;
                                titleDownX = x;
                                titleDownY = y;
                                mode = MODE_TITLE_PENDING;
                            } else {
                                mode = MODE_DRAG;
                                grabDx = x - w.anim.left;
                                grabDy = y - w.anim.top;
                            }
                        }
                    } else if (hit == MacWindow.HIT_RESIZE) {
                        // 先只记下来：MOVE 超阈值才真进 resize，否则 UP 时当普通点击转发给 guest
                        resizeCorner = w.resizeCorner(x, y, ui);
                        resizeAnchor[0] = (resizeCorner == MacWindow.RESIZE_TL
                                || resizeCorner == MacWindow.RESIZE_BL) ? w.anim.right : w.anim.left;
                        resizeAnchor[1] = (resizeCorner == MacWindow.RESIZE_TL
                                || resizeCorner == MacWindow.RESIZE_TR) ? w.anim.bottom : w.anim.top;
                        // 等比锁只属于本机虚拟屏（改窗口大小 = 改分辨率，档案比例要留住）。
                        // 远端窗口是纯视口：拖角永远自由比例（VD 一像素都不动，见 R15 未对齐清单）。
                        VirtualAppDisplay rg = guestOf(w);
                        resizeAspect = (rg != null && rg.fitAspect()) ? rg.aspect() : 0f;
                        resizeDownX = x;
                        resizeDownY = y;
                        mode = MODE_RESIZE_PENDING;
                        android.util.Log.i("MacDesk", "resize 待判定 win=" + w.title
                                + " corner=" + resizeCorner + " aspectLock=" + resizeAspect);
                    } else if (hit == MacWindow.HIT_CONSOLE) {
                        // ★ 全屏时顶部正中央既要能单击开面板、又要能"双击退出全屏"（Windows 逻辑）。
                        //   单击立刻开会把双击的第二下吃掉，所以全屏时**延迟 260ms**：
                        //   第二下在 300ms 内到 → 改判为双击，面板不弹、直接还原窗口化。
                        //   窗口化时不受影响（仍然立刻打开，没有延迟）。
                        if (w.maximized) {
                            if (now - w.lastTapMs < 300L) {
                                w.lastTapMs = 0L;
                                removeCallbacks(consoleOpenRunnable);
                                consolePending = null;
                                android.util.Log.i("MacDesk", "双击顶部中央 = 退出全屏 win="
                                        + w.title);
                                toggleMaximize(w);
                            } else {
                                w.lastTapMs = now;
                                consolePending = w;
                                removeCallbacks(consoleOpenRunnable);
                                postDelayed(consoleOpenRunnable, 260L);
                            }
                            mode = MODE_IDLE;
                            invalidate();
                            return true;
                        }
                        openSettings(w);
                    } else if (hit == MacWindow.HIT_BADGE) {
                        // 徽标点按 = 循环密度（三个指标里的 dpi 这一项；分辨率不变）。
                        // 两类窗口同一套：能不能改只看 caps().dpi 的代价（LIVE/REOPEN），不看窗口种类。
                        GuestBackend g = guest(w);
                        if (g != null) cycleGuestDensity(w, g);
                        mode = MODE_IDLE;
                    } else if (hit == MacWindow.HIT_NAV_BACK) {
                        GuestBackend g = guest(w);
                        if (g != null) g.key(android.view.KeyEvent.KEYCODE_BACK);
                        mode = MODE_IDLE;
                    } else if (hit == MacWindow.HIT_NAV_HOME) {
                        GuestBackend g = guest(w);
                        if (g != null) g.relaunch();          // ↻ 重新拉起这个 App
                        mode = MODE_IDLE;
                    } else if (hit == MacWindow.HIT_NAV_TASK) {
                        GuestBackend g = guest(w);
                        if (g != null) g.stopApp();           // ⏹ 停掉这个 App
                        mode = MODE_IDLE;
                    } else {
                        GuestBackend g = guest(w);
                        VirtualAppDisplay lg = localOf(g);
                        if (lg != null && lg.mouseMode() == 0) {
                            // 触摸档：多指要按落点分流 → 登记进指针表（内部会发 DOWN，并占用主手势状态）
                            addGuestPtr(w, lg, e.getPointerId(e.getActionIndex()), x, y, true);
                        } else if (g != null) {
                            // 鼠标档（注入鼠标 / uhid 真鼠标）与远端窗口：不进本机那张指针表
                            // （远端的多指走 forwardMultiTouch 的 MULTI 通道，收尾在 ACTION_POINTER_UP）
                            beginGuestTouch(w, x, y);
                        } else {
                            android.util.Log.w("MacDesk", "窗口内容没有 guest 输入通道 kind="
                                    + w.kind + " at=" + (int) x + "," + (int) y);
                            mode = MODE_IDLE;
                        }
                    }
                    invalidate();
                    return true;
                }
                // 3) 桌面图标：背景层，z-order 在窗口之下，必须在窗口命中之后才检查
                if (deskIconDown(x, y)) return true;
                mode = MODE_IDLE;
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                lastTouch[0] = x;
                lastTouch[1] = y;
                if (guestPtrs.size() > 0) {
                    // 多窗口并发：先按落点分流。放在 chrome 分支之前，是为了让
                    // “一根手指拖窗口 + 另一根手指在 App 里拖”同时生效。
                    dispatchGuestPointerMoves(e);
                }
                if (mode == MODE_BAR_PENDING) {
                    if (Math.abs(x - barDownX) > ui.dp(10f)) {
                        mode = MODE_BAR_DRAG;
                        removeCallbacks(barCloseLongPress);
                        android.util.Log.i("MacDesk", "任务栏按钮拖动重排 "
                                + (pressedWindowBtn == null ? "-" : pressedWindowBtn.title));
                    }
                    return true;
                }
                if (mode == MODE_BAR_DRAG) {
                    // 每帧先按当前顺序重排按钮位置，再判断"手指落在谁的左边" —— 拖动时才跟手
                    taskbar.layout(getWidth(), Math.max(1, getHeight() - imeBottom - keyboardHeight()),
                            0f, 0f, 0f, windows, apps);
                    taskbar.dragTo(pressedWindowBtn, x);
                    invalidate();
                    return true;
                }
                if (mode == MODE_DESK_DRAG) {
                    invalidate();
                    return true;
                }
                if (mode == MODE_MENU_DRAG) {
                    invalidate();
                    return true;
                }
                if (mode == MODE_DESK_ICON) {
                    // ★ 桌面图标只认"长按之后再拖"（用户要求：不要手一滑就把图标拖走）。
                    //   没等到长按就移动超过阈值 → 取消这次的候选，图标原地不动，给一句提示。
                    if (Math.abs(y - deskDownY) > ui.dp(DESK_DRAG_CANCEL_DP)
                            || Math.abs(x - deskDownX) > ui.dp(DESK_DRAG_CANCEL_DP)) {
                        removeCallbacks(deskLongPress);
                        String lbl = longPressCandidate == null ? "-" : longPressCandidate.label;
                        longPressCandidate = null;
                        longPressFired = false;
                        deskDrag = null;
                        mode = MODE_IDLE;
                        showHint("长按图标后再拖动");
                        android.util.Log.i("MacDesk", "图标拖动取消（未长按） title=" + lbl);
                        invalidate();
                    }
                    return true;
                }
                if (mode == MODE_TITLE_PENDING && titlePending != null) {
                    // 位移超过 6dp 才把它当拖拽（顶部带本就承担“按住拖动窗口”）
                    if (Math.abs(x - titleDownX) > ui.dp(6f)
                            || Math.abs(y - titleDownY) > ui.dp(6f)) {
                        // 全屏窗口没有标题带（MacWindow.hitTest），不会进这里；
                        // 万一进了也不拖 —— 用户要求"全屏不要靠拖动退出全屏"。
                        if (titlePending.maximized) {
                            titlePending = null;
                            mode = MODE_IDLE;
                            return true;
                        }
                        grabDx = titleDownX - titlePending.anim.left;
                        grabDy = titleDownY - titlePending.anim.top;
                        android.util.Log.i("MacDesk", "顶部带拖动 " + titlePending.title
                                + " at=" + (int) x + "," + (int) y);
                        titlePending = null;
                        mode = MODE_DRAG;
                    }
                    return true;
                }
                if (mode == MODE_MENU_SCROLL) {
                    if (menuDragApp != null) return true;
                    if (!menuScrolled && Math.abs(y - menuDownY) > ui.dp(6f)) {
                        menuScrolled = true;
                        pressedTile = -1;             // 变成滚动手势，不再触发点击
                    }
                    if (menuScrolled) {
                        float dy = menuScrollLastY - y;
                        menuScrollLastY = y;
                        if (taskbar.scrollMenu(dy)) invalidate();
                    }
                    return true;
                }
                if (mode == MODE_GUEST_TOUCH && touchGuest != null && guestPtrs.size() == 0) {
                    // 只有 table 为空时才走单手势路径（uhid/鼠标档、顶部带单击转发的 pending 手势、远端窗口）
                    MacWindow tw = (touchWindow != null) ? touchWindow : active;
                    long t = SystemClock.uptimeMillis();
                    armTouchWatchdog();          // 手势还活着：续期（长按/慢拖不该被兜底定时器切掉）
                    if (t - moveThrottleAt >= 16L && tw != null) {
                        moveThrottleAt = t;
                        VirtualAppDisplay lg = localOf(touchGuest);
                        if (e.getPointerCount() > 1 && touchGuest.caps().multiTouch) {
                            // 多指：整组指针一起发（双指缩放）。本机/远端同一条通道
                            // （远端 = 协议 MULTI；caps().multiTouch=false 的后端才跳过）
                            forwardMultiTouch(tw, e, 1, 0);
                            return true;
                        }
                        float[] p = slotToVd(tw, x, y);
                        guestVdX = p[0];
                        guestVdY = p[1];
                        if (lg != null && lg.mouseMode() == 2) {
                            // 真鼠标档：手指拖动也是"指针位移 → 相对增量"，不能走 touchMove
                            uhidMove(lg, tw, x, y);
                            return true;
                        }
                        touchGuest.touchMove(p[0], p[1], guestDownAt);
                    }
                    return true;
                }
                if (mode == MODE_PANEL_SLIDER && sliderPanel != null && sliderPanel.open
                        && sliderRow >= 0) {
                    java.util.List<SettingsPanel.Row> rows =
                            sliderPanel == appPanel ? appRows() : trayRows();
                    if (sliderRow < rows.size()) {
                        // ★ 这条日志同时是"拖角被滑条劫持"的证据：mode 13 与 RESIZE_PENDING 同值，
                        //   残留的 sliderPanel 会把拖角手势吃成滑条拖动。
                        android.util.Log.i("MacDesk", "滑条拖动 row=" + sliderRow
                                + " panelOpen=" + sliderPanel.open + " x=" + (int) x);
                        applySlider(sliderPanel, rows, sliderRow,
                                sliderPanel.sliderValueAt(ui, rows.get(sliderRow), x));
                    }
                    return true;
                }
                if (mode == MODE_RESIZE_PENDING && active != null) {
                    // 动了才算“拖角”：阈值 10dp（手指单击的抖动一般在 6dp 以内；
                    // 阈值太小会把“点一下角落”误判成 resize → 用户报的“点不动”就是这么来的）
                    if (Math.abs(x - resizeDownX) > ui.dp(10f)
                            || Math.abs(y - resizeDownY) > ui.dp(10f)) {
                        mode = MODE_RESIZE;
                        VirtualAppDisplay g = guestOf(active);
                        if (g != null) g.setDragging(true);
                        android.util.Log.i("MacDesk", "resize 开始 win=" + active.title
                                + " corner=" + resizeCorner + " aspectLock=" + resizeAspect);
                        applyResizeDrag(active, x, y);
                    }
                    return true;
                }
                if (mode == MODE_DRAG && active != null) {
                    // ★ 2026-11-24 用户要求：**全屏时不靠拖动退出全屏**。
                    //   旧实现一拖就把全屏还原成窗口化（`restoreFromMaximizedForDrag`），
                    //   用户在全屏 App 顶部滑动/点击时窗口会莫名缩小。现在全屏窗口没有标题带
                    //   （见 MacWindow.hitTest），压根不会进 MODE_DRAG；这里再兜一层。
                    if (active.maximized) {
                        return true;
                    }
                    float ww = active.anim.width(), hh = active.anim.height();
                    float l = clamp(x - grabDx, windowArea.left,
                            Math.max(windowArea.left, windowArea.right - ww));
                    float t = clamp(y - grabDy, windowArea.top,
                            Math.max(windowArea.top, windowArea.bottom - hh));
                    active.maximized = false;
                    active.setFrame(l, t, l + ww, t + hh);
                    active.anim.set(active.target);
                    invalidate();
                } else if (mode == MODE_RESIZE && active != null) {
                    applyResizeDrag(active, x, y);
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                int idx = e.getActionIndex();
                int hostId = e.getPointerId(idx);
                float px = e.getX(idx), py = e.getY(idx);
                // 只看**新按下的那根**（actionIndex）：已有指针早就归属好了，不能被重新洗牌。
                MacWindow gw = guestPtrTarget(px, py);
                if (gw != null) {
                    VirtualAppDisplay g = guestOf(gw);
                    if (g != null && g.mouseMode() == 0) {
                        addGuestPtr(gw, g, hostId, px, py, false);
                    } else {
                        // 鼠标档/远端（不进本机那张按窗口分流的指针表）：整组转发给后端，
                        // 远端就是靠这条把 POINTER_DOWN 发成协议 MULTI（forwardMultiTouch 自己会打日志）
                        MacWindow tw = (touchWindow != null) ? touchWindow : active;
                        // 远端窗口（g == null）只在“这一根手指就落在主手势那个窗口上”时转发：
                        // 落在**别的**窗口上的第二根手指没有归属（旧行为也是丢弃），硬塞进主手势窗口
                        // 会让对端收到一根屏外指针。本机鼠标档仍按原行为转发（forwardMultiTouch 会因为
                        // mouseMode != 0 自己跳过，均不改变本机可观察行为）。
                        if (mode == MODE_GUEST_TOUCH && tw != null && (g != null || gw == tw)) {
                            android.util.Log.i("MacDesk", "多指按下 idx=" + idx
                                    + " n=" + e.getPointerCount());
                            forwardMultiTouch(tw, e, 3, idx);
                        } else {
                            logDroppedPointer("POINTER_DOWN(鼠标档)", hostId, px, py, 0);
                        }
                    }
                } else {
                    // 没命中内容区，但落在**主手势那个窗口**的标题带/四角/黑边上（双指缩放时很常见）：
                    // 旧行为就是投给同一个 guest，这里保持一致，但同样要登记进表才能跟到抬起。
                    MacWindow tw = touchWindow;
                    VirtualAppDisplay g = tw == null ? null : guestOf(tw);
                    if (g != null && g.mouseMode() == 0 && ptrCountOf(g) > 0
                            && tw.anim.contains(px, py)) {
                        android.util.Log.i("MacDesk", "MT 第二根手指落在同一窗口的 chrome 上，仍投给该 guest win="
                                + tw.title + " at=" + (int) px + "," + (int) py);
                        addGuestPtr(tw, g, hostId, px, py, false);
                    } else if (g == null && tw != null && mode == MODE_GUEST_TOUCH
                            && touchGuest != null && localOf(touchGuest) == null
                            && touchGuest.caps().multiTouch && tw.anim.contains(px, py)) {
                        // 远端（不进本机那张指针表）：同样"投给同一个 guest"，只是走整组转发。
                        // 为什么这条不能少：第二根手指落在标题带/letterbox 黑边上时若丢掉 POINTER_DOWN，
                        // 对端只收到一根指针就永远不是双指缩放，而 MOVE 仍会发 MULTI —— 假的 ptrs=2。
                        android.util.Log.i("MacDesk", "MT 第二根手指落在远端窗口的 chrome/黑边上，整组转发 win="
                                + tw.title + " at=" + (int) px + "," + (int) py);
                        forwardMultiTouch(tw, e, 3, idx);
                    } else {
                        // 真正没有归属（任务栏/面板/桌面图标/别的窗口的标题）：不静默丢弃
                        logDroppedPointer("POINTER_DOWN", hostId, px, py, e.getPointerCount());
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                int idx = e.getActionIndex();
                // 不在指针表里的多指（远端窗口：它走单手势 + MULTI 通道，不进本机那张按窗口分流的表）：
                // 抬起也必须整组发出去，否则对端 App 会认为那根手指一直按着 —— 双指缩放会卡死。
                if (guestPtrs.get(e.getPointerId(idx)) == null && mode == MODE_GUEST_TOUCH
                        && touchGuest != null && touchGuest.caps().multiTouch) {
                    MacWindow tw = (touchWindow != null) ? touchWindow : active;
                    if (tw != null && forwardMultiTouch(tw, e, 4, idx)) return true;
                }
                removeGuestPtr(e.getPointerId(idx), e.getX(idx), e.getY(idx), "POINTER_UP");
                return true;
            }

            case MotionEvent.ACTION_UP: {
                if (mode != MODE_IDLE) {
                    android.util.Log.i("MacDesk", "[UP] mode=" + modeName(mode)
                            + " slider=" + (sliderPanel == null ? "-" : sliderRow));
                }
                if (mode == MODE_PANEL_SLIDER) {
                    clearSliderDrag();
                    return true;
                }
                // ★ 收尾一律用 lastTouch：真鼠标的抬起走 BUTTON_RELEASE 通道，
                // 那里带的是**光标位置**（与按下点相差几百 px），会把手势判成滑动。
                float ux = lastTouch[0], uy = lastTouch[1];
                // 指针表里的手先去收尾（每家一次 UP）；chrome 拖拽/缩放的收尾在 handleUp 里
                finishAllGuestPtrs(ux, uy, "UP");
                if (finishDeskInput(ux, uy)) return true;
                if (!upDone) handleUp(ux, uy);
                return true;
            }

            case MotionEvent.ACTION_CANCEL: {
                android.util.Log.i("MacDesk", "[CANCEL] mode=" + modeName(mode)
                        + " slider=" + (sliderPanel == null ? "-" : sliderRow));
                clearSliderDrag();          // ★ 以前不清：残留会让之后每次拖角都变成拖滑条
                finishAllGuestPtrs(x, y, "CANCEL");   // 表里的手势全收掉（旧代码只收一份标量）
                endGuestTouch();
                // 拖角中途被系统抢走手势（如返回手势）：放开拖拽标记，否则 VD 会一直按“拖动中”提交
                if (mode == MODE_RESIZE || mode == MODE_DRAG || mode == MODE_RESIZE_PENDING) {
                    VirtualAppDisplay cg = active == null ? null : guestOf(active);
                    if (cg != null) cg.setDragging(false);
                    resizeCorner = MacWindow.RESIZE_NONE;
                    resizeAspect = 0f;
                }
                titlePending = null;
                deskDrag = null;
                menuDragApp = null;
                longPressCandidate = null;
                removeCallbacks(deskLongPress);
                removeCallbacks(menuLongPress);
                pressedStart = pressedTray = false;
                pressedTile = -1;
                pressedDeviceRow = -1;
                pressedDeviceRowObj = null;
                pressedDeviceRowAction = false;
                pressedDeviceApp = -1;
                pressedWindowBtn = null;
                mode = MODE_IDLE;
                pressLight = -1;
                invalidate();
                return true;
            }
        }
        return super.onTouchEvent(e);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        // 独占模式：相对鼠标事件（SOURCE_MOUSE_RELATIVE）必须走 captured 通道，
        // 不能再进普通的绝对坐标分发链（否则光标坐标会被当成绝对位置注入，画面乱跑）。
        if (exclusiveMouse
                && e.getSource() == android.view.InputDevice.SOURCE_MOUSE_RELATIVE) {
            return onCapturedPointerEvent(e);
        }
        if (rawMouse) return super.dispatchGenericMotionEvent(e);
        int am = e.getActionMasked();
        if (inputDiag) {
            android.util.Log.i("MacDesk", "[G] " + MotionEvent.actionToString(am)
                    + " src=0x" + Integer.toHexString(e.getSource())
                    + " btn=" + e.getButtonState()
                    + " at=" + (int) e.getX() + "," + (int) e.getY());
        }
        int src = e.getSource();
        // ★ 不能写 (src & SOURCE_MOUSE) != 0：SOURCE_MOUSE(0x2002) 与 SOURCE_TOUCHSCREEN(0x1002)
        //   共享低位 bit，按位与会把触摸屏也判成鼠标。必须**相等比较**。
        boolean isMouse = src == android.view.InputDevice.SOURCE_MOUSE
                || src == android.view.InputDevice.SOURCE_MOUSE_RELATIVE
                || src == android.view.InputDevice.SOURCE_TOUCHPAD;
        if (!isMouse) return super.dispatchGenericMotionEvent(e);

        // 滚轮原样转发（滚轮不是触摸语义，保留）
        if (am == MotionEvent.ACTION_SCROLL) {
            float x = e.getX(), y = e.getY();
            MacWindow w = windowAtPoint(x, y);
            // ① Ctrl+滚轮 = 以指针位置为中心的步进捏合（系统级开关 settings/pinch_enabled）
            if (ctrlDown && pinchEnabled() && w != null) {
                float vs0 = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                int notches = (int) Math.signum(vs0 == 0 ? 1 : vs0);
                pinchWheel(notches, w, x, y);
                return true;
            }
            // 滚轮走 GuestBackend（以前只认本机后端：远端窗口滚不动）。能力位 caps().wheel 为 false 的后端
            // 才跳过 —— 目前两类窗口都能滚（远端 = MOUSE action 4 / AXIS_VSCROLL）。
            GuestBackend g = guest(w);
            if (g != null && !g.caps().wheel) g = null;
            float vs = e.getAxisValue(MotionEvent.AXIS_VSCROLL) * wheelSign();
            float hs = e.getAxisValue(MotionEvent.AXIS_HSCROLL) * wheelSign();
            // ★ 开始菜单打开时**先吃滚轮**：菜单是覆盖在桌面/窗口之上的"模态"面板，
            //   以前先判 guest，结果滚轮落到菜单下面的 App 里去了（菜单自己不滚，App 反而在动）。
            if (taskbar.menuOpen) {
                taskbar.scrollMenu(-vs * ui.dp(24f));
                invalidate();
                return true;
            }
            // 验收用：滚轮打到哪、方向是什么（natural 是设置项，vs 已按它取反）
            android.util.Log.i("MacDesk", "滚轮 win=" + (w == null ? "-" : w.title)
                    + " vs=" + vs + " hs=" + hs + " natural=" + (wheelNatural ? 1 : 0)
                    + " mode=" + (g == null ? -1 : g.mouseMode()));
            if (g != null && pointInSlot(w, x, y)) {
                if (g.mouseMode() == 2) {
                    // 真鼠标档：滚轮走 HID Wheel/AC Pan（正值 = 向上/向右），不需要绝对坐标
                    g.mouseUhid(uhidButtons, 0f, 0f, vs, hs);
                    android.util.Log.i("MacDesk", "guest uhid 滚轮 win=" + w.title
                            + " vs=" + vs + " hs=" + hs + " btn=" + uhidButtons);
                } else {
                    float[] p = slotToVd(w, x, y);
                    g.mouseScroll(p[0], p[1], vs, hs, e.getMetaState());
                }
            }
            return true;
        }

        // ★ 本设备实测：真鼠标的"抬起"只以 ACTION_BUTTON_RELEASE 出现在这条通道
        // （不发 ACTION_UP）。鼠标当手指用时，这就是 ACTION_UP 的等价物，
        // 必须转给与触摸相同的收尾函数，否则点击/拖拽永远不结束。
        if (am == MotionEvent.ACTION_HOVER_MOVE || am == MotionEvent.ACTION_HOVER_ENTER) {
            // 鼠标直通的窗口：把悬停也转发进去（App 才有 hover 高亮/tooltip）。
            // 触摸模式下**绝不发**：触摸型 App 收到 hover 会乱（历史上就是为此默认关掉的）。
            forwardHoverIfMouseMode(e);
            // 只记坐标（用于 BUTTON_PRESS 兜底），然后**交回系统**。
            // ★ 绝不能 return true：消费 hover 会让系统认定本 View 要"真鼠标事件"，
            // 于是鼠标点击不再合成 ACTION_DOWN/UP（只发 BUTTON_PRESS/RELEASE），
            // 鼠标就点不动了。交回 super，系统才会把点击翻译成触摸流（鼠标=手指）。
            // ★ 手势进行中不更新坐标：否则 UP 会用到悬停位置而非按下点。
            if (mode == MODE_IDLE && touchGuest == null) {
                lastTouch[0] = e.getX();
                lastTouch[1] = e.getY();
            }
            // 鼠标悬停也算"停留"：底边热区悬停满 2s → 任务栏就绪（再点一下打开）。
            barDwellTick(inBarHotZone(e.getY()), false);
            // 指针停在任务栏上时续期，别让它自己消失（用起来像 Windows 的自动隐藏）
            if (taskbarVisible() && !taskbar.bar.isEmpty() && e.getY() >= taskbar.bar.top) {
                barRevealUntil = Math.max(barRevealUntil,
                        SystemClock.uptimeMillis() + 2000L);
            }
            return super.dispatchGenericMotionEvent(e);
        }
        if (am == MotionEvent.ACTION_BUTTON_RELEASE) {
            // 右键/中键/侧键：按下时走了 mouse-bind，这里按同一结果收尾（补 KEY UP / 清按钮位）
            if (guestMouseUp(e.getMetaState())) {
                // ★ 2026-11-24：真机鼠标的"抬起"可能**只有 BUTTON_RELEASE、没有 ACTION_UP**
                //   （就是下面那条注释里的实测结论）。侧键按下时若已经开过一条 guest 触摸，
                //   这里必须自己收尾 —— 否则 guest 一直停在"按下"，500ms 后变成长按，
                //   下一次点击还会被当成同一次手势的延续（用户报的"右键触发触摸 + 长按"）。
                if (touchGuest != null) {
                    android.util.Log.i("MacDesk", "侧键抬起：收尾残留的 guest 触摸（避免长按）");
                    endGuestTouch();
                }
                suppressSideClickUntil = 0L;     // 这次侧键结束了，闸门立刻关，别吞后续左键
                diag(e, "GEN");
                return true;
            }
            // ★ 这条通道的坐标是光标位置，不是按下点：一律用 lastTouch。
            diag(e, "GEN");
            float x = lastTouch[0], y = lastTouch[1];
            if (finishDeskInput(x, y)) return true;
            if (!upDone) handleUp(x, y);
            return true;
        }
        if (am == MotionEvent.ACTION_BUTTON_PRESS) {
            diag(e, "GEN");
            int bs = e.getButtonState();
            // 非左键（右键/中键/侧键）：先过 mouse-bind 策略层，再看要不要当窗口菜单/触摸
            int side = bs & (MouseBind.BTN_SECONDARY | MouseBind.BTN_TERTIARY
                    | MouseBind.BTN_BACK | MouseBind.BTN_FORWARD);
            if (side != 0) {
                // ★ 2026-11-24：非左键**一律到此结束**，绝不往下落到"补一次真正的按下"那段。
                //   旧代码只在 handled==true 时才 return，而 handled 为 false 的两种情况
                //   （点在不 live 的窗口上 / 点在没有 guest 的位置）会掉进左键分支 ——
                //   于是右键既发了 BACK、又开了一条 guest 触摸；而抬起只走 BUTTON_RELEASE、
                //   没有 ACTION_UP 配对 → guest 停在按下态 → 500ms 后变长按。
                long nowSide = SystemClock.uptimeMillis();
                suppressSideClickUntil = nowSide + 500L;
                if (bindGuest != null && nowSide - lastSideHandledAt < 400L) {
                    // 同一次右键：合成触摸流已经建过绑定 → 只补闸门，别把 BACK 发两遍。
                    // ★ 判据必须是"真的已经有绑定"，不能只看时间：BUTTON_PRESS 先到的顺序里
                    //   它当时可能因为坐标旧/窗口不 live 而没命中，这时 DOWN 还得补一次。
                    android.util.Log.i("MacDesk", "侧键 BUTTON_PRESS 与合成触摸流重复，跳过 side="
                            + side);
                    return true;
                }
                // 这条通道的坐标**就是光标位置**（= 这次按下的位置），比 lastTouch 新
                float px = e.getX(), py = e.getY();
                if (px <= 0f && py <= 0f) {
                    px = lastTouch[0];
                    py = lastTouch[1];
                }
                lastTouch[0] = px;
                lastTouch[1] = py;
                boolean handled = handleSidePress(side, e.getMetaState(), px, py);
                android.util.Log.i("MacDesk", "侧键 BUTTON_PRESS side=" + side
                        + " handled=" + handled + "（不再走触摸路径）");
                return true;
            }
            // 左键：明确不是"侧键合成流"，把闸门关掉（否则紧接着的左键点击会被误吞）
            suppressSideClickUntil = 0L;
            // 有些设备/鼠标只发 BUTTON_PRESS 不发 ACTION_DOWN：补一次真正的按下，
            // 否则这次点击只会在抬起时被 handleUp 丢掉（"偶尔点不动"）。
            if (mode == MODE_IDLE && touchGuest == null
                    && SystemClock.uptimeMillis() - lastRealDownAt > 150L) {
                float x = lastTouch[0], y = lastTouch[1];
                MacWindow w = windowAtPoint(x, y);
                if (w != null && !w.closing && !w.minimized && guestClickable(w)
                        && !w.slot.isEmpty()) {
                    focus(w);
                    beginGuestTouch(w, x, y);
                    invalidate();
                } else {
                    // 窗口外（任务栏/桌面）：补一个 DOWN 交给触摸链处理
                    MotionEvent fake = MotionEvent.obtain(e.getEventTime(), e.getEventTime(),
                            MotionEvent.ACTION_DOWN, x, y, 0);
                    try {
                        onTouchEvent(fake);
                    } finally {
                        fake.recycle();
                    }
                }
            }
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    /** 日志用的按钮中文名（验收 grep 用）。 */
    private static String mouseButtonName(int bits) {
        if ((bits & MouseBind.BTN_SECONDARY) != 0) return "右键";
        if ((bits & MouseBind.BTN_TERTIARY) != 0) return "中键";
        if ((bits & MouseBind.BTN_BACK) != 0) return "侧键4";
        if ((bits & MouseBind.BTN_FORWARD) != 0) return "侧键5";
        return "左键";
    }

    /**
     * 非左键按下：先过 {@link MouseBind} 策略层（绑定成导航键/通知栏，否则转发给 App）。
     *
     * <p>触摸档选「穿透」时右键必须走 SOURCE_MOUSE + SECONDARY（{@code mouseButtonAt}），
     * **不能**糊成触摸事件 —— 否则 App 永远拿不到上下文菜单。
     */
    private boolean guestMouseDown(GuestBackend g, MacWindow w, int bits, int meta) {
        boolean shift = (meta & KeyEvent.META_SHIFT_ON) != 0;
        MouseBind.Bind bind = MouseBind.bind(g.mouseMode(), bits, shift, g.rightClick());
        String name = mouseButtonName(bits);
        bindGuest = g;
        bindWindow = w;
        bindBits = bits;
        if (bind != MouseBind.Bind.CLICK) {
            if (bind == MouseBind.Bind.NOTIF) {
                bindKey = 0;
                g.notif();
                android.util.Log.i("MacDesk", "guest " + name + " 绑定=NOTIF shift="
                        + (shift ? 1 : 0) + " win=" + w.title);
                return true;
            }
            int kc = MouseBind.keycode(bind);
            bindKey = kc;
            // 按下发 DOWN、抬起（guestMouseUp）补 UP：只发 DOWN 会让 guest 一直按住这个键
            g.keyEvent(true, kc, meta);
            android.util.Log.i("MacDesk", "guest " + name + " 绑定=" + bind.name()
                    + " key=" + kc + " shift=" + (shift ? 1 : 0) + " win=" + w.title);
            return true;
        }
        bindKey = 0;
        float[] p = slotToVd(w, lastTouch[0], lastTouch[1]);
        VirtualAppDisplay lg = localOf(g);
        if (lg != null && g.mouseMode() == 2) {
            // 真鼠标档（只有本机有 uhid）：只发 HID 按钮位图（相对通道没有绝对坐标）
            if (uhidWindow != w || Float.isNaN(lastUhidX)) uhidAnchor(w, p[0], p[1]);
            uhidButton(lg, w, bits, true, name + "按下");
            return true;
        }
        // 其余后端（本机触摸/注入鼠标、远端）都走同一个接缝：真右键 = MOUSE + SECONDARY 位图
        g.mouseButtonAt(p[0], p[1], bits, meta, true);
        android.util.Log.i("MacDesk", "guest " + name + "穿透(MOUSE) btn=" + bits
                + " at=" + (int) p[0] + "," + (int) p[1] + " win=" + w.title);
        return true;
    }

    /** 非左键抬起：绑定过的补 KEY UP，否则按档位发鼠标抬起。@return true=已处理 */
    private boolean guestMouseUp(int meta) {
        GuestBackend g = bindGuest;
        MacWindow w = bindWindow;
        int bits = bindBits, kc = bindKey;
        bindGuest = null;
        bindWindow = null;
        bindBits = 0;
        bindKey = 0;
        if (g == null) return false;
        String name = mouseButtonName(bits);
        if (kc != 0) {
            g.keyEvent(false, kc, meta);
            android.util.Log.i("MacDesk", "guest " + name + " 抬起 绑定 key=" + kc);
            return true;
        }
        VirtualAppDisplay lg = localOf(g);
        if (lg != null && g.mouseMode() == 2) {
            uhidButton(lg, w, bits, false, name + "抬起");
            return true;
        }
        if (w == null) return true;
        float[] p = slotToVd(w, lastTouch[0], lastTouch[1]);
        g.mouseButtonAt(p[0], p[1], 0, meta, false);
        android.util.Log.i("MacDesk", "guest " + name + "穿透抬起 btn=" + bits
                + " at=" + (int) p[0] + "," + (int) p[1]);
        return true;
    }

    /**
     * 侧键（右键/中键/侧键4/5）按下的**唯一**处理入口：mouse-bind 策略 + 任务栏右键菜单。
     *
     * <p>为什么抽出来：侧键可能从两条通道进来 —— 合成触摸流的 {@code ACTION_DOWN}
     * （真机常态，往往先到）和 {@code ACTION_BUTTON_PRESS}（可能后到，甚至收不到）。
     * 两条都走这里、并用 {@link #lastSideHandledAt} 去重，才能做到"一次右键 = 一个动作"，
     * 与事件顺序无关。
     */
    private boolean handleSidePress(int bits, int meta, float x, float y) {
        lastSideHandledAt = SystemClock.uptimeMillis();
        MacWindow mw = windowAtPoint(x, y);
        // ★ 只按 GuestBackend 取（以前只认本机后端 → 远端窗口的右键整个落到"没有命中"分支）
        GuestBackend mg = guest(mw);
        boolean handled = false;
        if (mg != null && mw.live && pointInSlot(mw, x, y)) {
            handled = guestMouseDown(mg, mw, bits, meta);
        }
        if (!handled && (bits & MouseBind.BTN_SECONDARY) != 0) {
            // 右键在任务栏窗口按钮上 = 弹出窗口菜单
            if (taskbarVisible()
                    && taskbar.hit(x, y, apps) == Taskbar.HIT_WINDOW
                    && taskbar.hitWindow != null) {
                openWindowMenu(taskbar.hitWindow);
                handled = true;
            }
        }
        if (!handled) {
            android.util.Log.i("MacDesk", "侧键 " + bits + " 没有命中可处理的目标 at="
                    + (int) x + "," + (int) y + "（仍然不进触摸链）");
        }
        return handled;
    }

    // ------------------------------------------------------------- 键盘

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (handleDesktopKey(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    /**
     * 键盘的**唯一**处理入口（桌面快捷键 + 转发给 guest）。
     *
     * <p>为什么由 MainActivity 也调用一次：分层渲染后 `DesktopRootLayout` 会 detach/attach 子 View，
     * 实测 DesktopView 会**丢焦点**，按键根本到不了它的 `dispatchKeyEvent` ——
     * 表现就是"数字/字母敲下去 App 收不到"。Activity 永远在前台，所以主入口放这里。
     * （搜索词、面板数字早就是这个思路，这次把 guest 转发也一起搬上来。）
     */
    boolean handleDesktopKey(KeyEvent e) {
        // 同一条事件可能先被 Activity 判一次、再被 View 判一次：第二次直接返回"已决定"，
        // 免得把 lastEscAt 之类的状态推两次。
        if (e == lastKeyEventSeen) return true;
        // 捏合手势要用 Ctrl 做修饰（Ctrl+滚轮 / Ctrl 两点 / Ctrl 镜像拖动），
        // 状态在这里跟踪；Ctrl 本身仍照原样转发给 guest（App 的 Ctrl 组合键不受影响）。
        if (e.getKeyCode() == KeyEvent.KEYCODE_CTRL_LEFT
                || e.getKeyCode() == KeyEvent.KEYCODE_CTRL_RIGHT) {
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
            if (ctrlDown != down) {
                ctrlDown = down;
                if (!down) {
                    // 松开 Ctrl = 结束当前捏合，并把间距"清零"→ 下次重新从 短边/4 或 /3 起手
                    // （用户定稿：间距不许跨会话叠加）。
                    if (pinchActive) pinchEnd("ctrl-up");
                    pinchPending = false;
                }
                android.util.Log.i("MacDesk", "Ctrl " + (down ? "按下" : "松开")
                        + " pinch_enabled=" + (pinchEnabled() ? 1 : 0));
            }
        }
        lastKeyEventSeen = e;
        int code = e.getKeyCode();
        int meta = e.getMetaState();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean ctrl = (meta & KeyEvent.META_CTRL_ON) != 0;
        boolean alt = (meta & KeyEvent.META_ALT_ON) != 0;
        if (searchOpen || System.getProperty("debug.keylog") != null) {
            android.util.Log.i("MacDesk", "KEY code=" + code + " action=" + e.getAction()
                    + " uni=" + e.getUnicodeChar() + " chars=" + e.getCharacters()
                    + " searchOpen=" + searchOpen + " focus=" + hasFocus());
        }

        // 独占鼠标退出键：与 scrcpy 的 relative mouse mode **完全一致**
        //   （app/src/cli.c: "--mouse uhid/aoa ... In "uhid" and "aoa" modes, the computer
        //    mouse is captured ... LAlt, LSuper or RSuper toggle the capture mode"）
        // 所以默认三个键都能退出：左 Alt / 左 Super / 右 Super；另外保留 Esc 作为本地便利键
        // （可 setprop debug.macdesk.exclusive_exit_key_extra 0 关掉，或用 --ei exclusive_exit_key 改）。
        if (exclusiveMouse && down
                && (code == KeyEvent.KEYCODE_ALT_LEFT
                    || code == KeyEvent.KEYCODE_META_LEFT
                    || code == KeyEvent.KEYCODE_META_RIGHT
                    || (code == exclusiveExitKey))) {
            exitExclusive("scrcpy-toggle-key=" + code);
            lastEscAt = 0L;
            return true;
        }

        // Esc ×2 = 把输入从 guest 手里抢回桌面（防独占 App 困住用户）
        if (code == KeyEvent.KEYCODE_ESCAPE && down) {
            long now = SystemClock.uptimeMillis();
            if (now - lastEscAt < 900L) {
                guestKeyGrab = false;
                lastEscAt = 0L;
                showHint("输入已交回桌面；点窗口内任意位置恢复");
                return true;
            }
            lastEscAt = now;
        }

        // 搜索打开时：实体键盘直接打进搜索词
        if (searchOpen && handleSearchKey(e)) return true;

        // App 面板打开时：停在「分辨率」标签直接敲 1920x1080 → 回车落地；其它标签的数字仍是渲染缩放
        if (appPanel.open && handlePanelKey(e)) return true;

        // 桌面快捷键
        if (down) {
            if (alt && code == KeyEvent.KEYCODE_TAB) {
                cycleWindow();
                return true;
            }
            if (alt && code == KeyEvent.KEYCODE_F4) {
                MacWindow w = focusedWindow();
                if (w != null) closeWindow(w);
                return true;
            }
            if (alt && code == KeyEvent.KEYCODE_ENTER) {
                MacWindow w = focusedWindow();
                if (w != null) toggleMaximize(w);
                return true;
            }
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_BUTTON_START) {
                taskbar.menuOpen = !taskbar.menuOpen;
                invalidate();
                return true;
            }
            if (ctrl && code == KeyEvent.KEYCODE_W) {
                MacWindow w = focusedWindow();
                if (w != null) closeWindow(w);
                return true;
            }
        }

        // 交给 guest（它有焦点且没被 Esc×2 抢回）。本机/远端同一个入口：GuestInput.keyInject。
        MacWindow w = keyTargetWindow();
        GuestBackend g = guest(w);
        if (g != null && guestKeyGrab) {
            // 验收用：这个键到底去了哪个窗口/哪块屏、走的哪条通道
            android.util.Log.i("MacDesk", "键盘→guest kind=" + g.kindName() + " win=" + w.title
                    + " code=" + code + " down=" + (down ? 1 : 0) + " keyMode=" + g.keyMode()
                    + " display=" + g.displayId() + " 其它窗口=" + windows.size());
            g.keyInject(down ? 0 : 1, code, meta);
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK && down && closeFocused()) return true;
        return false;
    }

    /**
     * 键盘目标的**唯一**选择规则：物理键盘转发（{@link #handleDesktopKey}）与虚拟键盘注入共用。
     *
     * <p>键盘只投给"最近聚焦的那个 guest"：`active` 会被各种路径改（任务栏、抬升、旋转），
     * 用它做键盘目标就会出现"几个键随机进不同 App"。
     */
    MacWindow keyTargetWindow() {
        if (keyTarget != null && !keyTarget.closing && !keyTarget.minimized
                && !keyTarget.suspended && guest(keyTarget) != null) return keyTarget;
        return focusedWindow();
    }

    /** 上一条被判定过的按键事件（去重：Activity 与 View 两条入口可能各来一次）。 */
    private KeyEvent lastKeyEventSeen;

    /** 面板打开时用键盘输入渲染缩放：数字累积，回车（或 900ms 无输入）生效。 */
    private final StringBuilder zoomDigits = new StringBuilder();
    private final Runnable zoomDigitsCommit = new Runnable() {
        @Override
        public void run() {
            commitZoomDigits();
        }
    };

    /** App 设置面板是否打开（MainActivity 的按键入口要用它做守卫）。 */
    boolean isAppPanelOpen() {
        return appPanel != null && appPanel.open;
    }

    boolean handleZoomKey(KeyEvent e) {
        // ★ 2026-11-24 修（用户报"按数字弹出渲染缩放提示、数字进不了 App"）：
        //   这个方法原来**没有面板开关守卫**，而 MainActivity.dispatchKeyEvent 是无条件调用它的，
        //   于是任何地方的数字键都被它吃掉（guest 永远收不到数字，只在桌面弹一句"渲染缩放 N%"）。
        //   现在只有 App 设置面板打开时才接管数字输入，其余情况一律放行给 guest。
        if (appPanel == null || !appPanel.open) return false;
        // 某些输入源（adb `input text`、组合输入）一次送一整串字符
        if (e.getAction() == KeyEvent.ACTION_MULTIPLE && e.getCharacters() != null) {
            StringBuilder digits = new StringBuilder();
            String chars = e.getCharacters();
            for (int i = 0; i < chars.length(); i++) {
                char ch = chars.charAt(i);
                if (ch >= '0' && ch <= '9' && digits.length() < 3) digits.append(ch);
            }
            if (digits.length() == 0) return false;
            zoomDigits.setLength(0);
            zoomDigits.append(digits);
            commitZoomDigits();
            return true;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (zoomDigits.length() == 0) return false;
            commitZoomDigits();
            return true;
        }
        if (code == KeyEvent.KEYCODE_DEL) {
            if (zoomDigits.length() == 0) return false;
            zoomDigits.setLength(zoomDigits.length() - 1);
            android.util.Log.i("MacDesk", "缩放输入 → " + zoomDigits);
            return true;
        }
        int c = e.getUnicodeChar();
        if (c < '0' || c > '9') return false;
        if (zoomDigits.length() >= 3) zoomDigits.setLength(0);
        zoomDigits.append((char) c);
        removeCallbacks(zoomDigitsCommit);
        postDelayed(zoomDigitsCommit, 900L);
        android.util.Log.i("MacDesk", "缩放输入 → " + zoomDigits + "%");
        showHint("渲染缩放 " + zoomDigits + "%（回车确认）");
        return true;
    }

    private void commitZoomDigits() {
        if (zoomDigits.length() == 0) return;
        int v = 0;
        try {
            v = Integer.parseInt(zoomDigits.toString());
        } catch (Throwable ignore) {
        }
        zoomDigits.setLength(0);
        MacWindow w = panelWindow();
        VirtualAppDisplay g = (w == null) ? null : guestOf(w);
        if (g == null) return;
        g.setZoomPct(v);
        saveAppCfg(g, appIdOf(w));
        android.util.Log.i("MacDesk", "渲染缩放（键盘）-> " + g.zoomPct() + "% win=" + w.title);
        invalidate();
    }

    /**
     * 搜索态的实体键盘处理（返回 true = 已消费）。
     *
     * <p>**为什么放在这里而不是只在 View.dispatchKeyEvent 里**：搜索词一变，
     * `DesktopRootLayout` 会重新排布子 View（detach/attach），DesktopView 会丢焦点，
     * 后续按键就收不到了（实测只进第一个字符）。所以 MainActivity 也调这个，
     * Activity 永远在前台，按键不会丢。
     */
    boolean handleSearchKey(KeyEvent e) {
        if (!searchOpen) return false;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        // 某些输入源（adb `input text`、组合输入）用 ACTION_MULTIPLE 一次送一整串
        if (e.getAction() == KeyEvent.ACTION_MULTIPLE && e.getCharacters() != null) {
            StringBuilder sb = new StringBuilder(menuQuery);
            String chars = e.getCharacters();
            for (int i = 0; i < chars.length(); i++) {
                char ch = Character.toLowerCase(chars.charAt(i));
                if (ch >= 32 && ch < 127) sb.append(ch);
            }
            setMenuQuery(sb.toString());
            return true;
        }
        lastSearchKeyAt = SystemClock.uptimeMillis();
        int code = e.getKeyCode();
        if (down) {
            if (code == KeyEvent.KEYCODE_ESCAPE) {
                closeSearch();
                return true;
            }
            if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (apps.size() == 1) {                 // 唯一结果直接启动
                    AppCatalog.App only = apps.get(0);
                    closeSearch();
                    taskbar.menuOpen = false;
                    launchApp(only);
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DEL) {
                if (!menuQuery.isEmpty()) {
                    setMenuQuery(menuQuery.substring(0, menuQuery.length() - 1));
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_SPACE) {
                setMenuQuery(menuQuery + " ");
                return true;
            }
            int uni = e.getUnicodeChar();
            if (uni >= 32 && uni < 127) {
                setMenuQuery(menuQuery + Character.toLowerCase((char) uni));
                return true;
            }
        }
        // 其它键（方向键/修饰键）不消费，继续走桌面快捷键
        return down && e.getUnicodeChar() != 0;
    }

    private MacWindow focusedWindow() {
        if (active != null && !active.closing && !active.minimized && !active.suspended) return active;
        for (int i = windows.size() - 1; i >= 0; i--) {
            MacWindow w = windows.get(i);
            if (!w.closing && !w.minimized && !w.suspended) return w;
        }
        return null;
    }

    /** Alt+Tab：把栈顶窗口挪到最底，实现轮换。 */
    private void cycleWindow() {
        android.util.Log.i("MacDesk", "Alt+Tab: windows=" + windows.size()
                + " top=" + (focusedWindow() == null ? "null" : focusedWindow().title));
        if (windows.size() < 2) return;
        MacWindow top = focusedWindow();
        if (top == null) return;
        windows.remove(top);
        windows.add(0, top);
        raiseFocusable();
        invalidate();
    }

    /**
     * 清掉"正在拖面板滑条"的全部状态。
     *
     * <p>为什么必须集中清理：`sliderPanel/sliderRow` 是**内存残留**，只要有一条路径漏清，
     * 后续手势就会被误判（历史 bug：残留 + MODE_PANEL_SLIDER 与 MODE_RESIZE_PENDING 同值，
     * 导致拖窗口角变成拖"渲染缩放"滑条、窗口完全不动、不重启 App 永远好不了）。
     */
    private void clearSliderDrag() {
        sliderPanel = null;
        sliderRow = -1;
        if (mode == MODE_PANEL_SLIDER) mode = MODE_IDLE;
    }

    /** 统一抬手处理：触摸的 ACTION_UP 与真鼠标的 ACTION_BUTTON_RELEASE 都走这里。 */
    /**
     * 拖角缩放（小米小窗式）：对角固定，被拖角跟着手指走；等比模式下锁定档案比例。
     *
     * <p>分辨率跟随缩放：VD = 档案 × k，k = 内容高 / REF_H（见 {@link ScreenProfile}）。
     * 拖动期间**只改视口、不下发分辨率**（{@link VirtualAppDisplay#setDragging}）：画面靠纹理缩放跟手，
     * 松手时几何一次提交。旧行为是拖动中每 500ms 提交一次，每次都是一次 guest 重布局，
     * 快速大跨度拖动时会把 Settings 这类 App 直接拖死（`resize 事务超时` 后无新帧）。
     */
    private void applyResizeDrag(MacWindow w, float x, float y) {
        if (resizeCorner == MacWindow.RESIZE_NONE) return;
        boolean leftSide = (resizeCorner == MacWindow.RESIZE_TL
                || resizeCorner == MacWindow.RESIZE_BL);
        boolean topSide = (resizeCorner == MacWindow.RESIZE_TL
                || resizeCorner == MacWindow.RESIZE_TR);
        float ax = resizeAnchor[0], ay = resizeAnchor[1];
        float minW = ui.dp(120f), minH = ui.dp(120f);
        float wNew = Math.max(minW, Math.abs(clamp(x, windowArea.left, windowArea.right) - ax));
        float hNew = Math.max(minH, Math.abs(clamp(y, windowArea.top, windowArea.bottom) - ay));

        // 等比锁定：取“被手指框住的内接矩形”，谁小听谁（与小米小窗手感一致）
        if (resizeAspect > 0.01f) {
            if (wNew / hNew > resizeAspect) wNew = hNew * resizeAspect;
            else hNew = wNew / resizeAspect;
        }
        // 吸附：k 就近落在 1/4 档（0.25 / 0.5 / 0.75 / 1 …），但只是**很小的磁吸**。
        // 旧阈值是 k 的 ±0.03（≈±29px），手指稍微一动就被吸回原档 → 窗口根本拖不大，
        // 用户看到的就是"改变窗口大小，画面并不缩放"（实测拖角只换来 2px 变化）。
        float k = (hNew - 2f) / (float) ScreenProfile.REF_H;
        float snapped = Math.round(k * 4f) / 4f;
        float snapH = snapped * ScreenProfile.REF_H + 2f;
        if (snapped >= 0.25f && Math.abs(snapH - hNew) <= ui.dp(3f)) {
            hNew = snapH;
            if (resizeAspect > 0.01f) wNew = hNew * resizeAspect;
        }
        wNew = Math.min(wNew, windowArea.width());
        hNew = Math.min(hNew, windowArea.height());
        float l = leftSide ? ax - wNew : ax;
        float t = topSide ? ay - hNew : ay;
        // 越界只整体平移（保住尺寸），不压缩
        l = clamp(l, windowArea.left, Math.max(windowArea.left, windowArea.right - wNew));
        t = clamp(t, windowArea.top, Math.max(windowArea.top, windowArea.bottom - hNew));
        w.maximized = false;
        w.setFrame(l, t, l + wNew, t + hNew);
        w.anim.set(w.target);
        invalidate();
    }

    /** 拖动中的尺寸气泡（小米小窗式）：档案、当前 VD 像素、缩放系数。 */
    String resizePillText() {
        if (mode != MODE_RESIZE || active == null) return null;
        VirtualAppDisplay g = guestOf(active);
        float k = (active.anim.height() - 2f) / (float) ScreenProfile.REF_H;
        String prof = g != null ? g.profile().toString() : "-";
        int vw = g != null ? g.vdW() : Math.round(active.anim.width());
        int vh = g != null ? g.vdH() : Math.round(active.anim.height());
        return (resizeAspect > 0.01f ? "等比 " : "自由 ") + prof + " → " + vw + "×" + vh
                + " · " + String.format(java.util.Locale.US, "%.2f", k) + "×";
    }

    /** 尺寸气泡位置（窗口上沿内侧）：四角把手在角上，气泡居中不挡手。 */
    float[] resizePillPos() {
        if (mode != MODE_RESIZE || active == null) return null;
        return new float[]{active.anim.centerX(), active.anim.top + ui.dp(30f)};
    }

    private void handleUp(float x, float y) {
        if (upDone) return;
        upDone = true;
        // ★ 鼠标抬起走这条路径（BUTTON_RELEASE），以前 **完全不清滑条状态** ——
        //   残留的 sliderPanel 会让后续所有拖角手势被当成滑条拖动（窗口不动、缩放乱变、重启才恢复）。
        if (mode == MODE_PANEL_SLIDER) {
            clearSliderDrag();
            return;
        }
            if (mode == MODE_TITLE_PENDING && titlePending != null) {
                // 顶部带按下但一直没移动 = 一次普通点击 → 转发给 guest（不能白吞）
                MacWindow w = titlePending;
                titlePending = null;
                mode = MODE_IDLE;
                forwardClickToGuest(w, x, y);
                return;
            }
            if (mode == MODE_MENU_SCROLL) {
                if (!menuScrolled && pressedTile >= 0 && pressedTile < apps.size()
                        && taskbar.tileAt(x, y) == pressedTile) {
                    launchApp(apps.get(pressedTile));
                }
                // 设备页签的 App 格子：抬手时**再命中一次同一个格子**（坐标没变才算点击；
                // 列表在按下与抬手之间变了就只认按下时的序号，越界由 tapDeviceApp 丢弃）
                if (!menuScrolled && pressedDeviceApp >= 0
                        && taskbar.deviceAppAt(x, y) == pressedDeviceApp) {
                    tapDeviceApp(pressedDeviceApp);
                }
                if (!menuScrolled && pressedDeviceRowObj != null) {
                    // 动作区判定：坐标没变就沿用手抬时的重算结果（它区分“行体”与右侧连接/断开按钮）；
                    // 坐标已经指到别的行了（列表在按下与抬手之间变过：展开/刷新/热插拔），
                    // 就只认**按下时那一行 + 按下时的动作区**——否则一次点击会被夹到另一行上。
                    int row = taskbar.deviceRowAt(x, y);       // 顺便刷新 hitDeviceAction
                    boolean action = taskbar.hitDeviceAction;
                    DeviceMenuRow now = (row >= 0 && row < taskbar.deviceRows.size())
                            ? taskbar.deviceRows.get(row) : null;
                    // 行对象是**每帧重建**的，所以不能比引用；只有"同一个位置换了一行"才算变
                    if (row != pressedDeviceRow || !sameRow(now, pressedDeviceRowObj)) {
                        // 行列表在按下与抬手之间换人了（展开/刷新/热插拔）：仍然执行**按下时那一行**
                        action = pressedDeviceRowAction;
                        android.util.Log.i("MacDesk", "menu devices 行列表在手势中变过：按下 row="
                                + pressedDeviceRow + " kind=" + pressedDeviceRowObj.kind
                                + " \"" + pressedDeviceRowObj.title + "\" → 抬手 row=" + row + " \""
                                + (now == null ? "-" : now.title) + "\"，按按下时那一行执行");
                    }
                    taskbar.hitDeviceRow = pressedDeviceRow;
                    onMenuDeviceRowTap(pressedDeviceRow, pressedDeviceRowObj, action);
                }
                pressedTile = -1;
                pressedDeviceRow = -1;
                pressedDeviceRowObj = null;
                pressedDeviceApp = -1;
                menuScrolled = false;
                mode = MODE_IDLE;
                return;
            }
            if (pressedStart) {
                pressedStart = false;
                taskbar.menuOpen = !taskbar.menuOpen;
                trayPanel.open = false;
                invalidate();
                return;
            }
            if (pressedTray) {
                pressedTray = false;
                trayPanel.open = !trayPanel.open;
                taskbar.menuOpen = false;
                invalidate();
                return;
            }
            if (barCloseLongPress != null) removeCallbacks(barCloseLongPress);
            if (mode == MODE_BAR_DRAG) {
                mode = MODE_IDLE;
                removeCallbacks(barCloseLongPress);
                pressedWindowBtn = null;
                android.util.Log.i("MacDesk", "任务栏顺序固定为：" + taskbar.names());
                invalidate();
                return;
            }
            if (mode == MODE_BAR_PENDING) {
                mode = MODE_IDLE;
                removeCallbacks(barCloseLongPress);
            }
            if (pressedWindowBtn != null) {
                MacWindow w = pressedWindowBtn;
                pressedWindowBtn = null;
                if (!w.closing) {
                    String act;
                    if (w.minimized) {
                        focus(w);
                        act = "还原";
                    } else if (w.focused) {
                        w.minimized = true;
                        raiseFocusable();
                        act = "最小化";
                    } else {
                        focus(w);
                        act = "聚焦";
                    }
                    android.util.Log.i("MacDesk", "任务栏点击 win=" + w.title + " → " + act
                            + " menuOpen=" + winMenu.open);
                    invalidate();
                }
                return;
            }
            if (mode == MODE_GUEST_TOUCH && touchGuest != null) {
                MacWindow tw = (touchWindow != null) ? touchWindow : active;
                finishGuestTouch(tw, x, y);
                return;
            }
            if (mode == MODE_RESIZE_PENDING && active != null) {
                // 按下去又没拖 = 一次普通点击：转发给 App（全屏键常在右下角），不改变窗口
                MacWindow w = active;
                int corner = resizeCorner;
                resizeCorner = MacWindow.RESIZE_NONE;
                resizeAspect = 0f;
                mode = MODE_IDLE;
                android.util.Log.i("MacDesk", "resize 未发生 → 转发点击 win=" + w.title
                        + " corner=" + corner);
                if (guestClickable(w) && pointInSlot(w, x, y)) forwardClickToGuest(w, x, y);
                invalidate();
                return;
            }
            if (mode == MODE_PRESS_LIGHT && active != null) {
                if (active.hitTest(x, y, ui) == pressLight) performLight(active, pressLight);
            }
            if (mode == MODE_RESIZE || mode == MODE_DRAG) {
                // 松手：放开拖拽标记（VD 回到“松手后去抖”的提交策略），角状态归零
                GuestBackend gb = guest(active);
                VirtualAppDisplay g = localOf(gb);
                RemoteWindow rr = remoteOf(gb);
                if (g != null) g.setDragging(false);
                if (rr != null) {
                    // 产品决定（D1/D2 的远端版）：远端窗口拖大小 = **只改视口**，不 resize 对端 VD。
                    //   （远端没有 resize 命令，且拖动中重开屏 = 重启 App，绝不允许）
                    android.util.Log.i("MacDesk", "remote: resize window-only win=" + active.title
                            + " winId=" + rr.winId + " geom=" + rectStr(active.target)
                            + " vd=" + rr.vdW + "x" + rr.vdH + "（VD 未变）");
                }
                resizeCorner = MacWindow.RESIZE_NONE;
                resizeAspect = 0f;
                // 横屏期间用户手工调过窗口 → “转回竖屏”要还原成他刚调的这个，不是转之前那个
                if (active != null && active.rotLand && active.hasPreRotFrame) {
                    active.preRotFrame.set(active.target);
                }
            }
            mode = MODE_IDLE;
            pressLight = -1;
            invalidate();
            return;
    }

    // ------------------------------------------------------- 设置面板（两个实例）
    //
    // 分工（用户定的）：
    //   · 顶部箭头 → appPanel：**只放这个 App 自己的设置**（分辨率/密度/适配/全屏/动作）
    //   · 右下角托盘 → trayPanel：**只放与单个 App 无关的**（桌面 / 系统 / 信息）
    // 两个面板用同一个 SettingsPanel：手风琴 + 下拉二级菜单，不再"点一下循环到下一个值"。

    /**
     * 给某个窗口的虚拟屏**强制方向**（-1=跟随 App，0=竖屏，1=横屏）。
     *
     * <p>手段是 shell 的两个命令（不需要 root，Shizuku 就够）：
     * <pre>
     *   cmd window fixed-to-user-rotation -d &lt;id&gt; enabled   # 忽略 App 自己的 orientation 请求
     *   cmd window user-rotation -d &lt;id&gt; lock 1              # 锁横屏（0=竖屏，free=跟随）
     * </pre>
     * 这样即使 App 自己请求竖屏，也能被我们摆成横的（反之亦然）。
     */
    /** 铺满模式下锁过 rotation=0 的窗口（退出铺满时要把方向控制交还回去）。 */
    private VirtualAppDisplay rotLockGuest;
    private long lastRotLockAt;

    /**
     * 铺满模式专用：把这块屏的 rotation 钉死在 0（忽略 App 的方向请求）。
     *
     * <p>理由见 {@link #syncRotation}：铺满时虚拟屏比例已等于窗口比例，再让平台转一次就等于
     * 把内容塞进一条窄带。节流 1s，避免每帧都发 shell 命令。
     */
    private void lockRotationZero(VirtualAppDisplay g) {
        if (g == null) return;
        long now = SystemClock.uptimeMillis();
        if (g == rotLockGuest && now - lastRotLockAt < 1000L) return;
        rotLockGuest = g;
        lastRotLockAt = now;
        android.util.Log.i("MacDesk", "铺满模式锁 rotation=0 display=" + g.displayId());
        setGuestRotation(g, 0);
    }

    void setGuestRotation(final GuestBackend g, final int mode) {
        if (g == null) return;
        // 三档语义一样，执行者不同：本机 = Shizuku 对自己那块 VirtualDisplay，远端 = 对端 shell（spec §8.2）。
        // 出错/未就绪的日志与“转没转”的确认都在后端那边（事实源 = 平台 rotation 轮询）。
        g.rotate(mode);
    }

    /**
     * 合成一个 SOURCE_MOUSE 事件（自检用：鼠标的 DOWN / BUTTON_PRESS / BUTTON_RELEASE 都要带
     * buttonState，`MotionEvent.obtain` 的短重载给不了，必须用长重载）。
     */
    private static MotionEvent synthMouse(int action, float x, float y,
                                          int buttonState, int meta) {
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.pressure = 1f;
        pc.size = 1f;
        long t = SystemClock.uptimeMillis();
        return MotionEvent.obtain(t, t, action, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                meta, buttonState, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_MOUSE, 0);
    }

    /**
     * 调试入口：合成一次**右键**，验证"右键不触发触摸、也没有长按"（--ez right_click_selftest true）。
     *
     * <p>为什么要合成：真机上右键的事件顺序是"合成触摸 DOWN（buttonState=SECONDARY）→
     * ACTION_BUTTON_PRESS → ACTION_BUTTON_RELEASE（没有 ACTION_UP）"，而
     * `adb shell input` 造不出这种组合。这里按两种顺序各喂一遍：
     * <ul>
     *   <li>{@code press_first=false}：触摸 DOWN 先到（真机常态）</li>
     *   <li>{@code press_first=true}：BUTTON_PRESS 先到</li>
     * </ul>
     * 期望（都不依赖顺序）：**只发一次 BACK**，guest 收不到任何触摸或长按。
     */
    void runSideButtonSelfTest(final boolean pressFirst, final int rightClickMode) {
        MacWindow target = null;
        for (MacWindow w : windows) {
            if (!w.closing && !w.minimized && !w.suspended && w.live
                    && w.kind == MacWindow.KIND_GUEST && !w.slot.isEmpty()) {
                target = w;
                break;
            }
        }
        if (target == null) {
            android.util.Log.w("MacDesk", "right_click_selftest: 没有 live 的 guest 窗口");
            return;
        }
        final MacWindow win = target;
        VirtualAppDisplay g = guestOf(win);
        if (g != null) g.setRightClick(rightClickMode);
        final float cx = win.slot.centerX(), cy = win.slot.centerY();
        android.util.Log.i("MacDesk", "right_click_selftest 开始 pressFirst=" + pressFirst
                + " right=" + rightClickMode + " win=" + win.title
                + " at=" + (int) cx + "," + (int) cy);
        post(new Runnable() {
            @Override
            public void run() {
                MotionEvent down = synthMouse(MotionEvent.ACTION_DOWN, cx, cy,
                        MouseBind.BTN_SECONDARY, 0);
                MotionEvent press = synthMouse(MotionEvent.ACTION_BUTTON_PRESS, cx, cy,
                        MouseBind.BTN_SECONDARY, 0);
                MotionEvent release = synthMouse(MotionEvent.ACTION_BUTTON_RELEASE, cx, cy,
                        0, 0);
                try {
                    if (pressFirst) {
                        dispatchGenericMotionEvent(press);
                        dispatchTouchEvent(down);
                    } else {
                        dispatchTouchEvent(down);
                        dispatchGenericMotionEvent(press);
                    }
                    dispatchGenericMotionEvent(release);
                } catch (Throwable t) {
                    android.util.Log.w("MacDesk", "right_click_selftest 抛异常", t);
                } finally {
                    down.recycle();
                    press.recycle();
                    release.recycle();
                }
                android.util.Log.i("MacDesk", "right_click_selftest 结束 pressFirst=" + pressFirst
                        + "（期望：只一次 BACK，且没有 guest touch DOWN）");
            }
        });
        postDelayed(new Runnable() {
            @Override
            public void run() {
                // 2 秒后检查：还有残留的 guest 按下就说明"右键变成了长按"
                if (touchGuest != null) {
                    android.util.Log.w("MacDesk", "right_click_selftest 失败：2s 后仍有 guest 触摸在按着"
                            + "（会触发生长按）");
                } else {
                    android.util.Log.i("MacDesk", "right_click_selftest 通过：没有残留的 guest 按下");
                }
            }
        }, 2000L);
    }

    /** 滚轮符号：Windows 一致（默认）= **原样透传 +1**，自然滚动 = **取反 -1**。 */
    /** 调试入口：打开/关闭开始菜单（--ez start_menu true），验收"菜单打开时滚轮不穿透"。 */
    void toggleStartMenuDebug(boolean open) {
        taskbar.menuOpen = open;
        if (open) trayPanel.open = false;
        android.util.Log.i("MacDesk", "开始菜单 menu=" + open);
        invalidate();
    }

    /**
     * 调试入口：在**当前第一个 guest 窗口中心**合成一次鼠标滚轮事件（--ez wheel_selftest true）。
     *
     * <p>为什么需要：`adb shell input roll` 走的是 trackball 源，我们的 `dispatchGenericMotionEvent`
     * 只认 SOURCE_MOUSE / MOUSE_RELATIVE / TOUCHPAD，所以那条路验不了滚轮。
     * 这里直接把 SOURCE_MOUSE + AXIS_VSCROLL 的事件喂进同一条分发链，能验：
     * ① 开始菜单打开时滚轮不该穿透给后面的 App；② "滚轮方向"设置是否按预期加工 vs
     * （Windows 档应**原样**透传，自然档应取反）。
     */
    /**
     * 自检：窗口右上角三颗状态键（− □ ✕）的几何与动作。
     *
     * <p>为什么必须有这个：这三颗键只有 13dp，**没法靠肉眼对坐标**；历史教训是
     * 控制台箭头的"视觉矩形"和"命中矩形"不一致，多出来的那圈把 App 的点击吞了
     * （用户报"偶尔点不动"）。所以这里把绘制/命中用的同一套几何读出来，逐点核对
     * `hitTest()` 的返回值，再用合成事件走一遍真实 DOWN/UP 链路，确认 最小化/最大化 真的生效。
     *
     * 触发：`am broadcast -a com.macwin.app.DEBUG --ez chrome_selftest true`
     */
    void runChromeSelfTest() {
        MacWindow w = focusedWindow();
        if (w == null) {
            // 没有窗口就自己造一个"系统信息"内置窗（不依赖 Shizuku / 虚拟屏）
            w = spawnWindow(new AppCatalog.App("系统信息", "", "", null, true,
                    MacWindow.KIND_GENERIC, 0xFF0A84FF));
        }
        final MacWindow win = w;
        postDelayed(new Runnable() {
            @Override
            public void run() {
                RectF f = new RectF();
                win.computeFrame(f);
                RectF rMin = win.chromeBtnRect(MacWindow.CHROME_MIN, f, ui);
                RectF rMax = win.chromeBtnRect(MacWindow.CHROME_MAX, f, ui);
                RectF rClose = win.chromeBtnRect(MacWindow.CHROME_CLOSE, f, ui);
                android.util.Log.i("MacDesk", "CHROME 自检 win=" + win.title
                        + " frame=" + (int) f.left + "," + (int) f.top + ","
                        + (int) f.right + "," + (int) f.bottom
                        + " 布局=" + (rMin != null ? "ok" : "窗口太小未布局"));
                if (rMin == null) return;
                android.util.Log.i("MacDesk", "CHROME 自检 min=" + rect(rMin)
                        + " max=" + rect(rMax) + " close=" + rect(rClose)
                        + " 尺寸=" + Math.round(rMin.width()) + "px"
                        + " 间距=" + Math.round(rMax.left - rMin.right) + "px");
                // ① 命中映射：三颗中心点必须各自命中自己的语义，内容中心必须仍是 BODY
                int hMin = win.hitTest(rMin.centerX(), rMin.centerY(), ui);
                int hMax = win.hitTest(rMax.centerX(), rMax.centerY(), ui);
                int hClose = win.hitTest(rClose.centerX(), rClose.centerY(), ui);
                int hBody = win.hitTest(f.centerX(), f.bottom - ui.dp(20f), ui);
                android.util.Log.i("MacDesk", "CHROME 自检 hit min=" + hitName(hMin)
                        + "(期望 MIN) max=" + hitName(hMax) + "(期望 MAX)"
                        + " close=" + hitName(hClose) + "(期望 CLOSE)"
                        + " body=" + hitName(hBody) + "(期望 BODY)"
                        + " ⇒ " + (hMin == MacWindow.HIT_MIN && hMax == MacWindow.HIT_MAX
                        && hClose == MacWindow.HIT_CLOSE
                        && hBody == MacWindow.HIT_BODY
                        ? "PASS" : "FAIL"));
                // ② 动作：合成 DOWN/UP 走真实事件链
                tapAt(rMin.centerX(), rMin.centerY());
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        boolean minOk = win.minimized;
                        android.util.Log.i("MacDesk", "CHROME 自检 点最小化 ⇒ minimized="
                                + (minOk ? 1 : 0) + (minOk ? " PASS" : " FAIL"));
                        win.minimized = false;
                        win.minimize = 0f;
                        invalidate();
                        // 坐标必须**重新算一遍**：窗口刚最小化过，computeFrame 里的 minimize 项
                        // 还在动画中，沿用开局那次的矩形会点到按钮外面（自检会误报 FAIL）
                        RectF f2 = new RectF();
                        win.computeFrame(f2);
                        RectF rMax2 = win.chromeBtnRect(MacWindow.CHROME_MAX, f2, ui);
                        if (rMax2 == null) rMax2 = rMax;
                        tapAt(rMax2.centerX(), rMax2.centerY());
                        postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                boolean maxOk = win.maximized;
                                android.util.Log.i("MacDesk", "CHROME 自检 点最大化 ⇒ maximized="
                                        + (maxOk ? 1 : 0) + (maxOk ? " PASS" : " FAIL"));
                                if (maxOk) toggleMaximize(win);   // 还原，别把测试痕迹留给用户
                                invalidate();
                                chromeMaskPhase(win);
                            }
                        }, 700L);
                    }
                }, 700L);
            }
        }, 600L);
    }

    /**
     * 自检第二阶段：per-app 开关（只留关闭键）。
     *
     * 要证明三件事：① 关掉的键**几何为空**（不画也不吃点击）；② 剩下的键**自动靠右收紧**；
     * ③ 原来最小化键的位置现在落回 BODY（点击穿透给 App，而不是打到一颗不存在的按钮）。
     */
    private void chromeMaskPhase(final MacWindow win) {
        final int saved = win.chromeMask;
        RectF f = new RectF();
        win.computeFrame(f);
        RectF allMin = win.chromeBtnRect(MacWindow.CHROME_MIN, f, ui);
        win.chromeMask = (1 << MacWindow.CHROME_CLOSE);          // 只留 ✕
        RectF onlyClose = win.chromeBtnRect(MacWindow.CHROME_CLOSE, f, ui);
        boolean minGone = win.chromeBtnRect(MacWindow.CHROME_MIN, f, ui) == null;
        int hitOldMin = allMin == null ? -1 : win.hitTest(allMin.centerX(), allMin.centerY(), ui);
        android.util.Log.i("MacDesk", "CHROME 自检 掩码=4（只留关闭）min几何为空="
                + (minGone ? 1 : 0)
                + " close=" + rect(onlyClose)
                + " 原最小化键位置命中=" + hitName(hitOldMin) + "(期望 BODY/非 MIN)"
                + " ⇒ " + (minGone && hitOldMin != MacWindow.HIT_MIN ? "PASS" : "FAIL"));
        win.chromeMask = saved;
        invalidate();
        android.util.Log.i("MacDesk", "CHROME 自检 掩码已还原 chrome=" + win.chromeMask);
        cfgRoundTripPhase(win);
        consoleBandPhase(win);
    }

    /**
     * 自检第四阶段：顶部**箭头 + 拖拽带**的新几何（2026-11-25 用户要求）。
     *
     * 要证明：① 箭头更小更窄（26×9dp）；② 拖拽带宽度 ≈ 3 倍箭头宽、高度是原来的一半；
     * ③ 拖拽带**只**在箭头周围 —— 偏离它之后同一行的点击必须落回 BODY（交给 App）。
     */
    private void consoleBandPhase(MacWindow win) {
        RectF f = new RectF();
        win.computeFrame(f);
        RectF h = win.consoleHandle(f, ui);
        float cx = h.centerX();
        float bandY = f.top + ui.dp(4f);
        int hitArrow = win.hitTest(cx, h.centerY(), ui);
        int hitBandL = win.hitTest(cx - h.width() * 1.2f, bandY, ui);
        int hitBandR = win.hitTest(cx + h.width() * 1.2f, bandY, ui);
        // 带外同高的点取**左侧**：右侧那一片是窗口按钮（MIN/MAX/CLOSE），会被它们命中
        int hitOutsideX = win.hitTest(cx - h.width() * 1.9f, bandY, ui);
        int hitBelowBand = win.hitTest(cx, f.top + ui.dp(12f), ui);
        android.util.Log.i("MacDesk", "CHROME 自检 箭头=" + rect(h)
                + " 尺寸=" + Math.round(h.width()) + "×" + Math.round(h.height()) + "px"
                + " 拖拽带宽=" + Math.round(h.width() * 3f) + "px 高="
                + Math.round(ui.dp(win.maximized ? 7f : 9f)) + "px");
        boolean pass = hitArrow == MacWindow.HIT_CONSOLE
                && hitBandL == MacWindow.HIT_TITLE
                && hitBandR == MacWindow.HIT_TITLE
                && hitOutsideX == MacWindow.HIT_BODY
                && hitBelowBand == MacWindow.HIT_BODY;
        android.util.Log.i("MacDesk", "CHROME 自检 命中 箭头=" + hitName(hitArrow)
                + "(期望 CONSOLE) 带左=" + hitName(hitBandL) + " 带右=" + hitName(hitBandR)
                + "(期望 TITLE) 带外同高=" + hitName(hitOutsideX)
                + " 带下=" + hitName(hitBelowBand) + "(期望 BODY) ⇒ " + (pass ? "PASS" : "FAIL"));
    }

    /**
     * 自检第三阶段：per-app 持久化**存→读往返**。
     *
     * 为什么值得单独测：app_cfg 是"一列错位就把别人的设置清零"的经典坑（新增第 9 列时最容易）。
     * 这里用一个临时 id 走真实的 `writeAppCfg()` → `loadAppCfg()` 往返，比只读代码可靠。
     */
    private void cfgRoundTripPhase(MacWindow win) {
        final String savedId = appIdOf(win);
        final String tmpId = "macdesk.selftest/chrome";
        appCfg.remove(tmpId);
        saveAppCfgChromeFor(tmpId, 2, win);          // 2 = 只留最大化
        loadAppCfg();                                // 从 prefs 重新读一遍
        float[] back = appCfg.get(tmpId);
        int got = (back != null && back.length > 8) ? (int) back[8] : -1;
        android.util.Log.i("MacDesk", "CHROME 自检 存档往返 chrome=2 → 读回=" + got
                + " ⇒ " + (got == 2 ? "PASS" : "FAIL"));
        // 清掉临时行，别把测试痕迹写进用户配置
        appCfg.remove(tmpId);
        writeAppCfg();
        loadAppCfg();
        android.util.Log.i("MacDesk", "CHROME 自检 临时行已清理 id=" + tmpId
                + " 当前窗口 id=" + savedId + " chrome=" + win.chromeMask);
    }

    /** 在桌面坐标系合成一次点击（DOWN+UP），走和手指完全相同的 onTouchEvent 链路。 */
    private void tapAt(float x, float y) {
        long t = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
        onTouchEvent(down);
        down.recycle();
        MotionEvent up = MotionEvent.obtain(t, t + 40L, MotionEvent.ACTION_UP, x, y, 0);
        onTouchEvent(up);
        up.recycle();
    }

    private static String hitName(int hit) {
        switch (hit) {
            case MacWindow.HIT_CLOSE: return "CLOSE";
            case MacWindow.HIT_MIN: return "MIN";
            case MacWindow.HIT_MAX: return "MAX";
            case MacWindow.HIT_TITLE: return "TITLE";
            case MacWindow.HIT_BODY: return "BODY";
            case MacWindow.HIT_RESIZE: return "RESIZE";
            case MacWindow.HIT_CONSOLE: return "CONSOLE";
            default: return "NONE";
        }
    }

    void runWheelSelfTest() {
        MacWindow target = null;
        for (MacWindow w : windows) {
            if (!w.closing && !w.minimized && w.kind == MacWindow.KIND_GUEST
                    && !w.slot.isEmpty()) {
                target = w;
                break;
            }
        }
        if (target == null) {
            android.util.Log.w("MacDesk", "wheel_selftest: 没有 guest 窗口");
            return;
        }
        float cx = target.slot.centerX(), cy = target.slot.centerY();
        android.util.Log.i("MacDesk", "wheel_selftest 目标 win=" + target.title
                + " at=" + (int) cx + "," + (int) cy + " menu=" + taskbar.menuOpen
                + " natural=" + (wheelNatural ? 1 : 0));
        MotionEvent ev = MotionEvent.obtain(android.os.SystemClock.uptimeMillis(),
                android.os.SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL,
                1, new MotionEvent.PointerProperties[]{new MotionEvent.PointerProperties()},
                new MotionEvent.PointerCoords[]{new MotionEvent.PointerCoords()},
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0);
        ev.setSource(android.view.InputDevice.SOURCE_MOUSE);
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = cx;
        pc.y = cy;
        pc.setAxisValue(MotionEvent.AXIS_VSCROLL, -1f);
        MotionEvent scroll = MotionEvent.obtain(android.os.SystemClock.uptimeMillis(),
                android.os.SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL,
                1, new MotionEvent.PointerProperties[]{new MotionEvent.PointerProperties()},
                new MotionEvent.PointerCoords[]{pc},
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0);
        try {
            dispatchGenericMotionEvent(scroll);
        } finally {
            scroll.recycle();
            ev.recycle();
        }
    }

    /** 调试入口：直接设滚轮方向（--ez wheel_natural true|false），写盘后立即生效。 */
    void setWheelNatural(boolean natural) {
        wheelNatural = natural;
        saveConfig();
        android.util.Log.i("MacDesk", "滚轮方向=" + (natural ? "自然" : "Windows")
                + " natural=" + (natural ? 1 : 0) + "（已持久化）");
        invalidate();
    }

    private float wheelSign() {
        return wheelNatural ? -1f : 1f;
    }

    /** 自定义步进：宽高 10px/格、密度 10dpi/格（够细，也不至于点到手软）。 */
    private static final int STEP_PX = 10;
    private static final int STEP_DPI = 10;

    /** 当前草稿（null 表示还没开始改 → 用现在的档案）。 */
    private ScreenProfile customDraftOf(ScreenProfile fallback) {
        return customDraft != null ? customDraft : fallback;
    }

    private static final String[] BOTTOM_OPTS = {"贴底（默认）", "让位 22dp", "让位 30dp"};
    private static final float[] BOTTOM_DP = {-1f, 22f, 30f};

    /** appPanel 对着的窗口：箭头打开时记下来，否则用焦点窗口。 */
    private MacWindow panelWindow() {
        if (appPanelFor != null && !appPanelFor.closing) return appPanelFor;
        return focusedWindow();
    }

    /** 第 idx 个分区（KIND_SECTION）的标题，给 tab 切组日志用。 */
    private static String sectionTitle(java.util.List<SettingsPanel.Row> rows, int idx) {
        int s = -1;
        for (SettingsPanel.Row r : rows) {
            if (r.kind != SettingsPanel.KIND_SECTION) continue;
            s++;
            if (s == idx) return r.key;
        }
        return "?";
    }

    /** App 面板的行：**两三个指标都独立成行**，点右侧 ▾ 走下拉二级菜单。 */
    private java.util.List<SettingsPanel.Row> appRows() {
        java.util.List<SettingsPanel.Row> rows = new java.util.ArrayList<>();
        final MacWindow w = panelWindow();
        // 面板对**两类窗口完全一致**：数据一律来自后端（GuestBackend），能力/代价一律来自 caps()。
        // 这里**没有** `if (本机) … else (远端) …` 的渲染分支（spec 不变量 1，现状 0 处）：
        // 能改但慢的项照常可点 + 行尾代价标签，真做不到的项才置灰并写原因。
        final GuestBackend g = guest(w);
        if (g == null) {
            rows.add(SettingsPanel.Row.section("App 设置"
                    + (w == null ? "（未选中）" : " · " + w.title)));
            rows.add(SettingsPanel.Row.info("提示", "点窗口顶部中央的 ⌄"));
            rows.add(SettingsPanel.Row.info("", "先聚焦一个 App 窗口"));
            return rows;
        }
        // tab 模式（appPanel.tabs=true）：分区标题只当顶部标签用，先把行按标签归组，最后按
        // 「显示/分辨率/输入/操作」顺序拼装 —— 列表顺序就是标签顺序。
        // 这样每组只有 4~7 行，面板高度不再随 App 的全部设置增长（旧手风琴一展开就超出屏高）。
        java.util.List<SettingsPanel.Row> tDisplay = new java.util.ArrayList<>();
        java.util.List<SettingsPanel.Row> tRes = new java.util.ArrayList<>();
        java.util.List<SettingsPanel.Row> tInput = new java.util.ArrayList<>();
        java.util.List<SettingsPanel.Row> tOps = new java.util.ArrayList<>();

        // ---- 调试信息：窗口 / 虚拟屏 / 实际绘制 三个分辨率一眼看到（用户要求放在这个面板里）
        RectF winRect = new RectF(w.anim);
        float slotW = w.slot.width(), slotH = w.slot.height();
        int effDpW = Math.round(g.vdW() * 160f / Math.max(1, g.dpi()));
        int effDpH = Math.round(g.vdH() * 160f / Math.max(1, g.dpi()));
        // 三条信息挤在「显示」标签里：面板高度只跟当前这一组有关，不再怕多一行
        tDisplay.add(SettingsPanel.Row.info("窗口/槽位",
                Math.round(winRect.width()) + "×" + Math.round(winRect.height())
                        + " / " + Math.round(slotW) + "×" + Math.round(slotH)));
        tDisplay.add(SettingsPanel.Row.info("虚拟屏/绘制",
                g.vdW() + "×" + g.vdH() + "@" + g.dpi() + " → "
                        + Math.round(slotW) + "×" + Math.round(slotH)
                        + " s=" + String.format(java.util.Locale.US, "%.2f",
                        slotW / Math.max(1, g.vdW()))
                        // 触顶：屏幕就这么大了，再拉大窗口只是放大画面
                        // （远端看的是编码预算（1600 边 / 2.2M 像素），不是宿主像素预算）
                        + (g.capped() ? " · 触顶" : "")));
        tDisplay.add(SettingsPanel.Row.info("逻辑空间", effDpW + "×" + effDpH + " dp"));
        tDisplay.add(SettingsPanel.Row.info("后端", g.kindName()));

        // ---- 面板渲染的**唯一依据**：能力/代价表（spec §2）。下面每一行都只看 caps，不看窗口种类 ——
        //      同一行控件本机/远端都能点，唯一的差别是"代价"（会不会重启对端 App）与真做不到的项。
        final GuestBackend.Caps caps = g.caps();
        final String tagRes = costTag(caps.resize);
        final String tagDpi = costTag(caps.dpi);
        final String tagZoom = costTag(caps.zoom);
        // 当前规格：用**标称**值（本机 = 档案，远端 = 对端 VD）。不能用 vdW/vdH：
        // 本机那是"档案 × k"的生效像素，跟着窗口和缩放每帧变，拿它比对预设永远对不上。
        final int[] nominal = g.nominalVdSpec();
        final ScreenProfile curSpec = new ScreenProfile(nominal[0], nominal[1], g.dpi());

        // ---- 「分辨率」标签：预设下拉（宽/高 stepper 在下面的自定义分支里）
        String[] resOpts = new String[ScreenProfile.PRESETS.length + 1];
        Runnable[] resRuns = new Runnable[ScreenProfile.PRESETS.length + 1];
        int resSel = -1;
        for (int i = 0; i < ScreenProfile.PRESETS.length; i++) {
            ScreenProfile ps = ScreenProfile.PRESETS[i];
            // 标签写**实际会生效**的尺寸（按后端自己的合法域夹过）+ 当前 dpi 下的逻辑尺寸：
            // 远端 VD 有长边 1600 / 2.2M 像素上限，选 1080×1920 会落成 900×1600，不写出来用户看不出差别。
            final int[] c = g.clampVdSpec(ps.w, ps.h);
            resOpts[i] = c[0] + "×" + c[1] + (ps.isLandscape() ? " 横屏" : "")
                    + " · " + Math.round(c[0] * 160f / Math.max(1, g.dpi()))
                    + "×" + Math.round(c[1] * 160f / Math.max(1, g.dpi())) + "dp";
            if (c[0] == curSpec.w && c[1] == curSpec.h) resSel = i;
            resRuns[i] = new Runnable() {
                @Override
                public void run() {
                    appCustom = false;
                    // 选中**立即生效**（代价写在行尾标签里），不再有"点了只写草稿"这一层
                    applyGuestSpec(w, g, new ScreenProfile(c[0], c[1], g.dpi()), "preset");
                }
            };
        }
        // 最后一项：进自定义（三指标都能逐格调）
        resOpts[ScreenProfile.PRESETS.length] = "自定义…";
        resRuns[ScreenProfile.PRESETS.length] = new Runnable() {
            @Override
            public void run() {
                appCustom = true;
                customDraft = curSpec;
                android.util.Log.i("MacDesk", "自定义模式 win=" + w.title
                        + " kind=" + g.kindName() + " 起始=" + curSpec);
            }
        };
        tRes.add(SettingsPanel.Row.enumRow("分辨率" + tagRes,
                curSpec.w + "×" + curSpec.h, resOpts, resRuns, resSel));
        // ---- 「分辨率」标签：键盘直接输入（预设盖不到的组合不该靠「一格 10px」点到手疼）
        tRes.add(SettingsPanel.Row.action("键盘输入", "宽×高 或 宽×高@dpi ▸",
                new Runnable() {
                    @Override
                    public void run() {
                        promptProfileInput(w, g);
                    }
                }));

        // ---- 「密度」：下拉（与分辨率独立）。改密度只改 dpi，像素不变 → 逻辑空间跟着变
        String[] dpiOpts = new String[ScreenProfile.DPI_STEPS.length];
        Runnable[] dpiRuns = new Runnable[ScreenProfile.DPI_STEPS.length];
        int dpiSel = -1;
        for (int i = 0; i < ScreenProfile.DPI_STEPS.length; i++) {
            final int d = ScreenProfile.DPI_STEPS[i];
            // 只写档位、不写"会得到多大 dp"：本机的像素是**生效像素**（档案 × k），跟着窗口变，
            // 写进下拉标签会在拖窗口时一直跳（当前的逻辑空间上面「逻辑空间」那行已经给了）。
            dpiOpts[i] = d + " dpi";
            if (d == g.dpi()) dpiSel = i;
            dpiRuns[i] = new Runnable() {
                @Override
                public void run() {
                    applyGuestDpi(w, g, d, "dpi");
                }
            };
        }
        // 行归属按 tab 分组：宽/高/上屏/自定义按钮在「分辨率」组，密度 stepper 在「显示」组
        // （密度是跟着设备观感走的，和预设下拉同一组，不跟宽高挤在一起）
        if (appCustom) {
            // —— 自定义三指标：宽/高/dpi 各自逐格调，点「应用」才下发 ——
            final ScreenProfile d0 = customDraftOf(curSpec);
            tRes.add(SettingsPanel.Row.stepper("宽", d0.w + " px",
                    new Runnable() {
                        @Override
                        public void run() {
                            customDraft = ScreenProfile.step(customDraftOf(d0), -STEP_PX, 0, 0);
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            customDraft = ScreenProfile.step(customDraftOf(d0), STEP_PX, 0, 0);
                        }
                    }));
            ScreenProfile dd = customDraftOf(d0);
            tRes.add(SettingsPanel.Row.stepper("高", dd.h + " px",
                    new Runnable() {
                        @Override
                        public void run() {
                            customDraft = ScreenProfile.step(customDraftOf(d0), 0, -STEP_PX, 0);
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            customDraft = ScreenProfile.step(customDraftOf(d0), 0, STEP_PX, 0);
                        }
                    }));
            ScreenProfile dz = customDraftOf(d0);
            SettingsPanel.Row dpiStep = SettingsPanel.Row.stepper("密度", dz.dpi + " dpi",
                    new Runnable() {
                        @Override
                        public void run() {
                            customDraft = ScreenProfile.step(customDraftOf(d0), 0, 0, -STEP_DPI);
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            customDraft = ScreenProfile.step(customDraftOf(d0), 0, 0, STEP_DPI);
                        }
                    });
            dpiStep.note = dz.dpW() + "×" + dz.dpH() + "dp"
                    + (dz.same(dz.clamped()) ? "" : " · 已夹取");
            tDisplay.add(dpiStep);
            tRes.add(SettingsPanel.Row.info("上屏", String.format(java.util.Locale.US,
                    "%.2f× 缩放", dz.displayScale())));
            tRes.add(SettingsPanel.Row.actions("自定义",
                    new String[]{"应用", "恢复默认", "返回"},
                    new Runnable[]{
                            new Runnable() {
                                @Override
                                public void run() {
                                    appCustom = false;
                                    customDraft = null;
                                    applyGuestSpec(w, g, customDraftOf(d0), "custom");
                                }
                            },
                            new Runnable() {
                                @Override
                                public void run() {
                                    customDraft = ScreenProfile.def();
                                }
                            },
                            new Runnable() {
                                @Override
                                public void run() {
                                    appCustom = false;
                                    customDraft = null;
                                }
                            }
                    }));
        } else {
            tDisplay.add(SettingsPanel.Row.enumRow("密度" + tagDpi, g.dpi() + " dpi",
                    dpiOpts, dpiRuns, dpiSel));
        }
        // 回滚开关 {@code remote_parity_ui=0}：恢复旧的"选只写草稿 + 点『应用规格』"两步。
        // 判据是"这是不是远端窗口"，不是代价：T01 全绿时远端 caps 全 LIVE，按代价判会让这个开关
        // 变成无操作（spec §6 要求它真能退回两步写法）。本机 remoteOf 恒 null，不受影响。
        if (!PARITY_UI) {
            RemoteWindow draftRw = remoteOf(g);
            if (draftRw != null) {
                tRes.add(remoteSpecApplyRow(w, draftRw));
                tRes.add(SettingsPanel.Row.info("改规格", "会重启该 App（受控 reopen）"));
            }
        }

        // ---- 「显示」标签：渲染缩放（%），只改"用多少像素渲染"，不改布局比例；1%（± 按钮）粒度
        //      公式两类窗口共用：VD 像素 = 槽位像素 / zoom（远端由 RemoteWindow.layout 去抖后发 RESIZE）。
        //      触顶时把**实际**比例也标出来：设定值只在预算内等于实际值，越了预算就只能靠放大。
        int actualPct = g.actualZoomPct();
        String zoomLabel = "渲染缩放" + tagZoom;
        if (w.maximized) zoomLabel += "（全屏时不生效）";
        else if (g.capped() && Math.abs(actualPct - g.zoomPct()) >= 1) {
            zoomLabel += "（触顶 实际 " + actualPct + "%）";
        }
        tDisplay.add(SettingsPanel.Row.slider(zoomLabel, g.effectiveZoom(),
                GuestBackend.ZOOM_MIN, GuestBackend.ZOOM_MAX, "%",
                new SettingsPanel.Row.Slider() {
                    @Override
                    public void onSlide(int v) {
                        g.setZoomPct(v);
                        saveGuestCfg(w, g, "zoom");
                    }
                }));
        // ---- 「显示」标签：远端画面的编码码率 / 发送缓冲（**只有远端窗口有**编码器，本机窗口没有这一层）
        //
        // 为什么放在这里而不是"只留调试广播"：用户调画质的第一直觉就是"去面板找码率"，
        // 而 adb 广播是开发者的入口。两者走同一条下发链（RemoteWindow.setVideoBitrateBps /
        // setVideoBufferFrames → ctl 的 BITRATE / VIDEOQ），所以界面与日志/自动化口径一致。
        final RemoteWindow panelRw = remoteOf(g);
        if (panelRw != null) {
            final int[] kbpsOpts = {0, 2000, 4000, 6000, 8000, 10000, 12000};
            String[] brLabels = new String[kbpsOpts.length];
            Runnable[] brRuns = new Runnable[kbpsOpts.length];
            int brSel = -1;
            for (int i = 0; i < kbpsOpts.length; i++) {
                brLabels[i] = kbpsOpts[i] == 0 ? "自动（按分辨率）" : (kbpsOpts[i] / 1000) + " Mbps";
                if (kbpsOpts[i] == encBitrateKbps) brSel = i;
                final int v = kbpsOpts[i];
                brRuns[i] = new Runnable() {
                    @Override
                    public void run() {
                        setEncoderBitrateKbps(v);
                    }
                };
            }
            tDisplay.add(SettingsPanel.Row.enumRow("画面码率",
                    encBitrateKbps == 0 ? "自动" : (encBitrateKbps / 1000) + " Mbps",
                    brLabels, brRuns, brSel < 0 ? 0 : brSel));

            final int[] bufOpts = {0, 3, 4, 6, 8};
            String[] bufLabels = new String[bufOpts.length];
            Runnable[] bufRuns = new Runnable[bufOpts.length];
            int bufSel = -1;
            for (int i = 0; i < bufOpts.length; i++) {
                bufLabels[i] = bufOpts[i] == 0 ? "自动（2 帧）" : bufOpts[i] + " 帧";
                if (bufOpts[i] == encBufferFrames) bufSel = i;
                final int v = bufOpts[i];
                bufRuns[i] = new Runnable() {
                    @Override
                    public void run() {
                        setEncoderBufferFrames(v);
                    }
                };
            }
            tDisplay.add(SettingsPanel.Row.enumRow("画面缓冲",
                    encBufferFrames == 0 ? "自动" : encBufferFrames + " 帧",
                    bufLabels, bufRuns, bufSel < 0 ? 0 : bufSel));
        }

        final int[] pcts = {25, 50, 75, 100, 125, 150, 200};
        String[] pctOpts = new String[pcts.length];
        Runnable[] pctRuns = new Runnable[pcts.length];
        int pctSel = -1;
        for (int i = 0; i < pcts.length; i++) {
            pctOpts[i] = pcts[i] + "%";
            if (pcts[i] == g.zoomPct()) pctSel = i;
            final int v = pcts[i];
            pctRuns[i] = new Runnable() {
                @Override
                public void run() {
                    g.setZoomPct(v);
                    saveGuestCfg(w, g, "zoom");
                    invalidate();
                }
            };
        }
        tDisplay.add(SettingsPanel.Row.enumRow("常用比例",
                g.zoomPct() + "%", pctOpts, pctRuns, pctSel));

        // ---- 「显示」标签：保持比例（本机 = fitAspect；远端 = 视口 fit/crop，两边同一行控件）
        tDisplay.add(SettingsPanel.Row.toggle("保持比例", g.fitAspect(), new Runnable() {
            @Override
            public void run() {
                g.setFitAspect(!g.fitAspect());
                // 落盘：本机写 per-app 档案，远端写设备维度键（见 cfgIdOf：两边互不污染）
                saveGuestCfg(w, g, "fit");
                android.util.Log.i("MacDesk", "保持比例 -> " + g.fitAspect()
                        + " kind=" + g.kindName() + " win=" + w.title);
                // 远端：把切换后的几何（scale/偏移/可见区域）打一条，fit↔crop 的差异不靠截图目测。
                // 推迟到下一帧：槽位（slot）是 syncRemoteFrame 按新填充模式算的，
                // 在这里立刻读 w.slot 拿到的还是旧模式的那个矩形（实测会把 crop 报成 fit 的尺寸）。
                if (remoteOf(g) != null) geomLogOnFrame = w;
                invalidate();
            }
        }));
        // 输入方式（per-app）：触摸（默认）/ 注入鼠标 / 真鼠标(uhid)。
        // 手机 App 大多按触摸做手势；浏览器/桌面/游戏在有鼠标时体验完全不同
        // （悬停高亮、真滚轮、右键菜单、按键位）。所以做成 per-app 而不是全局一刀切。
        // 只有 caps().uhidMouse 的后端才有第三档（远端没有 uhid 通道 → 那一档不该出现在面板上）。
        java.util.List<String> inOptsList = new java.util.ArrayList<>();
        inOptsList.add("触摸（默认）");
        inOptsList.add("注入鼠标");
        if (caps.uhidMouse) inOptsList.add("真鼠标(uhid)");
        final String[] inOpts = inOptsList.toArray(new String[0]);
        Runnable[] inRuns = new Runnable[inOpts.length];
        for (int i = 0; i < inOpts.length; i++) {
            final int m = i;
            inRuns[i] = new Runnable() {
                @Override
                public void run() {
                    g.setMouseMode(m);
                    saveGuestCfg(w, g, "mouse");
                    android.util.Log.i("MacDesk", "输入方式 -> " + MouseBind.mouseModeName(m)
                            + " mode=" + m + " kind=" + g.kindName() + " win=" + w.title);
                    invalidate();
                }
            };
        }
        tInput.add(SettingsPanel.Row.enumRow("输入方式", MouseBind.mouseModeName(g.mouseMode()),
                inOpts, inRuns, Math.min(g.mouseMode(), inOpts.length - 1)));
        // 鼠标语义（per-App，落盘 app_cfg 第 10 列）：决定「左键按下/拖动」到底是
        //   一根手指（scrcpy 的 sdk 语义，主流 App 友好）还是真鼠标事件（远程桌面/游戏友好）。
        // 放在这个 App 自己的设置里而不是总菜单：同一个鼠标在不同 App 里就该有不同语义。
        // 远端窗口没有这条通道（它走 server-remote/RemoteInject 那份代码），不显示。
        if (localOf(g) != null) {
            int msSel = 0;
            for (int i = 0; i < MOUSE_SCHEME_VALUES.length; i++) {
                if (MOUSE_SCHEME_VALUES[i].equals(g.mouseScheme())) msSel = i;
            }
            Runnable[] msRuns = new Runnable[MOUSE_SCHEME_VALUES.length];
            for (int i = 0; i < msRuns.length; i++) {
                final String val = MOUSE_SCHEME_VALUES[i];
                msRuns[i] = new Runnable() {
                    @Override
                    public void run() {
                        g.setMouseScheme(val);
                        saveGuestCfg(w, g, "mousescheme");
                        android.util.Log.i("MacDesk", "鼠标语义 -> " + val
                                + " win=" + w.title + " kind=" + g.kindName());
                        invalidate();
                    }
                };
            }
            tInput.add(SettingsPanel.Row.enumRow("鼠标语义", MOUSE_SCHEME_NAMES[msSel],
                    MOUSE_SCHEME_NAMES.clone(), msRuns, msSel));
        }
        // 右键行为（per-app）：返回（老手感）/ 穿透给 App（浏览器、桌面类才出上下文菜单）。
        // 只看这个设置，不看 Shift —— 两个明确选项，Shift 不再插一杠。
        SettingsPanel.Row rightRow = SettingsPanel.Row.enumRow("右键行为",
                g.rightClick() == GuestBackend.RIGHT_PASSTHROUGH ? "穿透给 App" : "返回（默认）",
                new String[]{"返回（默认）", "穿透给 App"},
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                g.setRightClick(GuestBackend.RIGHT_BACK);
                                saveGuestCfg(w, g, "right");
                                android.util.Log.i("MacDesk", "右键行为 -> 返回 right=0 kind="
                                        + g.kindName() + " win=" + w.title);
                                invalidate();
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                g.setRightClick(GuestBackend.RIGHT_PASSTHROUGH);
                                saveGuestCfg(w, g, "right");
                                android.util.Log.i("MacDesk", "右键行为 -> 穿透给 App right=1 kind="
                                        + g.kindName() + " win=" + w.title);
                                invalidate();
                            }
                        }
                }, g.rightClick() == GuestBackend.RIGHT_PASSTHROUGH ? 1 : 0);
        tInput.add(caps.rightClick ? rightRow
                : SettingsPanel.Row.off(rightRow, "这个后端没有右键通道"));
        // 键盘（per-app）：注入（默认）/ uhid 真键盘（系统把它当外接键盘，输入法行为会变）。
        SettingsPanel.Row keyRow = SettingsPanel.Row.enumRow("键盘",
                g.keyMode() == 1 ? "真键盘(uhid)" : "注入（默认）",
                new String[]{"注入（默认）", "真键盘(uhid)"},
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                g.setKeyMode(0);
                                saveGuestCfg(w, g, "key");
                                android.util.Log.i("MacDesk", "键盘 -> 注入 key=0 kind="
                                        + g.kindName() + " win=" + w.title);
                                invalidate();
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                g.setKeyMode(1);
                                saveGuestCfg(w, g, "key");
                                android.util.Log.i("MacDesk", "键盘 -> 真键盘(uhid) key=1 kind="
                                        + g.kindName() + " win=" + w.title);
                                invalidate();
                            }
                        }
                }, g.keyMode() == 1 ? 1 : 0);
        tInput.add(caps.uhidKeyboard ? keyRow
                : SettingsPanel.Row.off(keyRow, "远端没有 uhid 键盘（恒为注入）"));
        // 严格分辨率：锁定档案，不让虚拟屏/对端 VD 跟着窗口像素走（画面交给宿主缩放/letterbox）。
        // 默认关闭 → 铺满时走"1:1 原生像素"，最清晰；用户显式指定分辨率时再打开它。
        SettingsPanel.Row strictRow = SettingsPanel.Row.toggle("锁定分辨率", g.strictRes(),
                new Runnable() {
                    @Override
                    public void run() {
                        g.setStrictRes(!g.strictRes());
                        saveGuestCfg(w, g, "strict");
                        android.util.Log.i("MacDesk", "锁定分辨率 -> " + g.strictRes()
                                + " kind=" + g.kindName() + " win=" + w.title
                                + " vd=" + g.vdW() + "x" + g.vdH() + "@" + g.dpi());
                        invalidate();
                    }
                });
        tDisplay.add(caps.strictRes ? strictRow
                : SettingsPanel.Row.off(strictRow, "这个后端不跟窗口像素变"));
        tOps.add(SettingsPanel.Row.toggle("全屏", w.maximized, new Runnable() {
            @Override
            public void run() {
                toggleMaximize(w);
                w.autoMaximized = false;         // 用户手动点的
                // 不再"进全屏就主动请求横屏"：全屏后窗口是 2.2:1 的宽屏，铺满模式已经让虚拟屏
                // 跟着变成同样的宽屏（App 自己就重排成横屏布局）。再请求横屏会让平台把这块屏转
                // 90°，逻辑宽高互换，于是出现"先竖屏/左侧一条窄带，过一会儿才变全屏"的抖动
                //（实测日志：设方向 mode=1 → rotation 0→1 → 铺满模式锁 rotation=0 → 1→0）。
                invalidate();
            }
        }));

        // 方向（手动）：自动 / 横屏 / 竖屏。两类窗口都有这三档（spec §8.2）：本机发 Shizuku 命令，
        // 远端发控制面 ROTATE（命令串逐字一致）。转没转由平台 rotation 轮询确认，不在这里假装。
        if (caps.forcedRotation) {
            final GuestBackend rotGuest = g;
            final String[] rotOpts = {"自动（跟随 App）", "横屏", "竖屏"};
            int rotSel = w.forcedRotation < 0 ? 0 : (w.forcedRotation == 1 ? 1 : 2);
            tOps.add(SettingsPanel.Row.enumRow("方向", rotOpts[rotSel], rotOpts,
                    new Runnable[]{
                            new Runnable() {
                                @Override
                                public void run() {
                                    w.forcedRotation = -1;
                                    setGuestRotation(rotGuest, -1);
                                    saveAppCfgRotation(w, -1);
                                }
                            },
                            new Runnable() {
                                @Override
                                public void run() {
                                    w.forcedRotation = 1;
                                    setGuestRotation(rotGuest, 1);
                                    saveAppCfgRotation(w, 1);
                                }
                            },
                            new Runnable() {
                                @Override
                                public void run() {
                                    w.forcedRotation = 0;
                                    setGuestRotation(rotGuest, 0);
                                    saveAppCfgRotation(w, 0);
                                }
                            }
                    }, rotSel));
        } else {
            tOps.add(SettingsPanel.Row.off(
                    SettingsPanel.Row.info("方向", w.rot == 0 ? "竖屏" : "横屏"),
                    "方向跟随对端 VD（由那个 App 自己定）"));
        }
        tOps.add(SettingsPanel.Row.toggle("横屏即全屏", autoFullscreenOnLand, new Runnable() {
            @Override
            public void run() {
                autoFullscreenOnLand = !autoFullscreenOnLand;
                saveConfig();
                android.util.Log.i("MacDesk", "横屏即全屏=" + autoFullscreenOnLand);
                invalidate();
            }
        }));

        // ---- 「输入」标签：返回键/文本两个按钮（和输入方式/键盘放一起）
        //      返回键对两类窗口都能用（GuestInput.key）；「文本」按 caps().textInput 门禁
        //      （本机 = 剪贴板+Ctrl+V，远端 = 服务端 TEXT，两条通道都真存在）。
        SettingsPanel.Row inputActions = SettingsPanel.Row.actions("输入",
                new String[]{"返回键", "文本"},
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                g.key(android.view.KeyEvent.KEYCODE_BACK);
                                appPanel.open = false;
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                if (!g.caps().textInput) {
                                    // 点得到、但真的做不到：也要留一行日志（验收"每一项可点"靠它）
                                    android.util.Log.i("MacDesk", "面板动作 文本 ok=0 kind="
                                            + g.kindName() + " win=" + w.title
                                            + " reason=no_text_channel");
                                    showHint("这个窗口没有文本输入通道");
                                    return;
                                }
                                appPanel.open = false;
                                if (textInputCallback != null) textInputCallback.run();
                            }
                        }
                });
        tInput.add(caps.textInput ? inputActions
                : SettingsPanel.Row.off(inputActions, "这个后端没有文本输入通道"));
        // ---- 「操作」标签：窗口右上角三颗状态键的开关（per-app，关掉就不画也不吃点击）
        //      单独做成三行 toggle 而不是一个下拉：用户要的是"具体哪一颗"，一眼看到状态。
        tOps.add(SettingsPanel.Row.toggle("最小化键「−」",
                w.chromeOn(MacWindow.CHROME_MIN), new Runnable() {
                    @Override
                    public void run() {
                        w.setChromeOn(MacWindow.CHROME_MIN, !w.chromeOn(MacWindow.CHROME_MIN));
                        saveAppCfgChrome(w);
                        invalidate();
                    }
                }));
        tOps.add(SettingsPanel.Row.toggle("最大化键「□」",
                w.chromeOn(MacWindow.CHROME_MAX), new Runnable() {
                    @Override
                    public void run() {
                        w.setChromeOn(MacWindow.CHROME_MAX, !w.chromeOn(MacWindow.CHROME_MAX));
                        saveAppCfgChrome(w);
                        invalidate();
                    }
                }));
        tOps.add(SettingsPanel.Row.toggle("关闭键「✕」",
                w.chromeOn(MacWindow.CHROME_CLOSE), new Runnable() {
                    @Override
                    public void run() {
                        w.setChromeOn(MacWindow.CHROME_CLOSE, !w.chromeOn(MacWindow.CHROME_CLOSE));
                        saveAppCfgChrome(w);
                        invalidate();
                    }
                }));
        // ---- 「操作」标签：重启/停止/关闭
        tOps.add(SettingsPanel.Row.actions("动作",
                new String[]{"重启", "停止", "关闭"},
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                g.relaunch();
                                appPanel.open = false;
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                g.stopApp();
                                closeWindow(w);
                                appPanel.open = false;
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                closeWindow(w);
                                appPanel.open = false;
                            }
                        }
                }));
        rows.add(SettingsPanel.Row.section("显示"));
        rows.addAll(tDisplay);
        rows.add(SettingsPanel.Row.section("分辨率"));
        rows.addAll(tRes);
        rows.add(SettingsPanel.Row.section("输入"));
        rows.addAll(tInput);
        rows.add(SettingsPanel.Row.section("操作"));
        rows.addAll(tOps);
        return rows;
    }

    /** 右下面板的行：**只放与单个 App 无关的东西**。 */
    private java.util.List<SettingsPanel.Row> trayRows() {
        java.util.List<SettingsPanel.Row> rows = new java.util.ArrayList<>();

        // ---------------- 常规设备设置（亮度 / 音量 / 静音）
        rows.add(SettingsPanel.Row.section("设备"));
        // 滑条：整行可拖 + 右侧 [−][+]，值域取设备真实范围
        rows.add(SettingsPanel.Row.slider("亮度", brightPct(), 0, 100, "%",
                new SettingsPanel.Row.Slider() {
                    @Override
                    public void onSlide(int v) {
                        setBrightPct(v);
                    }
                }));
        rows.add(SettingsPanel.Row.slider("媒体音量", volCur(), 0, volMax(), "",
                new SettingsPanel.Row.Slider() {
                    @Override
                    public void onSlide(int v) {
                        setVol(v);
                    }
                }));
        rows.add(SettingsPanel.Row.toggle("静音", volCur() == 0, new Runnable() {
            @Override
            public void run() {
                if (volCur() == 0) {
                    setVol(volBeforeMute <= 0 ? Math.max(1, volMax() / 3) : volBeforeMute);
                } else {
                    volBeforeMute = volCur();
                    setVol(0);
                }
            }
        }));

        rows.add(SettingsPanel.Row.section("桌面"));
        rows.add(SettingsPanel.Row.toggle("任务栏常显", barPinned, new Runnable() {
            @Override
            public void run() {
                barPinned = !barPinned;
                saveConfig();
                invalidate();
            }
        }));
        String[] szOpts = Taskbar.SIZE_NAMES.clone();
        Runnable[] szRuns = new Runnable[szOpts.length];
        for (int i = 0; i < szOpts.length; i++) {
            final int idx = i;
            szRuns[i] = new Runnable() {
                @Override
                public void run() {
                    taskbar.sizeIndex = idx;
                    saveConfig();
                    layoutChrome();
                    invalidate();
                }
            };
        }
        rows.add(SettingsPanel.Row.enumRow("任务栏高度",
                Taskbar.SIZE_NAMES[taskbar.sizeIndex], szOpts, szRuns, taskbar.sizeIndex));

        int bottomSel = 0;
        if (!deadBandAuto) bottomSel = deadBandDp <= 22f ? 1 : 2;
        Runnable[] botRuns = new Runnable[BOTTOM_OPTS.length];
        for (int i = 0; i < botRuns.length; i++) {
            final float dp2 = BOTTOM_DP[i];
            botRuns[i] = new Runnable() {
                @Override
                public void run() {
                    setDeadBandDp(dp2);
                }
            };
        }
        rows.add(SettingsPanel.Row.enumRow("底部点击", BOTTOM_OPTS[bottomSel],
                BOTTOM_OPTS.clone(), botRuns, bottomSel));
        final String[] wOpts = {"Windows（默认）", "自然（反向）"};
        rows.add(SettingsPanel.Row.enumRow("滚轮方向", wOpts[wheelNatural ? 1 : 0], wOpts,
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                wheelNatural = false;
                                saveConfig();
                                android.util.Log.i("MacDesk", "滚轮方向=Windows（vs 原样透传 sign=1）");
                                invalidate();
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                wheelNatural = true;
                                saveConfig();
                                android.util.Log.i("MacDesk", "滚轮方向=自然（vs 取反 sign=-1）");
                                invalidate();
                            }
                        }
                }, wheelNatural ? 1 : 0));
        // 鼠标语义**不放总菜单**：它是 per-App 的策略（浏览器/远程桌面要真鼠标，普通 App 要手指），
        // 正式入口在「每个 App 自己的设置 → 输入方式」下面那一行。
        // 捏合（双指缩放）总开关：Ctrl+滚轮 / Ctrl 两点锚定 / 无锚点 Ctrl 拖动 三套都受它控制。
        // 放**全局**而不是 per-App：这是"宿主怎么产生两根手指"的策略，与具体 App 无关；
        // 关掉后 Ctrl+滚轮 回到普通滚动、Ctrl+点击/拖动 回到普通点击/拖窗口。
        rows.add(SettingsPanel.Row.toggle("捏合手势（Ctrl+滚轮/Ctrl 两点）", pinchEnabled(),
                new Runnable() {
                    @Override
                    public void run() {
                        setPinchEnabled(!pinchEnabled());
                        invalidate();
                    }
                }));
        rows.add(SettingsPanel.Row.toggle("会话恢复", sessionEnabled, new Runnable() {
            @Override
            public void run() {
                setSessionRestore(!sessionEnabled);
            }
        }));
        rows.add(SettingsPanel.Row.action("桌面图标", "重置排布", new Runnable() {
            @Override
            public void run() {
                resetDeskIcons();
                trayPanel.open = false;
            }
        }));

        rows.add(SettingsPanel.Row.section("系统"));
        final String[] rOpts = {"分层（默认）", "旧画布"};
        final int rSel = RENDERER_HIERARCHY.equals(
                cfg().getString(PREF_RENDERER, RENDERER_HIERARCHY)) ? 0 : 1;
        rows.add(SettingsPanel.Row.enumRow("渲染", rOpts[rSel], rOpts,
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                setRendererMode(RENDERER_HIERARCHY);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                setRendererMode(RENDERER_LEGACY);
                            }
                        }
                }, rSel));

        final String[] tOpts = {"纹理（默认）", "JPEG 回滚"};
        final int tSel = TRANSPORT_SURFACE.equals(frameTransport) ? 0 : 1;
        rows.add(SettingsPanel.Row.enumRow("画面传输", tOpts[tSel], tOpts,
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                setFrameTransport(TRANSPORT_SURFACE);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                setFrameTransport(TRANSPORT_IMAGE);
                            }
                        }
                }, tSel));

        rows.add(SettingsPanel.Row.toggle("输入诊断", inputDiag, new Runnable() {
            @Override
            public void run() {
                setInputDiag(!inputDiag);
            }
        }));
        rows.add(SettingsPanel.Row.action("Shizuku", ShizukuBridge.status(), new Runnable() {
            @Override
            public void run() {
                ShizukuBridge.requestPermission();
                trayPanel.open = false;
            }
        }));
        // 截图：快捷键 Ctrl+Alt+Q 依赖**宿主窗口有输入焦点**，而本机会把焦点自己置 false
        // （此时按键在进 dispatchKeyEvent 之前就被 VRI drop，见 focusGuardTick）。
        // 所以额外给一个“不需要键盘”的入口，焦点抢不回来时也截得到。
        rows.add(SettingsPanel.Row.action("截图", "Ctrl+Alt+Q", new Runnable() {
            @Override
            public void run() {
                trayPanel.open = false;
                if (screenshotCallback != null) screenshotCallback.run();
            }
        }));
        rows.add(SettingsPanel.Row.info("窗口", windows.size() + " 个 · 虚拟屏 "
                + localGuestCount() + " 块"));
        rows.add(SettingsPanel.Row.info("性能", glRenderer + " · "
                + String.format(java.util.Locale.US, "%.0f", fps) + "fps"));
        return rows;
    }

    private String trayFooter() {
        String bar = ShizukuBridge.status();
        if (bar == null) bar = "-";
        return bar.replace("Shizuku ", "") + " · " + windows.size() + "窗";
    }

    // ------------------------------------------------------- 常规设备设置（亮度 / 音量）
    //
    // 为什么亮度不写 Settings.System：写系统库要 WRITE_SETTINGS（还得让用户去设置里手动授予）。
    // 我们本来就是全屏宿主，直接改**本窗口**的 screenBrightness 立刻生效、零权限，观感一致。
    // 音量走 AudioManager（STREAM_MUSIC 调音量不需要权限，除非处于免打扰）。

    /** 亮度百分比：-1 = 还没设置过（沿用系统亮度时先从 60% 起步，避免一下变最暗）。 */
    private int brightPct = -1;
    /** 静音前的音量，取消静音时还回去。 */
    private int volBeforeMute = -1;

    private android.app.Activity hostActivity() {
        android.content.Context c = getContext();
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof android.app.Activity) return (android.app.Activity) c;
            c = ((android.content.ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    private int brightPct() {
        if (brightPct >= 0) return brightPct;
        float cur = -1f;
        android.app.Activity a = hostActivity();
        if (a != null) cur = a.getWindow().getAttributes().screenBrightness;
        brightPct = cur < 0f ? 60 : Math.round(cur * 100f);
        return brightPct;
    }

    private void setBrightPct(int p) {
        // 0% 是允许的：WindowManager 的 screenBrightness=0f 就是"本窗口能压到的最暗"，
        // 旧代码下限写死 5%，在部分 ROM 上看起来还是很亮（用户报"亮度到不了最低"）。
        int v = Math.max(0, Math.min(100, p));
        if (v == brightPct) return;
        brightPct = v;
        android.app.Activity a = hostActivity();
        if (a != null) {
            android.view.WindowManager.LayoutParams lp = a.getWindow().getAttributes();
            lp.screenBrightness = brightPct / 100f;
            a.getWindow().setAttributes(lp);
        }
        android.util.Log.i("MacDesk", "亮度 -> " + brightPct + "%（窗口 screenBrightness）");
        invalidate();
    }

    private android.media.AudioManager audioMgr() {
        return (android.media.AudioManager) getContext()
                .getSystemService(android.content.Context.AUDIO_SERVICE);
    }

    private int volMax() {
        android.media.AudioManager am = audioMgr();
        return am == null ? 15 : Math.max(1, am.getStreamMaxVolume(
                android.media.AudioManager.STREAM_MUSIC));
    }

    private int volCur() {
        android.media.AudioManager am = audioMgr();
        return am == null ? 0 : Math.max(0, am.getStreamVolume(
                android.media.AudioManager.STREAM_MUSIC));
    }

    private void setVol(int v) {
        android.media.AudioManager am = audioMgr();
        if (am == null) return;
        int nv = Math.max(0, Math.min(volMax(), v));
        try {
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, nv, 0);
            android.util.Log.i("MacDesk", "媒体音量 -> " + nv + "/" + volMax());
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "设置音量失败", t);
        }
        invalidate();
    }

    /**
     * 滑条行命中：返回 true 表示这次按下被滑条吃掉了。
     *
     * <p>右侧 [−][+] 走单击（±1）；点/拖轨道则进入 {@link #MODE_PANEL_SLIDER}，
     * 由 ACTION_MOVE 持续按 x 换算值 —— 这样才是"滑动条控制"，而不是一格一格点。
     */
    private boolean handleSliderHit(SettingsPanel panel, java.util.List<SettingsPanel.Row> rows,
                                    int row, float x) {
        SettingsPanel.Row r = rows.get(row);
        if (r.kind != SettingsPanel.KIND_SLIDER) return false;
        // 置灰（这类窗口做不到）：滑条不接手势，原因同上由 handleSettingsHit 打日志
        if (r.disabled) return true;
        int act = panel.hitAction;
        if (act == 0) {
            applySlider(panel, rows, row, r.value - 1);
        } else if (act == 1) {
            applySlider(panel, rows, row, r.value + 1);
        } else {
            applySlider(panel, rows, row, panel.sliderValueAt(ui, r, x));
            sliderPanel = panel;
            sliderRow = row;
            mode = MODE_PANEL_SLIDER;
        }
        return true;
    }

    /** 把滑条值写回：钳进值域、通知回调、重绘面板。 */
    private void applySlider(SettingsPanel panel, java.util.List<SettingsPanel.Row> rows,
                             int row, int value) {
        SettingsPanel.Row r = rows.get(row);
        int v = Math.max(r.vmin, Math.min(r.vmax, value));
        if (v == r.value) return;
        r.value = v;
        r.val = v + (r.unit == null ? "" : r.unit);
        if (r.cb != null) r.cb.onSlide(v);
        layoutChrome();
        invalidate();
    }

    /** 命中后执行：分区展开 / 下拉选择 / 开关 / 动作按钮。 */
    private void handleSettingsHit(SettingsPanel panel, java.util.List<SettingsPanel.Row> rows,
                                   int row) {
        SettingsPanel.Row r = rows.get(row);
        // 置灰行（这类窗口做不到）：看得见、点得到，但**不生效**，日志里留一行原因
        if (r.disabled) {
            android.util.Log.i("MacDesk", "面板行置灰 key=" + r.key
                    + " reason=" + (r.note == null ? "-" : r.note));
            return;
        }
        if (r.kind == SettingsPanel.KIND_SECTION) {
            int sec = -1;
            for (int i = 0; i <= row; i++) {
                if (rows.get(i).kind == SettingsPanel.KIND_SECTION) sec++;
            }
            panel.expanded = (panel.expanded == sec) ? -1 : sec;
            panel.dropdown = -1;
            layoutChrome();
            invalidate();
            return;
        }
        switch (r.kind) {
            case SettingsPanel.KIND_ENUM:
                if (panel.hitOpt >= 0 && r.optActs != null && panel.hitOpt < r.optActs.length) {
                    Runnable act = r.optActs[panel.hitOpt];
                    panel.dropdown = -1;
                    if (act != null) act.run();
                } else {
                    panel.dropdown = (panel.dropdown == row) ? -1 : row;
                }
                layoutChrome();
                invalidate();
                return;
            case SettingsPanel.KIND_TOGGLE:
                if (r.act != null) r.act.run();
                layoutChrome();
                invalidate();
                return;
            case SettingsPanel.KIND_STEPPER:
                if (panel.hitAction >= 0 && r.stepActs != null
                        && panel.hitAction < r.stepActs.length && r.stepActs[panel.hitAction] != null) {
                    r.stepActs[panel.hitAction].run();
                }
                invalidate();
                return;
            case SettingsPanel.KIND_ACTIONS:
                if (panel.hitAction >= 0 && r.actRuns != null
                        && panel.hitAction < r.actRuns.length
                        && r.actRuns[panel.hitAction] != null) {
                    r.actRuns[panel.hitAction].run();
                }
                layoutChrome();
                invalidate();
                return;
            case SettingsPanel.KIND_ACTION:
                if (r.act != null) r.act.run();
                layoutChrome();
                invalidate();
                return;
            default:
                return;
        }
    }

    /** 任务栏按钮的窗口菜单：右键 / 长按弹出（触屏没有右键，长按就是右键）。 */
    private java.util.List<SettingsPanel.Row> winMenuRows(final MacWindow w) {
        java.util.List<SettingsPanel.Row> rows = new java.util.ArrayList<>();
        final GuestBackend g = guest(w);
        final RemoteWindow rw = remoteOf(g);
        rows.add(SettingsPanel.Row.section(w.title));
        rows.add(SettingsPanel.Row.info("状态",
                (w.minimized ? "已最小化" : "运行中")
                        + (taskbar.pinned.contains(w) ? " · 已固定" : "")));
        if (rw != null) {
            // ★ 视口填充（fit/crop）的**唯一**入口是窗口顶部 ⌄ 面板里的「保持比例」——
            //   那里本机/远端是同一行控件，不再在这里摆第二份（用户要求"不要做两份"）。
            //   这个菜单只留**设备级**动作：按窗口比例重建远端屏（会重启对端 App，必须显式点）。
            rows.add(SettingsPanel.Row.info("视口", rw.fitAspect() ? "等比留边 fit" : "铺满裁切 crop"));
            rows.add(SettingsPanel.Row.action("按窗口比例重建远端屏", "⟳ 会重启 App",
                    new Runnable() {
                        @Override
                        public void run() {
                            winMenu.open = false;
                            reopenRemoteForWindow(w, rw, "profile");
                        }
                    }));
        }
        rows.add(SettingsPanel.Row.toggle("固定到任务栏", taskbar.pinned.contains(w),
                new Runnable() {
                    @Override
                    public void run() {
                        taskbar.setPinned(w, !taskbar.pinned.contains(w));
                        saveConfig();
                        android.util.Log.i("MacDesk", "任务栏固定 win=" + w.title
                                + " pinned=" + taskbar.pinned.contains(w));
                        invalidate();
                    }
                }));
        rows.add(SettingsPanel.Row.action(w.minimized ? "还原窗口" : "最小化",
                w.minimized ? "▣ 还原" : "▁ 收起", new Runnable() {
                    @Override
                    public void run() {
                        if (w.minimized) {
                            focus(w);
                        } else {
                            w.minimized = true;
                            raiseFocusable();
                        }
                        winMenu.open = false;
                        invalidate();
                    }
                }));
        rows.add(SettingsPanel.Row.action("返回键", "‹ 发送", new Runnable() {
            @Override
            public void run() {
                if (g != null) g.key(android.view.KeyEvent.KEYCODE_BACK);
                winMenu.open = false;
            }
        }));
        // 「输入文本」按后端能力门禁（spec §3-T02.6）：有通道才给按钮，没有就置灰写原因。
        // 远端也有通道（服务端 TEXT），所以正常情况下两类窗口都是可点的同一行。
        SettingsPanel.Row textRow = SettingsPanel.Row.action("输入文本", "⌨ 到 App",
                new Runnable() {
                    @Override
                    public void run() {
                        winMenu.open = false;
                        if (textInputCallback != null) textInputCallback.run();
                    }
                });
        rows.add(g != null && g.caps().textInput
                ? textRow
                : SettingsPanel.Row.off(textRow, "这个后端没有文本输入通道"));
        rows.add(SettingsPanel.Row.actions("结束",
                new String[]{"关闭", "停止 App"},
                new Runnable[]{
                        new Runnable() {
                            @Override
                            public void run() {
                                closeWindow(w);
                                winMenu.open = false;
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                if (g != null) g.stopApp();
                                closeWindow(w);
                                winMenu.open = false;
                            }
                        }
                }));
        return rows;
    }

    private void openWindowMenu(MacWindow w) {
        if (w == null || w.closing) return;
        removeCallbacks(barCloseLongPress);
        pressedWindowBtn = null;
        if (mode == MODE_BAR_PENDING || mode == MODE_BAR_DRAG) mode = MODE_IDLE;
        android.util.Log.i("MacDesk", "窗口菜单打开 win=" + w.title);
        winMenuFor = w;
        winMenu.open = true;
        winMenu.expanded = 0;
        winMenu.dropdown = -1;
        trayPanel.open = false;
        appPanel.open = false;
        layoutChrome();
        invalidate();
    }

    /** 由 overlay 层调（与任务栏同层，画在窗口之上）。 */
    private final RectF lastAppPanelRect = new RectF();

    void drawSettingsPanel(Canvas canvas) {
        taskbar.layout(getWidth(), Math.max(1, getHeight() - imeBottom - keyboardHeight()), 0f, 0f, 0f, windows, apps);
        // ① App 面板：贴着那个窗口的顶部内侧往下展开
        if (appPanel.open) {
            MacWindow w = panelWindow();
            if (w == null || w.closing) {
                appPanel.open = false;
            } else {
                java.util.List<SettingsPanel.Row> rows = appRows();
                RectF anchor = new RectF(w.anim.centerX() - 1f, w.anim.top,
                        w.anim.centerX() + 1f, w.anim.top);
                appPanel.showHint = false;
                // App 面板行太多（17 行 ≈ 392dp > 屏高 360dp），分区改成 tab，一屏只铺一组
                appPanel.tabs = true;
                appPanel.layout(ui, rows, getWidth(), getHeight(), anchor, false);
                // 面板矩形变化时才打一行：adb 自动化按坐标点行靠它算（拉图估坐标会点空，实测过）
                if (!appPanel.rect.equals(lastAppPanelRect)) {
                    lastAppPanelRect.set(appPanel.rect);
                    android.util.Log.i("MacDesk", "面板几何 rect="
                            + (int) appPanel.rect.left + "," + (int) appPanel.rect.top + ","
                            + (int) appPanel.rect.right + "," + (int) appPanel.rect.bottom
                            + " tab=" + appPanel.expanded + " rows=" + rows.size()
                            + " density=" + (int) (ui.d * 160f)
                            // 每行的中心 y（key:y …）：adb 自动化按它点行，不靠截图估坐标
                            + " at=" + appPanel.rowCenters(ui, rows));
                }
                // 面板右上角那行规格来自**后端本身**：远端窗口显示的就是对端 VD 的规格
                GuestBackend ag = guest(w);
                appPanel.draw(canvas, ui, rows, w.title,
                        ag == null ? null : ag.vdW() + "×" + ag.vdH() + "@" + ag.dpi());
            }
        }
        // ①.5 任务栏按钮的窗口菜单：贴着按钮往上弹
        if (winMenu.open) {
            MacWindow w = winMenuFor;
            RectF btn = (w == null) ? null : taskbar.buttons.get(w);
            if (w == null || w.closing || btn == null) {
                winMenu.open = false;
            } else {
                java.util.List<SettingsPanel.Row> rows = winMenuRows(w);
                winMenu.showHint = false;
                winMenu.layout(ui, rows, getWidth(), getHeight(), btn, true);
                winMenu.draw(canvas, ui, rows, w.title, null);
            }
        }
        // ② 右下面板：往上弹
        if (trayPanel.open) {
            java.util.List<SettingsPanel.Row> rows = trayRows();
            trayPanel.layout(ui, rows, getWidth(), getHeight(), taskbar.trayBtn, true);
            trayPanel.draw(canvas, ui, rows, "设置", trayFooter());
        }
    }

    /** 返回键：先关当前窗口 → 再收起菜单 → 最后让系统退出。 */
    boolean closeFocused() {
        if (taskbar.menuOpen || trayPanel.open || appPanel.open) {
            taskbar.menuOpen = false;
            trayPanel.open = false;
            appPanel.open = false;
            invalidate();
            return true;
        }
        for (int i = windows.size() - 1; i >= 0; i--) {
            MacWindow w = windows.get(i);
            if (w.focused && !w.closing && !w.minimized) {
                closeWindow(w);
                return true;
            }
        }
        return !windows.isEmpty();
    }

    private void performLight(MacWindow w, int light) {
        GuestBackend g = guest(w);
        if (light == MacWindow.HIT_CLOSE) {
            closeWindow(w);
        } else if (light == MacWindow.HIT_MIN) {
            w.minimized = true;
            raiseFocusable();
            android.util.Log.i("MacDesk", "最小化 kind=" + (g == null ? "-" : g.kindName())
                    + " win=" + w.title + " display=" + (g == null ? -1 : g.displayId()));
        } else if (light == MacWindow.HIT_MAX) {
            toggleMaximize(w);
        }
        invalidate();
    }

    // -------------------------------------------------------------------- 绘制

    @Override
    protected void onDraw(Canvas canvas) {
        long now = System.nanoTime();
        float dt = lastFrameNs == 0L ? 0.016f
                : Math.min(0.06f, (now - lastFrameNs) / 1_000_000_000f);
        lastFrameNs = now;
        boolean needFrame = updateAnimations(dt);
        animating = needFrame;

        if (layeredRenderer && rootLayout != null) {
            pushLayerState();          // 只推状态，本 View 的 canvas 上一笔不画
        } else {
            drawLegacy(canvas);        // 旧路径：全部层画在同一张 canvas 上
        }

        frameCount++;
        if (now - fpsStartNs > 500_000_000L) {
            fps = frameCount * 1_000_000_000f / (now - fpsStartNs);
            frameCount = 0;
            fpsStartNs = now;
        }
        if (needFrame) postInvalidateOnAnimation();

        // 帧率探针：自己把下一帧也要过来，把“事件驱动”变成“连续出帧”，否则量不到帧率
        if (fpsProbe) {
            fpsProbeFrames++;
            long nowMs = SystemClock.uptimeMillis();
            if (fpsProbeAt == 0L) {
                fpsProbeAt = nowMs;
            } else if (nowMs - fpsProbeAt >= 2000L) {
                double secs = (nowMs - fpsProbeAt) / 1000.0;
                android.util.Log.i("MacDesk", "fps_probe drawn="
                        + String.format(java.util.Locale.US, "%.1f", fpsProbeFrames / secs) + "/s"
                        + " frames=" + fpsProbeFrames
                        + " renderer=" + (layeredRenderer ? "view_hierarchy" : "legacy_canvas")
                        + " windows=" + windows.size()
                        + " gfx_fps=" + String.format(java.util.Locale.US, "%.1f", fps));
                fpsProbeFrames = 0;
                fpsProbeAt = nowMs;
            }
            postInvalidateOnAnimation();
        }
    }

    /**
     * 旧路径（desktop_renderer=legacy_canvas）：绘制顺序与 V4 之前逐行一致。
     * 绘制代码本身已搬进两个委托 View，这里只按旧次序驱动它们。
     */
    private void drawLegacy(Canvas canvas) {
        background.drawInto(canvas);
        overlay.drawUnderlay(canvas);                 // 诊断/磁贴：旧路径画在窗口之下
        for (MacWindow w : windows) w.draw(canvas, ui, contentRenderer(w));
        syncDeviceRowsForMenu();
        taskbar.layout(getWidth(), Math.max(1, getHeight() - imeBottom - keyboardHeight()), 0f, 0f, 0f, windows, apps);
        applyGestureExclusions();
        overlay.drawOverlay(canvas);                  // 任务栏/控制台/空提示/hint
    }

    /**
     * 分层路径：把每帧状态推进已挂接的各层。
     * 顺序与旧 onDraw 一致：taskbar.layout 必须在任务栏绘制之前算出 bar/content，
     * applyGestureExclusions 又依赖刚算出的 bar.top。
     */
    private void pushLayerState() {
        rootLayout.syncWindows(windows);
        syncDeviceRowsForMenu();
        taskbar.layout(getWidth(), Math.max(1, getHeight() - imeBottom - keyboardHeight()), 0f, 0f, 0f, windows, apps);
        applyGestureExclusions();
        background.invalidate();
        overlay.invalidate();
        for (WindowLayer layer : rootLayout.layers()) layer.sync();
    }

    private boolean updateAnimations(float dt) {
        boolean moving = false;
        // 图标"拿起"动画：拖拽时放大到 1，松手回 0（手机桌面手感）
        float liftTarget = (mode == MODE_DESK_DRAG) ? 1f : 0f;
        if (Math.abs(deskLift - liftTarget) > 0.01f) {
            float step = Math.min(1f, dt * 9f);
            deskLift += (liftTarget - deskLift) * step;
            moving = true;
        } else if (deskLift != liftTarget) {
            deskLift = liftTarget;
        }
        for (Iterator<MacWindow> it = windows.iterator(); it.hasNext(); ) {
            MacWindow w = it.next();
            if (w.suspended) continue;         // 挂起：不推进动画，也不会被 alive() 回收
            // 最小化动画飞向任务栏按钮
            RectF btn = taskbar.buttons.get(w);
            if (btn != null) w.dockIcon.set(btn);
            if (w.update(dt)) moving = true;
            if (!w.alive()) {
                it.remove();
                moving = true;
                releasePlayer(w);
            }
        }
        syncSurfaces();
        logRemoteStats();
        if (moving) refreshInfoWindows();
        return moving;
    }

    /** 远端窗口的纹理圆角由容器 outline 负责（容器不被缩放，半径直接用 dp）。 */

    /**
     * 远端窗口的内容层：裁切容器 + TextureView，挂在**该窗口自己的 WindowLayer** 的第 1 个子位置
     * （under 之下、over/chrome 之上），所以 z-order/遮挡/圆角天然正确。
     *
     * <p>为什么不挂到根容器（{@code surfaceHost}）：根容器的 child 顺序会把纹理顶到**所有窗口之上** ——
     * 一个被遮挡的远端窗口会把上层窗口的 chrome 盖掉。而 WindowLayer 内部就是本机 guest 纹理的同一位。
     *
     * <p>为什么纹理的尺寸钉成 VD 像素、缩放交给 View 变换：与 {@code WindowLayer.attachTexture} 同一个
     * 理由 —— TextureView 的 {@code onSizeChanged} 会把 SurfaceTexture 的默认 buffer 尺寸覆写成视图尺寸，
     * 钉死之后它就不会去抢解码器的输出几何。
     */
    private RemoteTex ensureRemoteTexture(final MacWindow w, final RemoteWindow rw) {
        RemoteTex tex = remoteTextures.get(w);
        if (tex != null) return tex;
        final WindowLayer layer = layerOf(w);
        if (layer == null) return null;
        final RemoteViewport box = new RemoteViewport(getContext());
        // 两档内容承载（实测结论写在这里，别只改默认值）：
        //   SurfaceView：解码器直接往子 Surface 出图，SurfaceFlinger 合成，不经过宿主 HWUI。
        //   TextureView：内容当成纹理由 HWUI 合成（旧行为，圆角/alpha 渐变都对）。
        //
        // 2026-11-29 ADT-3 + Xiaomi 15 Pro 实测（同探针源、同远端窗口）：
        //   手机编码 fps≈58-60；TV 解码 rgbfps 57-59；
        //   TextureView 档上屏 46.0/46.3，SurfaceView 档上屏 44.0/45.1/48.5 —— **没有改善**。
        // 说明“每帧丢在宿主 HWUI 消费”这个假设是错的：剩下的帧是在更上游（编码节奏 /
        // 解码→Surface 交接 / SF 合成）就没了。而 SurfaceView 还有两个真实代价：子 Surface
        // 切不出圆角（窗口化时四角变方）、也不支持 alpha 渐变（开合/最小化动画期间得把视频隐掉）。
        // 所以默认维持 TextureView，把 SurfaceView 留下来做开关：
        //   setprop debug.macdesk.remote_surface 1   （重启 App 生效）
        final boolean useSurface = GuestBackend.debugFlag("debug.macdesk.remote_surface", false);
        View content;
        android.view.TextureView ttv = null;
        if (useSurface) {
            final android.view.SurfaceView sv = new android.view.SurfaceView(getContext());
            // 默认 z-order（不 MediaOverlay / 不 OnTop）：子 Surface 在窗口 buffer **之下**，
            // 窗口 buffer 在子 Surface 矩形处被 SF 挖“透明扎”——所以我们画在 buffer 里的
            // 窗口 chrome、以及**其它窗口**都天然压在视频之上，跨窗口 z-order 不会错。
            sv.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(android.view.SurfaceHolder holder) {
                    rw.attachSurface(holder.getSurface());
                    android.util.Log.i("MacDesk", "远端 surface 就绪 win=" + w.title
                            + " winId=" + rw.winId + " vd=" + rw.vdW + "x" + rw.vdH);
                    invalidate();
                }

                @Override
                public void surfaceChanged(android.view.SurfaceHolder holder, int f, int tw, int th) {
                    android.util.Log.i("MacDesk", "远端 surface 尺寸变化 win=" + w.title
                            + " view=" + tw + "x" + th);
                }

                @Override
                public void surfaceDestroyed(android.view.SurfaceHolder holder) {
                    android.util.Log.i("MacDesk", "远端 surface 销毁 win=" + w.title
                            + " winId=" + rw.winId);
                    rw.detachSurface();
                }
            });
            content = sv;
        } else {
            final android.view.TextureView tv = new android.view.TextureView(getContext());
            tv.setOpaque(false);
            tv.setSurfaceTextureListener(new android.view.TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int tw, int th) {
                    st.setDefaultBufferSize(rw.vdW, rw.vdH);
                    rw.attachSurface(new android.view.Surface(st));
                    android.util.Log.i("MacDesk", "远端纹理就绪 win=" + w.title + " winId=" + rw.winId
                            + " view=" + tw + "x" + th + " buf=" + rw.vdW + "x" + rw.vdH);
                    invalidate();
                }

                @Override
                public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int tw, int th) {
                    // 受控 reopen 换了 VD 尺寸 → 视图尺寸跟着变，TextureView 会把默认 buffer 尺寸覆写成
                    // 视图尺寸；这里再钉回 VD 像素（否则解码器输出几何会被宿主视图拉着走）。
                    st.setDefaultBufferSize(rw.vdW, rw.vdH);
                }

                @Override
                public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
                    android.util.Log.i("MacDesk", "远端纹理销毁 win=" + w.title + " winId=" + rw.winId);
                    rw.detachSurface();
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {
                }
            });
            ttv = tv;
            content = tv;
        }
        box.addView(content, new FrameLayout.LayoutParams(rw.vdW, rw.vdH));
        // 容器与窗口层同尺寸（全屏）：它的坐标就是屏坐标，裁切矩形 = 槽位（不再改 layout 尺寸）
        layer.addView(box, 1, new FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        tex = new RemoteTex(box, content, ttv, useSurface, rw.vdW, rw.vdH);
        remoteTextures.put(w, tex);
        android.util.Log.i("MacDesk", "远端内容层已挂 win=" + w.title + " winId=" + rw.winId
                + " surface=" + (useSurface ? 1 : 0) + " layer_children=" + layer.getChildCount());
        return tex;
    }

    /** View.rotation 的方向：把“被平台转过的内容”反相回来（与 WindowLayer 同义，那边不可改）。 */
    private static float remoteViewRotationDeg(int rot) {
        switch (rot) {
            case 1: return -90f;
            case 2: return 180f;
            case 3: return 90f;
            default: return 0f;
        }
    }

    /**
     * 远端窗口每帧同步：几何与 {@code WindowLayer.sync()} **同一条链**
     * （{@code computeFrame} 含开合/最小化/挂起 → {@code guestSlot} → {@code texGeom}）。
     *
     * <p>所以"看到的"与 {@link #slotToVd}（触摸换算）用的几何是同一个函数输出，不可能错位 ——
     * 本仓历史上的“画面被拉宽/点到的位置偏了”全部出在这一条链被复制成两份的时候。
     *
     * <p>三项**只改宿主侧**的视口参数：
     * <ul>
     *   <li>{@code fill}（fit/crop）：只改 {@code guestSlot} 的 aspect 与 {@code texGeom} 的 cover；</li>
     *   <li>旋转：{@code w.rot} 跟对端 VD 的 rotation，槽位比例换成**旋转后**的可见比例；</li>
     *   <li>窗口大小：就是槽位大小（{@code anim}），不向对端发任何命令。</li>
     * </ul>
     */
    /**
     * 远端窗口全屏时是否用 cover 裁切"铺满"（与本机"全屏强制铺满"对齐）。
     *
     * <p>为什么需要开关：远端 VD 的比例**换不了**（{@code RemoteScreen.resize} 不支持，改比例只能重建会话
     * = 重启对端 App），所以竖屏 App 在横屏全屏下铺满 = 只看到中间一条（实测 720×1600 撑进 2400×1080
     * 时纵向只剩约 20%）。觉得裁得太多就用 {@code setprop debug.macdesk.remote_max_fill 0} 回到留黑边。
     */
    /**
     * 旧行为回滚开关（默认 **0 = 关闭**）。
     *
     * <p>1 = 全屏时用 cover 裁切假装铺满（parity 之前的做法）：画面被放大裁边、VD 分辨率不跟窗口。
     * 现在与本机一致 —— 全屏让 VD 比例跟窗口走（1:1 像素、不裁切）。留着只为真机 A/B。
     */
    static final boolean REMOTE_MAX_FILL = readBoolProp("debug.macdesk.remote_max_fill", false);

    private static boolean readBoolProp(String key, boolean def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String v = String.valueOf(get.invoke(null, key, def ? "1" : "0"));
            return !("0".equals(v.trim()) || "false".equalsIgnoreCase(v.trim()));
        } catch (Throwable t) {
            return def;
        }
    }

    private void syncRemoteFrame(MacWindow w, RemoteWindow rw) {
        int alpha = w.computeFrame(remoteFrame);
        // 对端 VD 的旋转（dumpsys display 轮询来的）：写进 w.rot，显示/输入/纹理三处共用这一份
        // flip180（调试开关）：对端报告 rotation=0 但画面整体颠倒时，用它把显示与输入一起翻 180°。
        // 注意必须写进 w.rot —— 显示、纹理、slotToVd 输入换算三者共用这一份，只翻显示会导致"点错位置"。
        int peerRot = RemoteWindow.flip180 ? ((rw.peerRot + 2) & 3) : rw.peerRot;
        // 方向变化的几何处理走与本机**同一条链**（「横屏即全屏」等开关因此对远端也生效）。
        // 它内部会把 w.rot 写成 rot（含抖动冻结分支），所以下面直接读 w.rot。
        applyRotation(w, rw, peerRot);
        boolean land = (w.rot & 1) == 1;
        // ★ 2026-11-29 parity：**与本机 syncLocalFrame 逐行一致**：
        //     boolean follow = (!g.fitAspect() || w.maximized) && !g.strictRes();
        //   —— 全屏永远跟随窗口（VD 比例 == 窗口比例 ⇒ 既没黑边也不裁切；远端现在能真 RESIZE，
        //      所以不需要再用 cover 裁切去"假装铺满"）。
        //   FILL_CROP 只是调试用的铺满开关，等价于 fitAspect=false。
        boolean fitOn = rw.fitAspect() && rw.fillMode != RemoteWindow.FILL_CROP;
        boolean follow = (!fitOn || w.maximized) && !rw.strictRes();
        // 比例一律走后端（本机是 {@code g.effAspect()} = 档案比例；远端同口径，见 RemoteWindow.effAspect）。
        // 以前远端这里手写 vdW/vdH —— 那是"当前 VD"，会和"槽位→VD"形成自激环，两边槽位就此分叉。
        w.guestAspect = follow ? -1f : rw.effAspect();
        // 触摸换算用的槽位（{@code slotToVd} 读的就是它）：按 {@code anim} 算，面板「窗口/槽位」一行也读它。
        // 漏了这一步的后果是 slot 为空 → 点击全部被 clamp 到 (0,0)（R6 实测踩到）。
        // **绘制**用的另一份在下面（remoteDrawSlot，按 computeFrame 算）—— 动画中两者会分叉，详见那里的注释。
        w.computeSlot(ui);
        // 面板里刚切过 fit/crop：槽位算完这一帧才能拿到新模式下的矩形，所以几何对账推迟到这里打
        if (geomLogOnFrame == w) {
            geomLogOnFrame = null;
            logRemoteGeom(w, rw, "fit-toggle");
        }
        // 视口跟随（锁定分辨率关掉时 VD 跟窗口像素走）。**与本机 syncLocalFrame 同一套输入**：
        //   · 全屏状态交给后端（本机 setMaximized → effectiveZoom=100 → VD=槽位像素）；
        //   · 像素预算 = 宿主主屏实际像素（本机 setPixelBudgetPx(budgetPx())）；
        //   · layout 的槽位：全屏时用**最终**矩形（w.target），窗口态用 w.slot —— 与本机
        //     `if (w.maximized) guestSlot(w.target,...) else w.slot` 一致，避免开合动画里连发 resize。
        // freeze 只剩这些：最小化（飞向任务栏）/挂起（对端 5fps）/关闭中。
        // **全屏不再 freeze** —— 本机全屏是要重算几何的，远端冻结就会停在"全屏了但分辨率没跟上"，
        // 表现为两头黑边（或以前那种 cover 裁切）。
        rw.setMaximized(w.maximized);
        rw.setPixelBudgetPx(budgetPx());
        boolean settled = w.anim.equals(w.target);
        if (w.maximized) {
            MacWindow.guestSlot(w.target, w.guestAspect, geoSlot);
            rw.layout(geoSlot, w.minimized || w.suspended || w.closing);
        } else {
            rw.layout(w.slot, w.minimized || w.suspended || w.closing);
        }
        // 画面几何还在追（拖动/动画/对端 resize 未落）时用 cover：视口始终填满，不会出现
        // "一条画面 + 两侧黑边"的中间态；与本机 liveCover 同一条规则。
        // ★ 只有 follow 才 cover（= 本机 liveCover 的定义）。**不能再叠加 fillMode==CROP**：
        //   fillMode 本身就是 fitAspect 的另一种写法（`fitAspect() == (fillMode==FILL_FIT)`，
        //   见 RemoteWindow.setFillMode/setFitAspect），再单独 OR 一次就等于"铺满裁切"绕过了
        //   strict 判定 —— 于是锁定分辨率（strict）时本机按档案留黑边、远端却把内容放大裁掉，
        //   两边画面不一致（用户 2026-11-30 报的就是这个）。follow 里已经包含 fit/max/strict 三态。
        boolean fill = (follow && (!settled || rw.pendingGeometry()))
                || (w.maximized && REMOTE_MAX_FILL);   // 回滚开关（默认 0：与本机一致，不裁切）
        w.liveCover = fill;
        RemoteTex tex = ensureRemoteTexture(w, rw);
        if (tex == null) return;
        if (alpha <= 3) {
            // INVISIBLE 而不是 GONE/removeView：TextureView 销毁重建会让 SurfaceTexture 换一块，
            // 解码器要重建、还会闪一帧黑（本仓本机路径踩过的同一个坑）
            tex.box.setVisibility(View.INVISIBLE);
            w.live = false;
            w.pausedReason = reasonOf(w, false);
            return;
        }
        // 受控 reopen 换过 VD 规格 → 纹理的布局尺寸/buffer 尺寸跟上（SurfaceTexture 不重建，不黑窗）
        if (tex.vdW != rw.vdW || tex.vdH != rw.vdH) {
            tex.vdW = rw.vdW;
            tex.vdH = rw.vdH;
            FrameLayout.LayoutParams tlp = (FrameLayout.LayoutParams) tex.view.getLayoutParams();
            tlp.width = rw.vdW;
            tlp.height = rw.vdH;
            tex.view.setLayoutParams(tlp);
            if (tex.tv != null) {
                android.graphics.SurfaceTexture st = tex.tv.getSurfaceTexture();
                if (st != null) st.setDefaultBufferSize(rw.vdW, rw.vdH);
            }
            android.util.Log.i("MacDesk", "远端内容改尺寸 win=" + w.title + " winId=" + rw.winId
                    + " vd=" + rw.vdW + "x" + rw.vdH + " surface=" + (tex.surface ? 1 : 0));
        }
        // ★ 绘制用的槽位必须从 {@code computeFrame} 的结果算（含最小化飞向任务栏、开合缩放），
        //   与 {@code WindowLayer.sync()} 同一条链；{@code w.slot} 是**触摸**换算用的（按 anim 算）。
        //   拿 w.slot 去画的话，最小化动画里 chrome 飞走了、画面留在原地 —— 用户报的
        //   “画面不跟着窗口移动”就是这个（拖动时两者相等，所以只有动画中才露）。
        MacWindow.guestSlot(remoteFrame, w.guestAspect, remoteDrawSlot);
        float slotW = Math.max(1f, remoteDrawSlot.width()), slotH = Math.max(1f, remoteDrawSlot.height());
        // 视口 = 槽位（容器是全屏的，所以直接用屏坐标）。
        // ★ 槽位变了必须让容器**重录**（裁剪烘在它的 display list 里，见 RemoteViewport.setViewport）：
        //   拖动/缩放/最大化/最小化动画期间槽位每帧都在变，只改字段的话画面就留在旧位置。
        boolean refollow = tex.box.setViewport(remoteDrawSlot, w.maximized ? 0f : ui.dp(6f));
        tex.box.setVisibility(View.VISIBLE);
        tex.box.setAlpha(alpha / 255f);
        remoteSlotAt0.set(0f, 0f, slotW, slotH);
        float[] gm = MacWindow.texGeom(remoteSlotAt0, w.rot, rw.vdW, rw.vdH, fill);
        float s = gm[0], offX = gm[1], offY = gm[2];
        logGeometryParity(w, rw.vdW, rw.vdH, w.guestAspect, fill, s, offX, offY);
        if (s > 0.01f) {
            // 内容一定是容器的子 View，且容器全屏：x/y 用**屏坐标**，与 WindowLayer.sync 同一套式子
            View tv = tex.view;
            tv.setPivotX(0f);
            tv.setPivotY(0f);
            tv.setRotation(remoteViewRotationDeg(w.rot));
            tv.setScaleX(s);
            tv.setScaleY(s);
            // 绕 pivot(0,0) 旋转后 bounding box 会跑到负坐标，按 rot 补平移（与 WindowLayer 同式），
            // 再叠加 texGeom 给出的居中/裁切偏移。容器负责把溢出部分裁掉（crop）。
            switch (w.rot) {
                case 1:
                    tv.setX(remoteDrawSlot.left + offX);
                    tv.setY(remoteDrawSlot.top + offY + s * rw.vdW);
                    break;
                case 3:
                    tv.setX(remoteDrawSlot.left + offX + s * rw.vdH);
                    tv.setY(remoteDrawSlot.top + offY);
                    break;
                case 2:
                    tv.setX(remoteDrawSlot.left + offX + s * rw.vdW);
                    tv.setY(remoteDrawSlot.top + offY + s * rw.vdH);
                    break;
                default:
                    tv.setX(remoteDrawSlot.left + offX);
                    tv.setY(remoteDrawSlot.top + offY);
                    break;
            }
        }
        // 日志打在纹理摆位之后：这样同一行里的 slot 与 tv 是**同一帧**的值，能直接看出“跟没跟”
        // SurfaceView 的子 Surface **不支持 alpha 渐变**（View.setAlpha 作用不到子 Surface），
        // 所以开合/最小化动画期间把子 Surface 隐掉、只显示窗口 chrome，动画结束再亮出来 —— 
        // 否则动画中视频会以不透明方块硬贴在屏上，比“晚一帧出现”难看得多。
        if (tex.surface) {
            int want = alpha >= 250 ? View.VISIBLE : View.INVISIBLE;
            if (tex.view.getVisibility() != want) tex.view.setVisibility(want);
        }
        if (refollow) logRemoteFollow(w, tex);
        boolean visible = !w.closing && !w.minimized && !w.suspended && w.open > 0.985f;
        w.live = visible && rw.hasFrame();
        w.badge = rw.describe();
        w.inputReady = rw.alive();
        w.pausedReason = visible ? null : reasonOf(w, false);
    }

    /**
     * 「远端画面跟着窗口走」的取证日志（tag=MacDesk）。
     *
     * <p>为什么打在**重录这一层**：这条 bug（画面留在旧位置）只能从“槽位变了”与“容器重录了”
     * 是否同一帧发生看出来。拖动是连续帧，按 100ms 限速避免刷爆 logcat；但最后一帧必须留痕 ——
     * 停手 150ms 后补一条 {@code settled=1}（静止后 onDraw 不再跑，不能靠下一帧补）。
     */
    private void logRemoteFollow(final MacWindow w, final RemoteTex tex) {
        tex.followFrames++;
        long now = SystemClock.elapsedRealtime();
        if (now - tex.followLogAt >= 100L) {
            tex.followLogAt = now;
            logRemoteFollowNow(w, tex, 0);
            return;
        }
        if (tex.followPending) return;
        tex.followPending = true;
        tex.box.postDelayed(new Runnable() {
            @Override
            public void run() {
                tex.followPending = false;
                logRemoteFollowNow(w, tex, 1);
            }
        }, 150L);
    }

    /** 一行：槽位矩形 + 纹理实际摆位（x/y/scale/rot）+ 上次日志以来重录了多少帧。 */
    private void logRemoteFollowNow(MacWindow w, RemoteTex tex, int settled) {
        android.util.Log.i("MacDesk", "remote tex follow win=" + w.title
                + " slot=" + Math.round(tex.box.viewport.left) + "," + Math.round(tex.box.viewport.top)
                + "," + Math.round(tex.box.viewport.width()) + "x" + Math.round(tex.box.viewport.height())
                + " tv=" + Math.round(tex.view.getX()) + "," + Math.round(tex.view.getY())
                + " s=" + String.format(Locale.US, "%.3f", tex.view.getScaleX())
                + " rot=" + w.rot
                + " redraw=" + tex.followFrames + " settled=" + settled);
        tex.followFrames = 0;
    }

    private void syncSurfaces() {
        if (players.isEmpty() && guests.isEmpty()) return;
        for (MacWindow w : windows) {
            GuestBackend g = guest(w);
            if (g != null) {
                syncGuest(w, g);
                continue;
            }
            VideoPlayer p = players.get(w);
            if (p == null) continue;

            if (p.width > 0 && p.height > 0) w.videoAspect = (float) p.width / p.height;
            w.computeSlot(ui);
            w.badge = p.describe();

            boolean occluded = false;
            int idx = windows.indexOf(w);
            for (int i = idx + 1; i < windows.size(); i++) {
                MacWindow above = windows.get(i);
                if (above.closing || above.open < 0.5f) continue;
                RectF ab = above.anim;
                if (RectF.intersects(ab, w.slot)) {
                    occluded = true;
                    break;
                }
            }
            boolean visible = !w.closing && !w.minimized
                    && w.open > 0.985f && !occluded;
            w.pausedReason = visible ? null : reasonOf(w, occluded);
            boolean keepPlaying = !w.minimized && !w.closing && w.open > 0.985f;
            p.setBounds(w.slot.left, w.slot.top, w.slot.right, w.slot.bottom, visible, keepPlaying);
            w.live = visible;
        }
    }

    /**
     * 跟随 guest 的屏方向：
     * <ul>
     *   <li>转成横屏 → 记住当前竖窗几何，然后在可用区内摆一块尽量大的横窗（就是用户说的
     *       “全屏自动横屏”）；</li>
     *   <li>转回竖屏 → 把当初的竖窗几何原样还回去。</li>
     * </ul>
     * 全屏（maximized）时不改几何：窗口本来就占满，槽位自己 letterbox。
     */
    /**
     * 跟随 App 的方向请求（用户要求）：
     * <ul>
     *   <li>App 从竖屏请求横屏 → 窗口按**旋转后的比例**变成横屏（绘制 / 触摸共用同一份几何）；</li>
     *   <li>App 转回竖屏 → 窗口还原成原来的等比例竖屏（记着转之前的矩形）；</li>
     *   <li>一律夹在可用区里，不超出屏幕边界。</li>
     * </ul>
     *
     * <p>关键前提：虚拟屏带 {@code ROTATES_WITH_CONTENT}，平台"转 90°"的实质是把**逻辑宽高互换**。
     * 所以只有当这块屏现在是**竖的**（vdW < vdH）时，旋转才会给 App 一个横的逻辑空间 —— 这正是
     * 播放器/游戏请求横屏的场景。反过来，如果这块屏本来就已经是宽的（铺满模式的全屏窗口），
     * App 请求横屏**早就满足了**，再转一次只会把逻辑空间翻成竖的（实测抖音：转过去变竖屏、
     * 再被 bounds 变化打回来，1 秒抖一轮）。那种情况直接锁 rotation 0。
     */
    private void syncRotation(MacWindow w, VirtualAppDisplay g) {
        // ★ 以平台为唯一事实源：这里每次都现场读一次，绝不用上一帧缓存的值。
        //   旧实现只看 layout() 里顺带刷新的 rotation，而 layout() 只在"这一帧要画这个窗口"
        //   时才跑 —— 窗口静止/被遮挡/挂起时压根不跑，于是出现"App 已经转了、宿主还是 0"
        //   的长期错位（症状：画面被横向拉宽，因为竖着的 buffer 被塞进横窗口）。
        applyRotation(w, g, g.pollRotation());
    }

    /**
     * 方向变化的**几何/全屏**处理（本机/远端共用）。
     *
     * <p>拆出来是为了让远端也能走同一条链（spec §3-T02.4）：本机的方向事实源是平台
     * {@code Display.getRotation()}（{@link VirtualAppDisplay#pollRotation}），远端是对端 VD 的
     * {@link RemoteWindow#peerRot}（{@code dumpsys display} 轮询来的）。两边的"转横屏了怎么办"
     * 必须是同一套 —— 否则「横屏即全屏」这类开关对远端就不生效。
     */
    private void applyRotation(MacWindow w, GuestBackend g, int rot) {
        boolean land = (rot & 1) == 1;
        if (rot == w.rot && land == w.rotLand) return;

        // ---- 防抖闸门（兜底）：2 秒内翻转 ≥4 次就冻结 1.5 秒，只认第一次。
        // 真有问题时宁可停在一个确定的方向上，也不要把画面每秒撕一次。
        long nowMs = SystemClock.uptimeMillis();
        if (nowMs < w.rotGuardUntilMs) {
            android.util.Log.i("MacDesk", "旋转抖动期间忽略 win=" + w.title + " rot=" + rot
                    + "（冻结剩余 " + (w.rotGuardUntilMs - nowMs) + "ms）");
            w.rot = rot;                 // 渲染仍与平台一致，只是不改几何
            return;
        }
        if (nowMs - w.rotFirstFlipMs > 2000L) {
            w.rotFirstFlipMs = nowMs;
            w.rotFlips = 0;
        }
        if (++w.rotFlips >= 4) {
            w.rotGuardUntilMs = nowMs + 1500L;
            w.rotFlips = 0;
            android.util.Log.w("MacDesk", "旋转 2 秒内抖了 4 次 → 冻结 1.5s win=" + w.title);
        }

        // ★ 不再"铺满模式锁 rotation=0"。
        //   旧逻辑：铺满时虚拟屏是宽的 → App 请求横屏 → 平台转了 → 我们判定"它已经够宽了"，
        //   发 `cmd window user-rotation lock 0` 把平台扭回 0。问题是那条命令是**异步 shell**，
        //   失败/太慢就没有第二次机会，App 已按横屏排好版、平台却停在 0，
        //   合成出来是一张被压扁的图 → 用户看到"应用转了、屏幕没转、画面变很宽"。
        //   现在改成：平台怎么转我们就怎么画（WindowLayer 已按 w.rot 旋转纹理），
        //   几何冻结已经能防止"resize 把 rotation 打回 0"的震荡（见 VirtualAppDisplay.recomputeTarget
        //   的 `if (isLandscape()) return;`），所以不需要再去和平台抢方向。
        if (rotLockGuest == g) {
            rotLockGuest = null;         // 旧版本可能锁过，交还方向控制
        }

        w.rot = rot;
        // 横屏 ↔ 横屏（1 ↔ 3，只是翻 180°）：**窗口几何不动**。
        // 不动的原因：两个方向都是“竖屏 VD 转了 90°”，可见尺寸本来就是 vh×vw，
        // 再跑一次“长高互换”会把一块横窗换回竖窗（实测 3→1 时槽位变成 540×304 的一条横带，
        // 画面被 letterbox 成横条）。这里只更新 rot，让渲染/触摸几何换到新方向就行。
        boolean sameOrientation = (land == w.rotLand);
        w.rotLand = land;
        if (w.closing || w.suspended) return;
        // 先把槽位按新方向重算一遍，再改窗口几何：这样本帧内的命中/触摸就已经对齐
        w.guestAspect = (g.fitAspect() && !g.strictRes()) ? g.effAspect() : -1f;
        w.computeSlot(ui);
        if (sameOrientation) {
            android.util.Log.i("MacDesk", "横屏方向翻转（1↔3）不改窗口几何 win=" + w.title
                    + " rot=" + rot);
            invalidate();
            return;
        }

        if (!land) {
            // 转回竖屏
            boolean hadPre = w.hasPreRotFrame;
            w.hasPreRotFrame = false;
            if (w.maximized) {
                // ★ 2026-11-24 修（用户报"全屏后 App 回竖屏，画面变得非常大"）：
                //   旧代码只清"横屏自动最大化"，**用户手动开的全屏会被保留**，但几何照样被
                //   还原成旋转前的小矩形 → 状态说全屏、窗口已经缩小。于是
                //   `VirtualAppDisplay` 仍按"全屏强制 100%"算 VD = 槽位像素：
                //   实测 677×962 的小窗里塞进 677×962 的虚拟屏（effDp 540×960 → 339×481），
                //   App 按一半的逻辑空间重排 → 画面突然变得非常大。
                if (!w.autoMaximized) {
                    // 手动全屏：旋转不该把用户的全屏吃掉 → 保持全屏，丢掉待还原矩形
                    android.util.Log.i("MacDesk", "回竖屏但窗口是用户手动全屏 → 保持全屏 win="
                            + w.title + " target=" + rectStr(w.target));
                    invalidate();
                    return;
                }
                // 横屏自动全屏：回竖屏要还原成窗口化，并且**必须同时清掉全屏状态**（不变量）
                w.maximized = false;
                w.autoMaximized = false;
                RectF p = restoreFrameFor(w, hadPre ? new RectF(w.preRotFrame)
                        : new RectF(w.restore));
                w.setFrame(p.left, p.top, p.right, p.bottom);
                w.anim.set(w.target);
                android.util.Log.i("MacDesk", "窗口转回竖屏（退出横屏自动全屏）win=" + w.title
                        + " -> " + Math.round(p.width()) + "x" + Math.round(p.height())
                        + " max=0");
                invalidate();
                return;
            }
            if (!hadPre) return;
            w.autoMaximized = false;
            RectF p = clampFrameInto(new RectF(w.preRotFrame), windowArea);
            w.setFrame(p.left, p.top, p.right, p.bottom);
            w.anim.set(w.target);
            android.util.Log.i("MacDesk", "窗口转回竖屏 win=" + w.title + " "
                    + Math.round(p.width()) + "x" + Math.round(p.height()) + " max=0");
            invalidate();
            return;
        }
        // 已经全屏：几何不动（槽位自己按比例处理），否则用户手动点开的全屏会被清掉
        if (w.maximized) {
            // ★ 全屏期间**不留**"待还原矩形"：否则回竖屏时可能拿一个远古矩形把窗口缩小，
            //   造成"状态全屏 + 窗口很小"（见上面竖屏分支的注释）。全屏期间的旋转不参与
            //   "自动全屏还原"这套逻辑 —— 用户自己开的全屏就是长期状态。
            w.hasPreRotFrame = false;
            w.autoMaximized = false;
            android.util.Log.i("MacDesk", "方向变化但窗口已全屏，保持全屏 win=" + w.title
                    + " target=" + rectStr(w.target) + " max=1");
            invalidate();
            return;
        }
        w.preRotFrame.set(w.target);
        w.hasPreRotFrame = true;

        if (autoFullscreenOnLand) {
            w.maximized = true;
            w.autoMaximized = true;
            w.setFrame(windowArea.left, windowArea.top, windowArea.right, windowArea.bottom);
            w.anim.set(w.target);
            android.util.Log.i("MacDesk", "auto_fullscreen_land win=" + w.title
                    + " kind=" + g.kindName() + " maximized=1"
                    + " rot=" + rot + " target=" + rectStr(w.target));
            invalidate();
            return;
        }
        // ★ 转横屏 = **长高互换**，窗口面积不变（用户定稿："应该是一样的窗口大小，只是长和高
        //   换了而已"）。旧实现按"铺满可用区"重摆，542×962 会跳成 1740×979（面积 3.3 倍），
        //   而且看上去像是自己被最大化了 —— 那不是转屏，那是改窗口。
        //   互换后比例天然自洽：原窗口若贴合档案比例 a（9:16），互换后就是 1/a（16:9），
        //   正好等于旋转后内容的 effAspect()，所以槽位既不需要 letterbox 也不会溢出。
        w.maximized = false;
        RectF old = new RectF(w.preRotFrame);
        float cx = old.centerX(), cy = old.centerY();
        float nw = old.height(), nh = old.width();
        // 可用区放不下（比如原来是竖长条，互换后比屏幕还宽）：等比缩小，中心不变
        RectF area = new RectF(windowArea.left, windowArea.top,
                windowArea.right, windowArea.bottom - taskbar.height());
        float k = Math.min(1f, Math.min(area.width() / Math.max(1f, nw),
                area.height() / Math.max(1f, nh)));
        nw *= k;
        nh *= k;
        // 中心可能贴着边（原窗口在角落），整体推回可用区，尺寸不变
        float l = clamp(cx - nw / 2f, area.left, Math.max(area.left, area.right - nw));
        float t = clamp(cy - nh / 2f, area.top, Math.max(area.top, area.bottom - nh));
        w.setFrame(l, t, l + nw, t + nh);
        w.anim.set(w.target);
        android.util.Log.i("MacDesk", "窗口转横屏 win=" + w.title
                + " old=" + Math.round(old.width()) + "x" + Math.round(old.height())
                + " new=" + Math.round(nw) + "x" + Math.round(nh)
                + "（长高互换）");
        invalidate();
    }


    // ------------------------------------------------ 真鼠标(uhid) 档的指针状态
    // 宿主**不捕获指针**（不需要 Qt 那套 grabMouse/回中）：Android 的系统光标就是"宿主光标"，
    // mx/my 就是它的绝对位置，所以这里只把绝对位移换算成相对增量交给 HID 鼠标。
    private int uhidButtons;                    // 当前 HID 按钮位图（1/2/4/8/16，与 MotionEvent 常量同值）
    private float lastUhidX = Float.NaN, lastUhidY = Float.NaN;
    private MacWindow uhidWindow;               // 锚点属于哪个窗口（换窗口要重取，否则第一下会跳）
    private long lastUhidLogAt;

    /** 换窗口/换档后重新取相对位移的锚点（绝对位置就是光标位置）。 */
    private void uhidAnchor(MacWindow w, float vx, float vy) {
        uhidWindow = w;
        lastUhidX = vx;
        lastUhidY = vy;
        uhidButtons = 0;
    }

    /**
     * 真鼠标档的指针移动：把绝对位移差成相对增量发给 uhid。
     * 位移为 0 就不发（60Hz 的悬停会产生大量原地事件，不发省一半以上带宽）。
     */
    private void uhidMove(VirtualAppDisplay g, MacWindow w, float x, float y) {
        if (g == null || w == null || w.slot.isEmpty()) return;
        float[] p = slotToVd(w, x, y);
        if (w != uhidWindow || Float.isNaN(lastUhidX)) {
            uhidAnchor(w, p[0], p[1]);
            return;
        }
        float dx = p[0] - lastUhidX, dy = p[1] - lastUhidY;
        lastUhidX = p[0];
        lastUhidY = p[1];
        if (Math.abs(dx) < 0.5f && Math.abs(dy) < 0.5f) return;
        g.mouseUhid(uhidButtons, dx, dy, 0f, 0f);
        long now = SystemClock.uptimeMillis();
        // 位移是 60Hz 量级，逐条打会刷爆日志：200ms 一条（有按钮按下时立刻打）
        if (uhidButtons != 0 || now - lastUhidLogAt >= 200L) {
            lastUhidLogAt = now;
            android.util.Log.i("MacDesk", "guest uhid 相对 win=" + w.title
                    + " dx=" + Math.round(dx) + " dy=" + Math.round(dy)
                    + " btn=" + uhidButtons + " vd=" + g.vdW() + "x" + g.vdH());
        }
    }

    /** 真鼠标档的按钮：只发 HID 位图（dx=dy=0），按下/抬起都要发。 */
    private void uhidButton(VirtualAppDisplay g, MacWindow w, int bit, boolean press, String why) {
        if (g == null) return;
        uhidButtons = press ? (uhidButtons | bit) : (uhidButtons & ~bit);
        g.mouseUhid(uhidButtons, 0f, 0f, 0f, 0f);
        android.util.Log.i("MacDesk", "guest uhid 按键 win=" + (w == null ? "-" : w.title)
                + " btn=" + uhidButtons + " press=" + (press ? 1 : 0) + " why=" + why);
    }

    private long lastHoverSentAt;
    private float lastHoverX = -9999f, lastHoverY = -9999f;

    /** 悬停转发（仅鼠标档的窗口）：节流 16ms + 位移 ≥2px，避免把 guest 刷爆。 */
    private void forwardHoverIfMouseMode(MotionEvent e) {
        // ★ 按下期间绝不能转发 hover：部分真机 ROM 会在左键拖动时**同时**发
        //   ACTION_HOVER_MOVE(buttonState=0) 到 generic motion 通道。
        //   如果把它照常注入，App 刚收到"左键按下"就又收到一次"无按键移动"，
        //   等于被告知鼠标已经松开 → 拖动立刻失效（用户实测：注入模式拖不动，
        //   而日志里 DOWN/MOVE/UP 全部 ok=true）。
        if ((e.getButtonState() & MouseBind.BTN_PRIMARY) != 0) {
            // 真按下中：绝不转发 hover（否则 App 以为松开了，拖动立刻失效）
            return;
        }
        if (touchGuest != null) {
            // ★ 自愈：系统说"没有任何键按着"，而我们这里还留着一条 guest 触摸 →
            //   说明那次 UP 丢了（窗口失焦/系统抢手势/后台切走都可能）。
            //   以前这里直接 return，于是 touchGuest 永久残留 → 之后 hover 全被吞（"用一会儿鼠标就不动了"）。
            //   现在按权威事实收尾：补一条 UP，再继续转发 hover。
            android.util.Log.w("MacDesk", "hover：按钮状态=0 但残留 guest 触摸 → 自愈收尾");
            endGuestTouch();
        }
        float x = e.getX(), y = e.getY();
        MacWindow w = windowAtPoint(x, y);
        VirtualAppDisplay g = w == null ? null : guestOf(w);
        if (g == null || g.mouseMode() == 0 || !w.live || !pointInSlot(w, x, y)) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastHoverSentAt < 16L) return;
        if (Math.abs(x - lastHoverX) < 2f && Math.abs(y - lastHoverY) < 2f) return;
        lastHoverSentAt = now;
        lastHoverX = x;
        lastHoverY = y;
        if (g.mouseMode() == 2) {
            // 真鼠标档：悬停位移 → 相对增量（不画指针，也不做窗口内 hover 高亮）
            uhidMove(g, w, x, y);
            return;
        }
        float[] p = slotToVd(w, x, y);
        g.mouseMove(p[0], p[1], e.getMetaState());
    }

    private static String reasonOf(MacWindow w, boolean occluded) {
        if (w.closing) return "关闭中…";
        if (w.minimized) return "已最小化到任务栏";
        if (w.open < 0.985f) return "正在打开…";
        if (occluded) return "被上层窗口遮挡";
        return null;
    }

    /** 虚拟屏窗口：画面是 canvas 上的一块像素，遮挡/圆角/缩放天然正确。 */
    /**
     * **唯一的** guest 同步入口（本机窗口与远端窗口都从这里进）。
     *
     * <p>哪些东西搬到了这里（R15 之前是两份）：最小化/挂起态 → 后端降档、徽标（{@code describe()}）
     * 与输入就绪的取值。剩下真的不同的只有"像素怎么上车"：本机是 VirtualDisplay 直连
     * TextureView（{@link #syncLocalFrame}），远端是 H.264 解码流写进 TextureView（{@link #syncRemoteFrame}）。
     * 那一处分派不许再扩散 —— 几何一律 {@code MacWindow.texGeom} 单出口，基准几何一律 {@code w.anim/target}。
     */
    private void syncGuest(MacWindow w, GuestBackend g) {
        // 挂起：最小化/挂起态落到后端（远端真发 CLOSE 把编码器降到 5fps；本机 no-op，见 GuestBackend）
        boolean wantSuspend = w.minimized || w.suspended;
        if (g.suspendBackend(wantSuspend)) {
            android.util.Log.i("MacDesk", "guest 挂起 kind=" + g.kindName()
                    + " on=" + (wantSuspend ? 1 : 0) + " win=" + w.title
                    + " display=" + g.displayId());
        }
        RemoteWindow rw = remoteOf(g);
        if (rw != null) {
            syncRemoteFrame(w, rw);
        } else {
            syncLocalFrame(w, localOf(g));
        }
    }

    private void syncLocalFrame(MacWindow w, VirtualAppDisplay g) {
        // 挂起：不动几何/状态。layer 和 TextureView 都留着（拆了再装会黑窗），只是画不出来
        if (w.suspended) return;
        // ★ 会话恢复：这一行上次是"关着"的 → 等虚拟屏真的建好（有 displayId）再挂起它，
        //   桌面因此恢复成"窗口还在、只是收起来了"，点开始菜单立刻回来（不重建屏、不再次 am start）。
        if (w.restoreSuspended && g.displayId() >= 0) {
            w.restoreSuspended = false;
            final MacWindow rw = w;
            final int rd = g.displayId();
            // ★ 必须 post 出去再挂起：本方法是从 syncSurfaces 的 `for (MacWindow : windows)` 里
            //   调进来的，而 suspendWindow → raiseFocusable → focus() 会 remove+add windows，
            //   同步执行就是 ConcurrentModificationException（实测启动 3 秒后崩在 syncSurfaces）。
            post(new Runnable() {
                @Override
                public void run() {
                    if (suspendWindow(rw)) {
                        android.util.Log.i("MacDesk", "会话恢复：窗口按上次状态收起 " + rw.title
                                + " display=" + rd);
                    } else {
                        android.util.Log.w("MacDesk", "会话恢复：收起失败（退回显示状态）" + rw.title);
                    }
                }
            });
        }
        // 旋转：托管 App 请求横屏时平台真的转了这块屏（ROTATES_WITH_CONTENT），
        // 我们跟着把窗口也摆成横的（并记住竖着时的几何，退出全屏时还回去）。
        syncRotation(w, g);
        // 适配策略：全屏永远跟随窗口，否则看 per-app 的「保持比例」开关
        boolean follow = (!g.fitAspect() || w.maximized) && !g.strictRes();
        w.guestAspect = follow ? -1f : g.effAspect();
        w.computeSlot(ui);
        // 把"是否需要铺满"告诉虚拟屏（横屏时它据此决定是否冻结几何）
        g.setFillMode(follow);
        // 像素预算 = **当前主屏实际像素**（不写死分辨率）。虚拟屏超过这个像素数就封顶，
        // 超出的部分永远显示不出来，只是白烧合成与内存（用户 2026-11-22 定稿）。
        g.setPixelBudgetPx(budgetPx());
        // 槽位像素 + 档案 → 目标分辨率。
        // ★ 全屏/还原时几何按**最终**窗口矩形算，不跟着开合动画一帧一变；否则动画 300ms 里
        //   会连发好几次 resize，App 每次都重排，观感就是"先竖屏、再突然变成全屏"。
        // ★ 顺序很重要：**先**把 max 告诉虚拟屏再 layout()。因为 layout() 会把"实际缩放"
        //   回写给 zoomPct（缩放不脱钩），若全屏态晚一步，全屏首帧就会以窗口态的 zoom 去算、
        //   算出 s=1.0 并把用户的缩放永久改成 100%（实测：全屏后退出，缩放变 100%）。
        // ★ 不变量兜底（2026-11-24）：**maximized ⟺ 几何 == 可用区**。
        //   任何路径把它弄坏（旋转还原 / 拖动 / 其它分支），都会让虚拟屏按"全屏强制 100%"
        //   去算 VD = 槽位像素，而窗口其实很小 → 分辨率骤降、effDp 减半、画面突然巨大。
        //   这里以"状态"为准把几何摆回全屏，并打警告日志方便对账。
        if (w.maximized && !w.closing && !w.suspended
                && (Math.abs(w.target.width() - windowArea.width()) > 1f
                || Math.abs(w.target.height() - windowArea.height()) > 1f
                || Math.abs(w.target.left - windowArea.left) > 1f
                || Math.abs(w.target.top - windowArea.top) > 1f)) {
            android.util.Log.w("MacDesk", "状态不一致修正：max=1 但几何不是可用区 → 摆回全屏 win="
                    + w.title + " 原=" + rectStr(w.target) + " 可用区=" + rectStr(windowArea));
            w.setFrame(windowArea.left, windowArea.top, windowArea.right, windowArea.bottom);
            w.anim.set(w.target);
            w.computeSlot(ui);
        }
        g.setMaximized(w.maximized);
        boolean settled = w.anim.equals(w.target);
        if (w.maximized) {
            MacWindow.guestSlot(w.target, w.guestAspect, geoSlot);
            g.layout(geoSlot);
        } else {
            g.layout(w.slot);
        }
        // 画面几何还在追（拖动 / 开合动画 / resize 未完成）时用 cover：视口始终填满，
        // 不会出现"竖着的一条画面 + 两侧黑边"那种中间态；多出的像素由 drawChild 裁掉。
        // ★ 拖动中**绝对不用 cover**：用户要求"缩放比例固定时，改窗口大小改的是分辨率，
        //   而不是把画面整体缩放"。注意 `pendingGeometry()` 在拖动期间几乎一直是 true
        //   （目标一直在变、提交有 150ms 节流），所以光去掉 isDragging() 不够 ——
        //   cover 会把画面拉满窗口，看起来仍然像"在缩放"。这里直接把拖动排除掉，
        //   拖动期间画面按**真实几何**（VD 与槽位的实际比例）摆放，只是可能露出一点黑边，
        //   下一次提交（≤150ms）就补上。
        w.liveCover = follow && !g.isDragging() && (!settled || g.pendingGeometry());
        g.tick(SystemClock.elapsedRealtime());
        {
            // 用与本机绘制**同一条**几何出口（texGeom）算一遍，只为对账日志
            MacWindow.guestSlot(w.maximized ? w.target : w.anim, w.guestAspect, geoSlot2);
            float sw2 = Math.max(1f, geoSlot2.width()), sh2 = Math.max(1f, geoSlot2.height());
            slotAt0.set(0f, 0f, sw2, sh2);
            float[] gm2 = MacWindow.texGeom(slotAt0, w.rot, g.vdW(), g.vdH(), w.liveCover);
            logGeometryParity(w, g.vdW(), g.vdH(), w.guestAspect, w.liveCover,
                    gm2[0], gm2[1], gm2[2]);
        }
        boolean visible = !w.closing && !w.minimized && w.open > 0.985f;
        w.live = visible && g.hasFrame();
        w.badge = g.describe();
        String err = g.error();
        if (err == null || err.isEmpty()) err = g.lastError;
        w.guestError = (err == null || err.isEmpty()) ? null : err;
        // 会话恢复出来的旧窗口：VirtualDisplay 已不存在 → 永远没有新帧 → 不参与点击
        w.inputReady = g.inputReady();
        w.pausedReason = visible ? null : reasonOf(w, false);
    }

    // ------------------------------------------------------------------ 远端窗口（R6）

    /** 该窗口自己的 WindowLayer（还没建出来就返回 null：syncWindows 是 post 出去的，会晚一帧）。 */
    private WindowLayer layerOf(MacWindow w) {
        if (rootLayout == null) return null;
        for (WindowLayer l : rootLayout.layers()) {
            if (l.window() == w) return l;
        }
        return null;
    }

    /**
     * 把一个已经建好的远端 VD 开成本机窗口（必须已在 UI 线程）。
     *
     * <p>复用 {@code KIND_GUEST} 而不新造类型：它已经带着全套语义（顶部带拖拽/三颗键/
     * 红绿灯/圆角/遮挡/迁移到任务栏），新造一个 kind 会把这些分支逐条复制一份。
     * 与本地 guest 的唯一区别是“内容从哪来”（远端 H.264 解码流），那个区别由后端的
     * {@link GuestBackend} 实现表达 —— 窗口管理与面板读的是同一张 {@link #guests} 表。
     */
    private void spawnRemoteWindow(final RemoteWindow rw) {
        if (rw == null) return;
        String title = rw.label() + " · " + rw.device;
        MacWindow w = new MacWindow(title, "", MacWindow.KIND_GUEST, 0xFF2E9BF0);
        w.pkg = rw.app.pkg;
        w.activity = rw.app.activity;
        w.userId = 0;
        w.maximized = false;
        // 保持远端 VD 的比例（不铺满）：槽位比例 == VD 比例 → texGeom 两轴缩放相等，画面不拉伸
        float aspect = rw.vdW / (float) rw.vdH;
        w.guestAspect = aspect;
        RectF start = windowedFrame(w);
        // 只把高度调成远端 VD 的比例（宽度不变），再夹回可用区；其余窗口几何逻辑完全复用
        float ww = start.width();
        float hh = Math.min(ww / aspect, windowArea.height() * 0.86f);
        ww = hh * aspect;
        start.set(start.centerX() - ww / 2f, start.top, start.centerX() + ww / 2f, start.top + hh);
        start = clampFrameInto(start, windowArea);
        w.restore.set(start);
        w.setFrame(start.left, start.top, start.right, start.bottom);
        w.anim.set(start);
        w.open = 0f;
        guests.put(w, rw);
        applyRemoteCfg(w, rw);
        // USB 掉链 / 共享连接被关之后自动关窗：窗口已经不可能是活的了，留着只是定格画面
        // + 一个点不动的任务栏按钮。回调在 device-io 线程上，这里切主线程走正常的关窗路径。
        rw.setLinkLostCallback(new Runnable() {
            @Override
            public void run() {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (w.closing) return;
                        android.util.Log.w("MacDesk", "远端链路已断 → 关闭窗口 title=" + w.title
                                + " win=" + rw.winId);
                        showHint("链路已断，窗口已关闭");
                        closeWindow(w);
                    }
                });
            }
        });
        windows.add(w);
        focus(w);
        // 远端窗口没有“本机虚拟屏”那些回调来驱动重画，必须自己每 500ms 推一帧：
        // syncGuest → syncRemoteFrame（摆位/活跃态/帧率日志）就跑在 onDraw 里，不推就永远不跑
        // （R6 实测踩到：窗口开完只在首次 invalidate 同步过一次，之后 rgbfps 日志与纹理摆位全部停住）。
        removeCallbacks(hudTick);
        postDelayed(hudTick, 500L);
        layoutChrome();
        // 码率/缓冲是全局偏好：新窗口（以及重连后的窗口）必须重放，否则用户设置会静默丢失
        applyEncoderTuning(rw);
        invalidate();
        android.util.Log.i("MacDesk", "远端窗口已开 title=" + title + " winId=" + rw.winId
                + " vd=" + rw.vdW + "x" + rw.vdH + "@" + rw.dpi
                + " pkg=" + rw.app.pkg + " device=" + rw.device
                + " geom=" + rectStr(start) + " windows=" + windows.size());
    }

    /**
     * 远端窗口的配置键（设备维度）：与 {@link #cfgIdOf} 的远端分支同一拼法。
     *
     * <p>为什么要单独一个函数：开窗（{@link #onRemoteAppTap}）时窗口对象还没生成，
     * 但 zoom 必须从**同一行**配置里读出来 —— 两处各拼一次键迟早会一个带 userId 一个不带。
     */
    private static String remoteCfgId(String pkg, String activity, String device) {
        return appId(pkg, activity, 0) + "@#" + (device == null ? "" : device);
    }

    /** 这个远端窗口的渲染缩放（per-app 配置 → 开窗就用它算 VD，spec §8.1）。 */
    private int remoteCfgZoom(RemoteApp app, RemoteTarget t) {
        float[] v = appCfg.get(remoteCfgId(app.pkg, app.activity, t == null ? "" : t.label));
        int z = (v != null && v.length > 4 && v[4] >= GuestBackend.ZOOM_MIN)
                ? Math.round(v[4]) : GuestBackend.ZOOM_DEFAULT;
        return Math.max(GuestBackend.ZOOM_MIN, Math.min(GuestBackend.ZOOM_MAX, z));
    }

    /**
     * 远端窗口**出生槽位**的估算（spec §8.1）。
     *
     * <p>为什么不能直接拿窗口真尺寸：远端 VD 必须在 {@code OPEN} 那一次就定下像素
     * （{@code vd = 槽位 / zoom}），而 OPEN 是“点 App 行”发起的后台动作 —— 那时窗口对象还不存在。
     * 所以这里按 {@link #windowedFrame} 的出生几何 + {@link #spawnRemoteWindow} 的收比例步骤先算一份。
     *
     * <p>估偏了不会卡住：第一帧 {@code RemoteWindow.layout} 会拿真实槽位反算，锁定分辨率关闭时
     * 补一次 LIVE RESIZE（不重启对端 App，日志有 {@code remote: resize 开始/完成}）；
     * 而 50% 缩放 + 手机屏这一点上，VD 本来就会被 clamp 到编码预算（1600 边/2.2M 像素），
     * 所以估偏几 px 根本不会产生第二笔 RESIZE。
     *
     * @return {@code {w, h}}（像素）；{@code {0, 0}} = 量不到几何 → 由 {@code DeviceLink} 退回旧行为
     */
    private int[] remoteBirthSlot(RemoteApp app, RemoteTarget t) {
        int[] vd = devices.vdSpec(t);
        float aspect = (vd != null && vd[0] > 0 && vd[1] > 0) ? vd[0] / (float) vd[1] : 9f / 16f;
        float barH = taskbar.height() + ui.dp(6f);
        float availH = windowArea.height() - barH - ui.dp(12f);
        ScreenProfile prof = profileOf(appId(app.pkg, app.activity, 0));
        float hh = Math.min(availH, prof.displayH() + 2f);
        float ww = Math.min((hh - 2f) * aspect + 2f, windowArea.width() - ui.dp(16f));
        float h2 = Math.min(ww / aspect, windowArea.height() * 0.86f);
        if (h2 < 8f) return new int[]{0, 0};
        return new int[]{Math.max(2, Math.round(h2 * aspect)), Math.max(2, Math.round(h2))};
    }

    /**
     * 远端窗口恢复自己的配置行（设备维度键，见 {@link #cfgIdOf}）。
     *
     * <p>为什么远端也要落盘（而 session/app_geom 不落）：三颗状态键、视口填充、锁定分辨率、渲染缩放、
     * 输入方式、右键行为、方向都是**用户偏好**（不是"上次的窗口几何"），下次打开同一个设备上的同一个 App
     * 应当还是这套；而窗口矩形属于这台设备的屏幕布局，每台设备各算各的，写进本机会话只会污染。
     *
     * <p>没有历史行就保持 {@code RemoteWindow} 的默认值（不开窗即按默认 zoom=50 算 VD，见 spec §8.1）。
     */
    private void applyRemoteCfg(MacWindow w, RemoteWindow rw) {
        String id = cfgIdOf(w, rw);
        // 档案：与本机同一个来源（per-app ScreenProfile）。远端「锁定分辨率」= VD 回到这份档案，
        // 所以必须在这里注入 —— 否则远端 strict 只能“冻结当前尺寸”，与本机不一致。
        rw.setProfile(profileOf(appId(rw.app.pkg, rw.app.activity, 0)));
        float[] v = appCfg.get(id);
        if (v == null) {
            android.util.Log.i("MacDesk", "remote: cfg 无历史行 id=" + id
                    + "（用默认：fit/触摸/zoom=" + rw.zoomPct() + "%）");
            return;
        }
        rw.setFitAspect(v.length > 1 ? v[1] > 0.5f : true);
        rw.setStrictRes(v.length > 3 && v[3] > 0.5f);
        if (v.length > 4 && v[4] >= GuestBackend.ZOOM_MIN) rw.setZoomPct(Math.round(v[4]));
        if (v.length > 5) rw.setMouseMode((int) v[5]);
        if (v.length > 6) rw.setRightClick((int) v[6]);
        // 方向：只恢复用户**明确选过**的档（0/1）。-1（自动）不发命令 —— 那是默认值，
        // 每开一个窗都对对端跑两条 shell（fixed-to-user-rotation + user-rotation）纯属白花 100~300ms。
        if (v.length > 2 && (v[2] == 0f || v[2] == 1f) && rw.caps().forcedRotation) {
            w.forcedRotation = (int) v[2];
            setGuestRotation(rw, w.forcedRotation);
        }
        w.chromeMask = (v.length > 8 ? (int) v[8] : MacWindow.CHROME_ALL) & MacWindow.CHROME_ALL;
        android.util.Log.i("MacDesk", "remote: cfg 已恢复 id=" + id
                + " fit=" + rw.fitAspect() + " strict=" + rw.strictRes()
                + " zoom=" + rw.zoomPct() + "% mouse=" + rw.mouseMode()
                + " right=" + rw.rightClick() + " chrome=" + w.chromeMask);
    }

    /**
     * 远端窗口的帧率对账（每 2s 一条）：{@code rgbfps} = 解码帧增量/时间。
     *
     * <p>为什么要单独打：{@code decoded} 是累计值，累计值大于 0 也可能是一秒钟前的旧帧；
     * 只有"每秒还在增"才能证明画面在动（验收第 6/8 条要的就是它）。
     */
    private void logRemoteStats() {
        long now = SystemClock.elapsedRealtime();
        if (remoteStatsAt == 0L) {
            remoteStatsAt = now;
            return;
        }
        long dt = now - remoteStatsAt;
        if (dt < 2000L) return;
        remoteStatsAt = now;
        for (Map.Entry<MacWindow, GuestBackend> en : guests.entrySet()) {
            MacWindow w = en.getKey();
            RemoteWindow rw = remoteOf(en.getValue());
            if (rw == null) continue;                 // 本机窗口的帧率另有 guest 自己那条链
            long dec = rw.decodedFrames();
            Long base = remoteStatsBase.put(w, dec);
            long delta = base == null ? 0L : dec - base;
            float fps = delta * 1000f / Math.max(1L, dt);
            android.util.Log.i("MacDesk", "remote win=" + w.title + " winId=" + rw.winId
                    + " rgbfps=" + String.format(Locale.US, "%.1f", fps)
                    + " decoded=" + dec + " dt_ms=" + dt
                    + " device=" + rw.device + " live=" + (w.live ? 1 : 0)
                    + " fill=" + RemoteWindow.fillName(rw.fillMode)
                    + " rot=" + w.rot
                    + " vd=" + rw.vdW + "x" + rw.vdH
                    + " slot=" + Math.round(w.slot.width()) + "x" + Math.round(w.slot.height())
                    + " " + rw.stats());
        }
    }

    private void releasePlayer(MacWindow w) {
        final VideoPlayer p = players.remove(w);
        final GuestBackend g = guests.remove(w);
        final RemoteWindow rn = remoteOf(g);
        remoteStatsBase.remove(w);
        if (geomLogOnFrame == w) geomLogOnFrame = null;   // 窗口没了就别再等那一帧的几何日志
        // TextureView 不用手动 removeView：它随窗口层的移除一起离开 View 树，
        // 那时会回调 onSurfaceTextureDestroyed（已在上面挂了 detachSurface）。这里只摘引用。
        remoteTextures.remove(w);
        if (rn != null) {
            // 先解绑解码器出口（Surface 由 RemoteWindow 自己 release），再让服务端 STOP：
            // 顺序反过来的话 STOP 会先把屏释放掉，解码器还在往一块已经不存在的 BufferQueue 里写。
            rn.release();
            devices.closeWindow(rn);
        }
        if (p == null && g == null) return;
        if (players.isEmpty() && guests.isEmpty()) removeCallbacks(hudTick);
        final VirtualAppDisplay lg = localOf(g);
        post(new Runnable() {
            @Override
            public void run() {
                if (p != null) p.release();
                // 本机虚拟屏的 release 必须延后（先在窗口层里摘引用再销毁 VD，否则会黑一帧）；
                // 远端在上面已经 release 过了（顺序与 STOP 强相关）。
                if (lg != null) lg.release();
            }
        });
    }

    /**
     * 控制面（shell 的 GuestUserService）被杀：它持有的 VirtualDisplay 一起消失，
     * 挂起的 App 的 task 会被系统**迁到主屏**（实测）。所以这里体面回收：
     * 从挂起表摘掉 + force-stop（不让它占着手机屏幕），下次打开就是一次干净的新建。
     */
    private void reclaimSuspendedWindows(String reason) {
        if (suspendedWindows.isEmpty()) return;
        for (java.util.Iterator<Map.Entry<String, MacWindow>> it =
             suspendedWindows.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, MacWindow> e = it.next();
            it.remove();
            MacWindow w = e.getValue();
            android.util.Log.w("MacDesk", "挂起窗口 " + e.getKey() + " 失效（" + reason
                    + "，虚拟屏已随之销毁）→ 回收：force-stop，避免 task 跑到主屏");
            VirtualAppDisplay g = guestOf(w);
            if (g != null) g.stopApp();
            destroySuspended(w, "控制面断开回收");
        }
    }

    /**
     * 随机输入突发：**按真实设备的完整序列**往同一条处理链里喂事件，用来复现"偶尔点不动"。
     *
     * <p>为什么不能只用 {@code adb shell input tap}：它只发 DOWN/UP，不发真鼠标独有的
     * {@code ACTION_BUTTON_PRESS/RELEASE}，而我们的 {@code dispatchGenericMotionEvent} 里有一条
     * "只收到 BUTTON_PRESS 时补一次 DOWN" 的兜底 —— 真鼠标走双通道，问题往往藏在那里。
     *
     * @param n     次数
     * @param mouse true = 鼠标序列（DOWN + BUTTON_PRESS + MOVE + UP + BUTTON_RELEASE），
     *              false = 手指序列（DOWN + MOVE + UP）
     */
    void runInputBurst(final int n, final boolean mouse) {
        runInputBurst(n, mouse, false);
    }

    /**
     * @param edge true = 随机点覆盖**整个窗口**（含顶部 16dp 拖动带、四角 10dp 缩放热区），
     *             这样才能复现"点在边缘附近偶尔无效"。
     */
    void runInputBurst(final int n, final boolean mouse, final boolean edge) {
        post(new Runnable() {
            @Override
            public void run() {
                MacWindow w0 = focusedWindow();
                VirtualAppDisplay g0 = (w0 == null) ? null : guestOf(w0);
                if (w0 == null || g0 == null || w0.slot.isEmpty()) {
                    android.util.Log.w("MacDesk", "burst: 没有可点的 guest 窗口");
                    return;
                }
                android.util.Log.i("MacDesk", "burst 开始 n=" + n + " mouse=" + mouse
                        + " slot=" + rect(w0.slot));
                final int src = mouse ? android.view.InputDevice.SOURCE_MOUSE
                        : android.view.InputDevice.SOURCE_TOUCHSCREEN;
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            MacWindow win = focusedWindow();
                            if (win == null || win.slot.isEmpty()) {
                                android.util.Log.w("MacDesk", "burst #" + (idx + 1)
                                        + " 跳过 win=" + (win == null ? "null" : win.title)
                                        + " slot=" + (win == null ? "-" : rect(win.slot)));
                                return;
                            }
                            float x = win.anim.left + win.anim.width()
                                    * (edge ? (0.02f + 0.96f * (float) Math.random())
                                            : (0.15f + 0.7f * (float) Math.random()));
                            float y = win.anim.top + win.anim.height()
                                    * (edge ? (0.02f + 0.96f * (float) Math.random())
                                            : (0.15f + 0.7f * (float) Math.random()));
                            long t = SystemClock.uptimeMillis();
                            int bs = mouse ? MotionEvent.BUTTON_PRIMARY : 0;
                            feedEvent(t, t, MotionEvent.ACTION_DOWN, x, y, src, bs);
                            if (mouse) {
                                feedEvent(t, t + 1, MotionEvent.ACTION_BUTTON_PRESS, x, y, src, bs);
                            }
                            feedEvent(t, t + 30, MotionEvent.ACTION_MOVE, x + 1.5f, y + 1f, src, bs);
                            feedEvent(t, t + 90, MotionEvent.ACTION_UP, x + 1.5f, y + 1f, src, 0);
                            if (mouse) {
                                feedEvent(t, t + 91, MotionEvent.ACTION_BUTTON_RELEASE,
                                        x + 1.5f, y + 1f, src, 0);
                            }
                            android.util.Log.i("MacDesk", "burst #" + (idx + 1) + " at="
                                    + (int) x + "," + (int) y + " mouse=" + mouse);
                        }
                    }, 260L * i);
                }
            }
        });
    }

    /**
     * 自测：造一次**双指捏合**手势喂进宿主触摸链，验证"宿主多指 → guest 多指"整条链路。
     * 用 adb 驱动：{@code am broadcast -a com.macwin.app.DEBUG --ez pinch true}。
     *
     * <p>步骤（每步 40ms）：DOWN(id0) → POINTER_DOWN(id1) → 两指反向张开 ×7 → POINTER_UP(id1) → UP(id0)。
     */
    void runPinchTest() {
        post(new Runnable() {
            @Override
            public void run() {
                final MacWindow w0 = focusedWindow();
                if (w0 == null || guestOf(w0) == null || w0.slot.isEmpty()) {
                    android.util.Log.w("MacDesk", "pinch: 没有可测的 guest 窗口");
                    return;
                }
                final float cx = w0.slot.centerX(), cy = w0.slot.centerY();
                final long t0 = SystemClock.uptimeMillis();
                android.util.Log.i("MacDesk", "pinch 开始 slot=" + rect(w0.slot));
                for (int step = 0; step < 11; step++) {
                    final int st = step;
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            long t = SystemClock.uptimeMillis();
                            float spread = Math.min(8, Math.max(0, st - 1)) * 22f;   // 张开位移
                            switch (st) {
                                case 0:
                                    feedMultiEvent(t0, t, MotionEvent.ACTION_DOWN, 0,
                                            new int[]{0}, new float[]{cx}, new float[]{cy});
                                    break;
                                case 1:
                                    feedMultiEvent(t0, t, MotionEvent.ACTION_POINTER_DOWN, 1,
                                            new int[]{0, 1},
                                            new float[]{cx, cx + 40f},
                                            new float[]{cy, cy});
                                    break;
                                case 9:
                                    feedMultiEvent(t0, t, MotionEvent.ACTION_POINTER_UP, 1,
                                            new int[]{0, 1},
                                            new float[]{cx, cx + 40f + 7 * 22f},
                                            new float[]{cy, cy});
                                    break;
                                case 10:
                                    feedMultiEvent(t0, t, MotionEvent.ACTION_UP, 0,
                                            new int[]{0}, new float[]{cx}, new float[]{cy});
                                    android.util.Log.i("MacDesk", "pinch 结束");
                                    break;
                                default:
                                    feedMultiEvent(t0, t, MotionEvent.ACTION_MOVE, 0,
                                            new int[]{0, 1},
                                            new float[]{cx - spread, cx + 40f + spread},
                                            new float[]{cy, cy});
                                    break;
                            }
                        }
                    }, 40L * step);
                }
            }
        });
    }

    /**
     * 自测：合成一段**真实的多指针序列**喂给 {@link #onTouchEvent}，验证
     * 「两根手指分别落在两个窗口 → 两个 guest 各收一条完整手势，互不 CANCEL」。
     *
     * <p>为什么必须走 onTouchEvent：要验证的就是 DOWN/POINTER_DOWN/MOVE/POINTER_UP/UP 那条
     * 状态机与按落点分流；绕到 hitTest/旁路就测不到了。
     *
     * <p>用 adb 驱动：{@code am broadcast -a com.macwin.app.DEBUG --ez multitouch_selftest true}。
     * 序列：DOWN(p0@A) → POINTER_DOWN(p0@A,p1@B) → 12×MOVE(50ms) → POINTER_UP(p1) → 200ms → UP(p0)。
     */
    // ============================================================ 捏合（双指缩放）
    // 从 androdesk（Qt 版）移植过来，三套手势共用一个**系统级开关**（settings/pinch_enabled）：
    //   ① Ctrl + 滚轮：以**指针所在位置**为中心做"步进捏合"，间距单调变化、每帧 ≤6%，
    //      起手间距 = VD 短边/4（放大）或 /3（捏合），固定倾角（每轮随机 ±15°，全程不变）。
    //   ② Ctrl 点第一处 = 设第一根手指；再 Ctrl 在第二处按住拖动 = 第二根跟指针（两点锚定）。
    //   ③ 没有锚点时 Ctrl+拖动 = 一指跟指针、另一指关于中心镜像。
    // 关键约束（都是 androdesk 那边实测踩出来的）：
    //   · ACTION_DOWN/UP 只能带**一个**指针（带两个时平台会压成单指，App 永远捏不动）；
    //   · 一次手势内 downTime 必须一致（这里统一用一个 downMs）；
    //   · 两指连线不旋转、间距不回退（否则 App 判成快速抖动/旋转手势）。
    private boolean ctrlDown;
    private boolean pinchActive;
    private int pinchMode;                 // 1=滚轮 2=两点 3=镜像
    private float pinchCx, pinchCy;        // 中心（guest 像素）
    private float pinchSpan, pinchTarget;
    private float pinchMaxR = 4096f;
    private float pinchBaseAngle = -1.5707963f;
    private float pinchTiltDeg;
    private long pinchDownMs;
    private GuestBackend pinchGuest;
    private MacWindow pinchWin;
    private boolean pinchPending;          // Ctrl+按下但还没拖动：抬手=设锚点，拖够=镜像捏合
    private float pinchPendingX, pinchPendingY;
    private boolean pinchAnchored;         // 已设第一指（方案②）
    private float pinchAnchorX, pinchAnchorY;
    private final android.os.Handler pinchHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable pinchTickR = new Runnable() {
        @Override public void run() { pinchTick(); }
    };
    private final Runnable pinchIdleR = new Runnable() {
        @Override public void run() { pinchEnd("idle"); }
    };

    /** 系统级开关：设置面板/广播里改，所有窗口即时生效。 */
    boolean pinchEnabled() { return cfg().getBoolean("pinch_enabled", true); }

    /**
     * 调试：鼠标 hover（不按键移动）自检 —— 走和真实悬停同一条注入链
     * （VirtualAppDisplay.mouseMove → InputInjector.mouse action=0）。
     * adb: --ez hover_test true
     */
    void runHoverTest() {
        MacWindow w = focusedWindow();
        if (w == null) {
            android.util.Log.w("MacDesk", "hover 自检：没有 guest 窗口");
            return;
        }
        VirtualAppDisplay g = localOf(guest(w));
        if (g == null) {
            android.util.Log.w("MacDesk", "hover 自检：焦点窗口不是本机虚拟屏");
            return;
        }
        if (g.mouseMode() == 0) {
            android.util.Log.w("MacDesk", "hover 自检：窗口是触摸档（mode=0），hover 本来就不转发");
            return;
        }
        float cx = (w.slot.left + w.slot.right) / 2f;
        float cy = (w.slot.top + w.slot.bottom) / 2f;
        android.util.Log.i("MacDesk", "hover 自检 开始 win=" + w.title
                + " mode=" + g.mouseMode() + " scheme=" + g.mouseScheme());
        for (int i = 0; i < 6; i++) {
            float x = cx + i * 12f;
            float y = cy + i * 8f;
            float[] p = slotToVd(w, x, y);
            g.mouseMove(p[0], p[1], 0);
        }
        android.util.Log.i("MacDesk", "hover 自检 完成 6 帧");
    }

    /**
     * 调试：模拟"按下后 UP 丢失"（窗口失焦/系统抢手势的真实后果），验证自愈能否救回来。
     * 入口 --ez mouse_lostup_test true
     *
     * 期望日志：先 "mouse hover：按键状态卡了 …ms → 自愈清零"，随后 hover 正常注入。
     */
    void runLostUpTest() {
        MacWindow w = focusedWindow();
        VirtualAppDisplay g = w == null ? null : localOf(guest(w));
        if (g == null || g.mouseMode() == 0) {
            android.util.Log.w("MacDesk", "lostup 自检：需要焦点窗口在「注入鼠标」档");
            return;
        }
        final VirtualAppDisplay gg = g;
        final float cx = (w.slot.left + w.slot.right) / 2f;
        final float cy = (w.slot.top + w.slot.bottom) / 2f;
        final float[] p = slotToVd(w, cx, cy);
        android.util.Log.i("MacDesk", "lostup 自检 开始 win=" + w.title + " mode=" + g.mouseMode());
        gg.touchDown(p[0], p[1]);          // 按下，**故意不发 UP**
        gg.mouseMove(p[0] + 3, p[1] + 3, 0);   // 立刻 hover：应被守卫拦掉（按下期间）
        postDelayed(new Runnable() {
            @Override
            public void run() {
                // 1.6s 后再 hover：超过 BUTTON_STALE_MS(1.5s) → 应触发自愈
                gg.mouseMove(p[0] + 40, p[1] + 30, 0);
                android.util.Log.i("MacDesk", "lostup 自检 完成（看上面有没有『自愈清零』）");
            }
        }, 1600L);
    }

    void setMouseScheme(String scheme) {
        if (scheme == null || scheme.isEmpty()) return;
        MacWindow w = focusedWindow();
        GuestBackend g = w == null ? null : guest(w);
        if (g == null) {
            android.util.Log.w("MacDesk", "鼠标语义：没有焦点窗口");
            return;
        }
        g.setMouseScheme(scheme);
        saveGuestCfg(w, g, "mousescheme");
        android.util.Log.i("MacDesk", "鼠标语义 -> " + scheme + " win=" + w.title);
        invalidate();
    }

    void setPinchEnabled(boolean on) {
        cfg().edit().putBoolean("pinch_enabled", on).apply();
        if (!on) { pinchEnd("disabled"); pinchAnchored = false; }
        android.util.Log.i("MacDesk", "捏合手势 pinch_enabled=" + (on ? 1 : 0));
    }

    private float pinchShortSide(GuestBackend g) {
        int vw = g != null ? g.vdW() : VirtualAppDisplay.DEFAULT_VD_W;
        int vh = g != null ? g.vdH() : VirtualAppDisplay.DEFAULT_VD_H;
        return Math.max(24f, Math.min(vw, vh));
    }

    private float pinchInitialSpan(GuestBackend g, boolean zoomIn) {
        return Math.max(24f, pinchShortSide(g) / (zoomIn ? 4f : 3f));
    }

    /** 发一次多指事件。single=true 只带 p0（DOWN/UP 必须如此）。 */
    private void pinchSend(int action, int actionIndex, float ax, float ay,
                           float bx, float by, boolean single) {
        if (pinchGuest == null) return;
        if (single) {
            pinchGuest.touchMulti(action, actionIndex, new int[]{0},
                    new float[]{ax}, new float[]{ay}, pinchDownMs);
        } else {
            pinchGuest.touchMulti(action, actionIndex, new int[]{0, 1},
                    new float[]{ax, bx}, new float[]{ay, by}, pinchDownMs);
        }
    }

    /** 角度：本手势固定的倾角（±15°），两指沿它对称摆开。 */
    private float[] pinchPoints(float span) {
        float r = Math.min(span / 2f, pinchMaxR);
        float dx = (float) Math.cos(pinchBaseAngle) * r;
        float dy = (float) Math.sin(pinchBaseAngle) * r;
        return new float[]{pinchCx + dx, pinchCy + dy, pinchCx - dx, pinchCy - dy};
    }

    /** 半径夹进 VD 屏幕内（中心贴边时自动收敛，两指绝不出屏）。 */
    private void pinchClampMaxR() {
        float cos = Math.abs((float) Math.cos(pinchBaseAngle));
        float sin = Math.abs((float) Math.sin(pinchBaseAngle));
        int vw = pinchGuest != null ? pinchGuest.vdW() : 1080;
        int vh = pinchGuest != null ? pinchGuest.vdH() : 1920;
        float rMax = 4096f;
        if (cos > 1e-4f) rMax = Math.min(rMax, Math.min(pinchCx, vw - pinchCx) / cos);
        if (sin > 1e-4f) rMax = Math.min(rMax, Math.min(pinchCy, vh - pinchCy) / sin);
        pinchMaxR = Math.max(24f, rMax);
    }

    /** ① Ctrl+滚轮：以指针位置为中心的步进捏合。 */
    void pinchWheel(int notches, MacWindow w, float x, float y) {
        // 双保险：输入路径已判过，这里再判一次 —— 调试入口/将来的调用点都不能绕过总开关
        if (!pinchEnabled()) { android.util.Log.i("MacDesk", "捏合手势已关闭，忽略滚轮捏合"); return; }
        if (notches == 0 || w == null) return;
        GuestBackend g = guest(w);
        if (g == null) return;
        float[] p = slotToVd(w, x, y);
        if (!pinchActive || pinchMode != 1) {
            pinchEnd("mode");
            pinchActive = true;
            pinchMode = 1;
            pinchGuest = g;
            pinchWin = w;
            pinchCx = p[0];
            pinchCy = p[1];
            pinchSpan = pinchInitialSpan(g, notches > 0);
            pinchTarget = pinchSpan;
            pinchTiltDeg = (float) ((Math.random() - 0.5) * 2 * 15.0);
            pinchBaseAngle = (float) (-Math.PI / 2 + Math.toRadians(pinchTiltDeg));
            pinchClampMaxR();
            pinchDownMs = SystemClock.uptimeMillis();
            float[] q = pinchPoints(pinchSpan);
            pinchSend(0, 0, q[0], q[1], q[2], q[3], true);    // ACTION_DOWN（单指）
            pinchSend(3, 1, q[0], q[1], q[2], q[3], false);   // POINTER_DOWN（两指）
            android.util.Log.i("MacDesk", "捏合(滚轮) 开始 win=" + w.title
                    + " 中心=" + (int) pinchCx + "," + (int) pinchCy
                    + " 间距=" + (int) pinchSpan + " 倾角=" + (int) pinchTiltDeg + "°");
        }
        float ratio = notches > 0 ? (float) Math.pow(1.10, notches) : (float) Math.pow(0.93, -notches);
        float burstStart = pinchSpan;          // 目标按"当前间距 × 倍率"算，不叠加
        float target = pinchTarget > 0 ? pinchTarget : pinchSpan;
        target = target * ratio;
        float minDelta = 0.05f * pinchShortSide(g);        // 越过 ScaleGestureDetector 的 spanSlop
        if (Math.abs(target - burstStart) < minDelta) {
            target = burstStart + (notches > 0 ? minDelta : -minDelta);
        }
        pinchTarget = Math.max(48f, Math.min(target, pinchMaxR * 2f));
        pinchHandler.removeCallbacks(pinchTickR);
        pinchHandler.post(pinchTickR);
        pinchHandler.removeCallbacks(pinchIdleR);
        pinchHandler.postDelayed(pinchIdleR, 700L);
        android.util.Log.i("MacDesk", "捏合(滚轮) 目标=" + (int) pinchTarget
                + " 当前=" + (int) pinchSpan + " notches=" + notches);
    }

    /** 16ms 补间：单调逼近目标，每帧最多 6%。 */
    private void pinchTick() {
        if (!pinchActive) return;
        float diff = pinchTarget - pinchSpan;
        float frac = 0.25f;
        float step = diff * frac;
        float maxStep = Math.max(1f, pinchSpan * 0.06f);
        if (Math.abs(step) > maxStep) step = step > 0 ? maxStep : -maxStep;
        pinchSpan += step;
        float[] q = pinchPoints(pinchSpan);
        pinchSend(1, 0, q[0], q[1], q[2], q[3], false);
        android.util.Log.i("MacDesk", "捏合(滚轮) 间距=" + (int) pinchSpan
                + " 角度=" + String.format(java.util.Locale.US, "%.3f", pinchBaseAngle)
                + " 倾角=" + (int) pinchTiltDeg + "°");
        if (Math.abs(pinchTarget - pinchSpan) > Math.max(0.8f, pinchTarget * 0.002f)) {
            pinchHandler.postDelayed(pinchTickR, 16L);
        }
    }

    /** 收尾：先把补间补完，再 POINTER_UP + UP。 */
    void pinchEnd(String why) {
        pinchHandler.removeCallbacks(pinchTickR);
        pinchHandler.removeCallbacks(pinchIdleR);
        if (!pinchActive) return;
        if (Math.abs(pinchTarget - pinchSpan) > 0.5f) {
            pinchSpan = pinchTarget;
            float[] q0 = pinchPoints(pinchSpan);
            pinchSend(1, 0, q0[0], q0[1], q0[2], q0[3], false);
        }
        float[] q = pinchPoints(pinchSpan);
        pinchSend(4, 1, q[0], q[1], q[2], q[3], false);     // POINTER_UP
        pinchSend(2, 0, q[0], q[1], q[2], q[3], true);      // UP（单指）
        android.util.Log.i("MacDesk", "捏合(" + (pinchMode == 1 ? "滚轮" : pinchMode == 2 ? "两点" : "镜像")
                + ") 结束 win=" + (pinchWin == null ? "-" : pinchWin.title)
                + " 最终间距=" + (int) pinchSpan + " why=" + why);
        if (pinchMode == 2) pinchAnchored = false;   // 两点方案一次用完就清锚点
        pinchActive = false;
        pinchMode = 0;
        pinchPending = false;
        pinchGuest = null;
        pinchWin = null;
    }

    /** ② 两点锚定：第二指跟指针、第一指固定在锚点。 */
    void anchorPinchBegin(MacWindow w, float x, float y) {
        if (!pinchEnabled()) return;
        GuestBackend g = guest(w);
        if (g == null) return;
        float[] p = slotToVd(w, x, y);
        pinchActive = true;
        pinchMode = 2;
        pinchGuest = g;
        pinchWin = w;
        pinchDownMs = SystemClock.uptimeMillis();
        pinchSpan = (float) Math.hypot(p[0] - pinchAnchorX, p[1] - pinchAnchorY);
        pinchTarget = pinchSpan;
        pinchSend(0, 0, p[0], p[1], pinchAnchorX, pinchAnchorY, true);
        pinchSend(3, 1, p[0], p[1], pinchAnchorX, pinchAnchorY, false);
        android.util.Log.i("MacDesk", "捏合(两点) 开始 win=" + w.title
                + " p0=" + (int) p[0] + "," + (int) p[1]
                + " 锚点=" + (int) pinchAnchorX + "," + (int) pinchAnchorY
                + " 间距=" + (int) pinchSpan);
    }

    void anchorPinchUpdate(MacWindow w, float x, float y) {
        if (!pinchActive || pinchMode != 2) return;
        float[] p = slotToVd(w, x, y);
        float span = (float) Math.hypot(p[0] - pinchAnchorX, p[1] - pinchAnchorY);
        if (span < 2f || Math.abs(span - pinchSpan) < 0.5f) return;
        pinchSpan = span;
        pinchSend(1, 0, p[0], p[1], pinchAnchorX, pinchAnchorY, false);
    }

    /** ③ 镜像：一指跟指针，另一指关于中心对称。 */
    void mirrorPinchBegin(MacWindow w, float x, float y) {
        if (!pinchEnabled()) return;
        GuestBackend g = guest(w);
        if (g == null) return;
        float[] p = slotToVd(w, x, y);
        pinchActive = true;
        pinchMode = 3;
        pinchGuest = g;
        pinchWin = w;
        pinchDownMs = SystemClock.uptimeMillis();
        // 中心从指针位置反推 half：保证起手时"手指就在指针上"且间距 = 短边/4
        float half = pinchInitialSpan(g, true) / 2f;
        double dx = p[0] - pinchPendingX, dy = p[1] - pinchPendingY;
        double len = Math.hypot(dx, dy);
        if (len < 1e-3) { dx = 0; dy = -1; len = 1; }
        pinchCx = (float) (p[0] - dx / len * half);
        pinchCy = (float) (p[1] - dy / len * half);
        pinchSpan = (float) Math.hypot(p[0] - pinchCx, p[1] - pinchCy) * 2f;
        pinchTarget = pinchSpan;
        pinchSend(0, 0, p[0], p[1], 2 * pinchCx - p[0], 2 * pinchCy - p[1], true);
        pinchSend(3, 1, p[0], p[1], 2 * pinchCx - p[0], 2 * pinchCy - p[1], false);
        android.util.Log.i("MacDesk", "捏合(镜像) 开始 win=" + w.title
                + " p0=" + (int) p[0] + "," + (int) p[1] + " 间距=" + (int) pinchSpan);
    }

    void mirrorPinchUpdate(MacWindow w, float x, float y) {
        if (!pinchActive || pinchMode != 3) return;
        float[] p = slotToVd(w, x, y);
        float bx = 2 * pinchCx - p[0], by = 2 * pinchCy - p[1];
        float span = (float) Math.hypot(p[0] - bx, p[1] - by);
        if (span < 4f || Math.abs(span - pinchSpan) < 0.5f) return;
        pinchSpan = span;
        pinchSend(1, 0, p[0], p[1], bx, by, false);
    }

    /** 调试：把托盘（系统设置）面板的行标题打出来 —— 用日志确认"开关有没有加上"。 */
    void dumpTrayRows() {
        java.util.List<SettingsPanel.Row> rows = trayRows();
        android.util.Log.i("MacDesk", "托盘面板行数=" + rows.size());
        for (int i = 0; i < rows.size(); i++) {
            SettingsPanel.Row r = rows.get(i);
            android.util.Log.i("MacDesk", "托盘行#" + i + " key=" + r.key
                    + " val=" + r.val + " on=" + r.on
                    + " kind=" + r.kind + (r.disabled ? " (置灰)" : ""));
        }
    }

    /** 注入鼠标档拖拽自检：合成一条完整 DOWN→MOVE×8→UP 链（SOURCE_MOUSE），
     *  用来确认"注入模式拖不动"到底卡在哪一层。入口 --ez mouse_drag_test true
     *  验证靠 logcat：MacDeskV / MacDeskSrv 的 mouse 直通 / MOVE / DOWN / UP 日志。
     */
    void runMouseDragTest() {
        postDelayed(new Runnable() {
            @Override
            public void run() {
                MacWindow w = focusedWindow();
                if (w == null || w.slot.isEmpty()) {
                    android.util.Log.w("MacDesk", "mouse drag test: 没有焦点窗口");
                    return;
                }
                GuestBackend g = guest(w);
                android.util.Log.i("MacDesk", "mouse drag test 开始 win=" + w.title
                        + " mode=" + (g == null ? -1 : g.mouseMode())
                        + " slot=" + rect(w.slot));
                final float cx = w.slot.centerX(), cy = w.slot.centerY();
                final long[] t = {SystemClock.uptimeMillis()};
                // ↓ SOURCE_MOUSE 的 DOWN（走 onTouchEvent 的鼠标分支）
                sendSynth(MotionEvent.ACTION_DOWN, cx, cy, t[0], 1);
                for (int i = 1; i <= 8; i++) {
                    final int k = i;
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            sendSynth(MotionEvent.ACTION_MOVE, cx + k * 12f, cy + k * 8f,
                                    t[0] + k * 16L, 1);
                        }
                    }, 40L * i);
                }
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        sendSynth(MotionEvent.ACTION_UP, cx + 96f, cy + 64f, t[0] + 400L, 0);
                        android.util.Log.i("MacDesk", "mouse drag test 结束");
                    }
                }, 420L);
            }
        }, 1200L);
    }

    private void sendSynth(int action, float x, float y, long when, int buttonState) {
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
        MotionEvent e = MotionEvent.obtain(when, when, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, buttonState, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_MOUSE, 0);
        dispatchTouchEvent(e);
        e.recycle();
    }

    /** 调试入口（模拟器/无鼠标环境验证用）：--ei pinch_wheel N（正=放大、负=捏合）。 */
    void pinchDebugWheel(final int steps) {
        post(new Runnable() {
            @Override public void run() {
                MacWindow w = focusedWindow();
                if (w == null || w.slot.isEmpty()) {
                    android.util.Log.w("MacDesk", "pinch 调试：没有焦点窗口");
                    return;
                }
                android.util.Log.i("MacDesk", "pinch 调试 win=" + w.title
                        + " steps=" + steps + " enabled=" + (pinchEnabled() ? 1 : 0));
                int left = Math.abs(steps), sign = steps > 0 ? 1 : -1;
                for (int i = 0; i < left; i++) {
                    final int k = sign;
                    postDelayed(new Runnable() {
                        @Override public void run() {
                            MacWindow t = focusedWindow();
                            if (t == null) return;
                            pinchWheel(k, t, t.slot.centerX(), t.slot.centerY());
                        }
                    }, 120L * i);
                }
            }
        });
    }

    void runMultiTouchSelfTest() {
        post(new Runnable() {
            @Override
            public void run() {
                final ArrayList<MacWindow> gw = new ArrayList<>();
                for (MacWindow w : windows) {
                    if (w.closing || w.minimized || w.suspended) continue;
                    if (w.kind != MacWindow.KIND_GUEST || w.slot.isEmpty()) continue;
                    if (guestOf(w) == null) continue;
                    // 只要“自己中心点确实落在自己身上”的窗口：并列窗口重叠时中心点会打到
                    // 上面那一个（日志里 win= 与预期不一致就是这个原因，宁可在这里就筛掉）。
                    MacWindow top = windowAtPoint(w.slot.centerX(), w.slot.centerY());
                    if (top != w) {
                        android.util.Log.i("MacDesk", "MT selftest 跳过被遮挡的窗口 " + w.title
                                + "（中心点命中 " + (top == null ? "桌面" : top.title) + "）");
                        continue;
                    }
                    gw.add(w);
                }
                if (gw.size() < 2) {
                    android.util.Log.w("MacDesk", "MT selftest 需要 2 个互不遮挡的 guest 窗口，当前 "
                            + gw.size() + "（把窗口拖开再试）");
                    return;
                }
                final MacWindow wa = gw.get(0), wb = gw.get(1);
                mtSelfTestBroken = false;
                // 用 slot 中心：这是内容区，会命中 HIT_BODY。若这个点被别的窗口盖住，
                // 日志里的 win= 会直接暴露出来（别猜）。
                final float ax = wa.slot.centerX(), ay = wa.slot.centerY();
                final float bx = wb.slot.centerX(), by = wb.slot.centerY();
                final long t0 = SystemClock.uptimeMillis();
                android.util.Log.i("MacDesk", "MT selftest 开始 A=" + wa.title + " slotA=" + rect(wa.slot)
                        + " B=" + wb.title + " slotB=" + rect(wb.slot));
                for (int step = 0; step < 16; step++) {
                    final int st = step;
                    // DOWN 0ms / POINTER_DOWN 80ms / MOVE×12 每 50ms / POINTER_UP +100ms / UP +200ms
                    long delay;
                    if (st == 0) delay = 0L;
                    else if (st == 1) delay = 80L;
                    else if (st <= 13) delay = 160L + 50L * (st - 2);
                    else if (st == 14) delay = 810L;
                    else delay = 1010L;
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            long t = SystemClock.uptimeMillis();
                            float d = Math.min(12, Math.max(0, st - 1)) * 4f;   // 两指各走 48px
                            float p0x = ax + d, p0y = ay;
                            // p1 往反方向走：日志里两条流一眼能分开
                            float p1x = bx - d, p1y = by;
                            switch (st) {
                                case 0:
                                    touchSelfTestEvent(t0, t, MotionEvent.ACTION_DOWN, 0,
                                            new int[]{0}, new float[]{p0x}, new float[]{p0y}, "DOWN");
                                    break;
                                case 1:
                                    touchSelfTestEvent(t0, t, MotionEvent.ACTION_POINTER_DOWN, 1,
                                            new int[]{0, 1}, new float[]{p0x, p1x}, new float[]{p0y, p1y},
                                            "POINTER_DOWN(2 指) A=" + wa.title + " B=" + wb.title);
                                    break;
                                case 14:
                                    touchSelfTestEvent(t0, t, MotionEvent.ACTION_POINTER_UP, 1,
                                            new int[]{0, 1}, new float[]{p0x, p1x}, new float[]{p0y, p1y},
                                            "POINTER_UP p1");
                                    break;
                                case 15:
                                    touchSelfTestEvent(t0, t, MotionEvent.ACTION_UP, 0,
                                            new int[]{0}, new float[]{p0x}, new float[]{p0y}, "UP p0");
                                    android.util.Log.i("MacDesk", "MT selftest 结束");
                                    break;
                                default:
                                    touchSelfTestEvent(t0, t, MotionEvent.ACTION_MOVE, 0,
                                            new int[]{0, 1}, new float[]{p0x, p1x}, new float[]{p0y, p1y},
                                            "MOVE " + (st - 1) + "/12");
                                    break;
                            }
                        }
                    }, delay);
                }
            }
        });
    }

    /** 造一条多指事件并**直接喂给 onTouchEvent**（自测用）。 */
    private void touchSelfTestEvent(long downTime, long eventTime, int action, int actionIndex,
                                    int[] ids, float[] xs, float[] ys, String step) {
        int n = ids.length;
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
        int a = action;
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            a = action | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }
        MotionEvent ev = MotionEvent.obtain(downTime, eventTime, a, n, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(" p").append(ids[i]).append("=(").append((int) xs[i]).append(",")
                    .append((int) ys[i]).append(")");
        }
        try {
            boolean used = onTouchEvent(ev);
            android.util.Log.i("MacDesk", "MT step=" + step + " ptrs=" + n + sb
                    + " onTouchEvent=" + used + " ptrTable=" + guestPtrs.size());
            // 表里的指针数中途变少 = 这一下手势被抢了（窗口焦点变化/系统收回），必须嚷嚷出来，
            // 否则“只看到一条完整手势 + 一条被切的”会让人以为是路由算错了。
            if (!mtSelfTestBroken && step.startsWith("MOVE") && guestPtrs.size() < 2) {
                mtSelfTestBroken = true;
                android.util.Log.w("MacDesk", "MT selftest 手势被打断：" + step
                        + " 时 ptrTable=" + guestPtrs.size()
                        + "（窗口焦点变化/系统抢手势；稍后重跑一次）");
            }
        } catch (Throwable th) {
            android.util.Log.w("MacDesk", "MT selftest 事件分发失败 step=" + step, th);
        } finally {
            ev.recycle();
        }
    }

    /** 造一条**多指** MotionEvent 喂进宿主触摸链（自测用）。 */
    private void feedMultiEvent(long downTime, long eventTime, int action, int actionIndex,
                                int[] ids, float[] xs, float[] ys) {
        int n = ids.length;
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
        int a = action;
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            a = action | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }
        MotionEvent ev = MotionEvent.obtain(downTime, eventTime, a, n, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            dispatchTouchEvent(ev);
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "pinch 事件分发失败", t);
        } finally {
            ev.recycle();
        }
    }

    /** 造一个带 buttonState / source 的事件并喂进对应的分发通道（触摸链或 generic 通道）。 */
    private void feedEvent(long downTime, long eventTime, int action, float x, float y,
                           int source, int buttonState) {
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = (source == android.view.InputDevice.SOURCE_MOUSE
                || source == android.view.InputDevice.SOURCE_MOUSE_RELATIVE)
                ? MotionEvent.TOOL_TYPE_MOUSE : MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.pressure = 1f;
        pc.size = 1f;
        MotionEvent ev = MotionEvent.obtain(downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, buttonState, 1f, 1f, 0, 0, source, 0);
        try {
            boolean generic = action == MotionEvent.ACTION_BUTTON_PRESS
                    || action == MotionEvent.ACTION_BUTTON_RELEASE
                    || action == MotionEvent.ACTION_HOVER_MOVE
                    || action == MotionEvent.ACTION_SCROLL;
            if (generic) {
                dispatchGenericMotionEvent(ev);
            } else {
                dispatchTouchEvent(ev);
            }
        } catch (Throwable t) {
            android.util.Log.w("MacDesk", "burst 事件分发失败", t);
        } finally {
            ev.recycle();
        }
    }

    /**
     * 自检：把一串「物理鼠标/键盘」事件喂进本 View 的处理链，
     * 用来在没有实物鼠标时验证 桌面 → GuestMirror → shell 注入 → guest 的全链路。
     */
    /**
     * 自测（真鼠标档专用）：没有实物鼠标时把一串 SOURCE_MOUSE 事件喂进本 View，
     * 验证真鼠标档的三个关键行为：悬停→相对位移、按钮位图、滚轮，以及右键的 mouse-bind 分支。
     * {@code am broadcast -a com.macwin.app.DEBUG --ez uhid_selftest true}
     */
    void runUhidSelfTest() {
        post(new Runnable() {
            @Override
            public void run() {
                final MacWindow w = focusedWindow();
                if (w == null || w.slot.isEmpty()) {
                    android.util.Log.w("MacDesk", "uhid_selftest: 没有 guest 窗口");
                    return;
                }
                final VirtualAppDisplay g = guestOf(w);
                final float cx = w.slot.centerX(), cy = w.slot.centerY();
                final int mouse = android.view.InputDevice.SOURCE_MOUSE;
                android.util.Log.i("MacDesk", "uhid_selftest 开始 win=" + w.title
                        + " mode=" + MouseBind.mouseModeName(g == null ? 0 : g.mouseMode()));
                for (int i = 0; i < 6; i++) {
                    final int k = i;
                    postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            long t = SystemClock.uptimeMillis();
                            // 逐步移动：每步位移相同，日志里能看出 dx/dy 是"增量"而不是绝对值
                            feedEvent(t, t, MotionEvent.ACTION_HOVER_MOVE,
                                    cx - 24f + k * 8f, cy - 18f + k * 6f, mouse, 0);
                        }
                    }, 80L * i);
                }
                // 右键：按下 + 抬起（走 mouse-bind：绑 BACK 或穿透 MOUSE）
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        long t = SystemClock.uptimeMillis();
                        feedEvent(t, t, MotionEvent.ACTION_BUTTON_PRESS, cx, cy, mouse,
                                MouseBind.BTN_SECONDARY);
                        feedEvent(t, t + 40, MotionEvent.ACTION_BUTTON_RELEASE, cx, cy, mouse, 0);
                    }
                }, 560L);
                // 滚轮：HID Wheel（mode=2 走 uhid，其它档走 injectMouse/shell swipe）
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        long t = SystemClock.uptimeMillis();
                        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
                        pp.id = 0;
                        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
                        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                        pc.x = cx;
                        pc.y = cy;
                        pc.setAxisValue(MotionEvent.AXIS_VSCROLL, -3f);
                        MotionEvent sc = MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1,
                                new MotionEvent.PointerProperties[]{pp},
                                new MotionEvent.PointerCoords[]{pc}, 0, 0, 1f, 1f, 0, 0, mouse, 0);
                        dispatchGenericMotionEvent(sc);
                        sc.recycle();
                    }
                }, 700L);
                // 左键点击：真鼠标的双通道（DOWN + BUTTON_PRESS / UP + BUTTON_RELEASE）
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        long t = SystemClock.uptimeMillis();
                        feedEvent(t, t, MotionEvent.ACTION_DOWN, cx, cy, mouse,
                                MouseBind.BTN_PRIMARY);
                        feedEvent(t, t + 1, MotionEvent.ACTION_BUTTON_PRESS, cx, cy, mouse,
                                MouseBind.BTN_PRIMARY);
                        feedEvent(t, t + 40, MotionEvent.ACTION_MOVE, cx + 4f, cy + 3f, mouse,
                                MouseBind.BTN_PRIMARY);
                        feedEvent(t, t + 90, MotionEvent.ACTION_UP, cx + 4f, cy + 3f, mouse, 0);
                        feedEvent(t, t + 91, MotionEvent.ACTION_BUTTON_RELEASE,
                                cx + 4f, cy + 3f, mouse, 0);
                        android.util.Log.i("MacDesk", "uhid_selftest 完成");
                    }
                }, 840L);
            }
        });
    }

    void runInputSelfTest() {
        postDelayed(new Runnable() {
            @Override
            public void run() {
                MacWindow w = focusedWindow();
                if (w == null) {
                    android.util.Log.w("MacDesk", "inputtest: 没有窗口");
                    return;
                }
                float cx = w.slot.centerX(), cy = w.slot.centerY();
                long t = SystemClock.uptimeMillis();
                android.util.Log.i("MacDesk", "inputtest: 目标窗口 " + w.title
                        + " slot=" + w.slot);

                // 悬停（两条通道都测：hover 通道 + generic motion 通道）
                for (int i = 0; i < 5; i++) {
                    MotionEvent hv = MotionEvent.obtain(t, t + i, MotionEvent.ACTION_HOVER_MOVE,
                            cx + i * 6, cy + i * 4, 0);
                    hv.setSource(android.view.InputDevice.SOURCE_MOUSE);
                    dispatchHoverEvent(hv);
                    hv.recycle();
                }
                MotionEvent hv2 = MotionEvent.obtain(t, t + 5, MotionEvent.ACTION_HOVER_MOVE,
                        cx, cy, 0);
                hv2.setSource(android.view.InputDevice.SOURCE_MOUSE);
                dispatchGenericMotionEvent(hv2);
                hv2.recycle();
                // 滚轮
                MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
                pp.id = 0;
                pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
                MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                pc.x = cx;
                pc.y = cy;
                pc.setAxisValue(MotionEvent.AXIS_VSCROLL, -3f);
                MotionEvent sc = MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_SCROLL, 1,
                        new MotionEvent.PointerProperties[]{pp},
                        new MotionEvent.PointerCoords[]{pc}, 0, 0, 1f, 1f, 0, 0,
                        android.view.InputDevice.SOURCE_MOUSE, 0);
                dispatchGenericMotionEvent(sc);
                sc.recycle();

                // 左键按下/抬起（走 onTouchEvent 的鼠标分支）
                MotionEvent dn = MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_DOWN, cx, cy, 0);
                dn.setSource(android.view.InputDevice.SOURCE_MOUSE);
                dispatchTouchEvent(dn);
                dn.recycle();
                MotionEvent up = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, cx, cy, 0);
                up.setSource(android.view.InputDevice.SOURCE_MOUSE);
                dispatchTouchEvent(up);
                up.recycle();

                // 键盘：字母 A + Ctrl+C
                dispatchKeyEvent(new KeyEvent(t, t + 80, KeyEvent.ACTION_DOWN,
                        KeyEvent.KEYCODE_A, 0, 0));
                dispatchKeyEvent(new KeyEvent(t, t + 90, KeyEvent.ACTION_UP,
                        KeyEvent.KEYCODE_A, 0, 0));
                dispatchKeyEvent(new KeyEvent(t, t + 100, KeyEvent.ACTION_DOWN,
                        KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON));
                dispatchKeyEvent(new KeyEvent(t, t + 110, KeyEvent.ACTION_UP,
                        KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON));
                android.util.Log.i("MacDesk", "inputtest: 已注入 hover×5 / scroll / click / key×4");

                // 鼠标拖拽（会触发指针捕获：DOWN → capture → MOVE/UP 走相对位移）
                MotionEvent d2 = MotionEvent.obtain(t, t + 200, MotionEvent.ACTION_DOWN, cx, cy, 0);
                d2.setSource(android.view.InputDevice.SOURCE_MOUSE);
                dispatchTouchEvent(d2);
                d2.recycle();
                for (int i = 1; i <= 6; i++) {
                    MotionEvent mv = MotionEvent.obtain(t, t + 200 + i * 16,
                            MotionEvent.ACTION_MOVE, cx + i * 10, cy + i * 8, 0);
                    mv.setSource(android.view.InputDevice.SOURCE_MOUSE);
                    dispatchTouchEvent(mv);
                    mv.recycle();
                }
                MotionEvent d3 = MotionEvent.obtain(t, t + 320, MotionEvent.ACTION_UP,
                        cx + 60, cy + 48, 0);
                d3.setSource(android.view.InputDevice.SOURCE_MOUSE);
                dispatchTouchEvent(d3);
                d3.recycle();
                android.util.Log.i("MacDesk", "inputtest: 拖拽完成（指针捕获）");
            }
        }, 2500L);
    }

    /** 合成一条鼠标滚轮事件（自检用；和真鼠标走同一条 dispatchGenericMotionEvent）。 */
    private MotionEvent synthScroll(float x, float y, float vs, long t) {
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.setAxisValue(MotionEvent.AXIS_VSCROLL, vs);
        return MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0);
    }

    /** 捏合手势自检：用**合成事件**走真实分发链，把三套手势各跑一遍（模拟器/无鼠标环境用）。
     *  入口：--ez pinch_selftest true
     *  为什么需要它：Ctrl+滚轮 / Ctrl+两点 / Ctrl+镜像都要真实鼠标才能触发，
     *  adb 的 `input` 合成不了滚轮和 Ctrl 组合，所以这里自己造事件喂进同一条链。 */
    void runPinchSelfTest() {
        postDelayed(new Runnable() {
            @Override
            public void run() {
                MacWindow w = focusedWindow();
                if (w == null || w.slot.isEmpty()) {
                    android.util.Log.w("MacDesk", "pinch selftest: 没有焦点窗口");
                    return;
                }
                final float cx = w.slot.centerX(), cy = w.slot.centerY();
                final long t = SystemClock.uptimeMillis();
                android.util.Log.i("MacDesk", "pinch selftest 开始 win=" + w.title
                        + " at=" + (int) cx + "," + (int) cy
                        + " enabled=" + (pinchEnabled() ? 1 : 0));
                // ★ 全程用 postDelayed 分步调度，**不能 Thread.sleep**：
                //   16ms 补间跑在主线程 Handler 上，阻塞主线程会让所有补间挤压到最后一刻，
                //   日志里就看不到"间距=…"的中间帧（实测踩过）。
                pinchSelfTestStep(0, cx, cy, t);
            }
        }, 1500L);
    }

    /** 自检脚本：每一步 = 一个延迟 Runnable（0..11）。 */
    private void pinchSelfTestStep(final int step, final float cx, final float cy, final long t) {
        final long delay = step == 0 ? 0L : 130L;
        postDelayed(new Runnable() {
            @Override
            public void run() {
                int i = step;
                if (i == 0) {                       // ① Ctrl 按下 + 滚轮放大第 1 格
                    ctrlKeyEvent(true, SystemClock.uptimeMillis());
                    MotionEvent sc = synthScroll(cx, cy, +1f, SystemClock.uptimeMillis());
                    dispatchGenericMotionEvent(sc); sc.recycle();
                } else if (i <= 2) {                // ① 放大第 2、3 格
                    MotionEvent sc = synthScroll(cx, cy, +1f, SystemClock.uptimeMillis());
                    dispatchGenericMotionEvent(sc); sc.recycle();
                } else if (i == 3) {
                    android.util.Log.i("MacDesk", "pinch selftest ① 滚轮放大 3 格 已发");
                } else if (i <= 5) {                // ① 捏合 2 格
                    MotionEvent sc = synthScroll(cx, cy, -1f, SystemClock.uptimeMillis());
                    dispatchGenericMotionEvent(sc); sc.recycle();
                } else if (i == 6) {
                    android.util.Log.i("MacDesk", "pinch selftest ① 滚轮捏合 2 格 已发，松 Ctrl");
                    ctrlKeyEvent(false, SystemClock.uptimeMillis());
                } else if (i == 7) {                // ② 设锚点
                    ctrlKeyEvent(true, SystemClock.uptimeMillis());
                    touchEvent(MotionEvent.ACTION_DOWN, cx - 200, cy, SystemClock.uptimeMillis());
                    touchEvent(MotionEvent.ACTION_UP, cx - 200, cy, SystemClock.uptimeMillis());
                } else if (i == 8) {                // ② 第二指按下并拖动（两点捏合）
                    long n = SystemClock.uptimeMillis();
                    touchEvent(MotionEvent.ACTION_DOWN, cx + 100, cy + 120, n);
                    touchEvent(MotionEvent.ACTION_MOVE, cx + 140, cy + 140, n + 40);
                    touchEvent(MotionEvent.ACTION_MOVE, cx + 180, cy + 160, n + 120);
                    touchEvent(MotionEvent.ACTION_MOVE, cx + 220, cy + 180, n + 200);
                } else if (i == 9) {                // ② 抬起 + 松 Ctrl
                    touchEvent(MotionEvent.ACTION_UP, cx + 220, cy + 180,
                            SystemClock.uptimeMillis());
                    ctrlKeyEvent(false, SystemClock.uptimeMillis());
                    android.util.Log.i("MacDesk", "pinch selftest ② 两点捏合 已跑");
                } else if (i == 10) {               // ③ 无锚点 Ctrl 拖动 = 镜像捏合
                    ctrlKeyEvent(true, SystemClock.uptimeMillis());
                    long n = SystemClock.uptimeMillis();
                    touchEvent(MotionEvent.ACTION_DOWN, cx, cy, n);
                } else if (i == 11) {
                    long n = SystemClock.uptimeMillis();
                    for (int k = 1; k <= 4; k++) {
                        touchEvent(MotionEvent.ACTION_MOVE, cx, cy - k * 18, n + k * 40);
                    }
                } else if (i == 12) {
                    touchEvent(MotionEvent.ACTION_UP, cx, cy - 72, SystemClock.uptimeMillis());
                    ctrlKeyEvent(false, SystemClock.uptimeMillis());
                    android.util.Log.i("MacDesk", "pinch selftest 结束（① 滚轮 ② 两点 ③ 镜像）");
                    return;
                }
                pinchSelfTestStep(step + 1, cx, cy, t);
            }
        }, delay);
    }

    private void ctrlKeyEvent(boolean down, long t) {
        dispatchKeyEvent(new KeyEvent(t, t,
                down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_CTRL_LEFT, 0,
                down ? KeyEvent.META_CTRL_ON : 0));
    }

    private void touchEvent(int action, float x, float y, long t) {
        MotionEvent e = MotionEvent.obtain(t, t, action, x, y, 0);
        e.setSource(android.view.InputDevice.SOURCE_MOUSE);
        dispatchTouchEvent(e);
        e.recycle();
    }

    private void sleepInTest(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    private int deskRows() {
        float cellH = ui.dp(CELL_H_DP);
        return Math.max(1, (int) ((taskbar.bar.top - ui.dp(4f) - ui.dp(6f)) / cellH));
    }

    /** 第 (col,row) 格的屏幕矩形；若与挖孔相交则整格右移避开。 */
    private void deskCellRect(int col, int row, RectF out) {
        float cellW = ui.dp(CELL_W_DP), cellH = ui.dp(CELL_H_DP);
        float gx = ui.dp(6f), gy = ui.dp(4f);
        float l = gx + col * cellW, t = gy + row * cellH;
        out.set(l, t, l + cellW - ui.dp(4f), t + cellH - ui.dp(6f));
        if (!cutRect.isEmpty() && RectF.intersects(out, cutRect)) {
            float shift = cutRect.right - out.left + ui.dp(4f);
            out.offset(shift, 0f);
        }
    }

    /** 屏幕坐标 → 最近的图标格（考虑挖孔避让后反查）。 */
    private int[] cellAt(float x, float y) {
        float cellW = ui.dp(CELL_W_DP), cellH = ui.dp(CELL_H_DP);
        int rows = deskRows();
        int c = Math.max(0, (int) ((x - ui.dp(6f)) / cellW));
        int r = Math.max(0, (int) ((y - ui.dp(4f)) / cellH));
        if (r >= rows) r = rows - 1;
        return new int[]{c, r};
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
