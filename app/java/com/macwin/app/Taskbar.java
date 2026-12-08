package com.macwin.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Windows 风格任务栏：底部整条 + 开始按钮 + 运行中窗口按钮 + 右下角托盘。
 * 高度极小（20 / 13 / 9 dp 三档，最矮约 27px），开始菜单是磁贴网格。
 */
final class Taskbar {

    static final float[] SIZES_DP = {20f, 13f, 9f};
    /** 内容矩形（bar 去掉底部防误触带）；按钮/时钟/托盘都用它 */
    final RectF content = new RectF();
    /** HyperOS AntiMistakeTouchView 占的物理底部高度，实测 20px */
    float deadBand = 20f;   // 由 DesktopView 按 dp 设置
    static final String[] SIZE_NAMES = {"标准 20dp", "紧凑 13dp", "极小 9dp"};
    private static final int COLS = 5;
    private static final String TAG_BAR = "MacDesk";
    /** 设备页签的行高（30dp：两行文字 + 右侧动作，手指点得到）。 */
    private static final float ROW_H_DP = 30f;

    static final int HIT_NONE = 0;
    static final int HIT_START = 1;
    static final int HIT_WINDOW = 2;
    static final int HIT_TRAY = 3;
    static final int HIT_CLOCK = 4;
    static final int HIT_MENU_TILE = 5;
    static final int HIT_MENU_BLANK = 7;
    static final int HIT_MENU_SEARCH = 8;   // 开始菜单顶部的搜索框
    static final int HIT_MENU_TAB = 9;      // 菜单顶部「应用 | 设备」页签（hitTab 指出是哪一个）
    static final int HIT_MENU_DEVICE_ROW = 10;   // 设备页签里的一行（hitDeviceRow = 序号）
    static final int HIT_MENU_DEVICE_TILE = 11;  // 设备页签里展开后的 App 格子（hitDeviceApp = 序号）

    /** 开始菜单的两页：应用网格 / 设备列表。 */
    static final int TAB_APPS = 0;
    static final int TAB_DEVICES = 1;

    private final Ui ui;
    int sizeIndex = 1;                     // 默认"紧凑"

    final RectF bar = new RectF();
    final RectF startBtn = new RectF();
    final RectF trayBtn = new RectF();
    final RectF clockR = new RectF();
    /** 任务栏按钮的**稳定顺序**：拖动重排只改这里，不跟着焦点/创建时间跳。 */
    final java.util.List<MacWindow> order = new java.util.ArrayList<>();
    /** 被"固定"的窗口（排在最左，且重排时不被挪走）。 */
    final java.util.Set<MacWindow> pinned = new java.util.HashSet<>();

    // ---- 持久化：按"窗口稳定标识"记顺序与固定集合，重启后恢复（不按对象引用）
    /** 持久化的顺序（key 见 {@link #keyOf(MacWindow)}）。 */
    final java.util.List<String> orderKeys = new java.util.ArrayList<>();
    /** 持久化的固定集合。 */
    final java.util.Set<String> pinnedKeys = new java.util.HashSet<>();
    /** 顺序/固定集合变了就回调（DesktopView 注入 → 写盘）。 */
    Runnable onPersist;
    private final java.util.List<String> lastOrderKeys = new java.util.ArrayList<>();
    private final java.util.Set<String> lastPinnedKeys = new java.util.HashSet<>();

    /** 窗口的稳定标识：客人窗口用包名（带 userId，兼容应用分身），内置窗口用标题。 */
    static String keyOf(MacWindow w) {
        if (w == null) return "";
        String id = (w.pkg != null && !w.pkg.isEmpty()) ? w.pkg : "title:" + w.title;
        if (w.userId > 0) id = id + "@" + w.userId;
        return id;
    }

    /**
     * 顺序/固定集合有变化才回调写盘（每帧都会调用，所以比较要便宜：
     * 直接比列表内容，不在每帧拼字符串）。
     */
    private void persistIfChanged() {
        if (orderKeys.equals(lastOrderKeys) && pinnedKeys.equals(lastPinnedKeys)) return;
        lastOrderKeys.clear();
        lastOrderKeys.addAll(orderKeys);
        lastPinnedKeys.clear();
        lastPinnedKeys.addAll(pinnedKeys);
        if (onPersist != null) onPersist.run();
    }
    final RectF menu = new RectF();
    /** 开始菜单顶部的搜索框（点它唤起输入法）。 */
    final RectF searchBox = new RectF();
    /** 当前搜索词（由 DesktopView 写，只用于绘制）。 */
    String searchText = "";
    /** 菜单顶部「应用 | 设备」两个页签的矩形（layout 写，绘制/命中读）。 */
    final RectF tabApps = new RectF();
    final RectF tabDevices = new RectF();
    /** 当前页签（{@link #TAB_APPS}/{@link #TAB_DEVICES}）。 */
    int tab = TAB_APPS;
    /**
     * 设备页签的行（由 DesktopView 每帧构建：本机 + 已保存目标 + 添加，或某台设备的 App 列表）。
     *
     * <p>为什么由 DesktopView 给：列表内容属于设备注册表，Taskbar 只认几何与像素；
     * 反过来让 Taskbar 依赖注册表，会把"菜单怎么画"和"设备怎么连"绑死。
     */
    java.util.List<com.macwin.app.device.DeviceMenuRow> deviceRows =
            java.util.Collections.emptyList();
    /**
     * 展开某台远端设备后的 App 网格（由 DesktopView 每帧写）。
     *
     * <p>与 {@link #deviceRows} 分工：行负责「‹ 返回设备」、USB 分区、连接状态这些**文字行**；
     * App 用网格（与开始菜单的 app 页同一套 cell/图标框/标签行）。空表 = 这家设备还没有 App，
     * 空态说明仍由一行 {@code KIND_NOTE} 给出。
     */
    java.util.List<com.macwin.app.device.RemoteApp> deviceApps =
            java.util.Collections.emptyList();
    /** 设备行的行高与列表区顶部（layout 写）。 */
    private float rowH = 1f, listTop;
    /** 最近一次命中的页签 / 设备行序号（-1 = 没有）。 */
    int hitTab = -1;
    int hitDeviceRow = -1;
    int hitDeviceApp = -1;
    /** 命中的那一行里，点击是否落在右侧动作按钮上（连接/断开）。 */
    boolean hitDeviceAction;
    /** 设备行右侧动作按钮的矩形（上一帧绘制时记录，命中测试用它 —— 与任务栏按钮同一个“上一帧几何”约定）。 */
    private final java.util.Map<Integer, RectF> deviceActionRects = new java.util.HashMap<>();
    /** 运行中窗口 → 任务栏按钮（最小化动画也飞向它） */
    final Map<MacWindow, RectF> buttons = new IdentityHashMap<>();

    boolean menuOpen;
    float menuScroll;
    private float maxScroll;

    // 布局结果
    private float tileW, tileH, gridTop, gridH;

    // 指针位置（由 DesktopView 每帧写入，用于悬停高亮）
    private float px = -1f, py = -1f;
    private boolean pointerActive;

    void pointer(float x, float y, boolean active) {
        px = x;
        py = y;
        pointerActive = active;
    }

    private boolean over(RectF r) {
        return pointerActive && r != null && r.contains(px, py);
    }

    // 命中结果（供 DesktopView 读取）
    MacWindow hitWindow;
    int hitIndex = -1;

    Taskbar(Ui ui) {
        this.ui = ui;
    }

    float height() {
        return ui.dp(SIZES_DP[sizeIndex]);
    }

    void cycleSize() {
        sizeIndex = (sizeIndex + 1) % SIZES_DP.length;
    }

    // ---------------------------------------------------------------- 布局

    void layout(int w, int h, float insL, float insR, float insB,
                List<MacWindow> windows, List<AppCatalog.App> apps) {
        float bh = height();
        // bar 贴屏幕真底边；但 HyperOS 的 AntiMistakeTouchView 压在物理最底 ~20px，
        // 手指落在那条带上会被厂商防误触吃掉。所以：底边不让位（视觉上仍然贴底），
        // 只把**可点内容**整体上移 deadBand，落在带子之上。
        bar.set(0, h - insB - bh - deadBand, w, h - insB);
        content.set(bar.left, bar.top, bar.right, bar.bottom - deadBand);

        float ch = content.height();
        float pad = Math.max(1f, ui.dp(1.5f));
        float btn = Math.max(ui.dp(6f), ch - pad * 2f);
        startBtn.set(ui.dp(3f), content.top + pad, ui.dp(3f) + btn, content.top + pad + btn);

        float rpad = ui.dp(5f);
        trayBtn.set(w - insR - rpad - btn, content.top + pad,
                w - insR - rpad, content.top + pad + btn);
        clockR.set(trayBtn.left - ui.dp(2f) - ui.dp(44f), content.top,
                trayBtn.left - ui.dp(2f), content.bottom);

        // 运行中窗口的按钮：顺序由 order 决定（用户拖动可重排；固定项永远在最左）。
        // 这样点窗口、切焦点都不会让按钮"跳位置"。
        buttons.clear();
        java.util.List<MacWindow> live = new java.util.ArrayList<>();
        for (MacWindow w0 : windows) if (!w0.closing && !w0.suspended) live.add(w0);
        order.retainAll(live);
        // 恢复持久化的"固定到任务栏"状态
        pinned.retainAll(live);
        for (MacWindow w0 : live) {
            if (pinnedKeys.contains(keyOf(w0))) pinned.add(w0);
        }
        // 新窗口：**先按持久化顺序**插入（重启后按钮位置不变），没记录过的再按创建时间补末尾
        java.util.List<MacWindow> fresh = new java.util.ArrayList<>();
        for (MacWindow w0 : live) if (!order.contains(w0)) fresh.add(w0);
        java.util.Collections.sort(fresh, new java.util.Comparator<MacWindow>() {
            @Override
            public int compare(MacWindow a, MacWindow b) {
                int ia = orderKeys.indexOf(keyOf(a));
                int ib = orderKeys.indexOf(keyOf(b));
                if (ia < 0) ia = Integer.MAX_VALUE;
                if (ib < 0) ib = Integer.MAX_VALUE;
                if (ia != ib) return ia < ib ? -1 : 1;
                return a.createdSeq - b.createdSeq;
            }
        });
        order.addAll(fresh);

        // 同步持久化快照：**顺序**跟当前窗口走（按钮只对开着的窗口有意义）；
        // **固定集合**是粘性的 —— 窗口关掉再打开，固定状态要还在，所以不在这里重建。
        orderKeys.clear();
        for (MacWindow w0 : order) orderKeys.add(keyOf(w0));
        persistIfChanged();
        // 固定的排前面（各自保持相对顺序）
        java.util.List<MacWindow> sorted = new java.util.ArrayList<>();
        for (MacWindow w0 : order) if (pinned.contains(w0)) sorted.add(w0);
        for (MacWindow w0 : order) if (!pinned.contains(w0)) sorted.add(w0);

        float x = startBtn.right + ui.dp(5f);
        float maxRight = clockR.left - ui.dp(4f);
        float bh2 = Math.max(ui.dp(5f), bh - ui.dp(5f));
        ui.text.setTypeface(ui.regular);
        ui.text.setTextSize(ui.dp(9.5f));
        boolean showText = bh >= ui.dp(13f);
        for (MacWindow win : sorted) {
            float tw = showText ? Math.min(ui.dp(104f), ui.text.measureText(win.title)) : 0f;
            float bw = ui.dp(3f) + bh2 + (tw > 0f ? ui.dp(4f) + tw : 0f) + ui.dp(5f);
            if (x + bw > maxRight) break;
            buttons.put(win, new RectF(x, content.top + ui.dp(1.5f),
                    x + bw, content.bottom - ui.dp(1.5f)));
            x += bw + ui.dp(2f);
        }
        // 放不下的窗口不再显示按钮（按钮区域被 clockR 之前的空间限制）

        // 开始菜单
        float mw = Math.min(ui.dp(300f), w - ui.dp(16f));
        tileW = (mw - ui.dp(8f)) / COLS;
        tileH = ui.dp(44f);
        // 顶部两个页签（应用 / 设备）占一行：搜索框与网格整体下移 dp(16f)，
        // 应用页的其余几何（磁贴尺寸/列数/滚动）一行未改。
        float tabH = ui.dp(16f);
        rowH = ui.dp(ROW_H_DP);
        int mrows = apps == null ? 1 : Math.max(1, (apps.size() + COLS - 1) / COLS);
        int drowss = tab == TAB_DEVICES
                ? Math.max(1, deviceRows.size())
                : 0;
        // 设备页签里，展开的 App 用与本机开始菜单**同一套**格子（tileW/tileH/COLS）：
        // 文字行在上，App 网格紧接在下面，两者共用同一个滚动偏移。
        int deviceAppRows = tab == TAB_DEVICES ? (deviceApps.size() + COLS - 1) / COLS : 0;
        float listH = tab == TAB_DEVICES
                ? drowss * rowH + deviceAppRows * tileH
                : mrows * tileH;
        float mh = Math.min(ui.dp(25f) + tabH + listH + ui.dp(7f),
                h - bar.height() - ui.dp(26f));
        menu.set(ui.dp(6f) + insL, bar.top - ui.dp(5f) - mh,
                ui.dp(6f) + insL + mw, bar.top - ui.dp(5f));
        float tx0 = menu.left + ui.dp(4f), tx1 = menu.right - ui.dp(4f);
        float tcy = menu.top + ui.dp(3f);
        tabApps.set(tx0, tcy, tx0 + (tx1 - tx0) / 2f - 1f, tcy + tabH);
        tabDevices.set(tabApps.right + 2f, tcy, tx1, tcy + tabH);
        searchBox.set(menu.left + ui.dp(7f), menu.top + ui.dp(5f) + tabH,
                menu.right - ui.dp(7f), menu.top + ui.dp(20f) + tabH);
        gridTop = menu.top + ui.dp(25f) + tabH;
        listTop = gridTop;
        gridH = menu.bottom - ui.dp(8f) - gridTop;
        if (tab == TAB_DEVICES) {
            maxScroll = Math.max(0f, deviceRows.size() * rowH + deviceAppRows * tileH - gridH);
        } else if (apps != null) {
            int rows = (apps.size() + COLS - 1) / COLS;
            maxScroll = Math.max(0f, rows * tileH - gridH);
        }
        menuScroll = Math.max(0f, Math.min(menuScroll, maxScroll));

    }

    /**
     * 拖动重排：把 {@code win} 挪到指针横坐标命中的那个按钮之前/之后（手机任务栏那种手感）。
     * 固定项不参与重排（它们永远在前，用户明确固定过）。
     */
    void dragTo(MacWindow win, float x) {
        if (win == null || pinned.contains(win)) return;
        int cur = order.indexOf(win);
        if (cur < 0) return;
        // 找指针压住的那个按钮（buttons 是上一帧的布局），命中就**交换** ——
        // 语义可预期：拖过一格换一格，不会因为"插到谁前面"的边界判断来回抖。
        for (MacWindow o : order) {
            if (o == win) continue;
            RectF r = buttons.get(o);
            if (r == null || !r.contains(x, r.centerY())) continue;
            int tgt = order.indexOf(o);
            if (tgt < 0 || tgt == cur) return;
            java.util.Collections.swap(order, cur, tgt);
            android.util.Log.i(TAG_BAR, "任务栏顺序 a=" + cur + " b=" + tgt + " -> " + names());
            return;
        }
    }

    /** 固定/取消固定某个窗口（同时更新持久化集合）。面板与调试入口都走这里。 */
    void setPinned(MacWindow w, boolean on) {
        if (w == null) return;
        String k = keyOf(w);
        if (on) {
            pinned.add(w);
            pinnedKeys.add(k);
        } else {
            pinned.remove(w);
            pinnedKeys.remove(k);
        }
        persistIfChanged();
    }

    /** 当前按钮顺序（日志/调试用）。 */
    String names() {
        StringBuilder sb = new StringBuilder();
        for (MacWindow w : order) sb.append(w.title).append(w.focused ? "*" : "").append(' ');
        return sb.toString().trim();
    }

    // ---------------------------------------------------------------- 命中

    int hit(float x, float y, List<AppCatalog.App> apps) {
        hitWindow = null;
        hitIndex = -1;
        hitTab = -1;
        hitDeviceRow = -1;
        hitDeviceApp = -1;
        hitDeviceAction = false;

        if (menuOpen && tabApps.contains(x, y)) {
            hitTab = TAB_APPS;
            return HIT_MENU_TAB;
        }
        if (menuOpen && tabDevices.contains(x, y)) {
            hitTab = TAB_DEVICES;
            return HIT_MENU_TAB;
        }
        if (menuOpen && tab == TAB_APPS && searchBox.contains(x, y)) {
            return HIT_MENU_SEARCH;
        }
        if (menuOpen && menu.contains(x, y)) {
            if (tab == TAB_DEVICES) {
                int r = deviceRowAt(x, y);
                if (r >= 0) {
                    hitDeviceRow = r;
                    return HIT_MENU_DEVICE_ROW;
                }
                int a = deviceAppAt(x, y);
                if (a >= 0) {
                    hitDeviceApp = a;
                    return HIT_MENU_DEVICE_TILE;
                }
                return HIT_MENU_BLANK;
            }
            int idx = tileAt(x, y);
            if (idx >= 0 && apps != null && idx < apps.size()) {
                hitIndex = idx;
                return HIT_MENU_TILE;
            }
            return HIT_MENU_BLANK;
        }
        if (y < bar.top) return HIT_NONE;
        // 底部防误触带里的事件可能压根不来；真来了也允许就近命中（把 y 折到内容区）
        if (y > content.bottom) {
            for (Map.Entry<MacWindow, RectF> e : buttons.entrySet()) {
                if (x >= e.getValue().left && x <= e.getValue().right) {
                    hitWindow = e.getKey();
                    return HIT_WINDOW;
                }
            }
            if (x <= startBtn.right + ui.dp(4f)) return HIT_START;
            if (x >= trayBtn.left - ui.dp(4f)) return HIT_TRAY;
            return HIT_CLOCK;
        }

        if (startBtn.contains(x, y)) return HIT_START;
        if (trayBtn.contains(x, y)) return HIT_TRAY;
        if (clockR.contains(x, y)) return HIT_CLOCK;
        for (Map.Entry<MacWindow, RectF> e : buttons.entrySet()) {
            if (e.getValue().contains(x, y)) {
                hitWindow = e.getKey();
                return HIT_WINDOW;
            }
        }
        // 点空白任务栏 = 收起菜单
        return HIT_CLOCK;
    }

    /** 磁贴序号（考虑滚动），-1 = 没点到磁贴。 */
    int tileAt(float x, float y) {
        if (y < gridTop || y > gridTop + gridH) return -1;
        float lx = x - menu.left - ui.dp(4f);
        if (lx < 0) return -1;
        int col = (int) (lx / tileW);
        if (col < 0 || col >= COLS) return -1;
        float ly = y - gridTop + menuScroll;
        int row = (int) (ly / tileH);
        if (row < 0) return -1;
        return row * COLS + col;
    }

    boolean scrollMenu(float dy) {
        float before = menuScroll;
        menuScroll = Math.max(0f, Math.min(menuScroll + dy, maxScroll));
        return Math.abs(menuScroll - before) > 0.5f;
    }

    /** 设备页签里文字行占的高度（展开设备时 = 「‹ 返回设备」+ 可能的空态说明行）。 */
    private float deviceRowsH() {
        return deviceRows.size() * rowH;
    }

    /** 设备页签里的行序号（考虑滚动），-1 = 没点到行（网格区不属于行）。 */
    int deviceRowAt(float x, float y) {
        if (y < listTop || y > listTop + gridH) return -1;
        if (x < menu.left + ui.dp(4f) || x > menu.right - ui.dp(4f)) return -1;
        float ly = y - listTop + menuScroll;
        if (ly < 0 || ly >= deviceRowsH()) return -1;
        int row = (int) (ly / rowH);
        if (row < 0 || row >= deviceRows.size()) return -1;
        RectF action = deviceActionRects.get(row);
        hitDeviceAction = action != null && action.contains(x, y);
        return row;
    }

    /**
     * 设备页签里第 {@code index} 个 App 格子的矩形（= 绘制用的格子，命中用同一份）。
     *
     * <p>格子与本机开始菜单完全相同：起点 {@code menu.left + 4dp}、宽 {@link #tileW}、
     * 高 {@link #tileH}、每行 {@link #COLS} 个；y 从文字行下方开始，跟着同一个 {@link #menuScroll}。
     */
    RectF deviceAppRect(int index) {
        int row = index / COLS, col = index % COLS;
        float tx = menu.left + ui.dp(4f) + col * tileW;
        float ty = listTop + deviceRowsH() - menuScroll + row * tileH;
        return new RectF(tx, ty, tx + tileW, ty + tileH);
    }

    /** 设备页签里命中的 App 格子序号（-1 = 没命中）。视觉矩形 == 命中矩形：直接扫同一份 {@link #deviceAppRect}。 */
    int deviceAppAt(float x, float y) {
        if (y < listTop || y > listTop + gridH) return -1;
        for (int i = 0; i < deviceApps.size(); i++) {
            if (deviceAppRect(i).contains(x, y)) return i;
        }
        return -1;
    }

    boolean menuCanScroll() {
        return maxScroll > 1f;
    }

    // ---------------------------------------------------------------- 绘制

    void draw(Canvas c, List<MacWindow> windows, List<AppCatalog.App> apps, MacWindow active,
              String clock, String shizuku, String gpu, float fps, boolean animating) {
        drawBar(c, windows, active, clock, shizuku);
        if (menuOpen) drawMenu(c, apps);
    }

    private void drawBar(Canvas c, List<MacWindow> windows, MacWindow active,
                         String clock, String shizuku) {
        ui.fill.setShader(null);
        ui.fill.setColor(0xF0121216);
        c.drawRect(bar, ui.fill);
        // 底部让位带：不画成空白，而是向下渐隐的阴影，
        // 让人眼把上沿那条当作"任务栏本体"，下面读成它的下沿投影（整体仍然贴底）
        if (bar.bottom > content.bottom) {
            ui.vGradient(c, bar.left, content.bottom, bar.right, bar.bottom,
                    0x30000000, 0x00000000);
        }
        ui.fill.setColor(0x1FFFFFFF);
        c.drawRect(bar.left, bar.top, bar.right, bar.top + Math.max(1f, ui.dp(0.7f)), ui.fill);

        // 开始按钮：四个方块（Windows 徽标）
        if (over(startBtn)) {
            ui.fill.setShader(null);
            ui.fill.setColor(0x33FFFFFF);
            c.drawRoundRect(startBtn, ui.dp(3f), ui.dp(3f), ui.fill);
        }
        drawStartGlyph(c, startBtn);

        // 窗口按钮
        for (Map.Entry<MacWindow, RectF> e : buttons.entrySet()) {
            MacWindow w = e.getKey();
            RectF r = e.getValue();
            boolean isActive = (w == active) && w.focused && !w.minimized;
            float rad = ui.dp(3f);
            ui.fill.setShader(null);
            ui.fill.setColor(over(r) ? 0x2BFFFFFF
                    : (isActive ? 0x33FFFFFF : (w.minimized ? 0x0EFFFFFF : 0x1AFFFFFF)));
            c.drawRoundRect(r, rad, rad, ui.fill);
            if (isActive) {
                RectF u = new RectF(r.left + ui.dp(3f), r.bottom - ui.dp(2f),
                        r.right - ui.dp(3f), r.bottom);
                ui.fill.setColor(Ui.alpha(w.accent, 235));
                c.drawRoundRect(u, ui.dp(1f), ui.dp(1f), ui.fill);
            }

            float ih = Math.min(r.height() - ui.dp(2f), ui.dp(11f));
            float ix = r.left + ui.dp(4f);
            float iy = r.centerY() - ih / 2f;
            drawAppIcon(c, w, new RectF(ix, iy, ix + ih, iy + ih));

            ui.text.setTypeface(ui.regular);
            ui.text.setTextSize(ui.dp(9.2f));
            ui.text.setColor(w.minimized ? 0x88FFFFFF : (isActive ? 0xFFFFFFFF : 0xCCFFFFFF));
            ui.text.setTextAlign(Paint.Align.LEFT);
            float tx = ix + ih + ui.dp(4f);
            float avail = r.right - ui.dp(4f) - tx;
            if (avail > ui.dp(14f)) {
                String t = ellipsize(w.title, avail);
                c.drawText(t, tx, r.centerY() + ui.dp(3.2f), ui.text);
            }
        }

        // 时钟
        ui.text.setTypeface(ui.mono);
        ui.text.setTextSize(ui.dp(Math.max(7.5f, SIZES_DP[sizeIndex] * 0.48f)));
        ui.text.setColor(0xCCFFFFFF);
        ui.text.setTextAlign(Paint.Align.RIGHT);
        c.drawText(clock, clockR.right - ui.dp(2f),
                content.centerY() + ui.text.getTextSize() * 0.35f, ui.text);

        // 托盘按钮：⌃ + 状态点
        if (over(trayBtn)) {
            ui.fill.setShader(null);
            ui.fill.setColor(0x2BFFFFFF);
            c.drawRoundRect(trayBtn, ui.dp(3f), ui.dp(3f), ui.fill);
        }
        float cx = trayBtn.centerX(), cy = trayBtn.centerY();
        ui.stroke.setStrokeWidth(Math.max(1f, ui.dp(1f)));
        ui.stroke.setColor(0xBBFFFFFF);
        float aw = ui.dp(3.4f);
        c.drawLine(cx - aw, cy + aw * 0.5f, cx, cy - aw * 0.6f, ui.stroke);
        c.drawLine(cx, cy - aw * 0.6f, cx + aw, cy + aw * 0.5f, ui.stroke);
        boolean ok = shizuku != null && shizuku.endsWith("✓");
        ui.circle(c, cx, content.bottom - ui.dp(3.2f), ui.dp(1.5f),
                ok ? 0xFF30D158 : 0xFFFF9F0A);
        ui.text.setTextAlign(Paint.Align.LEFT);
    }

    private void drawStartGlyph(Canvas c, RectF r) {
        boolean hot = menuOpen;
        ui.fill.setShader(null);
        ui.fill.setColor(hot ? 0x33FFFFFF : 0x18FFFFFF);
        c.drawRoundRect(r, ui.dp(3f), ui.dp(3f), ui.fill);
        float s = r.width() * 0.30f, g = r.width() * 0.09f;
        float l = r.centerX() - s - g / 2f, t = r.centerY() - s - g / 2f;
        ui.fill.setColor(0xFF63C6FF);
        c.drawRect(l, t, l + s, t + s, ui.fill);
        ui.fill.setColor(0xFF4E9BF0);
        c.drawRect(l + s + g, t, l + s + g + s, t + s, ui.fill);
        ui.fill.setColor(0xFF3E7FD6);
        c.drawRect(l, t + s + g, l + s, t + s + g + s, ui.fill);
        ui.fill.setColor(0xFF2F66B8);
        c.drawRect(l + s + g, t + s + g, l + s + g + s, t + s + g + s, ui.fill);
    }

    private void drawMenu(Canvas c, List<AppCatalog.App> apps) {
        float rad = ui.dp(9f);
        ui.softShadow(c, menu, rad, 14f, 6f, 12);
        ui.fill.setShader(null);
        ui.fill.setColor(0xF417171C);
        c.drawRoundRect(menu, rad, rad, ui.fill);
        ui.stroke.setStrokeWidth(Math.max(1f, ui.dp(0.8f)));
        ui.stroke.setColor(0x22FFFFFF);
        c.drawRoundRect(menu, rad, rad, ui.stroke);

        drawTabs(c);
        if (tab == TAB_DEVICES) {
            drawDeviceList(c);
            return;
        }

        // 搜索框（点它唤起输入法；支持拼音/首字母）
        boolean empty = searchText == null || searchText.isEmpty();
        ui.fill.setShader(null);
        ui.fill.setColor(0x26FFFFFF);
        c.drawRoundRect(searchBox, ui.dp(5f), ui.dp(5f), ui.fill);
        ui.text.setTypeface(empty ? ui.regular : ui.medium);
        ui.text.setTextSize(ui.dp(8.4f));
        ui.text.setColor(empty ? 0x88FFFFFF : 0xFFEDEDF2);
        ui.text.setTextAlign(Paint.Align.LEFT);
        float stx = searchBox.left + ui.dp(8f);
        String shown = empty ? "搜索应用：直接敲键盘（拼音 / 首字母）" : searchText;
        while (shown.length() > 1 && ui.text.measureText(shown) > searchBox.width() - ui.dp(34f)) {
            shown = shown.substring(0, shown.length() - 1);
        }
        ui.text.setTypeface(ui.mono);
        c.drawText(shown, stx, searchBox.centerY() + ui.dp(3.2f), ui.text);
        ui.text.setTypeface(ui.regular);
        ui.text.setTextSize(ui.dp(7.6f));
        ui.text.setColor(0x88FFFFFF);
        ui.text.setTextAlign(Paint.Align.RIGHT);
        c.drawText(empty ? "应用 " + apps.size() : apps.size() + " 项",
                searchBox.right - ui.dp(8f), searchBox.centerY() + ui.dp(3f), ui.text);
        ui.text.setTextAlign(Paint.Align.LEFT);
        ui.fill.setShader(null);
        ui.fill.setColor(0x1FFFFFFF);
        c.drawRect(menu.left + ui.dp(7f), menu.top + ui.dp(21f) + ui.dp(16f),
                menu.right - ui.dp(7f), menu.top + ui.dp(21f) + ui.dp(16f) + 1f, ui.fill);

        if (apps == null) return;

        // 磁贴网格（裁剪 + 滚动）
        int clip = c.save();
        c.clipRect(menu.left + ui.dp(4f), gridTop, menu.right - ui.dp(4f), gridTop + gridH);
        int firstRow = Math.max(0, (int) Math.floor(menuScroll / tileH));
        int rows = (apps.size() + COLS - 1) / COLS;
        for (int row = firstRow; row < rows; row++) {
            float ty = gridTop + row * tileH - menuScroll;
            if (ty > gridTop + gridH) break;
            for (int col = 0; col < COLS; col++) {
                int idx = row * COLS + col;
                if (idx >= apps.size()) break;
                AppCatalog.App app = apps.get(idx);
                float tx = menu.left + ui.dp(4f) + col * tileW;
                drawTile(c, app, tx, ty);
            }
        }
        c.restoreToCount(clip);

        if (menuCanScroll()) {
            ui.text.setTypeface(ui.mono);
            ui.text.setTextSize(ui.dp(6.8f));
            ui.text.setColor(0x66FFFFFF);
            ui.text.setTextAlign(Paint.Align.RIGHT);
            c.drawText(String.format(Locale.US, "%d%%",
                            Math.round(menuScroll * 100f / Math.max(1f, maxScroll))),
                    menu.right - ui.dp(6f), menu.bottom - ui.dp(2f), ui.text);
        }
    }

    /** 菜单顶部两个页签（应用 / 设备）：选中态是亮块（不靠颜色区分，避开色弱）。 */
    private void drawTabs(Canvas c) {
        ui.text.setTypeface(ui.medium);
        ui.text.setTextSize(ui.dp(7.6f));
        ui.text.setTextAlign(Paint.Align.CENTER);
        drawTab(c, tabApps, "应用", tab == TAB_APPS);
        drawTab(c, tabDevices, "设备", tab == TAB_DEVICES);
        ui.text.setTextAlign(Paint.Align.LEFT);
        ui.text.setTypeface(ui.regular);
    }

    private void drawTab(Canvas c, RectF r, String label, boolean on) {
        ui.fill.setShader(null);
        ui.fill.setColor(on ? 0x33FFFFFF : 0x12FFFFFF);
        c.drawRoundRect(r, ui.dp(4f), ui.dp(4f), ui.fill);
        ui.text.setColor(on ? 0xFFEDEDF2 : 0x88FFFFFF);
        c.drawText(label, r.centerX(), r.centerY() + ui.dp(2.8f), ui.text);
    }

    /** 设备页签：本机 / 已保存目标 / ＋ 添加设备（或某台设备的 App 列表），两行文字 + 右侧动作。 */
    private void drawDeviceList(Canvas c) {
        if (deviceRows.isEmpty() && deviceApps.isEmpty()) return;
        deviceActionRects.clear();
        int clip = c.save();
        c.clipRect(menu.left + ui.dp(4f), listTop, menu.right - ui.dp(4f), listTop + gridH);
        for (int i = 0; i < deviceRows.size(); i++) {
            float ty = listTop + i * rowH - menuScroll;
            if (ty + rowH < listTop) continue;
            if (ty > listTop + gridH) break;
            drawDeviceRow(c, deviceRows.get(i), ty, i);
        }
        if (!deviceApps.isEmpty()) {
            int firstRow = Math.max(0, (int) Math.floor((menuScroll - deviceRowsH()) / tileH));
            int rows = (deviceApps.size() + COLS - 1) / COLS;
            for (int row = firstRow; row < rows; row++) {
                float ty = listTop + deviceRowsH() - menuScroll + row * tileH;
                if (ty > listTop + gridH) break;
                for (int col = 0; col < COLS; col++) {
                    int idx = row * COLS + col;
                    if (idx >= deviceApps.size()) break;
                    RectF r = deviceAppRect(idx);
                    com.macwin.app.device.RemoteApp app = deviceApps.get(idx);
                    // 真图标（设备侧 ICON 拉回来的）优先；拿不到就画"首字 + 按包名稳定色块"
                    drawTile(c, com.macwin.app.device.RemoteIcons.get(app.pkg),
                            com.macwin.app.device.RemoteIcons.accent(app.pkg), app.label,
                            r.left, r.top);
                }
            }
        }
        c.restoreToCount(clip);
        if (menuCanScroll()) {
            ui.text.setTypeface(ui.mono);
            ui.text.setTextSize(ui.dp(6.8f));
            ui.text.setColor(0x66FFFFFF);
            ui.text.setTextAlign(Paint.Align.RIGHT);
            c.drawText(String.format(Locale.US, "%d%%",
                            Math.round(menuScroll * 100f / Math.max(1f, maxScroll))),
                    menu.right - ui.dp(6f), menu.bottom - ui.dp(2f), ui.text);
            ui.text.setTextAlign(Paint.Align.LEFT);
            ui.text.setTypeface(ui.regular);
        }
    }

    /** 一行设备：左侧状态点 + 标题/副标题，右侧动作按钮（连接/断开/打开）。 */
    private void drawDeviceRow(Canvas c, com.macwin.app.device.DeviceMenuRow row, float ty, int index) {
        float pad = ui.dp(2f);
        RectF cell = new RectF(menu.left + ui.dp(4f) + pad, ty + pad,
                menu.right - ui.dp(4f) - pad, ty + rowH - pad);
        if (pointerActive && cell.contains(px, py)) {
            ui.fill.setShader(null);
            ui.fill.setColor(0x1FFFFFFF);
            c.drawRoundRect(cell, ui.dp(5f), ui.dp(5f), ui.fill);
        }
        // 状态点：字号/小圆点共用一套颜色，色盲也能靠右侧动作文案区分
        float dotX = cell.left + ui.dp(8f), dotY = cell.centerY();
        int dot;
        switch (row.kind) {
            case com.macwin.app.device.DeviceMenuRow.KIND_LOCAL:
                dot = 0xFF4E9BF0;                      // 本机：蓝
                break;
            case com.macwin.app.device.DeviceMenuRow.KIND_ADD:
                dot = 0xFF8E8E93;                      // 添加：灰
                break;
            default:
                switch (row.state) {
                    case com.macwin.app.device.RemoteTarget.CONNECTED:
                        dot = 0xFF30D158;              // 已连接：绿
                        break;
                    case com.macwin.app.device.RemoteTarget.CONNECTING:
                        dot = 0xFFFF9F0A;              // 连接中：橙
                        break;
                    case com.macwin.app.device.RemoteTarget.FAILED:
                        dot = 0xFFFF453A;              // 失败：红
                        break;
                    default:
                        dot = 0xFF636366;              // 未连接：深灰
                        break;
                }
                break;
        }
        ui.circle(c, dotX, dotY, ui.dp(3.2f), dot);

        // 右侧动作按钮（先算宽度，标题按剩余宽度省略）
        float actionRight = cell.right - ui.dp(6f);
        float titleLeft = dotX + ui.dp(7f);
        float titleRight = actionRight - ui.dp(4f);
        if (!row.action.isEmpty()) {
            ui.text.setTypeface(ui.medium);
            ui.text.setTextSize(ui.dp(7.2f));
            float aw = ui.text.measureText(row.action) + ui.dp(12f);
            RectF btn = new RectF(actionRight - aw, cell.centerY() - ui.dp(7f),
                    actionRight, cell.centerY() + ui.dp(7f));
            ui.fill.setShader(null);
            ui.fill.setColor(row.state == com.macwin.app.device.RemoteTarget.CONNECTED
                    ? 0x26FFFFFF : 0x332E9BF0);
            c.drawRoundRect(btn, ui.dp(4f), ui.dp(4f), ui.fill);
            ui.text.setColor(row.state == com.macwin.app.device.RemoteTarget.CONNECTED
                    ? 0xCCFFFFFF : 0xFF8FC4F5);
            ui.text.setTextAlign(Paint.Align.CENTER);
            c.drawText(row.action, btn.centerX(), btn.centerY() + ui.dp(2.6f), ui.text);
            ui.text.setTextAlign(Paint.Align.LEFT);
            deviceActionRects.put(index, btn);
            titleRight = btn.left - ui.dp(6f);
        }

        ui.text.setTypeface(ui.medium);
        ui.text.setTextSize(ui.dp(8.2f));
        ui.text.setColor(0xFFEDEDF2);
        c.drawText(ellipsize(row.title, titleRight - titleLeft), titleLeft,
                cell.top + ui.dp(11f), ui.text);
        if (!row.sub.isEmpty()) {
            ui.text.setTypeface(ui.mono);
            ui.text.setTextSize(ui.dp(6.6f));
            ui.text.setColor(0x88FFFFFF);
            c.drawText(ellipsize(row.sub, titleRight - titleLeft), titleLeft,
                    cell.bottom - ui.dp(4.5f), ui.text);
        }
        ui.text.setTypeface(ui.regular);
    }

    /** 设备页签的几何快照（调试图标坐标用；日志里的 rect 直接拿去 {@code input tap}）。 */
    String geomDebug() {
        StringBuilder sb = new StringBuilder();
        sb.append("menu=").append(rect(menu))
                .append(" tab_apps=").append(rect(tabApps))
                .append(" tab_devices=").append(rect(tabDevices))
                .append(" listTop=").append(Math.round(listTop))
                .append(" rowH=").append(Math.round(rowH))
                // 本机开始菜单 app 页的格子几何：与下面 appgrid 的 cell 是**同一组字段**（tileW/tileH/COLS）
                .append(" cell=").append(Math.round(tileW)).append('x').append(Math.round(tileH))
                .append(" cols=").append(COLS)
                .append(" gridH=").append(Math.round(gridH))
                .append(" scroll=").append(Math.round(menuScroll));
        for (int i = 0; i < deviceRows.size(); i++) {
            float ty = listTop + i * rowH - menuScroll;
            sb.append(" row").append(i).append('=').append(deviceRows.get(i).kind).append(':')
                    .append(deviceRows.get(i).title).append(':')
                    .append(rect(new RectF(menu.left + ui.dp(4f), ty,
                            menu.right - ui.dp(4f), ty + rowH)));
            RectF a = deviceActionRects.get(i);
            if (a != null) sb.append(" act").append(i).append('=').append(rect(a));
        }
        if (!deviceApps.isEmpty()) {
            int rows = (deviceApps.size() + COLS - 1) / COLS;
            sb.append(" appgrid=n").append(deviceApps.size()).append(" rows=").append(rows)
                    .append(" cell=").append(Math.round(tileW)).append('x').append(Math.round(tileH))
                    .append(" cols=").append(COLS)
                    .append(" top=").append(Math.round(listTop + deviceRowsH() - menuScroll));
            // 前 5 个格子（够拿去做 input tap 命中换算；矩形就是绘制/命中共用的那一份）
            for (int i = 0; i < Math.min(5, deviceApps.size()); i++) {
                sb.append(" app").append(i).append('=').append(deviceApps.get(i).pkg)
                        .append(':').append(rect(deviceAppRect(i)));
            }
        }
        return sb.toString();
    }

    private static String rect(RectF r) {
        return (int) r.left + "," + (int) r.top + "," + (int) r.right + "," + (int) r.bottom;
    }

    private void drawTile(Canvas c, AppCatalog.App app, float tx, float ty) {
        drawTile(c, app.icon, app.accent, app.label, tx, ty);
    }

    /**
     * 一个格子的绘制：图标框 + 标签行。
     *
     * <p>开始菜单的 app 页与「设备」页里展开的远端 App 网格**共用这一个方法** —— 两边格子长得一样
     * 不是靠两张相似的代码维持，而是同一段绘制（尺寸/圆角/标签省略都只在这里）。
     * {@code icon == null} 时画 {@code accent} 色块 + 标签首字（绝不留空白格子）。
     */
    private void drawTile(Canvas c, Bitmap icon, int accent, String label, float tx, float ty) {
        float pad = ui.dp(2f);
        RectF cell = new RectF(tx + pad, ty + pad, tx + tileW - pad, ty + tileH - pad);
        if (pointerActive && cell.contains(px, py)) {
            ui.fill.setShader(null);
            ui.fill.setColor(0x22FFFFFF);
            c.drawRoundRect(cell, ui.dp(6f), ui.dp(6f), ui.fill);
        }
        float iconH = Math.min(cell.width() - ui.dp(14f), tileH - ui.dp(15f));
        float ix = cell.centerX() - iconH / 2f;
        float iy = cell.top + ui.dp(2f);
        RectF ic = new RectF(ix, iy, ix + iconH, iy + iconH);

        if (icon != null) {
            RectF clipR = new RectF(ic);
            int sc = c.save();
            float r = ui.dp(7f);
            android.graphics.Path p = new android.graphics.Path();
            p.addRoundRect(clipR, r, r, android.graphics.Path.Direction.CW);
            c.clipPath(p);
            c.drawBitmap(icon, null, clipR, ui.bitmap);
            c.restoreToCount(sc);
        } else {
            ui.fill.setShader(null);
            ui.fill.setColor(accent);
            c.drawRoundRect(ic, ui.dp(7f), ui.dp(7f), ui.fill);
            ui.label(c, label.isEmpty() ? "?" : label.substring(0, 1),
                    ic.centerX(), ic.centerY() + ui.dp(5f),
                    13f, 0xF2FFFFFF, ui.medium, Paint.Align.CENTER);
        }

        ui.text.setTypeface(ui.regular);
        ui.text.setTextSize(ui.dp(7.2f));
        ui.text.setColor(0xE6FFFFFF);
        ui.text.setTextAlign(Paint.Align.CENTER);
        String shown = ellipsize(label, cell.width() + ui.dp(3f));
        c.drawText(shown, cell.centerX(), ic.bottom + ui.dp(8.5f), ui.text);
        ui.text.setTextAlign(Paint.Align.LEFT);
    }


    /** 任务栏按钮里的窗口小图标（优先用 App 图标，否则用强调色方块）。 */
    void drawAppIcon(Canvas c, MacWindow w, RectF r) {
        if (w.appIcon != null) {
            RectF clipR = new RectF(r);
            int sc = c.save();
            android.graphics.Path p = new android.graphics.Path();
            p.addRoundRect(clipR, ui.dp(2.5f), ui.dp(2.5f), android.graphics.Path.Direction.CW);
            c.clipPath(p);
            c.drawBitmap(w.appIcon, null, clipR, ui.bitmap);
            c.restoreToCount(sc);
            return;
        }
        ui.fill.setShader(null);
        ui.fill.setColor(w.accent);
        c.drawRoundRect(r, ui.dp(2.5f), ui.dp(2.5f), ui.fill);
    }

    private String ellipsize(String s, float maxW) {
        if (s == null) return "";
        if (ui.text.measureText(s) <= maxW) return s;
        String ell = "…";
        int n = s.length();
        while (n > 1 && ui.text.measureText(s.substring(0, n) + ell) > maxW) n--;
        return s.substring(0, n) + ell;
    }

    private static String shorten(String s, int max) {
        if (s == null) return "?";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
