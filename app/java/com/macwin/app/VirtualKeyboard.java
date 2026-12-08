package com.macwin.app;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 宿主自绘的**虚拟键盘**：按键合成真实 {@link KeyEvent}，走两条既有通道注入 ——
 * <ul>
 *   <li>{@link #TARGET_GUEST}：投给当前键盘目标窗口的虚拟屏（{@code VirtualAppDisplay.keyEvent}），
 *       用来在没有物理键盘时测「App 能收到字母/数字/退格/回车/方向键」；</li>
 *   <li>{@link #TARGET_HOST}：交给 Activity 的真实按键入口（{@code MainActivity.dispatchKeyEvent}
 *       → {@code ScreenshotTool.isHotkey} → {@code DesktopView.handleDesktopKey}），
 *       用来测宿主快捷键（Alt+Tab / Alt+F4 / Ctrl+W / Ctrl+Alt+Q 截图）。</li>
 * </ul>
 *
 * <p>**为什么不用系统软键盘**：用户明确不要屏幕键盘。软键盘只能在宿主自己的 EditText 里打字，
 * 既进不了 guest 虚拟屏，也测不了宿主快捷键，而且会拉起 IME 抢走窗口焦点（本仓已有
 * "焦点被系统搬走" 的历史问题）。自绘 + 合成 KeyEvent 才能精确控制"按下/抬起/修饰键状态"。
 *
 * <p>**挂载方式**：面板是 {@link DesktopRootLayout} 的最顶层临时层（与 ScreenshotTool 的选区层同一机制），
 * 而不是画在 DesktopView / DesktopOverlay 里。理由：
 * <ol>
 *   <li>关闭时直接从视图树摘掉 → 不参与任何 onDraw/命中测试（零开销），
 *       而画在 overlay 里每帧都要多一次"面板是否打开"的判断和绘制调用；</li>
 *   <li>它是**精确像素尺寸**的子 View（不是 MATCH_PARENT），触摸只有落在卡片里才归它，
 *       卡片外的点击照旧落到 DesktopView，不会像全屏浮层那样需要把事件再转发一遍；</li>
 *   <li>面板要压在任务栏之上（它会盖住底边），addTopLayer 正好绕开
 *       "插到 Overlay 之前" 的默认规则。</li>
 * </ol>
 *
 * <p>**视觉矩形 == 命中矩形**：按键矩形只在 {@code Panel.layoutKeys} 里算一次，绘制与
 * {@code keyAt} 命中用的是同一个 {@link RectF} 实例；View 本身也正好是卡片大小，
 * 没有"命中区比视觉大一圈"的可能（历史问题：.wiki 里注入点击被吞掉的那类 bug）。
 */
final class VirtualKeyboard {

    private static final String TAG = "MacDesk";

    /** 注入目标：guest 虚拟屏。 */
    static final int TARGET_GUEST = 0;
    /** 注入目标：宿主 Activity（和物理键盘走同一条链）。 */
    static final int TARGET_HOST = 1;

    private static final float PAD_DP = 6f;
    private static final float GAP_DP = 3f;
    private static final float HEADER_DP = 22f;
    private static final float ROW_H_DP = 30f;
    private static final float CARD_RADIUS_DP = 10f;
    private static final float PANEL_MAX_W_DP = 420f;
    /** 面板打开时的重绘心跳：guest 窗口有无会变，提示行要跟着变（关闭即停）。 */
    private static final long REFRESH_MS = 800L;

    // ------------------------------------------------------------------ 键位表

    /** 一个键：显示文字 + 键码 + 宽度权重（1 = 十分之一内容宽，即字母键宽）。 */
    private static final class Key {
        final String label;
        final int code;
        final float weight;

        Key(String label, int code, float weight) {
            this.label = label;
            this.code = code;
            this.weight = weight;
        }

        /** 锁定式修饰键：点一次开、再点一次关（不是按住才生效）。 */
        boolean isLockModifier() {
            return code == KeyEvent.KEYCODE_CTRL_LEFT
                    || code == KeyEvent.KEYCODE_ALT_LEFT
                    || code == KeyEvent.KEYCODE_SHIFT_LEFT;
        }
    }

    /** 修饰键单独拎出来，selftest / 绘制都要判身份，不能靠字符串比较。 */
    private static final Key KEY_CTRL = new Key("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT, 2f);
    private static final Key KEY_ALT = new Key("Alt", KeyEvent.KEYCODE_ALT_LEFT, 2f);
    private static final Key KEY_SHIFT = new Key("Shift", KeyEvent.KEYCODE_SHIFT_LEFT, 2f);

    /** 够用即可的 6 行：数字 / QWERTY 三行 / 修饰与功能键 / 退格回车方向空格。 */
    private static final Key[][] ROWS = {
            {
                    new Key("1", KeyEvent.KEYCODE_1, 1f), new Key("2", KeyEvent.KEYCODE_2, 1f),
                    new Key("3", KeyEvent.KEYCODE_3, 1f), new Key("4", KeyEvent.KEYCODE_4, 1f),
                    new Key("5", KeyEvent.KEYCODE_5, 1f), new Key("6", KeyEvent.KEYCODE_6, 1f),
                    new Key("7", KeyEvent.KEYCODE_7, 1f), new Key("8", KeyEvent.KEYCODE_8, 1f),
                    new Key("9", KeyEvent.KEYCODE_9, 1f), new Key("0", KeyEvent.KEYCODE_0, 1f),
            },
            letters("QWERTYUIOP"),
            letters("ASDFGHJKL"),
            letters("ZXCVBNM"),
            {
                    new Key("Esc", KeyEvent.KEYCODE_ESCAPE, 2f),
                    new Key("Tab", KeyEvent.KEYCODE_TAB, 2f),
                    KEY_CTRL, KEY_ALT, KEY_SHIFT,
            },
            {
                    new Key("Backspace", KeyEvent.KEYCODE_DEL, 2f),
                    new Key("Enter", KeyEvent.KEYCODE_ENTER, 2f),
                    new Key("←", KeyEvent.KEYCODE_DPAD_LEFT, 1f),
                    new Key("↑", KeyEvent.KEYCODE_DPAD_UP, 1f),
                    new Key("↓", KeyEvent.KEYCODE_DPAD_DOWN, 1f),
                    new Key("→", KeyEvent.KEYCODE_DPAD_RIGHT, 1f),
                    new Key("Space", KeyEvent.KEYCODE_SPACE, 2f),
            },
    };

    /** 字母行展开：KEYCODE_A + 偏移，省掉手写 26 个 Key。 */
    private static Key[] letters(String chars) {
        Key[] out = new Key[chars.length()];
        for (int i = 0; i < out.length; i++) {
            char ch = chars.charAt(i);
            out[i] = new Key(String.valueOf(ch), KeyEvent.KEYCODE_A + (ch - 'A'), 1f);
        }
        return out;
    }

    /** 按 keyCode 找键位定义（selftest 与面板点击用同一份定义）。 */
    private static Key keyFor(int code) {
        for (Key[] row : ROWS) {
            for (Key k : row) {
                if (k.code == code) return k;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 状态

    private final Activity activity;
    private final DesktopRootLayout root;
    private final DesktopView desktop;
    private final ScreenshotTool snip;
    private final Ui ui;
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 非 null = 面板打开（关闭时是 null，所以"关着"这条路径零开销）。 */
    private Panel panel;
    private int target = TARGET_GUEST;
    /** 锁定式修饰键状态，合成 meta 的唯一来源。 */
    private boolean ctrl, alt, shift;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            if (panel == null) return;
            // 面板是 addTopLayer 的最顶层子 View（追加到 child 末尾 = 最上面），开始菜单 / App 设置面板
            // 同在顶层但加入更早，会被这张 95% 不透明的卡片整块压住、触摸也被卡片吃掉。
            // 两者互斥：菜单一打开就把面板收起，否则表现为"开始按钮能点、点开的菜单点不动"。
            boolean menuOpen = desktop.taskbar().menuOpen;
            boolean appPanelOpen = desktop.isAppPanelOpen();
            if (menuOpen || appPanelOpen) {
                Log.i(TAG, "vk: panel=0 reason=" + (menuOpen ? "menu-open" : "app-panel-open"));
                toggle(false);
                return;
            }
            panel.invalidate();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    /** 根容器尺寸变化（旋转/分屏）：面板是精确像素尺寸，不会自己跟着变，必须重算。 */
    private final View.OnLayoutChangeListener rootResize = new View.OnLayoutChangeListener() {
        @Override
        public void onLayoutChange(View v, int l, int t, int r, int b,
                                   int ol, int ot, int or, int ob) {
            if (panel == null) return;
            if (r - l == or - ol && b - t == ob - ot) return;
            applyPanelSize();
        }
    };

    VirtualKeyboard(Activity activity, DesktopRootLayout root, DesktopView desktop,
                    ScreenshotTool snip) {
        this.activity = activity;
        this.root = root;
        this.desktop = desktop;
        this.snip = snip;
        this.ui = new Ui(activity.getResources().getDisplayMetrics().density);
    }

    boolean visible() {
        return panel != null;
    }

    String targetName() {
        return target == TARGET_HOST ? "host" : "guest";
    }

    // ------------------------------------------------------------------ 开关 / 目标

    /** 打开或关闭面板。关闭时把心跳和图层一起摘干净。 */
    void toggle(boolean on) {
        if (!on) {
            if (panel == null) {
                Log.i(TAG, "vk: panel=0 noop=1");
                return;
            }
            Panel closing = panel;
            // 先把状态置空再补发 UP：补发的 UP 走宿主链路时可能重入 toggle(false)
            // （比如截图选区层已经 active），重入看到 panel==null 会立刻返回，不会重复摘层。
            panel = null;
            handler.removeCallbacks(refresh);
            root.removeOnLayoutChangeListener(rootResize);
            root.removeTopLayer(closing);
            releasePressedKeys(closing, "panel-off");
            Log.i(TAG, "vk: panel=0");
            return;
        }
        if (panel != null) {
            Log.i(TAG, "vk: panel=1 noop=1 target=" + targetName());
            return;
        }
        if (root.getWidth() <= 0 || root.getHeight() <= 0) {
            // 还没布局（刚启动就发广播）：下一帧再试，否则宽度算出来是 0，面板会是一根线
            root.post(new Runnable() {
                @Override
                public void run() {
                    toggle(true);
                }
            });
            Log.i(TAG, "vk: panel-wait rootW=" + root.getWidth() + " rootH=" + root.getHeight());
            return;
        }
        panel = new Panel(activity);
        applyPanelSize();
        root.addTopLayer(panel, (FrameLayout.LayoutParams) panel.getLayoutParams());
        root.addOnLayoutChangeListener(rootResize);
        handler.removeCallbacks(refresh);
        handler.postDelayed(refresh, REFRESH_MS);
        Log.i(TAG, "vk: panel=1 target=" + targetName() + " rootW=" + root.getWidth()
                + " rootH=" + root.getHeight());
    }

    void setTarget(String name) {
        int nt;
        if ("host".equalsIgnoreCase(name)) {
            nt = TARGET_HOST;
        } else if ("guest".equalsIgnoreCase(name)) {
            nt = TARGET_GUEST;
        } else {
            Log.i(TAG, "vk: target-invalid value=" + name);
            return;
        }
        // 切目标前必须按**旧**目标把还按着的键抬起：DOWN 已经发给旧目标，切完再发 UP 就发错地方了
        // （guest 侧会认为这个键一直按着）。
        if (panel != null) releasePressedKeys(panel, "target-change");
        target = nt;
        if (panel != null) panel.invalidate();
        Log.i(TAG, "vk: target=" + targetName());
    }

    /** 面板尺寸 = 卡片尺寸（视觉矩形 == 命中矩形的前提）；底边贴着任务栏上沿。 */
    private void applyPanelSize() {
        if (panel == null) return;
        int rw = root.getWidth(), rh = root.getHeight();
        if (rw <= 0 || rh <= 0) return;
        float pad = ui.dp(PAD_DP), gap = ui.dp(GAP_DP);
        float pw = Math.min(rw - ui.dp(16f), ui.dp(PANEL_MAX_W_DP));
        float ph = pad * 2f + ui.dp(HEADER_DP) + gap
                + ROWS.length * ui.dp(ROW_H_DP) + (ROWS.length - 1) * gap;
        ph = Math.min(ph, rh * 0.52f);        // 矮屏：不让面板吃掉半个画面
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.round(pw), Math.round(ph), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = bottomMargin(rh);
        panel.setLayoutParams(lp);
        panel.requestLayout();
        Log.i(TAG, "vk: panel-size w=" + lp.width + " h=" + lp.height
                + " bottom=" + lp.bottomMargin + " target=" + targetName());
    }

    /** 贴着任务栏上沿：面板要压在任务栏之上但**不盖住开始按钮**，否则打开面板就没法操作任务栏。 */
    private int bottomMargin(int rh) {
        float barTop = desktop.barVisible() ? desktop.taskbar().bar.top : 0f;
        if (barTop <= 0f) return Math.round(ui.dp(10f));
        return Math.max(0, Math.round(rh - barTop + ui.dp(6f)));
    }

    // ------------------------------------------------------------------ 事件合成

    /** 合成 meta：锁定态直接映射到 *_ON|*_LEFT_ON（ABI 语义：左右各一个键，这里一律按左键）。 */
    private int meta() {
        int m = 0;
        if (ctrl) m |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        if (alt) m |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        if (shift) m |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        return m;
    }

    private boolean isLocked(Key k) {
        if (k.code == KeyEvent.KEYCODE_CTRL_LEFT) return ctrl;
        if (k.code == KeyEvent.KEYCODE_ALT_LEFT) return alt;
        if (k.code == KeyEvent.KEYCODE_SHIFT_LEFT) return shift;
        return false;
    }

    /** 手指按下（或 selftest 第一步）：修饰键 = 切换锁定，普通键 = 发 DOWN。 */
    private void pressKey(Key k) {
        if (k.isLockModifier()) {
            toggleLock(k);
            return;
        }
        send(k.code, true, meta());
    }

    /** 手指抬起（或 selftest 第二步）：修饰键的 UP 在 toggleLock 里发，这里不发第二次。 */
    private void releaseKey(Key k) {
        if (k.isLockModifier()) return;
        send(k.code, false, meta());
    }

    /**
     * 把面板上所有还按着的手指（多指各自一个 pointerId）逐个抬起。
     * 关闭面板 / 切注入目标前必须调：DOWN 已经发给下游，不补 UP 就会让 App 认为普通键一直按着。
     * 修饰键的 releaseKey 是空操作（它的 UP 在 toggleLock 里发过），重复调用也安全。
     */
    private void releasePressedKeys(Panel p, String why) {
        if (p.pressedById.isEmpty()) return;
        List<Key> keys = new ArrayList<>(p.pressedById.values());
        p.pressedById.clear();
        p.invalidate();
        for (Key k : keys) {
            Log.i(TAG, "vk: release label=" + k.label + " code=" + k.code + " why=" + why);
            releaseKey(k);
        }
    }

    /**
     * 锁定式修饰键：按一次开（发自己的 DOWN），再按一次关（发自己的 UP）。
     * 为什么修饰键要发自己的 DOWN/UP：guest 侧靠 KEYCODE_CTRL_LEFT 这类事件维护
     * "某个 Shift/Ctrl 物理键被按住" 的状态，只给字母带 meta 而不发修饰键事件，
     * 部分控件（滑动手势、组合键菜单）收不到。
     */
    private void toggleLock(Key k) {
        boolean on;
        if (k.code == KeyEvent.KEYCODE_CTRL_LEFT) {
            ctrl = !ctrl;
            on = ctrl;
        } else if (k.code == KeyEvent.KEYCODE_ALT_LEFT) {
            alt = !alt;
            on = alt;
        } else {
            shift = !shift;
            on = shift;
        }
        // meta 在切换**之后**取：按下时带自己的 LEFT_ON，抬起时已经不含自己（和真实按键一致）
        int m = meta();
        send(k.code, on, m);
        if (panel != null) panel.invalidate();
        Log.i(TAG, "vk: lock label=" + k.label + " on=" + (on ? 1 : 0)
                + " meta=0x" + Integer.toHexString(m) + " target=" + targetName());
    }

    /** 唯一的下游分叉：guest 虚拟屏 / 宿主 Activity。 */
    private void send(int code, boolean down, int m) {
        if (target == TARGET_HOST) {
            sendHost(code, down, m);
            return;
        }
        MacWindow w = desktop.keyTargetWindow();
        VirtualAppDisplay g = desktop.guestOf(w);
        if (g == null) {
            Log.i(TAG, "vk: key=guest-skip code=" + code + " down=" + (down ? 1 : 0)
                    + " reason=no-guest");
            if (panel != null) panel.invalidate();      // 让"没有 guest 窗口"提示亮起来
            return;
        }
        // 文案里刻意保留"键盘→guest"：和物理键盘转发那条日志用同一条 grep 对账
        Log.i(TAG, "vk: 键盘→guest win=" + w.title + " code=" + code + " down=" + (down ? 1 : 0)
                + " meta=0x" + Integer.toHexString(m) + " keyMode=" + g.keyMode()
                + " display=" + g.displayId());
        g.keyEvent(down, code, m);
    }

    /**
     * 宿主目标：**直接调 Activity 的按键入口**，和物理键盘到宿主后的第一跳完全相同
     * （MainActivity.dispatchKeyEvent → ScreenshotTool.isHotkey / handleSearchKey /
     * handlePanelKey → DesktopView.handleDesktopKey）。
     *
     * <p>为什么不是直接调 {@code desktop.handleDesktopKey}：Ctrl+Alt+Q 的判定写在
     * MainActivity.dispatchKeyEvent 里（截图要先于"转发给 guest"吃掉），只调 handleDesktopKey
     * 会绕过它，虚拟键盘就永远测不出截图链路——而"没有物理键盘时验证快捷键"正是本面板的目的。
     *
     * <p>注意：这里不是把按键塞回系统输入队列，所以**不依赖真实输入焦点**；能证明的是
     * "按键到达宿主后代码链路正确"，不能证明"系统会把物理按键派给宿主"（焦点仍可能被 guest 屏抢走）。
     */
    private void sendHost(int code, boolean down, int m) {
        long t = SystemClock.uptimeMillis();
        KeyEvent e = new KeyEvent(t, t,
                down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, code, 0, m);
        boolean handled = activity.dispatchKeyEvent(e);
        Log.i(TAG, "vk: host-key code=" + code + " down=" + (down ? 1 : 0)
                + " meta=0x" + Integer.toHexString(m)
                + " hotkey=" + (ScreenshotTool.isHotkey(e) ? 1 : 0)
                + " handled=" + (handled ? 1 : 0));
        // 截图选区层也是 addTopLayer，且比面板更晚加入 → 压在面板之上，会把面板的触摸全吃掉。
        // 快捷键真的触发了截图就主动收起面板，否则用户看到的是"面板点了没反应"。
        if (panel != null && snip != null && snip.active()) {
            Log.i(TAG, "vk: panel=0 reason=snip-active");
            toggle(false);
        }
    }

    // ------------------------------------------------------------------ 自检

    /**
     * 自检：Ctrl 按下 → Alt 按下 → 按 Q → 全部抬起（走 target=host 真实链路）。
     * 全靠定时器驱动，不需要物理键盘；命中截图快捷键时日志里会出现
     * {@code 截图: 开始/冻结 reason=hotkey}，可据此断言快捷键分支可达。
     */
    void selfTest() {
        toggle(true);                       // 面板可见才能肉眼同时验证
        setTarget("host");                  // 自检目标是宿主快捷键，强制切到 host
        final Key kCtrl = keyFor(KeyEvent.KEYCODE_CTRL_LEFT);
        final Key kAlt = keyFor(KeyEvent.KEYCODE_ALT_LEFT);
        final Key kQ = keyFor(KeyEvent.KEYCODE_Q);
        Log.i(TAG, "vk: selftest start target=" + targetName()
                + " ctrl=" + (kCtrl == null ? "null" : "ok")
                + " alt=" + (kAlt == null ? "null" : "ok")
                + " q=" + (kQ == null ? "null" : "ok"));
        if (kCtrl == null || kAlt == null || kQ == null) return;
        sentDown.clear();
        // 序列：Ctrl↓、Alt↓、Q↓、Q↑、Alt↑、Ctrl↑（修饰键出现两次 = 切两次 = 开/关）
        runSelfTestStep(new Key[]{kCtrl, kAlt, kQ, kQ, kAlt, kCtrl}, 0);
    }

    /**
     * 自检的一步：**串行**跑（每一步在回调里排下一步）。
     * 为什么不能一次性把所有步都 postDelayed 出去：同一个键的"按下/抬起"会被排成
     * 两个独立的定时任务，先到的那个看到"还没按下"就又按一次——实测表现为
     * Q 在 Ctrl 之后立刻被按下（而且当时 Alt 还没生效），整串时序全乱。
     */
    private void runSelfTestStep(final Key[] seq, final int i) {
        if (i >= seq.length) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    boolean active = snip != null && snip.active();
                    Log.i(TAG, "vk: selftest keys-done snip=" + (active ? 1 : 0));
                    if (active) {
                        // 快捷键命中会留下截图选区层（它压在面板之上会吞掉面板触摸）：
                        // 用 Esc 走一遍真实的取消路径，把状态复原
                        sendHost(KeyEvent.KEYCODE_ESCAPE, true, 0);
                        sendHost(KeyEvent.KEYCODE_ESCAPE, false, 0);
                    }
                    Log.i(TAG, "vk: selftest done");
                }
            }, 250L);
            return;
        }
        final Key k = seq[i];
        if (k.isLockModifier()) {
            pressKey(k);                    // 锁定键：一次点击 = 一次切换
        } else if (!sentDown.remove(k)) {
            sentDown.add(k);
            pressKey(k);
        } else {
            releaseKey(k);
        }
        // 间隔 120ms：截图走 PixelCopy 异步（冻结要一帧以上），太快看不出"按 Q 时修饰键已生效"
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                runSelfTestStep(seq, i + 1);
            }
        }, 120L);
    }

    /** selftest 里已经按下、还没抬起的键（同一个 Key 出现两次就变成抬起）。 */
    private final List<Key> sentDown = new ArrayList<>();

    // ------------------------------------------------------------------ 面板

    /**
     * 键盘面板 View：尺寸 = 卡片尺寸，绘制与命中用**同一批** {@link RectF}。
     * 卡片外的触摸根本不会进到这里（FrameLayout 按 View 边界分派），所以不需要转发。
     */
    private final class Panel extends View {

        private final List<RectF> rects = new ArrayList<>();
        private final List<Key> defs = new ArrayList<>();
        private final RectF closeRect = new RectF();
        private final RectF guestPill = new RectF();
        private final RectF hostPill = new RectF();
        /**
         * 每根手指各自按着哪个键（pointerId → Key）。
         * 为什么不能只存一个 Key：两拇指同时打字时第二根手指落下是 ACTION_POINTER_DOWN，
         * 只认 ACTION_DOWN 会把它整条事件静默吞掉（连 press 日志都没有），
         * 而本仓的判据是"只认日志"——丢键会直接污染"这个 App 收不到 x 键"的结论。
         */
        private final HashMap<Integer, Key> pressedById = new HashMap<>();
        /** 几何只记一次（尺寸变了才重记），避免每帧刷日志。 */
        private int loggedW = -1, loggedH = -1;

        Panel(Activity c) {
            super(c);
            setClickable(true);          // 只有卡片范围内的触摸归它，卡片外由 DesktopView 收
            setFocusable(false);         // 不抢焦点：宿主的按键入口在 Activity，不靠 View 焦点
        }

        // -------------------------------------------------------- 布局（视觉矩形 == 命中矩形）

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            layoutKeys(w, h);
        }

        private void layoutKeys(int w, int h) {
            rects.clear();
            defs.clear();
            if (w <= 0 || h <= 0) return;
            float pad = ui.dp(PAD_DP), gap = ui.dp(GAP_DP);
            float rowsTop = pad + ui.dp(HEADER_DP) + gap;
            float rowH = (h - rowsTop - pad - gap * (ROWS.length - 1)) / ROWS.length;
            // 权重 1 = 十分之一内容宽：前三行宽度一致，键帽大小才不会一行一个样
            float unit = (w - pad * 2f - gap * 9f) / 10f;
            float y = rowsTop;
            for (Key[] row : ROWS) {
                float sum = 0f;
                for (Key k : row) sum += k.weight;
                float rowW = unit * sum + gap * (row.length - 1);
                float x = pad + (w - pad * 2f - rowW) / 2f;   // 少于 10 键的行居中（QWERTY 阶梯）
                for (Key k : row) {
                    float kw = unit * k.weight;
                    rects.add(new RectF(x, y, x + kw, y + rowH));
                    defs.add(k);
                    x += kw + gap;
                }
                y += rowH + gap;
            }
            layoutHeader(w, pad, gap);
        }

        private void layoutHeader(int w, float pad, float gap) {
            float top = pad, bot = pad + ui.dp(HEADER_DP);
            float cy = (top + bot) / 2f;
            float s = Math.min(ui.dp(18f), bot - top + ui.dp(6f));    // 关闭按钮：正方形
            closeRect.set(w - pad - s, cy - s / 2f, w - pad, cy + s / 2f);
            float hostW = textW("host", 9f) + ui.dp(14f);
            hostPill.set(closeRect.left - gap - hostW, top, closeRect.left - gap, bot);
            float guestW = textW("guest", 9f) + ui.dp(14f);
            guestPill.set(hostPill.left - gap - guestW, top, hostPill.left - gap, bot);
        }

        private float textW(String s, float sp) {
            ui.text.setTypeface(ui.medium);
            ui.text.setTextSize(sp * ui.d);
            return ui.text.measureText(s);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            int w = r - l, h = b - t;
            if (w == loggedW && h == loggedH) return;
            loggedW = w;
            loggedH = h;
            // 验收用：面板到底在哪儿、多大（不靠截图推断）
            Log.i(TAG, "vk: panel-geom l=" + l + " t=" + t + " w=" + w + " h=" + h
                    + " rootW=" + root.getWidth() + " rootH=" + root.getHeight()
                    + " target=" + targetName());
        }

        // -------------------------------------------------------- 命中

        private Key keyAt(float x, float y) {
            int i = indexAt(x, y);
            return i < 0 ? null : defs.get(i);
        }

        private int indexAt(float x, float y) {
            for (int i = 0; i < rects.size(); i++) {
                if (rects.get(i).contains(x, y)) return i;
            }
            return -1;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int idx = e.getActionIndex();
                    int id = e.getPointerId(idx);
                    float x = e.getX(idx), y = e.getY(idx);
                    // 标题栏三块只认第一根手指：第二根手指误落到标题栏时不该改目标/关面板
                    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        if (closeRect.contains(x, y)) {
                            toggle(false);
                            return true;
                        }
                        if (guestPill.contains(x, y)) {
                            setTarget("guest");
                            return true;
                        }
                        if (hostPill.contains(x, y)) {
                            setTarget("host");
                            return true;
                        }
                    }
                    Key k = keyAt(x, y);
                    if (k == null) return true;      // 键缝：吃掉，别漏到桌面
                    pressedById.put(id, k);
                    invalidate();
                    // 验收用：命中的键矩形原样打出来（视觉矩形 == 命中矩形的直接证据）
                    RectF r = rects.get(indexAt(x, y));
                    Log.i(TAG, "vk: press label=" + k.label + " code=" + k.code + " id=" + id
                            + " x=" + Math.round(x) + " y=" + Math.round(y)
                            + " rect=" + Math.round(r.left) + "," + Math.round(r.top) + ","
                            + Math.round(r.right) + "," + Math.round(r.bottom)
                            + " target=" + targetName());
                    pressKey(k);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP: {
                    int idx = e.getActionIndex();
                    int id = e.getPointerId(idx);
                    Key k = pressedById.remove(id);
                    invalidate();
                    if (k != null) {
                        Log.i(TAG, "vk: release label=" + k.label + " code=" + k.code
                                + " id=" + id + " target=" + targetName());
                        releaseKey(k);
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    // 系统收回手势：没有逐指 UP 可等，直接全抬，避免卡在按下态
                    releasePressedKeys(this, "cancel");
                    return true;
                }
                default:
                    return true;
            }
        }

        // -------------------------------------------------------- 绘制

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (rects.isEmpty()) return;
            // 卡片本体铺满整个 View：这就是命中区，不存在"命中比视觉大"的余量
            ui.roundRect(c, 0f, 0f, w, h, ui.dp(CARD_RADIUS_DP), 0xF41A1A22);
            drawHeader(c, w);
            for (int i = 0; i < rects.size(); i++) drawKey(c, rects.get(i), defs.get(i));
        }

        private void drawHeader(Canvas c, int w) {
            float pad = ui.dp(PAD_DP);
            float base = pad + ui.dp(HEADER_DP) / 2f + ui.dp(3.4f);
            ui.label(c, "虚拟键盘", pad + ui.dp(2f), base, 10f, 0xFFEDEDF2,
                    ui.medium, Paint.Align.LEFT);
            float tx = pad + ui.dp(2f) + textW("虚拟键盘", 10f) + ui.dp(8f);
            boolean noGuest = target == TARGET_GUEST
                    && desktop.guestOf(desktop.keyTargetWindow()) == null;
            if (noGuest) {
                // 没有 guest 窗口时把"为什么敲不动"直接写在面板上，省得去翻日志
                ui.label(c, "没有 guest 窗口", tx, base, 9f, 0xFFFF8A65,
                        ui.medium, Paint.Align.LEFT);
            } else {
                ui.label(c, "target=" + targetName(), tx, base, 9f, 0x99FFFFFF,
                        ui.medium, Paint.Align.LEFT);
            }
            drawPill(c, guestPill, "guest", target == TARGET_GUEST);
            drawPill(c, hostPill, "host", target == TARGET_HOST);
            ui.label(c, "×", closeRect.centerX(), closeRect.centerY() + ui.dp(4f), 11f,
                    0xFFB9B9C6, ui.medium, Paint.Align.CENTER);
            ui.fill.setShader(null);
            ui.fill.setColor(0x22FFFFFF);
            c.drawRect(pad, pad + ui.dp(HEADER_DP) + ui.dp(1.5f), w - pad,
                    pad + ui.dp(HEADER_DP) + ui.dp(2f), ui.fill);
        }

        private void drawPill(Canvas c, RectF r, String label, boolean on) {
            ui.roundRect(c, r, r.height() / 2f, on ? 0xFF3A6BE0 : 0x33FFFFFF);
            ui.label(c, label, r.centerX(), r.centerY() + ui.dp(3.2f), 9f,
                    on ? 0xFFFFFFFF : 0xCCFFFFFF, ui.medium, Paint.Align.CENTER);
        }

        private void drawKey(Canvas c, RectF r, Key k) {
            boolean locked = isLocked(k);
            boolean down = pressedById.containsValue(k);
            int bg = locked ? 0xFF3A6BE0 : (down ? 0xFF4C4C5A : 0xFF2A2A33);
            ui.roundRect(c, r, ui.dp(5f), bg);
            ui.label(c, k.label, r.centerX(), r.centerY() + ui.dp(3.6f), 10f,
                    locked || down ? 0xFFFFFFFF : 0xFFDCDCE6, ui.medium, Paint.Align.CENTER);
        }
    }
}
